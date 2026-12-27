package com.example.recording

import android.content.Context
import android.util.Log
import com.example.data.datastore.UserPreferencesRepository
import com.example.walkie.model.WtIceCandidate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.io.FileInputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Client-side background responder for P2P call recording streaming.
 * Listens for Host stream requests via lightweight Firestore signaling and streams the matching
 * local audio file directly over a WebRTC DataChannel using Spotify-style adaptive chunk sizing
 * (12 KB initial fast-start -> ramps up to 24 KB / 48 KB when link is fast -> throttles on backpressure).
 */
class ClientRecordingStreamResponder(
    private val context: Context,
    private val signalingSource: RecordingSignalingSource,
    private val preferencesRepository: UserPreferencesRepository,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "ClientRecordingStream"
        // Keep max frame strictly under WebRTC SCTP 64 KB message ceiling (48 KB + 13 B header)
        private const val MIN_CHUNK_BYTES = 12 * 1024       // 12 KB fast start / congested link
        private const val MID_CHUNK_BYTES = 24 * 1024       // 24 KB steady state
        private const val MAX_CHUNK_BYTES = 48 * 1024       // 48 KB high throughput (safe under 64 KB SCTP)
        private const val LOW_WATERMARK_BYTES = 48 * 1024L
        private const val HIGH_WATERMARK_BYTES = 192 * 1024L
        private const val MAX_BUFFERED_PAUSE_BYTES = 384 * 1024L
    }

    private sealed interface ResponderState {
        data object Idle : ResponderState
        data class Listening(
            val hostCode: String,
            val clientUid: String,
            val listenerJob: Job
        ) : ResponderState
    }

    private val lifecycleLock = Any()
    private var responderState: ResponderState = ResponderState.Idle
    private var activeStreamJob: Job? = null
    private var activePeer: RecordingDataChannelPeer? = null
    private val handledSessions = Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * Starts listening for P2P recording requests. Idempotent for the same (hostCode, clientUid)
     * so calling from both SmsBridgeApp, ClientViewModel, and SmsBridgeService never creates duplicate listeners.
     */
    fun start(hostCode: String, clientUid: String) {
        val normalizedHost = hostCode.trim().uppercase()
        val normalizedClient = clientUid.trim()
        if (normalizedHost.isBlank() || normalizedClient.isBlank()) {
            stop()
            return
        }

        synchronized(lifecycleLock) {
            val current = responderState
            if (current is ResponderState.Listening &&
                current.listenerJob.isActive &&
                current.hostCode == normalizedHost &&
                current.clientUid == normalizedClient
            ) {
                return
            }
            stopLocked()

            val job = scope.launch(Dispatchers.IO) {
                Log.i(TAG, "Started P2P Call Recording responder for host=$normalizedHost client=$normalizedClient")
                signalingSource.observeIncomingStreamRequests(normalizedHost).collect { requests ->
                    if (handledSessions.size > 200) {
                        handledSessions.clear()
                    }
                    val next = requests.firstOrNull { handledSessions.add(it.sessionId) }
                    if (next != null) {
                        handleIncomingRequest(next, normalizedClient)
                    }
                }
            }
            responderState = ResponderState.Listening(
                hostCode = normalizedHost,
                clientUid = normalizedClient,
                listenerJob = job
            )
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        val current = responderState
        if (current is ResponderState.Listening) {
            current.listenerJob.cancel()
        }
        responderState = ResponderState.Idle
        teardownActiveStream()
    }

    private fun teardownActiveStream() {
        activeStreamJob?.cancel()
        activeStreamJob = null
        activePeer?.dispose()
        activePeer = null
    }

    private fun handleIncomingRequest(request: RecordingStreamSession, myClientUid: String) {
        val isExactTarget = request.targetClientUid.isBlank() ||
            request.targetClientUid == "cellular_fallback" ||
            request.targetClientUid == myClientUid

        if (isExactTarget) {
            launchStreamSession(request, isFallbackResponder = false)
        } else {
            // Multi-client / reinstalled-client fallback: give exact target 1.8s to claim first.
            // If the original clientUid is offline or stale (e.g. "2 Clients Connected"), step in seamlessly!
            scope.launch(Dispatchers.IO) {
                delay(1_800L)
                val latest = signalingSource.getSessionOnce(request.sessionId)
                if (latest == null || latest.status != RecordingStreamStatus.REQUESTED) {
                    Log.d(TAG, "Session ${request.sessionId} already claimed (${latest?.status}); fallback skipping.")
                    return@launch
                }
                Log.i(TAG, "Original targetClientUid=${request.targetClientUid} did not claim ${request.sessionId}; stepping in as fallback client=$myClientUid")
                launchStreamSession(latest, isFallbackResponder = true)
            }
        }
    }

    private fun launchStreamSession(request: RecordingStreamSession, isFallbackResponder: Boolean) {
        teardownActiveStream()

        activeStreamJob = scope.launch(Dispatchers.IO) {
            val sessionId = request.sessionId
            var peer: RecordingDataChannelPeer? = null
            var sessionObserverJob: Job? = null
            var pumpJob: Job? = null

            try {
                val offerSdp = request.offer
                if (offerSdp.isNullOrBlank()) {
                    signalingSource.markError(sessionId, "Invalid P2P stream offer")
                    return@launch
                }

                val treeUri = preferencesRepository.callRecordingsTreeUriFlow.firstOrNull()
                val matchResult = CallRecordingLocator.findRecordingWithDiagnostics(
                    context = context,
                    treeUriString = treeUri,
                    callId = request.callId,
                    phoneNumber = request.phoneNumber,
                    contactName = request.contactName,
                    callTimestampMs = request.callTimestamp,
                    durationSeconds = request.callDurationSeconds,
                    preferredFileName = request.preferredFileName
                )

                val recording = when (matchResult) {
                    is RecordingMatchResult.Found -> matchResult.recording
                    is RecordingMatchResult.NotFound -> {
                        if (isFallbackResponder) {
                            // Wait slightly longer so any other paired client that DOES have the file can claim it first
                            delay(2_200L)
                            val recheck = signalingSource.getSessionOnce(sessionId)
                            if (recheck == null || recheck.status != RecordingStreamStatus.REQUESTED) {
                                return@launch
                            }
                        }
                        Log.w(
                            TAG,
                            "Recording not found for call=${request.callId} (scanned=${matchResult.totalFilesScanned}, permValid=${matchResult.permissionValid}): ${matchResult.message}"
                        )
                        signalingSource.markError(sessionId, matchResult.message)
                        return@launch
                    }
                }

                val paused = AtomicBoolean(false)
                val closedByHost = AtomicBoolean(false)
                val seekTargetOffset = AtomicLong(-1L)
                val addedHostCandidates = Collections.synchronizedSet(mutableSetOf<String>())
                val answerDocWritten = AtomicBoolean(false)
                val pendingLocalIceCandidates = Collections.synchronizedList(mutableListOf<WtIceCandidate>())

                peer = RecordingDataChannelPeer(
                    context = context,
                    isInitiator = false,
                    listener = object : RecordingDataChannelPeer.Listener {
                        override fun onLocalIceCandidate(sdpMid: String, sdpMLineIndex: Int, sdp: String) {
                            val cand = WtIceCandidate(sdp = sdp, sdpMid = sdpMid, sdpMLineIndex = sdpMLineIndex)
                            if (!answerDocWritten.get()) {
                                pendingLocalIceCandidates.add(cand)
                                return
                            }
                            scope.launch(Dispatchers.IO) {
                                signalingSource.addIceCandidateClient(sessionId, cand)
                            }
                        }

                        override fun onIceStateChanged(state: PeerConnection.IceConnectionState) {
                            if (state == PeerConnection.IceConnectionState.FAILED ||
                                state == PeerConnection.IceConnectionState.CLOSED
                            ) {
                                closedByHost.set(true)
                            }
                        }

                        override fun onDataChannelOpen() {
                            val currentPeer = activePeer ?: return
                            if (pumpJob?.isActive == true) return
                            pumpJob = scope.launch(Dispatchers.IO) {
                                streamFileAdaptively(
                                    peer = currentPeer,
                                    recording = recording,
                                    paused = paused,
                                    closedByHost = closedByHost,
                                    seekTargetOffset = seekTargetOffset
                                )
                            }
                        }

                        override fun onDataChannelClosed() {
                            closedByHost.set(true)
                        }

                        override fun onControlMessage(json: String) {
                            try {
                                val obj = JSONObject(json)
                                when (obj.optString("cmd")) {
                                    "SEEK" -> {
                                        val offset = obj.optLong("offset", 0L).coerceAtLeast(0L)
                                        Log.d(TAG, "Host requested P2P SEEK to byte $offset")
                                        seekTargetOffset.set(offset)
                                        paused.set(false)
                                    }
                                    "PAUSE" -> paused.set(true)
                                    "RESUME" -> paused.set(false)
                                    "CLOSE" -> closedByHost.set(true)
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "Malformed control JSON: $json", e)
                            }
                        }

                        override fun onAudioChunkReceived(offset: Long, data: ByteArray) {
                            // Client is sender only
                        }
                    }
                )
                activePeer = peer

                // Apply any host ICE candidates already present on the request doc
                request.iceCandidatesHost.forEach { cand ->
                    val key = "${cand.sdpMid}|${cand.sdpMLineIndex}|${cand.sdp}"
                    if (addedHostCandidates.add(key)) {
                        peer.addRemoteIceCandidate(cand.sdpMid, cand.sdpMLineIndex, cand.sdp)
                    }
                }

                // Observe session updates for trickle ICE candidates & remote stop
                sessionObserverJob = scope.launch(Dispatchers.IO) {
                    signalingSource.observeSession(sessionId).collect { updated ->
                        if (updated == null || updated.status == RecordingStreamStatus.ENDED) {
                            closedByHost.set(true)
                            return@collect
                        }
                        updated.iceCandidatesHost.forEach { cand ->
                            val key = "${cand.sdpMid}|${cand.sdpMLineIndex}|${cand.sdp}"
                            if (addedHostCandidates.add(key)) {
                                peer.addRemoteIceCandidate(cand.sdpMid, cand.sdpMLineIndex, cand.sdp)
                            }
                        }
                    }
                }

                peer.setRemoteOfferAndCreateAnswer(
                    offerSdp = offerSdp,
                    onSuccess = { answerSdp ->
                        scope.launch(Dispatchers.IO) {
                            val initialCandidates = synchronized(pendingLocalIceCandidates) {
                                val copy = pendingLocalIceCandidates.toList()
                                pendingLocalIceCandidates.clear()
                                copy
                            }
                            signalingSource.writeAnswerAndMetadata(
                                sessionId = sessionId,
                                answerSdp = answerSdp,
                                fileName = recording.fileName,
                                fileSizeBytes = recording.sizeBytes,
                                durationMs = recording.durationMs,
                                mimeType = recording.mimeType,
                                initialClientCandidates = initialCandidates
                            )
                            answerDocWritten.set(true)

                            val extraCandidates = synchronized(pendingLocalIceCandidates) {
                                val copy = pendingLocalIceCandidates.toList()
                                pendingLocalIceCandidates.clear()
                                copy
                            }
                            extraCandidates.forEach { cand ->
                                signalingSource.addIceCandidateClient(sessionId, cand)
                            }

                            Log.i(TAG, "Answered P2P recording stream $sessionId (${recording.fileName}, ${recording.sizeBytes} bytes)")
                        }
                    },
                    onFailure = { err ->
                        scope.launch(Dispatchers.IO) {
                            signalingSource.markError(sessionId, "WebRTC answer failed: $err")
                        }
                        closedByHost.set(true)
                    }
                )

                // Wait until stream finishes or times out (max 15 min per playback session)
                val maxEnd = System.currentTimeMillis() + 15 * 60_000L
                while (isActive && !closedByHost.get() && System.currentTimeMillis() < maxEnd) {
                    delay(250L)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error handling P2P recording stream $sessionId", e)
                signalingSource.markError(sessionId, e.message ?: "P2P stream failed")
            } finally {
                pumpJob?.cancel()
                sessionObserverJob?.cancel()
                peer?.dispose()
                if (activePeer === peer) {
                    activePeer = null
                }
                Log.d(TAG, "Cleaned up Client P2P recording stream $sessionId")
            }
        }
    }

    private suspend fun streamFileAdaptively(
        peer: RecordingDataChannelPeer,
        recording: LocalCallRecording,
        paused: AtomicBoolean,
        closedByHost: AtomicBoolean,
        seekTargetOffset: AtomicLong
    ) {
        val pfd = CallRecordingLocator.openFileDescriptor(context, recording.uri)
        if (pfd == null) {
            peer.sendControlMessage(
                JSONObject().put("evt", "ERROR").put("msg", "Could not open local recording file").toString()
            )
            closedByHost.set(true)
            return
        }

        try {
            FileInputStream(pfd.fileDescriptor).use { fis ->
                val channel = fis.channel
                val fileSize = try {
                    channel.size().takeIf { it > 0L }
                        ?: pfd.statSize.takeIf { it > 0L }
                        ?: recording.sizeBytes
                } catch (_: Exception) {
                    pfd.statSize.takeIf { it > 0L } ?: recording.sizeBytes
                }

                if (fileSize <= 0L) {
                    peer.sendControlMessage(
                        JSONObject().put("evt", "ERROR").put("msg", "Recording file is empty or unreadable").toString()
                    )
                    closedByHost.set(true)
                    return
                }

                // Send metadata header first so Host immediately initializes progressive MediaDataSource
                val metaJson = JSONObject()
                    .put("evt", "META")
                    .put("size", fileSize)
                    .put("durationMs", recording.durationMs)
                    .put("mime", recording.mimeType)
                    .put("name", recording.fileName)
                    .toString()
                peer.sendControlMessage(metaJson)

                var currentOffset = 0L
                var currentChunkSize = MIN_CHUNK_BYTES // Start fast with 12 KB chunks
                var consecutiveFastSends = 0
                var eofNotified = false
                val scratch = ByteArray(MAX_CHUNK_BYTES)

                while (!closedByHost.get() && peer.isChannelOpen()) {
                    // 1. Honor instant SEEK requests from Host (MediaPlayer moov-atom or user scrub!)
                    val requestedSeek = seekTargetOffset.getAndSet(-1L)
                    if (requestedSeek >= 0L) {
                        currentOffset = requestedSeek.coerceAtMost(fileSize)
                        channel.position(currentOffset)
                        // Drop chunk size briefly to 12 KB right after seek for ultra-low seek latency
                        currentChunkSize = MIN_CHUNK_BYTES
                        consecutiveFastSends = 0
                        eofNotified = false
                    }

                    // 2. If paused, wait cleanly until resumed or seeked (saves data!)
                    if (paused.get()) {
                        delay(80L)
                        continue
                    }

                    // 3. If we reached end of file, notify EOF and stay alive for any future user seeks
                    if (currentOffset >= fileSize) {
                        if (!eofNotified) {
                            peer.sendControlMessage(JSONObject().put("evt", "EOF").toString())
                            eofNotified = true
                        }
                        delay(120L)
                        continue
                    }

                    // 4. Adaptive congestion control based on WebRTC DataChannel bufferedAmount
                    val buffered = peer.bufferedAmount()
                    if (buffered > MAX_BUFFERED_PAUSE_BYTES) {
                        currentChunkSize = MIN_CHUNK_BYTES
                        consecutiveFastSends = 0
                        delay(30L)
                        continue
                    } else if (buffered > HIGH_WATERMARK_BYTES) {
                        currentChunkSize = maxOf(MIN_CHUNK_BYTES, currentChunkSize / 2)
                        consecutiveFastSends = 0
                        delay(12L)
                    } else if (buffered < LOW_WATERMARK_BYTES) {
                        consecutiveFastSends++
                        if (consecutiveFastSends >= 3 && currentChunkSize < MAX_CHUNK_BYTES) {
                            currentChunkSize = when (currentChunkSize) {
                                MIN_CHUNK_BYTES -> MID_CHUNK_BYTES
                                else -> MAX_CHUNK_BYTES
                            }
                            consecutiveFastSends = 0
                        }
                    }

                    // 5. Read next adaptive slice from local file channel
                    val toRead = minOf(currentChunkSize.toLong(), fileSize - currentOffset).toInt()
                    val buf = java.nio.ByteBuffer.wrap(scratch, 0, toRead)
                    var totalRead = 0
                    while (totalRead < toRead) {
                        val n = channel.read(buf)
                        if (n <= 0) break
                        totalRead += n
                    }

                    if (totalRead <= 0) {
                        if (!eofNotified) {
                            peer.sendControlMessage(JSONObject().put("evt", "EOF").toString())
                            eofNotified = true
                        }
                        delay(120L)
                        continue
                    }

                    val sent = peer.sendAudioChunk(currentOffset, scratch, totalRead)
                    if (!sent) {
                        delay(25L)
                        continue
                    }
                    currentOffset += totalRead
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error during adaptive P2P chunk streaming", e)
            peer.sendControlMessage(
                JSONObject().put("evt", "ERROR").put("msg", e.message ?: "Streaming error").toString()
            )
        } finally {
            try {
                pfd.close()
            } catch (_: Exception) {}
        }
    }
}
