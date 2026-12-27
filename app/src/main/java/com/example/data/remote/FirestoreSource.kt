package com.example.data.remote

import android.os.Build
import android.util.Log
import com.example.domain.model.CallRecord
import com.example.domain.model.ConnectedDevice
import com.example.domain.model.SmsMessage
import com.example.domain.model.UserRole
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

class FirestoreSource(private val firestore: FirebaseFirestore) {

    companion object {
        private const val TAG = "FirestoreSource"

        // Dedicated, isolated collections for SMS Forwarder to ensure clean database organization
        const val COLLECTION_USERS = "sms_forwarder_users"
        const val COLLECTION_PAIRINGS = "sms_forwarder_pairings"
        const val COLLECTION_LINKS = "sms_forwarder_links"
        const val COLLECTION_SMS = "sms_forwarder_messages"
        const val COLLECTION_CALLS = "sms_forwarder_calls"
    }

    suspend fun saveUserProfile(
        uid: String,
        email: String,
        role: UserRole,
        fcmToken: String = "",
        linkedUid: String? = null
    ): Result<Unit> {
        return try {
            val userMap = mutableMapOf<String, Any>(
                "uid" to uid,
                "email" to email,
                "role" to role.key,
                "deviceName" to "${Build.MANUFACTURER} ${Build.MODEL}",
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (fcmToken.isNotEmpty()) userMap["fcmToken"] = fcmToken
            if (linkedUid != null) userMap["linkedUid"] = linkedUid

            firestore.collection(COLLECTION_USERS).document(uid)
                .set(userMap, SetOptions.merge())
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error saving user profile", e)
            Result.failure(e)
        }
    }

    suspend fun getUserProfile(uid: String): Result<Map<String, Any>?> {
        return try {
            val doc = firestore.collection(COLLECTION_USERS).document(uid).get().await()
            Result.success(doc.data)
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching user profile", e)
            Result.failure(e)
        }
    }

    suspend fun updateFcmToken(uid: String, token: String): Result<Unit> {
        return try {
            firestore.collection(COLLECTION_USERS).document(uid)
                .set(mapOf("fcmToken" to token), SetOptions.merge())
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun saveHostPhoneNumber(hostCode: String, phoneNumber: String): Result<Unit> {
        return try {
            firestore.collection(COLLECTION_USERS).document(hostCode)
                .set(mapOf("phoneNumber" to phoneNumber.trim()), SetOptions.merge())
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getHostPhoneNumber(hostCode: String): String? {
        return try {
            val doc = firestore.collection(COLLECTION_USERS).document(hostCode).get().await()
            doc.getString("phoneNumber")?.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    // ----------------- Pairing APIs -----------------

    suspend fun createPairingCode(
        code: String,
        clientUid: String,
        fcmToken: String,
        deviceName: String
    ): Result<Unit> {
        return try {
            val now = System.currentTimeMillis()
            val expiresAt = now + (10 * 60 * 1000) // 10 minutes

            val pairingData = mapOf(
                "code" to code,
                "clientUid" to clientUid,
                "clientFcmToken" to fcmToken,
                "deviceName" to deviceName,
                "createdAt" to now,
                "expiresAt" to expiresAt,
                "status" to "pending",
                "hostUid" to null
            )

            firestore.collection(COLLECTION_PAIRINGS).document(code)
                .set(pairingData)
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error creating pairing code", e)
            Result.failure(e)
        }
    }

    fun observePairingDoc(code: String): Flow<Map<String, Any>?> = callbackFlow {
        val listener: ListenerRegistration = firestore.collection(COLLECTION_PAIRINGS).document(code)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e(TAG, "Error observing pairing doc", error)
                    trySend(null)
                    return@addSnapshotListener
                }
                trySend(snapshot?.data)
            }
        awaitClose { listener.remove() }
    }

    suspend fun pairWithCode(
        code: String,
        hostUid: String
    ): Result<Pair<String, String>> {
        // Returns Pair(clientUid, clientDeviceName)
        return try {
            val pairingRef = firestore.collection(COLLECTION_PAIRINGS).document(code)
            val doc = pairingRef.get().await()

            if (!doc.exists()) {
                return Result.failure(Exception("Invalid pairing code. Please check and try again."))
            }

            val expiresAt = doc.getLong("expiresAt") ?: 0L
            if (System.currentTimeMillis() > expiresAt) {
                return Result.failure(Exception("Pairing code has expired. Please generate a new code on the client device."))
            }

            val clientUid = doc.getString("clientUid")
                ?: return Result.failure(Exception("Corrupt pairing payload."))
            val clientDeviceName = doc.getString("deviceName") ?: "Client Device"

            // 1. Update pairing doc to paired
            pairingRef.update(
                mapOf(
                    "hostUid" to hostUid,
                    "status" to "paired"
                )
            ).await()

            // 2. Create link doc
            val linkId = "${hostUid}__${clientUid}"
            val linkData = mapOf(
                "hostUid" to hostUid,
                "clientUid" to clientUid,
                "clientDeviceName" to clientDeviceName,
                "pairedAt" to FieldValue.serverTimestamp(),
                "active" to true
            )
            firestore.collection(COLLECTION_LINKS).document(linkId)
                .set(linkData, SetOptions.merge())
                .await()

            // 3. Update host user doc with linked clientUid
            firestore.collection(COLLECTION_USERS).document(hostUid)
                .update(
                    mapOf(
                        "role" to UserRole.HOST.key,
                        "linkedUid" to clientUid,
                        "linkedDeviceName" to clientDeviceName
                    )
                ).await()

            // 4. Update client user doc with linked hostUid
            firestore.collection(COLLECTION_USERS).document(clientUid)
                .update(
                    mapOf(
                        "role" to UserRole.CLIENT.key,
                        "linkedUid" to hostUid
                    )
                ).await()

            Result.success(Pair(clientUid, clientDeviceName))
        } catch (e: Exception) {
            Log.e(TAG, "Error completing pairing", e)
            Result.failure(e)
        }
    }

    suspend fun registerDirectLink(
        hostCode: String,
        clientUid: String,
        clientDeviceName: String
    ): Result<Unit> {
        return try {
            val linkId = "${hostCode}__${clientUid}"
            val linkData = mapOf(
                "hostUid" to hostCode,
                "clientUid" to clientUid,
                "clientDeviceName" to clientDeviceName,
                "pairedAt" to FieldValue.serverTimestamp(),
                "active" to true
            )
            firestore.collection(COLLECTION_LINKS).document(linkId)
                .set(linkData, SetOptions.merge())
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error registering direct link", e)
            Result.failure(e)
        }
    }

    fun observeConnectedClients(hostCode: String): Flow<List<Map<String, Any>>> = callbackFlow {
        val listener = firestore.collection(COLLECTION_LINKS)
            .whereEqualTo("hostUid", hostCode)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e(TAG, "Error observing connected clients", error)
                    return@addSnapshotListener
                }
                val clients = snapshot?.documents
                    ?.mapNotNull { it.data }
                    ?.filter { it["unlinked"] != true }
                    ?: emptyList()
                trySend(clients)
            }
        awaitClose { listener.remove() }
    }

    fun observeConnectedDevices(hostCode: String): Flow<List<ConnectedDevice>> = callbackFlow {
        val listener = firestore.collection(COLLECTION_LINKS)
            .whereEqualTo("hostUid", hostCode)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e(TAG, "Error observing connected devices", error)
                    return@addSnapshotListener
                }
                val devices = snapshot?.documents
                    ?.mapNotNull { doc ->
                        val data = doc.data ?: return@mapNotNull null
                        if (data["unlinked"] == true) return@mapNotNull null
                        val enriched = data.toMutableMap()
                        if ((enriched["clientUid"] as? String).isNullOrBlank()) {
                            enriched["clientUid"] = doc.id.substringAfter("${hostCode}__", doc.id)
                        }
                        ConnectedDevice.fromMap(enriched)
                    }
                    ?.sortedWith(compareByDescending<ConnectedDevice> { it.active }.thenByDescending { it.lastSeenAt })
                    ?.distinctBy { device ->
                        val nameKey = device.clientDeviceName.trim().lowercase()
                        if (nameKey.isNotEmpty() && nameKey != "android device") nameKey else device.clientUid
                    }
                    ?: emptyList()
                trySend(devices)
            }
        awaitClose { listener.remove() }
    }

    fun observeClientLink(hostCode: String, clientUid: String): Flow<Map<String, Any>?> = callbackFlow {
        val linkId = "${hostCode}__${clientUid}"
        val listener = firestore.collection(COLLECTION_LINKS).document(linkId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e(TAG, "Error observing client link $linkId", error)
                    return@addSnapshotListener
                }
                trySend(snapshot?.data)
            }
        awaitClose { listener.remove() }
    }

