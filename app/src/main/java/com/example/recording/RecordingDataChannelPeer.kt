package com.example.recording

import android.content.Context
import android.util.Log
import com.example.walkie.engine.PeerConnectionEngine
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer

/**
 * WebRTC DataChannel peer dedicated to low-latency P2P adaptive chunked audio streaming.
 * Uses a single ordered, reliable DataChannel ("call_audio_stream") over direct P2P ICE/STUN:
 *  - Binary frames: [0x41 ('A')][8-byte offset][4-byte length][raw audio chunk bytes]
 *  - Text frames: lightweight JSON control commands (SEEK, PAUSE, RESUME, CLOSE, META, EOF, ERROR)
 */
class RecordingDataChannelPeer(
    context: Context,
    private val isInitiator: Boolean,
    private val listener: Listener
) {
    interface Listener {
        fun onLocalIceCandidate(sdpMid: String, sdpMLineIndex: Int, sdp: String)
        fun onIceStateChanged(state: PeerConnection.IceConnectionState)
        fun onDataChannelOpen()
        fun onDataChannelClosed()
        fun onControlMessage(json: String)
        fun onAudioChunkReceived(offset: Long, data: ByteArray)
    }

    companion object {
        private const val TAG = "RecordingDataPeer"
        private const val CHANNEL_LABEL = "call_audio_stream"
        private const val MAGIC_AUDIO_CHUNK: Byte = 0x41 // 'A'
        private const val HEADER_BYTES = 1 + 8 + 4
    }

    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    @Volatile
    private var dataChannel: DataChannel? = null
    @Volatile
    private var disposed = false
    @Volatile
    private var remoteDescriptionSet = false
    private val iceLock = Any()
    private val sendLock = Any()
    private val pendingRemoteCandidates = mutableListOf<IceCandidate>()

    init {
        PeerConnectionEngine.initFactoryIfNeeded(context)
        setup()
    }

    private fun setup() {
        factory = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .createPeerConnectionFactory()

        val iceServers = listOf(
            // Fast direct P2P STUN (used first on same LAN / non-symmetric NAT)
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.relay.metered.ca:80").createIceServer(),
            // Public TURN relays for Symmetric 5G CGNAT <-> Wi-Fi NAT traversal
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443?transport=tcp")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer(),
            PeerConnection.IceServer.builder("turns:openrelay.metered.ca:443?transport=tcp")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer()
        )

        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceTransportsType = PeerConnection.IceTransportsType.ALL
        }

        peerConnection = factory?.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate != null && !disposed) {
                    listener.onLocalIceCandidate(
                        candidate.sdpMid ?: "",
                        candidate.sdpMLineIndex,
                        candidate.sdp
                    )
                }
            }

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                if (newState != null && !disposed) {
                    Log.d(TAG, "P2P stream ICE state: $newState")
                    listener.onIceStateChanged(newState)
                }
            }

            override fun onDataChannel(dc: DataChannel?) {
                if (dc != null && !disposed) {
                    Log.d(TAG, "Received remote DataChannel: ${dc.label()}")
                    attachDataChannel(dc)
                }
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {}
        })

        if (isInitiator) {
            val init = DataChannel.Init().apply {
                ordered = true
            }
            peerConnection?.createDataChannel(CHANNEL_LABEL, init)?.let { attachDataChannel(it) }
        }
    }

    private fun attachDataChannel(dc: DataChannel) {
        dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}

            override fun onStateChange() {
                if (disposed) return
                when (dc.state()) {
                    DataChannel.State.OPEN -> {
                        Log.i(TAG, "P2P DataChannel OPEN")
                        listener.onDataChannelOpen()
                    }
                    DataChannel.State.CLOSED, DataChannel.State.CLOSING -> {
                        Log.d(TAG, "P2P DataChannel closed")
                        listener.onDataChannelClosed()
                    }
                    else -> {}
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || disposed) return
                val data = buffer.data ?: return
                val remaining = data.remaining()
                if (remaining <= 0) return

                if (!buffer.binary) {
                    val bytes = ByteArray(remaining)
                    data.get(bytes)
                    listener.onControlMessage(String(bytes, Charsets.UTF_8))
                } else {
                    if (remaining < HEADER_BYTES) return
                    val magic = data.get()
                    if (magic != MAGIC_AUDIO_CHUNK) return
                    val offset = data.long
                    val length = data.int
                    if (length <= 0 || length > data.remaining()) return
                    val chunk = ByteArray(length)
                    data.get(chunk)
                    listener.onAudioChunkReceived(offset, chunk)
                }
            }
        })
        if (dc.state() == DataChannel.State.OPEN) {
            listener.onDataChannelOpen()
        }
    }

    fun isChannelOpen(): Boolean = synchronized(sendLock) {
        !disposed && dataChannel?.state() == DataChannel.State.OPEN
    }

    fun bufferedAmount(): Long = synchronized(sendLock) {
        if (disposed) 0L else dataChannel?.bufferedAmount() ?: 0L
    }

    fun sendControlMessage(json: String): Boolean = synchronized(sendLock) {
        val dc = dataChannel ?: return false
        if (disposed || dc.state() != DataChannel.State.OPEN) return false
        val bytes = json.toByteArray(Charsets.UTF_8)
        return try {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        } catch (e: Exception) {
            Log.w(TAG, "Error sending control message", e)
            false
        }
    }

    fun sendAudioChunk(offset: Long, chunk: ByteArray, length: Int = chunk.size): Boolean = synchronized(sendLock) {
        val dc = dataChannel ?: return false
        if (disposed || dc.state() != DataChannel.State.OPEN) return false
        val frame = ByteBuffer.allocate(HEADER_BYTES + length)
        frame.put(MAGIC_AUDIO_CHUNK)
        frame.putLong(offset)
        frame.putInt(length)
        frame.put(chunk, 0, length)
        frame.flip()
        return try {
            dc.send(DataChannel.Buffer(frame, true))
        } catch (e: Exception) {
            Log.w(TAG, "Error sending audio chunk at offset=$offset", e)
            false
        }
    }

    fun createOffer(onSuccess: (String) -> Unit, onFailure: (String) -> Unit) {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }
        peerConnection?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) {
                    onFailure("Null SDP offer")
                    return
                }
                peerConnection?.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() = onSuccess(desc.description)
                    override fun onSetFailure(error: String?) = onFailure(error ?: "setLocalDescription failed")
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                }, desc)
            }

            override fun onCreateFailure(error: String?) = onFailure(error ?: "createOffer failed")
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }, constraints)
    }

    fun setRemoteOfferAndCreateAnswer(
        offerSdp: String,
        onSuccess: (String) -> Unit,
        onFailure: (String) -> Unit
    ) {
        val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
        peerConnection?.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                drainPendingRemoteIceCandidates()
                val constraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
                }
                peerConnection?.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(answerDesc: SessionDescription?) {
                        if (answerDesc == null) {
                            onFailure("Null SDP answer")
                            return
                        }
                        peerConnection?.setLocalDescription(object : SdpObserver {
                            override fun onSetSuccess() = onSuccess(answerDesc.description)
                            override fun onSetFailure(error: String?) = onFailure(error ?: "setLocalDescription failed")
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onCreateFailure(p0: String?) {}
                        }, answerDesc)
                    }

                    override fun onCreateFailure(error: String?) = onFailure(error ?: "createAnswer failed")
                    override fun onSetSuccess() {}
                    override fun onSetFailure(error: String?) {}
                }, constraints)
            }

            override fun onSetFailure(error: String?) = onFailure(error ?: "setRemoteDescription failed")
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
        }, remoteDesc)
    }

    fun setRemoteAnswer(answerSdp: String, onDone: () -> Unit = {}) {
        val remoteDesc = SessionDescription(SessionDescription.Type.ANSWER, answerSdp)
        peerConnection?.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                drainPendingRemoteIceCandidates()
                onDone()
            }
            override fun onSetFailure(error: String?) {
                Log.e(TAG, "Failed setting remote answer: $error")
            }
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
        }, remoteDesc)
    }

    fun addRemoteIceCandidate(sdpMid: String, sdpMLineIndex: Int, sdp: String) {
        if (disposed) return
        val candidate = IceCandidate(sdpMid, sdpMLineIndex, sdp)
        synchronized(iceLock) {
            if (disposed) return
            if (!remoteDescriptionSet) {
                pendingRemoteCandidates.add(candidate)
                return
            }
        }
        peerConnection?.addIceCandidate(candidate)
    }

    private fun drainPendingRemoteIceCandidates() {
        val toAdd: List<IceCandidate>
        synchronized(iceLock) {
            remoteDescriptionSet = true
            if (pendingRemoteCandidates.isEmpty()) return
            toAdd = pendingRemoteCandidates.toList()
            pendingRemoteCandidates.clear()
        }
        if (!disposed) {
            toAdd.forEach { peerConnection?.addIceCandidate(it) }
        }
    }

    fun dispose() {
        synchronized(sendLock) {
            if (disposed) return
            disposed = true
            synchronized(iceLock) {
                pendingRemoteCandidates.clear()
            }
            try {
                dataChannel?.unregisterObserver()
                dataChannel?.close()
                dataChannel?.dispose()
                peerConnection?.close()
                peerConnection?.dispose()
                factory?.dispose()
            } catch (e: Exception) {
                Log.w(TAG, "Error disposing RecordingDataChannelPeer", e)
            } finally {
                dataChannel = null
                peerConnection = null
                factory = null
            }
        }
    }
}
