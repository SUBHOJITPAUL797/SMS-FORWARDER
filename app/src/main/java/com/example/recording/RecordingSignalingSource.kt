package com.example.recording

import android.util.Log
import com.example.walkie.model.WtIceCandidate
import com.example.walkie.repository.WalkieTalkieSignalingSource
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import kotlin.math.abs

/**
 * Lightweight Firestore signaling source for P2P call recording streaming.
 * Uses the existing sms_forwarder_wt_sessions collection with status = "stream_requested"
 * and sessionType = "call_recording_stream" so it never collides with Walkie-Talkie calls
 * and works immediately under deployed Firestore rules.
 *
 * ZERO audio bytes are ever written to Firestore — only SDP/ICE & file metadata.
 */
class RecordingSignalingSource(private val firestore: FirebaseFirestore) {

    companion object {
        private const val TAG = "RecordingSignaling"
        private const val COLLECTION = WalkieTalkieSignalingSource.COLLECTION_WT_SESSIONS
        private const val MAX_REQUEST_AGE_MS = 10 * 60_000L // Tolerates cross-device clock skew
    }

    suspend fun createStreamRequest(session: RecordingStreamSession): Result<Unit> {
        return try {
            val normalizedSession = session.copy(hostCode = session.hostCode.trim().uppercase())
            withTimeout(8_000L) {
                firestore.collection(COLLECTION)
                    .document(normalizedSession.sessionId)
                    .set(normalizedSession.toMap(), SetOptions.merge())
                    .await()
            }
            Log.d(TAG, "Created P2P recording stream request ${normalizedSession.sessionId} for host=${normalizedSession.hostCode} call=${normalizedSession.callId}")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed creating stream request", e)
            Result.failure(e)
        }
    }

    suspend fun writeAnswerAndMetadata(
        sessionId: String,
        answerSdp: String,
        fileName: String,
        fileSizeBytes: Long,
        durationMs: Long,
        mimeType: String,
        initialClientCandidates: List<WtIceCandidate> = emptyList()
    ): Result<Unit> {
        return try {
            val payload = mutableMapOf<String, Any>(
                "answer" to answerSdp,
                "status" to RecordingStreamStatus.ACTIVE.key,
                "fileName" to fileName,
                "fileSizeBytes" to fileSizeBytes,
                "durationMs" to durationMs,
                "mimeType" to mimeType
            )
            if (initialClientCandidates.isNotEmpty()) {
                payload["iceCandidatesClient"] = initialClientCandidates.map { it.toMap() }
            }
            firestore.collection(COLLECTION)
                .document(sessionId)
                .set(payload, SetOptions.merge())
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing stream answer", e)
            Result.failure(e)
        }
    }

    suspend fun getSessionOnce(sessionId: String): RecordingStreamSession? {
        return try {
            val snap = withTimeout(4_000L) {
                firestore.collection(COLLECTION).document(sessionId).get().await()
            }
            snap.data?.let { RecordingStreamSession.fromMap(it) }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun addIceCandidateHost(sessionId: String, candidate: WtIceCandidate): Result<Unit> {
        return try {
            firestore.collection(COLLECTION)
                .document(sessionId)
                .set(
                    mapOf("iceCandidatesHost" to FieldValue.arrayUnion(candidate.toMap())),
                    SetOptions.merge()
                )
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "Failed adding host ICE candidate", e)
            Result.failure(e)
        }
    }

    suspend fun addIceCandidateClient(sessionId: String, candidate: WtIceCandidate): Result<Unit> {
        return try {
            firestore.collection(COLLECTION)
                .document(sessionId)
                .set(
                    mapOf("iceCandidatesClient" to FieldValue.arrayUnion(candidate.toMap())),
                    SetOptions.merge()
                )
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "Failed adding client ICE candidate", e)
            Result.failure(e)
        }
    }

    suspend fun markError(sessionId: String, message: String): Result<Unit> {
        return try {
            firestore.collection(COLLECTION)
                .document(sessionId)
                .set(
                    mapOf(
                        "status" to RecordingStreamStatus.ERROR.key,
                        "errorMessage" to message
                    ),
                    SetOptions.merge()
                )
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun markEnded(sessionId: String): Result<Unit> {
        return try {
            firestore.collection(COLLECTION)
                .document(sessionId)
                .set(mapOf("status" to RecordingStreamStatus.ENDED.key), SetOptions.merge())
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteSession(sessionId: String) {
        try {
            firestore.collection(COLLECTION).document(sessionId).delete().await()
        } catch (e: Exception) {
            Log.w(TAG, "Failed deleting stream session $sessionId", e)
        }
    }

    fun observeSession(sessionId: String): Flow<RecordingStreamSession?> = callbackFlow {
        val listener: ListenerRegistration = firestore.collection(COLLECTION)
            .document(sessionId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e(TAG, "Error observing stream session $sessionId", error)
                    trySend(null)
                    return@addSnapshotListener
                }
                val data = snapshot?.data
                trySend(data?.let { RecordingStreamSession.fromMap(it) })
            }
        awaitClose { listener.remove() }
    }

    /**
     * Observes ALL fresh incoming P2P call recording stream requests for a hostCode.
     * Exact-client prioritization and multi-client fallback are handled in [ClientRecordingStreamResponder]
     * so stale clientUids (e.g. after reinstall or with 2 connected clients) never cause silent timeouts.
     */
    fun observeIncomingStreamRequests(
        hostCode: String
    ): Flow<List<RecordingStreamSession>> = callbackFlow {
        val normalizedHostCode = hostCode.trim().uppercase()
        val listener: ListenerRegistration = firestore.collection(COLLECTION)
            .whereEqualTo("hostCode", normalizedHostCode)
            .whereEqualTo("status", RecordingStreamStatus.REQUESTED.key)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e(TAG, "Error observing incoming stream requests for $normalizedHostCode", error)
                    trySend(emptyList())
                    return@addSnapshotListener
                }
                val now = System.currentTimeMillis()
                val sessions = snapshot?.documents
                    ?.mapNotNull { doc ->
                        val data = doc.data ?: return@mapNotNull null
                        if (data["sessionType"] != RecordingStreamSession.SESSION_TYPE) return@mapNotNull null
                        RecordingStreamSession.fromMap(data)
                    }
                    ?.filter { session ->
                        abs(now - session.createdAt) < MAX_REQUEST_AGE_MS
                    }
                    ?.sortedByDescending { it.createdAt }
                    ?: emptyList()
                trySend(sessions)
            }
        awaitClose { listener.remove() }
    }
}