    /**
     * Disconnects and removes a specific client from the host by deleting its link document(s) in Firestore.
     */
    suspend fun disconnectClient(
        hostCode: String,
        clientUid: String,
        clientDeviceName: String = ""
    ): Result<Unit> {
        return try {
            if (clientUid.isNotBlank()) {
                val linkId = "${hostCode}__${clientUid}"
                try {
                    firestore.collection(COLLECTION_LINKS).document(linkId).delete().await()
                } catch (_: Exception) {}
                try {
                    firestore.collection(COLLECTION_LINKS).document(clientUid).delete().await()
                } catch (_: Exception) {}
            }

            // Also clean up any matching link documents for this host + clientUid / clientDeviceName
            val querySnapshot = firestore.collection(COLLECTION_LINKS)
                .whereEqualTo("hostUid", hostCode)
                .get()
                .await()

            for (doc in querySnapshot.documents) {
                val docClientUid = doc.getString("clientUid").orEmpty()
                val docDeviceName = doc.getString("clientDeviceName").orEmpty()
                val matchesUid = clientUid.isNotBlank() && (docClientUid == clientUid || doc.id == "${hostCode}__${clientUid}" || doc.id == clientUid)
                val matchesName = clientDeviceName.isNotBlank() && docDeviceName.equals(clientDeviceName, ignoreCase = true)
                if (matchesUid || matchesName) {
                    try {
                        doc.reference.delete().await()
                    } catch (e: Exception) {
                        // Fallback if delete rule is restricted: mark unlinked & inactive
                        doc.reference.update(mapOf("active" to false, "unlinked" to true)).await()
                    }
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error disconnecting client $clientUid ($clientDeviceName)", e)
            Result.failure(e)
        }
    }

    /**
     * Updates the lastSeenAt timestamp for a specific client link.
     * Called by the client's foreground service every 5 minutes as a heartbeat.
     * Respects host disconnection: if active is false or doc does not exist, fails safely without overwriting active status.
     */
    suspend fun updateClientLastSeen(hostCode: String, clientUid: String): Result<Unit> {
        return try {
            val linkId = "${hostCode}__${clientUid}"
            val docRef = firestore.collection(COLLECTION_LINKS).document(linkId)
            val snapshot = docRef.get().await()
            if (!snapshot.exists()) {
                return Result.failure(Exception("Link doc $linkId does not exist"))
            }
            val active = snapshot.getBoolean("active") ?: true
            if (!active) {
                return Result.failure(Exception("Client $clientUid was disconnected by host"))
            }
            docRef.update("lastSeenAt", System.currentTimeMillis()).await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update lastSeenAt for $clientUid", e)
            Result.failure(e)
        }
    }

    /**
     * Sends a remote location request from Host to a specific Client device.
     */
    suspend fun requestClientLocation(hostCode: String, clientUid: String): Result<Unit> {
        return try {
            val linkId = "${hostCode}__${clientUid}"
            firestore.collection(COLLECTION_LINKS).document(linkId)
                .update(mapOf("locationRequestedAt" to System.currentTimeMillis()))
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error requesting client location for $clientUid", e)
            Result.failure(e)
        }
    }

    /**
     * Pushes the latest acquired GPS location data and battery status from Client to Host.
     */
    suspend fun updateClientLocation(
        hostCode: String,
        clientUid: String,
        locationData: Map<String, Any>
    ): Result<Unit> {
        return try {
            val linkId = "${hostCode}__${clientUid}"
            firestore.collection(COLLECTION_LINKS).document(linkId)
                .update(
                    mapOf(
                        "lastLocation" to locationData,
                        "lastSeenAt" to System.currentTimeMillis()
                    )
                ).await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error updating client location for $clientUid", e)
            Result.failure(e)
        }
    }

    /**
     * Sends a remote call-recordings folder path hint from Host to a specific Client device.
     * The Client shows a 1-tap notification/banner to confirm Android SAF access to that exact folder.
     */
    suspend fun requestClientRecordingFolder(
        hostCode: String,
        clientUid: String,
        folderPath: String
    ): Result<Unit> {
        return try {
            val linkId = "${hostCode}__${clientUid}"
            val payload = mapOf(
                "requestedRecordingFolderPath" to folderPath.trim(),
                "recordingFolderRequestedAt" to System.currentTimeMillis()
            )
            firestore.collection(COLLECTION_LINKS).document(linkId)
                .set(payload, SetOptions.merge())
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error requesting recording folder for $clientUid", e)
            Result.failure(e)
        }
    }

    /**
     * Publishes live local recording folder health metadata (path, file count, permission status)
     * from Client to Host so the Host immediately sees if a folder is empty, expired, or blocked.
     */
    suspend fun updateClientRecordingStatus(
        hostCode: String,
        clientUid: String,
        statusData: Map<String, Any>,
        clearRequest: Boolean = false
    ): Result<Unit> {
        return try {
            val linkId = "${hostCode}__${clientUid}"
            val docRef = firestore.collection(COLLECTION_LINKS).document(linkId)
            val snap = docRef.get().await()
            if (!snap.exists() || snap.getBoolean("active") == false) {
                return Result.failure(Exception("Client link $linkId is inactive or missing"))
            }
            val updates = mutableMapOf<String, Any>(
                "recordingFolderStatus" to statusData,
                "lastSeenAt" to System.currentTimeMillis()
            )
            if (clearRequest) {
                updates["requestedRecordingFolderPath"] = ""
            }
            docRef.set(updates, SetOptions.merge()).await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "Error updating recording folder status for $clientUid", e)
            Result.failure(e)
        }
    }

    suspend fun removePairingDoc(code: String) {
        try {
            firestore.collection(COLLECTION_PAIRINGS).document(code).delete().await()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clean up pairing code $code", e)
        }
    }

    // ----------------- SMS Forwarding APIs -----------------

    suspend fun uploadSms(hostUid: String, message: SmsMessage): Result<Unit> {
        return try {
            firestore.collection(COLLECTION_SMS)
                .document(hostUid)
                .collection("messages")
                .document(message.messageId)
                .set(message.toMap(), SetOptions.merge())
                .await()
            com.example.util.NetworkUtils.markCloudSuccess()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to upload SMS to Firestore", e)
            Result.failure(e)
        }
    }

    /**
     * Fast, strictly time-bounded cloud SMS upload used by real-time forwarding.
     * Prevents Firestore offline persistence from hanging indefinitely when mobile data
     * stalls or drops, allowing instant failover to cellular SMS.
     */
    suspend fun uploadSmsFast(
        hostUid: String,
        message: SmsMessage,
        timeoutMs: Long = 2_200L
    ): Result<Unit> {
        return try {
            withTimeout(timeoutMs) {
                firestore.collection(COLLECTION_SMS)
                    .document(hostUid)
                    .collection("messages")
                    .document(message.messageId)
                    .set(message.toMap(), SetOptions.merge())
                    .await()
            }
            com.example.util.NetworkUtils.markCloudSuccess()
            Result.success(Unit)
        } catch (e: Exception) {
            com.example.util.NetworkUtils.markCloudFailure()
            Log.w(TAG, "Fast SMS cloud upload failed/timed out after ${timeoutMs}ms: ${e.message}")
            Result.failure(e)
        }
    }

    data class SmsSyncBatch(
        val upserted: List<SmsMessage>,
        val removedIds: List<String>
    )

    fun observeSmsMessages(hostUid: String, limit: Long = 25): Flow<List<SmsMessage>> = callbackFlow {
        val listener = firestore.collection(COLLECTION_SMS)
            .document(hostUid)
            .collection("messages")
            .orderBy("receivedAt", Query.Direction.DESCENDING)
            .limit(limit)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e(TAG, "Error listening to SMS collection", error)
                    return@addSnapshotListener
                }
                val messages = snapshot?.documents?.mapNotNull { doc ->
                    doc.data?.let { SmsMessage.fromMap(it) }
                } ?: emptyList()
                trySend(messages)
            }
        awaitClose { listener.remove() }
    }

    fun observeSmsBatch(hostUid: String, limit: Long = 25): Flow<SmsSyncBatch> = callbackFlow {
        if (hostUid.isBlank()) {
            trySend(SmsSyncBatch(emptyList(), emptyList()))
            close()
            return@callbackFlow
        }
        val listener = firestore.collection(COLLECTION_SMS)
            .document(hostUid)
            .collection("messages")
            .orderBy("receivedAt", Query.Direction.DESCENDING)
            .limit(limit)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e(TAG, "Error listening to SMS batch", error)
                    return@addSnapshotListener
                }
                if (snapshot == null) return@addSnapshotListener

                val upserted = mutableListOf<SmsMessage>()
                val removedIds = mutableListOf<String>()

                for (dc in snapshot.documentChanges) {
                    when (dc.type) {
                        DocumentChange.Type.ADDED, DocumentChange.Type.MODIFIED -> {
                            val msg = SmsMessage.fromMap(dc.document.data)
                            upserted.add(msg)
                        }
                        DocumentChange.Type.REMOVED -> {
                            removedIds.add(dc.document.id)
                        }
                    }
                }
                trySend(SmsSyncBatch(upserted, removedIds))
            }
        awaitClose { listener.remove() }
    }

    suspend fun fetchOlderSms(hostUid: String, beforeTimestamp: Long, limit: Long = 25): Result<List<SmsMessage>> {
        if (hostUid.isBlank()) return Result.success(emptyList())
        return try {
            val snapshot = firestore.collection(COLLECTION_SMS)
                .document(hostUid)
                .collection("messages")
                .whereLessThan("receivedAt", beforeTimestamp)
                .orderBy("receivedAt", Query.Direction.DESCENDING)
                .limit(limit)
                .get()
                .await()

            val messages = snapshot.documents.mapNotNull { doc ->
                doc.data?.let { SmsMessage.fromMap(it) }
            }
            Result.success(messages)
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching older SMS messages", e)
            Result.failure(e)
        }
    }

    suspend fun fetchLatestSms(hostUid: String, limit: Long = 25): Result<List<SmsMessage>> {
        if (hostUid.isBlank()) return Result.success(emptyList())
        return try {
            val snapshot = firestore.collection(COLLECTION_SMS)
                .document(hostUid)
                .collection("messages")
                .orderBy("receivedAt", Query.Direction.DESCENDING)
                .limit(limit)
                .get()
                .await()

            val messages = snapshot.documents.mapNotNull { doc ->
                doc.data?.let { SmsMessage.fromMap(it) }
            }
            Result.success(messages)
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching latest SMS messages", e)
            Result.failure(e)
        }
    }

    suspend fun markSmsAsRead(hostUid: String, messageId: String): Result<Unit> {
        return try {
            firestore.collection(COLLECTION_SMS)
                .document(hostUid)
                .collection("messages")
                .document(messageId)
                .update("read", true)
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun markAllSmsAsRead(hostUid: String): Result<Unit> {
        return try {
            val unreadDocs = firestore.collection(COLLECTION_SMS)
                .document(hostUid)
                .collection("messages")
                .whereEqualTo("read", false)
                .get()
                .await()

            val chunks = unreadDocs.documents.chunked(450)
            for (chunk in chunks) {
                val batch = firestore.batch()
                for (doc in chunk) {
                    batch.update(doc.reference, "read", true)
                }
                batch.commit().await()
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteSms(hostUid: String, messageId: String): Result<Unit> {
        return try {
            firestore.collection(COLLECTION_SMS)
                .document(hostUid)
                .collection("messages")
                .document(messageId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting SMS $messageId from Firestore", e)
            Result.failure(e)
        }
    }

    suspend fun deleteMultipleSms(hostUid: String, messageIds: List<String>): Result<Unit> {
        return try {
            // Firestore batches support up to 500 operations per batch
            val chunks = messageIds.chunked(450)
            for (chunk in chunks) {
                val batch = firestore.batch()
                for (id in chunk) {
                    val docRef = firestore.collection(COLLECTION_SMS)
                        .document(hostUid)
                        .collection("messages")
                        .document(id)
                    batch.delete(docRef)
                }
                batch.commit().await()
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting multiple SMS from Firestore", e)
            Result.failure(e)
        }
    }

    // ----------------- Call Forwarding APIs -----------------

    suspend fun uploadCall(hostUid: String, call: CallRecord): Result<Unit> {
        return try {
            firestore.collection(COLLECTION_CALLS)
                .document(hostUid)
                .collection("calls")
                .document(call.callId)
                .set(call.toMap(), SetOptions.merge())
                .await()
            com.example.util.NetworkUtils.markCloudSuccess()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to upload Call to Firestore", e)
            Result.failure(e)
        }
    }

    /**
     * Merges only call recording metadata fields so background SAF discovery never
     * overwrites read state or other fields updated concurrently by the Host.
     */
    suspend fun patchCallRecordingMetadata(
        hostUid: String,
        callId: String,
        fileName: String,
        sizeBytes: Long,
        durationMs: Long,
        mimeType: String
    ): Result<Unit> {
        return try {
            val patch = mapOf(
                "hasRecording" to true,
                "recordingFileName" to fileName,
                "recordingSizeBytes" to sizeBytes,
                "recordingDurationMs" to durationMs,
                "recordingMimeType" to mimeType
            )
            firestore.collection(COLLECTION_CALLS)
                .document(hostUid)
                .collection("calls")
                .document(callId)
                .set(patch, SetOptions.merge())
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to patch recording metadata for call=$callId", e)
            Result.failure(e)
        }
    }

    /**
     * Fast, strictly time-bounded cloud Call upload used by real-time call forwarding
     * so broken/stalled data switches to cellular SMS within ~2.2 seconds.
     */
    suspend fun uploadCallFast(
        hostUid: String,
        call: CallRecord,
        timeoutMs: Long = 2_200L
    ): Result<Unit> {
        return try {
            withTimeout(timeoutMs) {
                firestore.collection(COLLECTION_CALLS)
                    .document(hostUid)
                    .collection("calls")
                    .document(call.callId)
                    .set(call.toMap(), SetOptions.merge())
                    .await()
            }
            com.example.util.NetworkUtils.markCloudSuccess()
            Result.success(Unit)
        } catch (e: Exception) {
            com.example.util.NetworkUtils.markCloudFailure()
            Log.w(TAG, "Fast Call cloud upload failed/timed out after ${timeoutMs}ms: ${e.message}")
            Result.failure(e)
        }
    }

    data class CallSyncBatch(
        val upserted: List<CallRecord>,
        val removedIds: List<String>
    )

    fun observeCallRecords(hostUid: String, limit: Long = 25): Flow<List<CallRecord>> = callbackFlow {
        val listener = firestore.collection(COLLECTION_CALLS)
            .document(hostUid)
            .collection("calls")
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .limit(limit)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e(TAG, "Error listening to Calls collection", error)
                    return@addSnapshotListener
                }
                val calls = snapshot?.documents?.mapNotNull { doc ->
                    doc.data?.let { CallRecord.fromMap(it) }
                } ?: emptyList()
                trySend(calls)
            }
        awaitClose { listener.remove() }
    }

    fun observeCallBatch(hostUid: String, limit: Long = 25): Flow<CallSyncBatch> = callbackFlow {
        if (hostUid.isBlank()) {
            trySend(CallSyncBatch(emptyList(), emptyList()))
            close()
            return@callbackFlow
        }
        val listener = firestore.collection(COLLECTION_CALLS)
            .document(hostUid)
            .collection("calls")
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .limit(limit)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e(TAG, "Error listening to Calls batch", error)
                    return@addSnapshotListener
                }
                if (snapshot == null) return@addSnapshotListener

                val upserted = mutableListOf<CallRecord>()
                val removedIds = mutableListOf<String>()

                for (dc in snapshot.documentChanges) {
                    when (dc.type) {
                        DocumentChange.Type.ADDED, DocumentChange.Type.MODIFIED -> {
                            val record = CallRecord.fromMap(dc.document.data)
                            upserted.add(record)
                        }
                        DocumentChange.Type.REMOVED -> {
                            removedIds.add(dc.document.id)
                        }
                    }
                }
                trySend(CallSyncBatch(upserted, removedIds))
            }
        awaitClose { listener.remove() }
    }

    suspend fun fetchOlderCalls(hostUid: String, beforeTimestamp: Long, limit: Long = 25): Result<List<CallRecord>> {
        if (hostUid.isBlank()) return Result.success(emptyList())
        return try {
            val snapshot = firestore.collection(COLLECTION_CALLS)
                .document(hostUid)
                .collection("calls")
                .whereLessThan("timestamp", beforeTimestamp)
                .orderBy("timestamp", Query.Direction.DESCENDING)
                .limit(limit)
                .get()
                .await()

            val calls = snapshot.documents.mapNotNull { doc ->
                doc.data?.let { CallRecord.fromMap(it) }
            }
            Result.success(calls)
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching older call records", e)
            Result.failure(e)
        }
    }

    suspend fun fetchLatestCalls(hostUid: String, limit: Long = 25): Result<List<CallRecord>> {
        if (hostUid.isBlank()) return Result.success(emptyList())
        return try {
            val snapshot = firestore.collection(COLLECTION_CALLS)
                .document(hostUid)
                .collection("calls")
                .orderBy("timestamp", Query.Direction.DESCENDING)
                .limit(limit)
                .get()
                .await()

            val calls = snapshot.documents.mapNotNull { doc ->
                doc.data?.let { CallRecord.fromMap(it) }
            }
            Result.success(calls)
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching latest call records", e)
            Result.failure(e)
        }
    }

    suspend fun markCallAsRead(hostUid: String, callId: String): Result<Unit> {
        return try {
            firestore.collection(COLLECTION_CALLS)
                .document(hostUid)
                .collection("calls")
                .document(callId)
                .update("read", true)
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun markAllCallsAsRead(hostUid: String): Result<Unit> {
        return try {
            val unreadDocs = firestore.collection(COLLECTION_CALLS)
                .document(hostUid)
                .collection("calls")
                .whereEqualTo("read", false)
                .get()
                .await()

            val chunks = unreadDocs.documents.chunked(450)
            for (chunk in chunks) {
                val batch = firestore.batch()
                for (doc in chunk) {
                    batch.update(doc.reference, "read", true)
                }
                batch.commit().await()
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteCall(hostUid: String, callId: String): Result<Unit> {
        return try {
            firestore.collection(COLLECTION_CALLS)
                .document(hostUid)
                .collection("calls")
                .document(callId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting call $callId from Firestore", e)
            Result.failure(e)
        }
    }

    suspend fun deleteMultipleCalls(hostUid: String, callIds: List<String>): Result<Unit> {
        return try {
            val chunks = callIds.chunked(450)
            for (chunk in chunks) {
                val batch = firestore.batch()
                for (id in chunk) {
                    val docRef = firestore.collection(COLLECTION_CALLS)
                        .document(hostUid)
                        .collection("calls")
                        .document(id)
                    batch.delete(docRef)
                }
                batch.commit().await()
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting multiple calls from Firestore", e)
            Result.failure(e)
        }
    }
}
