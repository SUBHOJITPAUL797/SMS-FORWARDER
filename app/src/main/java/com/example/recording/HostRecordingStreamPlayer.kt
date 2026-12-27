package com.example.recording

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import com.example.domain.model.CallRecord
import com.example.walkie.model.WtIceCandidate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Host-side adaptive P2P call recording player.
 * Connects directly to the Client phone via WebRTC DataChannel and feeds incoming audio chunks
 * into Android's MediaPlayer via [P2pChunkedMediaDataSource] so playback starts progressively
 * (like Spotify) without ever storing audio files in Firestore or waiting for the full file.
 */
class HostRecordingStreamPlayer(
    private val context: Context,
    private val signalingSource: RecordingSignalingSource,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "HostRecordingPlayer"
        private const val INITIAL_PREBUFFER_BYTES = 24 * 1024L // Start playback after just ~24 KB!
        private const val CONNECT_TIMEOUT_MS = 25_000L
    }

    private val _state = MutableStateFlow(RecordingStreamUiState())
    val state: StateFlow<RecordingStreamUiState> = _state.asStateFlow()

    private var activeSessionId: String? = null
    private var peer: RecordingDataChannelPeer? = null
    private var dataSource: P2pChunkedMediaDataSource? = null
    private var mediaPlayer: MediaPlayer? = null
    private var sessionObserverJob: Job? = null
    private var progressTickerJob: Job? = null
    private var connectTimeoutJob: Job? = null
    private val mediaPlayerStarted = AtomicBoolean(false)
    private val mediaPlayerPrepared = AtomicBoolean(false)

    // Rolling throughput telemetry
    private val bytesWindowCount = AtomicLong(0L)
    private var bytesWindowStartMs = System.currentTimeMillis()

    fun togglePlayCall(hostCode: String, myUid: String, call: CallRecord) {
        val current = _state.value
        if (current.activeCallId == call.callId) {
            when (current.phase) {
                RecordingPlaybackPhase.PLAYING -> {
                    pause()
                    return
                }
                RecordingPlaybackPhase.PAUSED -> {
                    resume()
                    return
                }
                RecordingPlaybackPhase.COMPLETED -> {
                    seekTo(0L)
                    resume()
                    return
                }
                RecordingPlaybackPhase.CONNECTING, RecordingPlaybackPhase.BUFFERING -> {
                    stop()
                    return
                }
                RecordingPlaybackPhase.ERROR, RecordingPlaybackPhase.IDLE -> {
                    // Restart fresh
                }
            }
        }
        startStreamingCall(hostCode, myUid, call)
    }

    fun pause() {
        try {
            val mp = mediaPlayer
            if (mp != null && mediaPlayerPrepared.get() && mp.isPlaying) {
                mp.pause()
                peer?.sendControlMessage(JSONObject().put("cmd", "PAUSE").toString())
                _state.update { it.copy(phase = RecordingPlaybackPhase.PAUSED) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error pausing P2P playback", e)
        }
    }

    fun resume() {
        try {
            val mp = mediaPlayer
            if (mp != null && mediaPlayerPrepared.get()) {
                peer?.sendControlMessage(JSONObject().put("cmd", "RESUME").toString())
                mp.start()
                _state.update { it.copy(phase = RecordingPlaybackPhase.PLAYING) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error resuming P2P playback", e)
        }
    }

    fun seekTo(positionMs: Long) {
        val mp = mediaPlayer ?: return
        if (!mediaPlayerPrepared.get()) return
        val duration = _state.value.durationMs.coerceAtLeast(1L)
        val clampedMs = positionMs.coerceIn(0L, duration)
        val totalBytes = _state.value.totalBytes
        if (totalBytes > 0L) {
            val estByteOffset = ((clampedMs.toDouble() / duration.toDouble()) * totalBytes.toDouble())
                .toLong()
                .coerceIn(0L, totalBytes)
            sendSeekCommand(estByteOffset)
        }
        try {
            mp.seekTo(clampedMs.toInt())
            _state.update { it.copy(positionMs = clampedMs) }
        } catch (e: Exception) {
            Log.w(TAG, "Error seeking P2P audio", e)
        }
    }

    fun stop() {
        val oldSessionId = activeSessionId
        activeSessionId = null

        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        progressTickerJob?.cancel()
        progressTickerJob = null
        sessionObserverJob?.cancel()
        sessionObserverJob = null

        mediaPlayerStarted.set(false)
        mediaPlayerPrepared.set(false)

        try {
            peer?.sendControlMessage(JSONObject().put("cmd", "CLOSE").toString())
        } catch (_: Exception) {}

        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {}
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null

        try {
            dataSource?.close()
        } catch (_: Exception) {}
        dataSource = null

        peer?.dispose()
        peer = null

        if (!oldSessionId.isNullOrBlank()) {
            scope.launch(Dispatchers.IO) {
                signalingSource.markEnded(oldSessionId)
                delay(1500L)
                signalingSource.deleteSession(oldSessionId)
            }
        }

        _state.value = RecordingStreamUiState()
    }

    private fun startStreamingCall(hostCode: String, myUid: String, call: CallRecord) {
        stop()

        val normalizedHostCode = hostCode.trim().uppercase()
        if (normalizedHostCode.isBlank()) {
            _state.value = RecordingStreamUiState(
                activeCallId = call.callId,
                phase = RecordingPlaybackPhase.ERROR,
                errorMessage = "Host code unavailable."
            )
            return
        }

        val sessionId = "stream_${UUID.randomUUID().toString().take(12)}"
        activeSessionId = sessionId
        bytesWindowCount.set(0L)
        bytesWindowStartMs = System.currentTimeMillis()

        val initialDurationMs = if (call.recordingDurationMs > 0L) {
            call.recordingDurationMs
        } else {
            call.durationSeconds.coerceAtLeast(0) * 1000L
        }

        _state.value = RecordingStreamUiState(
            activeCallId = call.callId,
            phase = RecordingPlaybackPhase.CONNECTING,
            fileName = call.recordingFileName,
            durationMs = initialDurationMs,
            totalBytes = call.recordingSizeBytes,
            statusDetail = "Sending P2P signal to Client..."
        )

        val addedClientCandidates = Collections.synchronizedSet(mutableSetOf<String>())
        val answerApplied = AtomicBoolean(false)
        val dataChannelOpened = AtomicBoolean(false)
        val requestDocCreated = AtomicBoolean(false)
        val pendingLocalIceCandidates = Collections.synchronizedList(mutableListOf<WtIceCandidate>())

        val newPeer = RecordingDataChannelPeer(
            context = context,
            isInitiator = true,
            listener = object : RecordingDataChannelPeer.Listener {
                override fun onLocalIceCandidate(sdpMid: String, sdpMLineIndex: Int, sdp: String) {
                    if (activeSessionId != sessionId) return
                    val cand = WtIceCandidate(sdp = sdp, sdpMid = sdpMid, sdpMLineIndex = sdpMLineIndex)
                    if (!requestDocCreated.get()) {
                        pendingLocalIceCandidates.add(cand)
                        return
                    }
                    scope.launch(Dispatchers.IO) {
                        signalingSource.addIceCandidateHost(sessionId, cand)
                    }
                }

                override fun onIceStateChanged(state: PeerConnection.IceConnectionState) {
                    if (activeSessionId != sessionId) return
                    when (state) {
                        PeerConnection.IceConnectionState.FAILED -> {
                            failStream(sessionId, call.callId, "P2P connection failed (check Client is online).")
                        }
                        else -> {}
                    }
                }

                override fun onDataChannelOpen() {
                    if (activeSessionId != sessionId) return
                    dataChannelOpened.set(true)
                    connectTimeoutJob?.cancel()
                    _state.update {
                        if (it.phase == RecordingPlaybackPhase.CONNECTING) {
                            it.copy(
                                phase = RecordingPlaybackPhase.BUFFERING,
                                statusDetail = "P2P tunnel open • Buffering audio chunks..."
                            )
                        } else it
                    }
                }

                override fun onDataChannelClosed() {
                    if (activeSessionId != sessionId) return
                    dataSource?.markChannelClosed()
                }

                override fun onControlMessage(json: String) {
                    if (activeSessionId != sessionId) return
                    handleControlEvent(sessionId, call.callId, json)
                }

                override fun onAudioChunkReceived(offset: Long, data: ByteArray) {
                    if (activeSessionId != sessionId) return
                    handleIncomingChunk(sessionId, call.callId, offset, data)
                }
            }
        )
        peer = newPeer

        // Timeout with stage-specific diagnosis (Signaling vs NAT/ICE tunnel)
        connectTimeoutJob = scope.launch(Dispatchers.IO) {
            delay(CONNECT_TIMEOUT_MS)
            if (activeSessionId == sessionId && _state.value.phase == RecordingPlaybackPhase.CONNECTING) {
                val diagnosticMsg = when {
                    !requestDocCreated.get() ->
                        "Could not reach signaling server. Check internet on this Host phone."
                    !answerApplied.get() ->
                        "Client phone did not answer. Open SMS Bridge on the Client phone and ensure both devices run the latest update."
                    !dataChannelOpened.get() ->
                        "Client found recording, but P2P tunnel timed out across mobile/Wi-Fi NAT. Tap retry to reconnect."
                    else ->
                        "P2P connection timed out. Tap retry."
                }
                failStream(sessionId, call.callId, diagnosticMsg)
            }
        }

        newPeer.createOffer(
            onSuccess = { offerSdp ->
                scope.launch(Dispatchers.IO) {
                    if (activeSessionId != sessionId) return@launch
                    val initialCandidates = synchronized(pendingLocalIceCandidates) {
                        val copy = pendingLocalIceCandidates.toList()
                        pendingLocalIceCandidates.clear()
                        copy
                    }
                    val session = RecordingStreamSession(
                        sessionId = sessionId,
                        hostCode = normalizedHostCode,
                        hostUid = myUid,
                        targetClientUid = call.clientUid,
                        callId = call.callId,
                        phoneNumber = call.phoneNumber,
                        contactName = call.contactName,
                        callTimestamp = call.timestamp,
                        callDurationSeconds = call.durationSeconds,
                        preferredFileName = call.recordingFileName,
                        status = RecordingStreamStatus.REQUESTED,
                        offer = offerSdp,
                        iceCandidatesHost = initialCandidates
                    )
                    val res = signalingSource.createStreamRequest(session)
                    if (res.isFailure) {
                        failStream(sessionId, call.callId, "Failed to signal Client phone (check internet).")
                        return@launch
                    }
                    requestDocCreated.set(true)
                    _state.update {
                        if (it.phase == RecordingPlaybackPhase.CONNECTING) {
                            it.copy(statusDetail = "Waiting for Client phone to locate recording...")
                        } else it
                    }

                    // Flush any ICE candidates gathered while createStreamRequest was in-flight
                    val extraCandidates = synchronized(pendingLocalIceCandidates) {
                        val copy = pendingLocalIceCandidates.toList()
                        pendingLocalIceCandidates.clear()
                        copy
                    }
                    extraCandidates.forEach { cand ->
                        signalingSource.addIceCandidateHost(sessionId, cand)
                    }

                    // Observe Client answer, ICE candidates, and error status
                    sessionObserverJob = scope.launch(Dispatchers.IO) {
                        signalingSource.observeSession(sessionId).collect { updated ->
                            if (activeSessionId != sessionId || updated == null) return@collect

                            if (updated.status == RecordingStreamStatus.ERROR) {
                                failStream(
                                    sessionId,
                                    call.callId,
                                    updated.errorMessage ?: "Recording unavailable on Client phone."
                                )
                                return@collect
                            }

                            if (!updated.answer.isNullOrBlank() && answerApplied.compareAndSet(false, true)) {
                                _state.update {
                                    if (it.phase == RecordingPlaybackPhase.CONNECTING) {
                                        it.copy(statusDetail = "Client found file • Opening P2P tunnel...")
                                    } else it
                                }
                                if (updated.fileSizeBytes > 0L) {
                                    ensureDataSourceInitialized(
                                        sessionId = sessionId,
                                        fileSize = updated.fileSizeBytes,
                                        durationMs = updated.durationMs,
                                        fileName = updated.fileName
                                    )
                                }
                                newPeer.setRemoteAnswer(updated.answer)
                            }

                            updated.iceCandidatesClient.forEach { cand ->
                                val key = "${cand.sdpMid}|${cand.sdpMLineIndex}|${cand.sdp}"
                                if (addedClientCandidates.add(key)) {
                                    newPeer.addRemoteIceCandidate(cand.sdpMid, cand.sdpMLineIndex, cand.sdp)
                                }
                            }
                        }
                    }
                }
            },
            onFailure = { err ->
                failStream(sessionId, call.callId, "Could not start P2P offer: $err")
            }
        )
    }

    private fun handleControlEvent(sessionId: String, callId: String, json: String) {
        try {
            val obj = JSONObject(json)
            when (obj.optString("evt")) {
                "META" -> {
                    val size = obj.optLong("size", 0L)
                    val durationMs = obj.optLong("durationMs", 0L)
                    val name = obj.optString("name", "")
                    if (size > 0L) {
                        ensureDataSourceInitialized(sessionId, size, durationMs, name)
                    }
                }
                "EOF" -> {
                    dataSource?.markEof()
                    maybeStartProgressivePlayback(sessionId, callId, forceStart = true)
                }
                "ERROR" -> {
                    failStream(sessionId, callId, obj.optString("msg", "Client streaming error"))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error parsing control event: $json", e)
        }
    }

    @Synchronized
    private fun ensureDataSourceInitialized(
        sessionId: String,
        fileSize: Long,
        durationMs: Long,
        fileName: String
    ) {
        if (activeSessionId != sessionId || dataSource != null || fileSize <= 0L) return
        val cacheFile = File(context.cacheDir, "p2p_call_${sessionId}.tmp")
        dataSource = P2pChunkedMediaDataSource(
            tempFile = cacheFile,
            totalSizeBytes = fileSize,
            onNeedByteOffset = { neededOffset ->
                sendSeekCommand(neededOffset)
            }
        )
        _state.update { cur ->
            cur.copy(
                fileName = fileName.ifBlank { cur.fileName },
                totalBytes = fileSize,
                durationMs = if (durationMs > 0L) durationMs else cur.durationMs
            )
        }
    }

    private fun handleIncomingChunk(sessionId: String, callId: String, offset: Long, data: ByteArray) {
        val ds = dataSource ?: return
        ds.writeChunk(offset, data)

        // Update adaptive chunk & throughput telemetry
        val now = System.currentTimeMillis()
        val accumulated = bytesWindowCount.addAndGet(data.size.toLong())
        val elapsedMs = (now - bytesWindowStartMs).coerceAtLeast(1L)
        var kbps = _state.value.throughputKbps
        if (elapsedMs >= 500L) {
            kbps = ((accumulated * 1000L) / elapsedMs / 1024L).toInt().coerceAtLeast(1)
            bytesWindowCount.set(0L)
            bytesWindowStartMs = now
        }

        val buffered = ds.totalBufferedBytes()
        val chunkKb = (data.size / 1024).coerceAtLeast(1)
        _state.update { cur ->
            cur.copy(
                bufferedBytes = buffered,
                currentChunkKb = chunkKb,
                throughputKbps = kbps
            )
        }

        val threshold = minOf(INITIAL_PREBUFFER_BYTES, ds.size)
        if (buffered >= threshold) {
            maybeStartProgressivePlayback(sessionId, callId, forceStart = false)
        }
    }

    private fun maybeStartProgressivePlayback(sessionId: String, callId: String, forceStart: Boolean) {
        val ds = dataSource ?: return
        if (!forceStart && ds.totalBufferedBytes() < minOf(INITIAL_PREBUFFER_BYTES, ds.size)) return
        if (!mediaPlayerStarted.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            if (activeSessionId != sessionId) return@launch
            try {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(ds)
                    setOnPreparedListener { player ->
                        if (activeSessionId != sessionId) {
                            player.release()
                            return@setOnPreparedListener
                        }
                        mediaPlayerPrepared.set(true)
                        val realDuration = player.duration.toLong()
                        if (realDuration > 0L) {
                            _state.update { it.copy(durationMs = realDuration) }
                        }
                        player.start()
                        _state.update { it.copy(phase = RecordingPlaybackPhase.PLAYING) }
                        startProgressTicker(sessionId)
                        Log.i(TAG, "Progressive P2P playback started immediately (duration=${realDuration}ms)")
                    }
                    setOnCompletionListener {
                        if (activeSessionId == sessionId) {
                            _state.update {
                                it.copy(
                                    phase = RecordingPlaybackPhase.COMPLETED,
                                    positionMs = it.durationMs
                                )
                            }
                        }
                    }
                    setOnErrorListener { _, what, extra ->
                        Log.e(TAG, "MediaPlayer error what=$what extra=$extra")
                        if (activeSessionId == sessionId) {
                            failStream(sessionId, callId, "Audio format error during P2P playback.")
                        }
                        true
                    }
                }
                mediaPlayer = mp
                mp.prepareAsync()
            } catch (e: Exception) {
                Log.e(TAG, "Failed preparing progressive MediaPlayer", e)
                failStream(sessionId, callId, "Could not start audio playback: ${e.message}")
            }
        }
    }

    private fun startProgressTicker(sessionId: String) {
        progressTickerJob?.cancel()
        progressTickerJob = scope.launch(Dispatchers.IO) {
            while (isActive && activeSessionId == sessionId) {
                val mp = mediaPlayer
                val ds = dataSource
                if (mp != null && mediaPlayerPrepared.get()) {
                    try {
                        val pos = mp.currentPosition.toLong().coerceAtLeast(0L)
                        val dur = mp.duration.toLong().takeIf { it > 0L } ?: _state.value.durationMs
                        val buf = ds?.totalBufferedBytes() ?: _state.value.bufferedBytes
                        _state.update { cur ->
                            cur.copy(
                                positionMs = pos.coerceAtMost(dur.coerceAtLeast(pos)),
                                durationMs = dur,
                                bufferedBytes = buf
                            )
                        }
                    } catch (_: Exception) {}
                }
                delay(250L)
            }
        }
    }

    private fun sendSeekCommand(byteOffset: Long) {
        try {
            peer?.sendControlMessage(
                JSONObject()
                    .put("cmd", "SEEK")
                    .put("offset", byteOffset.coerceAtLeast(0L))
                    .toString()
            )
        } catch (_: Exception) {}
    }

    private fun failStream(sessionId: String, callId: String, message: String) {
        if (activeSessionId != sessionId) return
        Log.w(TAG, "P2P recording stream error ($sessionId): $message")
        connectTimeoutJob?.cancel()
        progressTickerJob?.cancel()
        sessionObserverJob?.cancel()
        dataSource?.markError()
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
        try {
            dataSource?.close()
        } catch (_: Exception) {}
        dataSource = null
        peer?.dispose()
        peer = null
        activeSessionId = null

        scope.launch(Dispatchers.IO) {
            signalingSource.deleteSession(sessionId)
        }

        _state.value = RecordingStreamUiState(
            activeCallId = callId,
            phase = RecordingPlaybackPhase.ERROR,
            errorMessage = message
        )
    }
}
