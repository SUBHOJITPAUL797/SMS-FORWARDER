package com.example.data.repository

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.example.data.datastore.UserPreferencesRepository
import com.example.data.local.AppDatabase
import com.example.data.local.QueueStatus
import com.example.data.local.SmsQueueEntity
import com.example.data.remote.AuthSource
import com.example.data.remote.FirestoreSource
import com.example.domain.model.ConnectedDevice
import com.example.domain.model.SmsMessage
import com.example.worker.SmsUploadWorker
import com.example.data.local.HostMessageEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

enum class InboxSyncScope(val label: String, val maxCount: Int?, val daysLimit: Int?) {
    ALL_TIME("Entire Inbox (All Time - No Limit)", null, null),
    LAST_500("Last 500 Messages", 500, null),
    LAST_100("Last 100 Messages", 100, null),
    LAST_30_DAYS("Last 30 Days", null, 30),
    LAST_7_DAYS("Last 7 Days", null, 7)
}

data class SyncResult(
    val totalFound: Int,
    val newImported: Int,
    val alreadyExisted: Int
)

class SmsRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val firestoreSource: FirestoreSource,
    private val authSource: AuthSource,
    private val preferencesRepository: UserPreferencesRepository
) {
    companion object {
        private const val TAG = "SmsRepository"
    }

    private val recentSmsCache = java.util.Collections.synchronizedMap(
        object : java.util.LinkedHashMap<String, Long>(50, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
                return size > 100
            }
        }
    )

    private val recentFallbackSentCache = java.util.Collections.synchronizedMap(
        object : java.util.LinkedHashMap<String, Long>(50, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
                return size > 100
            }
        }
    )

    private val smsDao = database.smsQueueDao()
    private val hostMessageDao = database.hostMessageDao()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hostSmsSyncJobs = mutableMapOf<String, Job>()

    val totalQueueCount: Flow<Int> = smsDao.getTotalCountFlow()
    val uploadedCount: Flow<Int> = smsDao.getUploadedCountFlow()
    val pendingCount: Flow<Int> = smsDao.getPendingCountFlow()
    val localQueueMessages: Flow<List<SmsQueueEntity>> = smsDao.getAllMessages()

    suspend fun handleIncomingSms(
        messageId: String,
        sender: String,
        body: String,
        receivedAt: Long
    ): Result<Unit> {
        val userRole = preferencesRepository.userRoleFlow.firstOrNull() ?: com.example.domain.model.UserRole.CLIENT
        if (userRole == com.example.domain.model.UserRole.HOST) {
            // 1. Offline forwarded cellular SMS from a client device
            if (body.startsWith("[FWD:")) {
                Log.i(TAG, "Host device received offline forwarded cellular SMS: $body")
                val fwdRegex = Regex("^\\[FWD:([^\\]]+)\\]\\s*([\\s\\S]*)")
                val match = fwdRegex.find(body)
                val originalSender = match?.groupValues?.getOrNull(1)?.trim() ?: sender
                val originalBody = match?.groupValues?.getOrNull(2)?.trim() ?: body
                val hostCode = preferencesRepository.getOrCreateHostCode()

                // Show rich Host notification with OTP extraction & floating window overlay
                com.example.util.HostNotificationManager.showSmsNotification(
                    context = context,
                    sender = originalSender,
                    body = originalBody,
                    messageId = messageId,
                    hostCode = hostCode
                )

                if (hostCode.isNotBlank()) {
                    val clientDeviceName = "Offline Cellular ($sender)"
                    val fwdMessage = SmsMessage(
                        messageId = messageId,
                        sender = originalSender,
                        body = originalBody,
                        receivedAt = receivedAt,
                        uploadedAt = System.currentTimeMillis(),
                        clientUid = "cellular_fallback",
                        clientDeviceName = clientDeviceName,
                        read = false
                    )
                    hostMessageDao.insert(HostMessageEntity.fromSmsMessage(hostCode, fwdMessage))
                    if (com.example.util.NetworkUtils.shouldAttemptCloudImmediate(context)) {
                        firestoreSource.uploadSmsFast(hostCode, fwdMessage)
                    }
                }
                return Result.success(Unit)
            }

            // 2. Offline forwarded cellular CALL ALERT from a client device
            if (body.startsWith("[CALL ALERT]")) {
                Log.i(TAG, "Host device received offline forwarded cellular CALL ALERT: $body")
                val hostCode = preferencesRepository.getOrCreateHostCode()
                val parsedCallType = when {
                    body.contains("Missed call", ignoreCase = true) -> com.example.domain.model.CallType.MISSED
                    body.contains("Incoming call", ignoreCase = true) -> com.example.domain.model.CallType.RINGING
                    body.contains("Answered call", ignoreCase = true) -> com.example.domain.model.CallType.INCOMING
                    body.contains("Declined call", ignoreCase = true) -> com.example.domain.model.CallType.REJECTED
                    body.contains("Outgoing call", ignoreCase = true) -> com.example.domain.model.CallType.OUTGOING
                    else -> com.example.domain.model.CallType.MISSED
                }
                val afterColon = body.substringAfter(":", "").trim()
                val durationMatch = Regex("\\((\\d+)s\\)").find(afterColon)
                val parsedDuration = durationMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val cleanedCaller = afterColon
                    .replace(Regex("\\s*\\(Ringing now\\)"), "")
                    .replace(Regex("\\s*\\(\\d+s\\)"), "")
                    .trim()
                val numInParens = Regex("\\(([^)]+)\\)").find(cleanedCaller)?.groupValues?.getOrNull(1)?.trim()
                val parsedPhone = numInParens ?: cleanedCaller.ifBlank { sender }
                val parsedContact = if (numInParens != null) {
                    cleanedCaller.substringBefore("(").trim()
                } else ""

                val callRecord = com.example.domain.model.CallRecord(
                    callId = "cell_call_${messageId}",
                    phoneNumber = parsedPhone,
                    contactName = parsedContact,
                    callType = parsedCallType,
                    durationSeconds = parsedDuration,
                    timestamp = receivedAt,
                    uploadedAt = System.currentTimeMillis(),
                    clientUid = "cellular_fallback",
                    clientDeviceName = "Offline Cellular ($sender)",
                    simSlot = 1,
                    read = false
                )

                com.example.util.HostNotificationManager.showCallNotification(
                    context = context,
                    callRecord = callRecord,
                    hostCode = hostCode
                )
                if (hostCode.isNotBlank()) {
                    database.hostCallDao().insert(com.example.data.local.HostCallEntity.fromCallRecord(hostCode, callRecord))
                    if (com.example.util.NetworkUtils.shouldAttemptCloudImmediate(context)) {
                        firestoreSource.uploadCallFast(hostCode, callRecord)
                    }
                }
                return Result.success(Unit)
            }

            // For normal direct SMS on Host device, do not re-forward
            Log.d(TAG, "Host device received direct SMS, skipping forward.")
            return Result.success(Unit)
        }

        val dedupKey = "${sender.trim().lowercase()}|${body.trim()}"
        val now = System.currentTimeMillis()
        synchronized(recentSmsCache) {
            val lastSeen = recentSmsCache[dedupKey]
            if (lastSeen != null && (now - lastSeen) < 8_000L) {
                Log.d(TAG, "Duplicate broadcast SMS ignored by sliding dedup cache: $dedupKey")
                return Result.success(Unit)
            }
            recentSmsCache[dedupKey] = now
        }

        val entity = SmsQueueEntity(
            messageId = messageId,
            sender = sender,
            body = body,
            receivedAt = receivedAt,
            status = QueueStatus.PENDING.name,
            retryCount = 0
        )

        // 1. Insert into local Room DB immediately
        smsDao.insert(entity)

        // 2. Check strictly validated internet + fast-fail circuit breaker
        val canTryCloud = com.example.util.NetworkUtils.shouldAttemptCloudImmediate(context)
        val hostUid = preferencesRepository.linkedUidFlow.firstOrNull()
        val clientUid = preferencesRepository.getOrCreateDeviceUid()
        val clientDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}"

        if (canTryCloud && !hostUid.isNullOrEmpty()) {
            val message = SmsMessage(
                messageId = messageId,
                sender = sender,
                body = body,
                receivedAt = receivedAt,
                uploadedAt = System.currentTimeMillis(),
                clientUid = clientUid,
                clientDeviceName = clientDeviceName,
                read = false
            )
            val uploadRes = firestoreSource.uploadSmsFast(hostUid, message, timeoutMs = 2_200L)
            if (uploadRes.isSuccess) {
                smsDao.updateStatus(messageId, QueueStatus.UPLOADED.name)
                Log.d(TAG, "SMS $messageId uploaded immediately to Firestore via validated internet.")
                return Result.success(Unit)
            } else {
                Log.w(TAG, "Cloud SMS upload failed/timed out for $messageId. Switching IMMEDIATELY to cellular SMS fallback.")
            }
        } else {
            Log.i(TAG, "Data offline/unvalidated or circuit open (canTryCloud=$canTryCloud, hasHost=${!hostUid.isNullOrEmpty()}). Executing 0ms instant cellular SMS fallback.")
        }

        // 3. Instant Smart Fallback: Send via Cellular SMS immediately without delay (anti-loop protected)
        val isBridgeControlSms = body.startsWith("[FWD:") || body.startsWith("[CALL ALERT]")
        if (!isBridgeControlSms) {
            val fallbackKey = "sms_fp|${sender.trim().lowercase()}|${body.trim()}"
            val shouldSend = synchronized(recentFallbackSentCache) {
                val lastFallback = recentFallbackSentCache[fallbackKey]
                if (lastFallback == null || (System.currentTimeMillis() - lastFallback) > 15_000L) {
                    recentFallbackSentCache[fallbackKey] = System.currentTimeMillis()
                    true
                } else {
                    false
                }
            }
            if (shouldSend) {
                val sentFallback = trySendOfflineCellularFallback(sender, body)
                Log.i(TAG, "Instant cellular SMS fallback result for $messageId: $sentFallback")
            }
        }

        // 4. Enqueue expedited WorkManager job so Cloud DB syncs automatically once data returns
        enqueueUploadWorker(messageId)
        return Result.success(Unit)
    }

    suspend fun trySendOfflineCellularFallback(sender: String, body: String): Boolean {
        try {
            val isFallbackEnabled = preferencesRepository.isOfflineSmsFallbackEnabledFlow.firstOrNull() ?: true
            if (!isFallbackEnabled) {
                Log.d(TAG, "Offline cellular SMS fallback is disabled by user.")
                return false
            }

            var destinationNumber = preferencesRepository.fallbackDestinationNumberFlow.firstOrNull()?.trim() ?: ""
            if (destinationNumber.isBlank()) {
                destinationNumber = preferencesRepository.hostPhoneNumberFlow.firstOrNull()?.trim() ?: ""
            }
            if (destinationNumber.isBlank()) {
                Log.w(TAG, "No destination mobile number configured for offline cellular SMS fallback.")
                return false
            }

            val quota = preferencesRepository.getConsistentQuotaSnapshot()
            val availableSims = com.example.util.SimUtils.getAvailableSims(context)
            if (availableSims.isEmpty()) {
                Log.w(TAG, "No active SIM card found on device to send offline SMS.")
                return false
            }

            val selection = com.example.util.SimUtils.selectSimForQuota(
                availableSims = availableSims,
                preferredSlot = quota.preferredSlot,
                sim1Count = quota.sim1Count,
                sim1Limit = quota.sim1Limit,
                sim2Count = quota.sim2Count,
                sim2Limit = quota.sim2Limit,
                isRolloverEnabled = quota.isRolloverEnabled
            ) ?: return false

            val targetSim = selection.simInfo
            val targetSlotIndex = selection.slotIndex

            val formattedText = com.example.util.SimUtils.formatForwardedSms(sender, body)
            val sendResult = com.example.util.SimUtils.sendCellularSms(
                context = context,
                subscriptionId = targetSim.subscriptionId,
                destinationNumber = destinationNumber,
                messageText = formattedText
            )

            return if (sendResult.isSuccess) {
                val parts = sendResult.getOrNull() ?: 1
                preferencesRepository.incrementSmsSentCount(targetSlotIndex, parts)
                Log.i(TAG, "Successfully dispatched offline fallback SMS to $destinationNumber via SIM ${targetSlotIndex + 1} ($parts parts)")
                true
            } else {
                Log.e(TAG, "Failed to send offline fallback SMS via cellular SIM to $destinationNumber", sendResult.exceptionOrNull())
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error in trySendOfflineCellularFallback", e)
            return false
        }
    }

    suspend fun uploadPendingMessage(messageId: String): Result<Unit> {
        val entity = smsDao.getByMessageId(messageId)
            ?: return Result.failure(Exception("Message $messageId not found in local DB"))

        if (entity.status == QueueStatus.UPLOADED.name) {
            return Result.success(Unit)
        }

        val hostUid = preferencesRepository.linkedUidFlow.firstOrNull()
            ?: return Result.failure(Exception("No linked Host UID found"))

        val clientUid = preferencesRepository.getOrCreateDeviceUid()
        val clientDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}"

        val message = SmsMessage(
            messageId = entity.messageId,
            sender = entity.sender,
            body = entity.body,
            receivedAt = entity.receivedAt,
            uploadedAt = System.currentTimeMillis(),
            clientUid = clientUid,
            clientDeviceName = clientDeviceName,
            read = false
        )

        val uploadRes = firestoreSource.uploadSms(hostUid, message)
        return if (uploadRes.isSuccess) {
            smsDao.updateStatus(messageId, QueueStatus.UPLOADED.name)
            Result.success(Unit)
        } else {
            smsDao.incrementRetryCount(messageId)
            smsDao.updateStatus(messageId, QueueStatus.FAILED.name)
            Result.failure(uploadRes.exceptionOrNull() ?: Exception("Upload failed"))
        }
    }

    suspend fun syncAllPendingMessages() {
        // Prune uploaded queue items older than 14 days to keep local DB slim
        val fourteenDaysAgo = System.currentTimeMillis() - (14 * 24 * 3600 * 1000L)
        smsDao.clearOldUploaded(fourteenDaysAgo)

        val pendingList = smsDao.getMessagesByStatus(QueueStatus.PENDING.name) +
                smsDao.getMessagesByStatus(QueueStatus.FAILED.name)
        for (item in pendingList) {
            uploadPendingMessage(item.messageId)
        }
    }

    /**
     * Reads real SMS messages directly from Android's Telephony ContentProvider (inbox)
     * and forwards them to the paired Host device with support for all-time and custom range sync.
     */
    suspend fun syncRealDeviceInbox(scope: InboxSyncScope = InboxSyncScope.ALL_TIME): Result<SyncResult> {
        return try {
            val contentResolver = context.contentResolver
            val uri = android.provider.Telephony.Sms.Inbox.CONTENT_URI
            val projection = arrayOf(
                android.provider.Telephony.Sms._ID,
                android.provider.Telephony.Sms.ADDRESS,
                android.provider.Telephony.Sms.BODY,
                android.provider.Telephony.Sms.DATE
            )

            var selection: String? = null
            var selectionArgs: Array<String>? = null
            if (scope.daysLimit != null) {
                val cutoff = System.currentTimeMillis() - (scope.daysLimit * 24 * 3600 * 1000L)
                selection = "${android.provider.Telephony.Sms.DATE} >= ?"
                selectionArgs = arrayOf(cutoff.toString())
            }

            val cursor = contentResolver.query(
                uri,
                projection,
                selection,
                selectionArgs,
                "${android.provider.Telephony.Sms.DATE} DESC"
            )

            var totalFound = 0
            var newImported = 0
            var alreadyExisted = 0
            val pendingEntities = mutableListOf<SmsQueueEntity>()
            val hostUid = preferencesRepository.linkedUidFlow.firstOrNull()
            val clientUid = preferencesRepository.getOrCreateDeviceUid()
            val clientDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}"

            cursor?.use { c ->
                val addressCol = c.getColumnIndex(android.provider.Telephony.Sms.ADDRESS)
                val bodyCol = c.getColumnIndex(android.provider.Telephony.Sms.BODY)
                val dateCol = c.getColumnIndex(android.provider.Telephony.Sms.DATE)

                while (c.moveToNext()) {
                    if (scope.maxCount != null && totalFound >= scope.maxCount) {
                        break
                    }
                    totalFound++

                    val address = if (addressCol >= 0) c.getString(addressCol) ?: "Unknown" else "Unknown"
                    val body = if (bodyCol >= 0) c.getString(bodyCol) ?: "" else ""
                    val date = if (dateCol >= 0) c.getLong(dateCol) else System.currentTimeMillis()

                    val messageId = com.example.receiver.SmsReceiver.generateMessageId(address, body, date)
                    val existing = smsDao.getByMessageId(messageId)
                    if (existing == null) {
                        val entity = SmsQueueEntity(
                            messageId = messageId,
                            sender = address,
                            body = body,
                            receivedAt = date,
                            status = QueueStatus.PENDING.name,
                            retryCount = 0
                        )
                        pendingEntities.add(entity)
                        newImported++
                    } else {
                        alreadyExisted++
                    }
                }
            }

            // Batch insert all new messages into Room DB
            if (pendingEntities.isNotEmpty()) {
                smsDao.insertAll(pendingEntities)
            }

            // Immediately upload in controlled batches if host is linked
            if (!hostUid.isNullOrEmpty() && pendingEntities.isNotEmpty()) {
                val chunks = pendingEntities.chunked(25)
                for (chunk in chunks) {
                    for (entity in chunk) {
                        val msg = SmsMessage(
                            messageId = entity.messageId,
                            sender = entity.sender,
                            body = entity.body,
                            receivedAt = entity.receivedAt,
                            uploadedAt = System.currentTimeMillis(),
                            clientUid = clientUid,
                            clientDeviceName = clientDeviceName,
                            read = false
                        )
                        val uploadRes = firestoreSource.uploadSms(hostUid, msg)
                        if (uploadRes.isSuccess) {
                            smsDao.updateStatus(entity.messageId, QueueStatus.UPLOADED.name)
                        } else {
                            enqueueUploadWorker(entity.messageId)
                        }
                    }
                    kotlinx.coroutines.delay(20)
                }
            }

            Result.success(SyncResult(totalFound, newImported, alreadyExisted))
        } catch (e: Exception) {
            Log.e(TAG, "Error querying real device SMS inbox", e)
            Result.failure(e)
        }
    }

    fun enqueueUploadWorker(messageId: String) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val inputData = Data.Builder()
            .putString(SmsUploadWorker.KEY_MESSAGE_ID, messageId)
            .build()

        val uploadRequest = OneTimeWorkRequestBuilder<SmsUploadWorker>()
            .setConstraints(constraints)
            .setInputData(inputData)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                10,
                TimeUnit.SECONDS
            )
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()

        WorkManager.getInstance(context).enqueue(uploadRequest)
    }

    fun startHostSync(hostCode: String, force: Boolean = false) {
        if (hostCode.isBlank()) return
        synchronized(hostSmsSyncJobs) {
            if (force) {
                hostSmsSyncJobs.remove(hostCode)?.cancel()
            }
            hostSmsSyncJobs.keys.filter { it != hostCode }.forEach { oldCode ->
                hostSmsSyncJobs.remove(oldCode)?.cancel()
            }
            if (hostSmsSyncJobs[hostCode]?.isActive == true) return
            hostSmsSyncJobs[hostCode] = repoScope.launch {
                try {
                    firestoreSource.observeSmsBatch(hostCode, limit = 25).collect { batch ->
                        if (batch.upserted.isNotEmpty()) {
                            val entities = batch.upserted.map { HostMessageEntity.fromSmsMessage(hostCode, it) }
                            hostMessageDao.insertAll(entities)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in host SMS live sync", e)
                }
            }
        }
    }

    suspend fun syncLatestMessagesFromCloud(hostCode: String, limit: Long = 25): Result<Int> {
        if (hostCode.isBlank()) return Result.success(0)
        return try {
            val fetchResult = firestoreSource.fetchLatestSms(hostCode, limit = limit)
            if (fetchResult.isFailure) {
                return Result.failure(fetchResult.exceptionOrNull() ?: Exception("Failed to fetch latest SMS"))
            }
            val messages = fetchResult.getOrNull() ?: emptyList()
            if (messages.isNotEmpty()) {
                val entities = messages.map { HostMessageEntity.fromSmsMessage(hostCode, it) }
                hostMessageDao.insertAll(entities)
            }
            Result.success(messages.size)
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing latest SMS from cloud", e)
            Result.failure(e)
        }
    }

    fun observeHostSmsList(hostUid: String): Flow<List<SmsMessage>> {
        startHostSync(hostUid)
        return hostMessageDao.observeMessages(hostUid).map { entities ->
            entities.map { it.toSmsMessage() }
        }
    }

    suspend fun loadOlderMessagesFromCloud(hostCode: String, pageSize: Long = 25): Result<Int> {
        return try {
            val oldestTimestamp = hostMessageDao.getOldestTimestamp(hostCode) ?: System.currentTimeMillis()
            val fetchResult = firestoreSource.fetchOlderSms(hostCode, beforeTimestamp = oldestTimestamp, limit = pageSize)
            if (fetchResult.isFailure) {
                return Result.failure(fetchResult.exceptionOrNull() ?: Exception("Failed to fetch older SMS"))
            }
            val messages = fetchResult.getOrNull() ?: emptyList()
            if (messages.isNotEmpty()) {
                val entities = messages.map { HostMessageEntity.fromSmsMessage(hostCode, it) }
                hostMessageDao.insertAll(entities)
            }
            Result.success(messages.size)
        } catch (e: Exception) {
            Log.e(TAG, "Error loading older SMS from cloud", e)
            Result.failure(e)
        }
    }

    fun observeConnectedClients(hostCode: String): Flow<List<Map<String, Any>>> {
        return firestoreSource.observeConnectedClients(hostCode)
    }

    fun observeConnectedDevices(hostCode: String): Flow<List<ConnectedDevice>> {
        return firestoreSource.observeConnectedDevices(hostCode)
    }

    suspend fun disconnectClient(
        hostCode: String,
        clientUid: String,
        clientDeviceName: String = ""
    ): Result<Unit> {
        return firestoreSource.disconnectClient(hostCode, clientUid, clientDeviceName)
    }

    suspend fun updateClientLastSeen(hostCode: String, clientUid: String): Result<Unit> {
        return firestoreSource.updateClientLastSeen(hostCode, clientUid)
    }

    fun observeClientLink(hostCode: String, clientUid: String): Flow<Map<String, Any>?> {
        return firestoreSource.observeClientLink(hostCode, clientUid)
    }

    suspend fun requestClientRecordingFolder(
        hostCode: String,
        clientUid: String,
        folderPath: String
    ): Result<Unit> {
        return firestoreSource.requestClientRecordingFolder(hostCode, clientUid, folderPath)
    }

    suspend fun updateClientRecordingStatus(
        hostCode: String,
        clientUid: String,
        statusData: Map<String, Any>,
        clearRequest: Boolean = false
    ): Result<Unit> {
        return firestoreSource.updateClientRecordingStatus(hostCode, clientUid, statusData, clearRequest)
    }

    suspend fun registerClientLink(hostCode: String): Result<Unit> {
        val clientUid = preferencesRepository.getOrCreateDeviceUid()
        val clientDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}"
        return firestoreSource.registerDirectLink(hostCode, clientUid, clientDeviceName)
    }

    suspend fun markAsRead(hostUid: String, messageId: String): Result<Unit> {
        hostMessageDao.markAsRead(messageId)
        return firestoreSource.markSmsAsRead(hostUid, messageId)
    }

    suspend fun markAllAsRead(hostUid: String): Result<Unit> {
        hostMessageDao.markAllAsRead(hostUid)
        return firestoreSource.markAllSmsAsRead(hostUid)
    }

    suspend fun deleteSms(hostUid: String, messageId: String): Result<Unit> {
        // Delete from local Room cache immediately
        hostMessageDao.deleteById(messageId)
        // Delete from local client queue if present
        smsDao.deleteByMessageId(messageId)
        // Delete from Firestore cloud DB
        return firestoreSource.deleteSms(hostUid, messageId)
    }

    suspend fun deleteMultipleSms(hostUid: String, messageIds: List<String>): Result<Unit> {
        // Delete from local Room cache immediately in chunks of 450 to avoid SQLite variable limits
        messageIds.chunked(450).forEach { chunk ->
            hostMessageDao.deleteMultiple(chunk)
            smsDao.deleteMultiple(chunk)
        }
        // Delete from Firestore cloud DB
        return firestoreSource.deleteMultipleSms(hostUid, messageIds)
    }

    suspend fun requestClientLocation(hostCode: String, clientUid: String): Result<Unit> {
        return firestoreSource.requestClientLocation(hostCode, clientUid)
    }

    suspend fun updateClientLocation(
        hostCode: String,
        clientUid: String,
        locationData: Map<String, Any>
    ): Result<Unit> {
        return firestoreSource.updateClientLocation(hostCode, clientUid, locationData)
    }

    suspend fun uploadPendingMessageDirect(hostUid: String, message: SmsMessage): Result<Unit> {
        return firestoreSource.uploadSmsFast(hostUid, message, timeoutMs = 2_500L)
    }
}
