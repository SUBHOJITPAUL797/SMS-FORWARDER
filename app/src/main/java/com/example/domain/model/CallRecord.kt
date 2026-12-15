package com.example.domain.model

enum class CallType(val displayName: String) {
    RINGING("Ringing"),
    MISSED("Missed"),
    INCOMING("Received"),
    OUTGOING("Outgoing"),
    REJECTED("Rejected");

    companion object {
        fun fromString(value: String?): CallType {
            return entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: MISSED
        }
    }
}

data class CallRecord(
    val callId: String = "",
    val phoneNumber: String = "",
    val contactName: String = "",
    val callType: CallType = CallType.MISSED,
    val durationSeconds: Int = 0,
    val timestamp: Long = System.currentTimeMillis(),
    val uploadedAt: Long = System.currentTimeMillis(),
    val clientUid: String = "",
    val clientDeviceName: String = "",
    val simSlot: Int = 1,
    val read: Boolean = false,
    // Lightweight metadata only — actual audio is NEVER uploaded to Firestore, streamed P2P on demand
    val hasRecording: Boolean = false,
    val recordingFileName: String = "",
    val recordingSizeBytes: Long = 0L,
    val recordingDurationMs: Long = 0L,
    val recordingMimeType: String = ""
) {
    fun toMap(): Map<String, Any> = mapOf(
        "callId" to callId,
        "phoneNumber" to phoneNumber,
        "contactName" to contactName,
        "callType" to callType.name,
        "durationSeconds" to durationSeconds,
        "timestamp" to timestamp,
        "uploadedAt" to uploadedAt,
        "clientUid" to clientUid,
        "clientDeviceName" to clientDeviceName,
        "simSlot" to simSlot,
        "read" to read,
        "hasRecording" to hasRecording,
        "recordingFileName" to recordingFileName,
        "recordingSizeBytes" to recordingSizeBytes,
        "recordingDurationMs" to recordingDurationMs,
        "recordingMimeType" to recordingMimeType
    )

    fun getDisplayName(): String {
        return if (contactName.isNotBlank()) contactName else phoneNumber.ifBlank { "Unknown Caller" }
    }

    fun formattedDuration(): String {
        return when {
            callType == CallType.RINGING -> "Ringing..."
            callType == CallType.MISSED -> "Missed (0s)"
            callType == CallType.REJECTED -> "Rejected (0s)"
            durationSeconds <= 0 -> "0s"
            durationSeconds < 60 -> "${durationSeconds}s"
            else -> {
                val mins = durationSeconds / 60
                val secs = durationSeconds % 60
                if (secs > 0) "${mins}m ${secs}s" else "${mins}m"
            }
        }
    }

    /**
     * Whether this call record is eligible to show the inline P2P recording streamer.
     */
    fun canStreamRecording(): Boolean {
        if (hasRecording) return true
        return (callType == CallType.INCOMING || callType == CallType.OUTGOING) && durationSeconds > 0
    }

    companion object {
        fun fromMap(map: Map<String, Any?>): CallRecord {
            return CallRecord(
                callId = map["callId"] as? String ?: "",
                phoneNumber = map["phoneNumber"] as? String ?: "Unknown",
                contactName = map["contactName"] as? String ?: "",
                callType = CallType.fromString(map["callType"] as? String),
                durationSeconds = (map["durationSeconds"] as? Number)?.toInt() ?: 0,
                timestamp = (map["timestamp"] as? Number)?.toLong() ?: System.currentTimeMillis(),
                uploadedAt = (map["uploadedAt"] as? Number)?.toLong() ?: System.currentTimeMillis(),
                clientUid = map["clientUid"] as? String ?: "",
                clientDeviceName = map["clientDeviceName"] as? String ?: "",
                simSlot = (map["simSlot"] as? Number)?.toInt() ?: 1,
                read = map["read"] as? Boolean ?: false,
                hasRecording = map["hasRecording"] as? Boolean ?: false,
                recordingFileName = map["recordingFileName"] as? String ?: "",
                recordingSizeBytes = (map["recordingSizeBytes"] as? Number)?.toLong() ?: 0L,
                recordingDurationMs = (map["recordingDurationMs"] as? Number)?.toLong() ?: 0L,
                recordingMimeType = map["recordingMimeType"] as? String ?: ""
            )
        }
    }
}
