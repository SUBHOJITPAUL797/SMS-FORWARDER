package com.example.recording

import com.example.walkie.model.WtIceCandidate

enum class RecordingStreamStatus(val key: String) {
    REQUESTED("stream_requested"),
    ACTIVE("stream_active"),
    ENDED("stream_ended"),
    ERROR("stream_error");

    companion object {
        fun fromKey(key: String?): RecordingStreamStatus {
            return entries.firstOrNull { it.key == key } ?: ENDED
        }
    }
}

/**
 * Firestore signaling-only session document for P2P call recording streaming.
 * Zero audio bytes are ever stored in Firestore; only SDP/ICE and file metadata pass here.
 */
data class RecordingStreamSession(
    val sessionId: String = "",
    val hostCode: String = "",
    val hostUid: String = "",
    val targetClientUid: String = "",
    val callId: String = "",
    val phoneNumber: String = "",
    val contactName: String = "",
    val callTimestamp: Long = 0L,
    val callDurationSeconds: Int = 0,
    val preferredFileName: String = "",
    val status: RecordingStreamStatus = RecordingStreamStatus.REQUESTED,
    val offer: String? = null,
    val answer: String? = null,
    val iceCandidatesHost: List<WtIceCandidate> = emptyList(),
    val iceCandidatesClient: List<WtIceCandidate> = emptyList(),
    val fileName: String = "",
    val fileSizeBytes: Long = 0L,
    val durationMs: Long = 0L,
    val mimeType: String = "",
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis()
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "sessionType" to SESSION_TYPE,
        "sessionId" to sessionId,
        "hostCode" to hostCode,
        "hostUid" to hostUid,
        "targetClientUid" to targetClientUid,
        "callId" to callId,
        "phoneNumber" to phoneNumber,
        "contactName" to contactName,
        "callTimestamp" to callTimestamp,
        "callDurationSeconds" to callDurationSeconds,
        "preferredFileName" to preferredFileName,
        "status" to status.key,
        "offer" to offer,
        "answer" to answer,
        "iceCandidatesHost" to iceCandidatesHost.map { it.toMap() },
        "iceCandidatesClient" to iceCandidatesClient.map { it.toMap() },
        "fileName" to fileName,
        "fileSizeBytes" to fileSizeBytes,
        "durationMs" to durationMs,
        "mimeType" to mimeType,
        "errorMessage" to errorMessage,
        "createdAt" to createdAt
    )

    companion object {
        const val SESSION_TYPE = "call_recording_stream"

        @Suppress("UNCHECKED_CAST")
        fun fromMap(map: Map<String, Any?>): RecordingStreamSession {
            val hostCands = (map["iceCandidatesHost"] as? List<Map<String, Any>>)
                ?.map { WtIceCandidate.fromMap(it) } ?: emptyList()
            val clientCands = (map["iceCandidatesClient"] as? List<Map<String, Any>>)
                ?.map { WtIceCandidate.fromMap(it) } ?: emptyList()

            return RecordingStreamSession(
                sessionId = map["sessionId"] as? String ?: "",
                hostCode = map["hostCode"] as? String ?: "",
                hostUid = map["hostUid"] as? String ?: "",
                targetClientUid = map["targetClientUid"] as? String ?: "",
                callId = map["callId"] as? String ?: "",
                phoneNumber = map["phoneNumber"] as? String ?: "",
                contactName = map["contactName"] as? String ?: "",
                callTimestamp = (map["callTimestamp"] as? Number)?.toLong() ?: 0L,
                callDurationSeconds = (map["callDurationSeconds"] as? Number)?.toInt() ?: 0,
                preferredFileName = map["preferredFileName"] as? String ?: "",
                status = RecordingStreamStatus.fromKey(map["status"] as? String),
                offer = map["offer"] as? String,
                answer = map["answer"] as? String,
                iceCandidatesHost = hostCands,
                iceCandidatesClient = clientCands,
                fileName = map["fileName"] as? String ?: "",
                fileSizeBytes = (map["fileSizeBytes"] as? Number)?.toLong() ?: 0L,
                durationMs = (map["durationMs"] as? Number)?.toLong() ?: 0L,
                mimeType = map["mimeType"] as? String ?: "",
                errorMessage = map["errorMessage"] as? String,
                createdAt = (map["createdAt"] as? Number)?.toLong() ?: System.currentTimeMillis()
            )
        }
    }
}

enum class RecordingPlaybackPhase {
    IDLE,
    CONNECTING,
    BUFFERING,
    PLAYING,
    PAUSED,
    COMPLETED,
    ERROR
}

data class RecordingStreamUiState(
    val activeCallId: String? = null,
    val phase: RecordingPlaybackPhase = RecordingPlaybackPhase.IDLE,
    val fileName: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val currentChunkKb: Int = 12,
    val throughputKbps: Int = 0,
    val statusDetail: String = "",
    val errorMessage: String? = null
) {
    val bufferedFraction: Float
        get() = if (totalBytes > 0L) (bufferedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    val playbackFraction: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
}
