package com.example.data.repository

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CallLog
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.data.datastore.UserPreferencesRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CallQueueEntity
import com.example.data.local.QueueStatus
import com.example.data.remote.AuthSource
import com.example.data.remote.FirestoreSource
import com.example.data.local.HostCallEntity
import com.example.domain.model.CallRecord
import com.example.domain.model.CallType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.LinkedHashMap
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import com.example.worker.CallUploadWorker

class CallRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val firestoreSource: FirestoreSource,
    private val authSource: AuthSource,
    private val preferencesRepository: UserPreferencesRepository
) {
    companion object {
        private const val TAG = "CallRepository"
    }

    private val recentCallCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, Long>(50, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
                return size > 100
            }
        }
    )

    private val recentCallFallbackCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, Long>(50, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
                return size > 100
            }
        }
    )

    private val callDao = database.callQueueDao()
    private val hostCallDao = database.hostCallDao()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hostCallSyncJobs = mutableMapOf<String, Job>()

    val totalQueueCount: Flow<Int> = callDao.getTotalCountFlow()
    val uploadedCount: Flow<Int> = callDao.getUploadedCountFlow()
    val pendingCount: Flow<Int> = callDao.getPendingCountFlow()
    val localQueueCalls: Flow<List<CallQueueEntity>> = callDao.getAllCalls()

    /**
     * Called by PhoneCallReceiver when an incoming/missed/outgoing call event occurs.
     */
    suspend fun handleIncomingCall(
        callId: String,
        phoneNumber: String,
        contactName: String,
        callType: CallType,
        durationSeconds: Int,
        timestamp: Long,
        simSlot: Int
    ): Result<Unit> {
        val normalizedCaller = phoneNumber.filter { it.isDigit() }.takeLast(8).ifEmpty { phoneNumber.trim() }
        val dedupKey = "$normalizedCaller|${callType.name}"
        val now = System.currentTimeMillis()
        synchronized(recentCallCache) {
            val lastSeen = recentCallCache[dedupKey]
            if (lastSeen != null && (now - lastSeen) < 8_000L) {
                Log.d(TAG, "Duplicate call event ignored by sliding dedup cache: $dedupKey")
                return Result.success(Unit)
            }
            recentCallCache[dedupKey] = now
        }

        // Check if Call Forwarding is enabled by user
        val isEnabled = preferencesRepository.isCallForwardingEnabledFlow.firstOrNull() ?: true
        if (!isEnabled) {
            Log.d(TAG, "Call forwarding is toggled OFF by user. Skipping.")
            return Result.success(Unit)
        }

        val entity = CallQueueEntity(
            callId = callId,
            phoneNumber = phoneNumber,
            contactName = contactName,
            callType = callType.name,
            durationSeconds = durationSeconds,
            timestamp = timestamp,
            simSlot = simSlot,
            status = QueueStatus.PENDING.name,
            retryCount = 0
        )

        // 1. Insert into local Room DB immediately
        callDao.insert(entity)

        // 2. Check strictly validated internet + fast-fail circuit breaker FIRST so offline fallback has 0ms I/O delay
        val canTryCloud = com.example.util.NetworkUtils.shouldAttemptCloudImmediate(context)
        val hostUid = preferencesRepository.linkedUidFlow.firstOrNull()
        val clientUid = preferencesRepository.getOrCreateDeviceUid()
        val clientDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}"

        if (canTryCloud && !hostUid.isNullOrEmpty()) {
            // Upload call alert immediately with ZERO SAF I/O wait so Host notifications & 2.2s cellular fallback stay instant.
            val record = CallRecord(
                callId = callId,
                phoneNumber = phoneNumber,
                contactName = contactName,
                callType = callType,
                durationSeconds = durationSeconds,
                timestamp = timestamp,
                uploadedAt = now,
                clientUid = clientUid,
                clientDeviceName = clientDeviceName,
                simSlot = simSlot,
                read = false
            )

            val uploadResult = firestoreSource.uploadCallFast(hostUid, record, timeoutMs = 2_200L)
            if (uploadResult.isSuccess) {
                callDao.updateStatus(callId, QueueStatus.UPLOADED.name)
                Log.i(TAG, "Call $callId ($callType) uploaded immediately to Host $hostUid")

                // Discover local call recording metadata asynchronously (NEVER delays live alert or uploads audio bytes)
                if ((callType == CallType.INCOMING || callType == CallType.OUTGOING) && durationSeconds > 0) {
                    repoScope.launch {
                        try {
                            val treeUri = preferencesRepository.callRecordingsTreeUriFlow.firstOrNull()
                            val matchedRecording = com.example.recording.CallRecordingLocator.findRecordingForCall(
                                context = context,
                                treeUriString = treeUri,
                                callId = callId,
                                phoneNumber = phoneNumber,
                                contactName = contactName,
                                callTimestampMs = timestamp,
                                durationSeconds = durationSeconds
                            )
                            if (matchedRecording != null) {
                                firestoreSource.patchCallRecordingMetadata(
                                    hostUid = hostUid,
                                    callId = callId,
                                    fileName = matchedRecording.fileName,
                                    sizeBytes = matchedRecording.sizeBytes,
                                    durationMs = matchedRecording.durationMs,
                                    mimeType = matchedRecording.mimeType
                                )
                                Log.i(TAG, "Attached recording metadata asynchronously for call=$callId (${matchedRecording.fileName})")
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Async call recording metadata lookup failed for $callId", e)
                        }
                    }
                }
                return Result.success(Unit)
            } else {
                Log.w(TAG, "Cloud Call upload failed/timed out for $callId. Switching IMMEDIATELY to cellular SMS fallback.")
            }
        } else {
            Log.i(TAG, "Data offline/unvalidated or circuit open (canTryCloud=$canTryCloud, hasHost=${!hostUid.isNullOrEmpty()}). Executing 0ms instant cellular SMS fallback for Call $callId ($callType).")
        }

        // 3. Instant Smart Fallback: Send via Cellular SMS immediately (deduplicated per call event)
        val sentFallback = sendCallFallbackDeduplicated(
            phoneNumber = phoneNumber,
            contactName = contactName,
            callType = callType,
            durationSeconds = durationSeconds,
            timestamp = timestamp
        )
        Log.i(TAG, "Instant cellular call fallback result for $callId: $sentFallback")

        // 4. Enqueue expedited WorkManager job so Cloud DB syncs automatically once data returns
        enqueueUploadWorker(callId)

        return Result.success(Unit)
    }

    private suspend fun sendCallFallbackDeduplicated(
        phoneNumber: String,
        contactName: String,
        callType: CallType,
        durationSeconds: Int,
        timestamp: Long
    ): Boolean {
        val cleanNum = phoneNumber.filter { it.isDigit() }.takeLast(8).ifEmpty { phoneNumber.trim() }
        // Sliding 25s window per (number + callType) avoids bucket-boundary double SMS between PhoneCallReceiver & CallLogObserver
        val fallbackKey = "${cleanNum}_${callType.name}"
        val now = System.currentTimeMillis()
        synchronized(recentCallFallbackCache) {
            val prev = recentCallFallbackCache[fallbackKey]
            if (prev != null && (now - prev) < 25_000L) {
                Log.d(TAG, "Duplicate cellular call fallback skipped: $fallbackKey")
                return false
            }
            recentCallFallbackCache[fallbackKey] = now
        }
        return trySendOfflineCellularCallFallback(
            phoneNumber = phoneNumber,
            contactName = contactName,
            callType = callType,
            durationSeconds = durationSeconds
        )
    }

    /**
     * Sends an offline cellular SMS fallback to the host phone when data/internet is disconnected.
     */
    private suspend fun trySendOfflineCellularCallFallback(
        phoneNumber: String,
        contactName: String,
        callType: CallType,
        durationSeconds: Int
    ): Boolean {
        try {
            val isFallbackEnabled = preferencesRepository.isOfflineSmsFallbackEnabledFlow.firstOrNull() ?: true
            if (!isFallbackEnabled) {
                Log.d(TAG, "Offline cellular fallback is toggled OFF by user in settings. Skipping SMS fallback for call.")
                return false
            }

            var destinationNumber = preferencesRepository.fallbackDestinationNumberFlow.firstOrNull()?.trim() ?: ""
            if (destinationNumber.isBlank()) {
                destinationNumber = preferencesRepository.hostPhoneNumberFlow.firstOrNull()?.trim() ?: ""
            }

            if (destinationNumber.isBlank()) {
                Log.w(TAG, "No fallback destination phone number or host phone number configured. Cannot dispatch cellular SMS.")
                return false
            }

            val quota = preferencesRepository.getConsistentQuotaSnapshot()
            val availableSims = com.example.util.SimUtils.getAvailableSims(context)
            if (availableSims.isEmpty()) {
                Log.w(TAG, "No active SIM card found on device to send offline call alert SMS.")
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

            val formattedText = com.example.util.SimUtils.formatForwardedCall(
                caller = phoneNumber,
                contactName = contactName,
                callType = callType,
                durationSeconds = durationSeconds
            )

            val sendResult = com.example.util.SimUtils.sendCellularSms(
                context = context,
                subscriptionId = targetSim.subscriptionId,
                destinationNumber = destinationNumber,
                messageText = formattedText
            )

            return if (sendResult.isSuccess) {
                val parts = sendResult.getOrNull() ?: 1
                preferencesRepository.incrementSmsSentCount(targetSlotIndex, parts)
                Log.i(TAG, "Successfully dispatched offline call alert SMS to $destinationNumber via SIM ${targetSlotIndex + 1} ($parts parts)")
                true
            } else {
                Log.e(TAG, "Failed to send offline call alert SMS via cellular SIM to $destinationNumber", sendResult.exceptionOrNull())
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error in trySendOfflineCellularCallFallback", e)
            return false
        }
    }

    suspend fun syncAllPendingCalls(): Int {
        val hostUid = preferencesRepository.linkedUidFlow.firstOrNull()
        if (hostUid.isNullOrEmpty()) return 0

        // Prune uploaded queue items older than 14 days to keep local DB slim
        val fourteenDaysAgo = System.currentTimeMillis() - (14 * 24 * 3600 * 1000L)
        callDao.clearOldUploaded(fourteenDaysAgo)

        val pending = callDao.getCallsByStatus(QueueStatus.PENDING.name) +
                callDao.getCallsByStatus(QueueStatus.FAILED.name)
        if (pending.isEmpty()) return 0

        var successCount = 0
        for (item in pending) {
            if (uploadPendingCall(item.callId).isSuccess) {
                successCount++
            }
        }

        Log.i(TAG, "Sync complete: $successCount / ${pending.size} calls uploaded")
        return successCount
    }

    private fun mapCallType(typeInt: Int): CallType {
        return when (typeInt) {
            CallLog.Calls.INCOMING_TYPE -> CallType.INCOMING
            CallLog.Calls.OUTGOING_TYPE -> CallType.OUTGOING
            CallLog.Calls.MISSED_TYPE -> CallType.MISSED
            CallLog.Calls.REJECTED_TYPE -> CallType.REJECTED
            else -> CallType.MISSED
        }
    }

    fun generateCallId(phoneNumber: String, timestamp: Long, type: CallType): String {
        val cleanNum = phoneNumber.filter { it.isDigit() }.takeLast(8).ifEmpty { phoneNumber.trim() }
        val timeBucket = timestamp / 5_000L
        val hash = Math.abs("${cleanNum}_${type.name}_$timeBucket".hashCode())
        return "call_${timeBucket}_$hash"
    }

    /**
     * Scans real call log history from Android's CallLog ContentProvider and forwards to the paired Host.
     */
    suspend fun syncRealDeviceCallLog(scope: InboxSyncScope = InboxSyncScope.ALL_TIME): Result<SyncResult> {
        return try {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
                return Result.failure(SecurityException("READ_CALL_LOG permission not granted"))
            }

            val contentResolver = context.contentResolver
            val uri = CallLog.Calls.CONTENT_URI
            val projection = arrayOf(
                CallLog.Calls._ID,
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DURATION,
                CallLog.Calls.DATE
            )

            var selection: String? = null
            var selectionArgs: Array<String>? = null
            if (scope.daysLimit != null) {
                val cutoff = System.currentTimeMillis() - (scope.daysLimit * 24 * 3600 * 1000L)
                selection = "${CallLog.Calls.DATE} >= ?"
                selectionArgs = arrayOf(cutoff.toString())
            }

            val cursor = contentResolver.query(
                uri,
                projection,
                selection,
                selectionArgs,
                "${CallLog.Calls.DATE} DESC"
            )

            var totalFound = 0
            var newImported = 0
            var alreadyExisted = 0
            val pendingEntities = mutableListOf<CallQueueEntity>()
            val hostUid = preferencesRepository.linkedUidFlow.firstOrNull()
            val clientUid = preferencesRepository.getOrCreateDeviceUid()
            val clientDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}"

            cursor?.use { c ->
                val numberCol = c.getColumnIndex(CallLog.Calls.NUMBER)
                val nameCol = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val typeCol = c.getColumnIndex(CallLog.Calls.TYPE)
                val durationCol = c.getColumnIndex(CallLog.Calls.DURATION)
                val dateCol = c.getColumnIndex(CallLog.Calls.DATE)

                while (c.moveToNext()) {
                    if (scope.maxCount != null && totalFound >= scope.maxCount) {
                        break
                    }
                    totalFound++

                    val rawNumber = if (numberCol >= 0) c.getString(numberCol) ?: "" else ""
                    val isValidNumber = rawNumber.isNotBlank() &&
                            !rawNumber.equals("Unknown", ignoreCase = true) &&
                            rawNumber != "-1" && rawNumber != "-2" && rawNumber != "-3" &&
                            !rawNumber.equals("private", ignoreCase = true)

                    if (!isValidNumber) {
                        continue // Skip calls without valid phone numbers during sync to prevent fake/unknown logs
                    }
                    val number = rawNumber

                    var name = if (nameCol >= 0) c.getString(nameCol) ?: "" else ""
                    if (name.isBlank()) {
                        name = com.example.util.ContactUtils.resolveContactName(context, number)
                    }
                    val typeInt = if (typeCol >= 0) c.getInt(typeCol) else CallLog.Calls.MISSED_TYPE
                    val duration = if (durationCol >= 0) c.getInt(durationCol) else 0
                    val date = if (dateCol >= 0) c.getLong(dateCol) else System.currentTimeMillis()

                    val callType = mapCallType(typeInt)
                    val callId = generateCallId(number, date, callType)

                    val existing = callDao.getByCallId(callId)
                    if (existing == null) {
                        val entity = CallQueueEntity(
                            callId = callId,
                            phoneNumber = number,
                            contactName = name,
                            callType = callType.name,
                            durationSeconds = duration,
                            timestamp = date,
                            simSlot = 1,
                            status = QueueStatus.PENDING.name,
                            retryCount = 0
                        )
                        pendingEntities.add(entity)
                        newImported++
                    } else if (existing.status == QueueStatus.PENDING.name || existing.status == QueueStatus.FAILED.name) {
                        pendingEntities.add(existing)
                    } else {
                        alreadyExisted++
                    }
                }
            }

            // Also pick up any previous PENDING or FAILED calls that may have failed before
            val priorPending = callDao.getCallsByStatus(QueueStatus.PENDING.name) +
                    callDao.getCallsByStatus(QueueStatus.FAILED.name)
            for (p in priorPending) {
                if (pendingEntities.none { it.callId == p.callId }) {
                    pendingEntities.add(p)
                }
            }

            if (pendingEntities.isNotEmpty()) {
                callDao.insertAll(pendingEntities)
            }

            // Immediately batch-upload to Firestore if host is linked (scan SAF folder ONCE per batch!)
            val treeUri = preferencesRepository.callRecordingsTreeUriFlow.firstOrNull()
            val recordingIndex = if (!hostUid.isNullOrEmpty() && pendingEntities.isNotEmpty()) {
                com.example.recording.CallRecordingLocator.loadRecordingIndex(context, treeUri)
            } else null
            if (!hostUid.isNullOrEmpty() && pendingEntities.isNotEmpty()) {
                val chunks = pendingEntities.chunked(25)
                for (chunk in chunks) {
                    for (entity in chunk) {
                        val callType = CallType.fromString(entity.callType)
                        val matchedRec = if (recordingIndex != null && (callType == CallType.INCOMING || callType == CallType.OUTGOING) && entity.durationSeconds > 0) {
                            com.example.recording.CallRecordingLocator.findRecordingInIndex(
                                context = context,
                                index = recordingIndex,
                                callId = entity.callId,
                                phoneNumber = entity.phoneNumber,
                                contactName = entity.contactName,
                                callTimestampMs = entity.timestamp,
                                durationSeconds = entity.durationSeconds
                            )
                        } else null
                        val record = CallRecord(
                            callId = entity.callId,
                            phoneNumber = entity.phoneNumber,
                            contactName = entity.contactName,
                            callType = callType,
                            durationSeconds = entity.durationSeconds,
                            timestamp = entity.timestamp,
                            uploadedAt = System.currentTimeMillis(),
                            clientUid = clientUid,
                            clientDeviceName = clientDeviceName,
                            simSlot = entity.simSlot,
                            read = false,
                            hasRecording = matchedRec != null,
                            recordingFileName = matchedRec?.fileName ?: "",
                            recordingSizeBytes = matchedRec?.sizeBytes ?: 0L,
                            recordingDurationMs = matchedRec?.durationMs ?: 0L,
                            recordingMimeType = matchedRec?.mimeType ?: ""
                        )
                        val uploadRes = firestoreSource.uploadCall(hostUid, record)
                        if (uploadRes.isSuccess) {
                            callDao.updateStatus(entity.callId, QueueStatus.UPLOADED.name)
                        } else {
                            enqueueUploadWorker(entity.callId)
                        }
                    }
                    kotlinx.coroutines.delay(20)
                }
            }

            Result.success(SyncResult(totalFound, newImported, alreadyExisted))
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing real device call log", e)
            Result.failure(e)
        }
    }

    /**
     * Syncs latest N calls from CallLog (used by CallLogObserver and PhoneCallReceiver).
     */
    suspend fun syncLatestRecentCalls(limit: Int = 5): Int {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return 0
        }
        val hostUid = preferencesRepository.linkedUidFlow.firstOrNull() ?: return 0
        val clientUid = preferencesRepository.getOrCreateDeviceUid()
        val clientDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}"

        return try {
            val projection = arrayOf(
                CallLog.Calls._ID,
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DURATION,
                CallLog.Calls.DATE
            )
            val cursor = context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )
            var count = 0
            cursor?.use { c ->
                val numberCol = c.getColumnIndex(CallLog.Calls.NUMBER)
                val nameCol = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val typeCol = c.getColumnIndex(CallLog.Calls.TYPE)
                val durationCol = c.getColumnIndex(CallLog.Calls.DURATION)
                val dateCol = c.getColumnIndex(CallLog.Calls.DATE)

                while (c.moveToNext() && count < limit) {
                    val rawNumber = if (numberCol >= 0) c.getString(numberCol) ?: "" else ""
                    val isValidNumber = rawNumber.isNotBlank() &&
                            !rawNumber.equals("Unknown", ignoreCase = true) &&
                            rawNumber != "-1" && rawNumber != "-2" && rawNumber != "-3" &&
                            !rawNumber.equals("private", ignoreCase = true)

                    if (!isValidNumber) {
                        continue // Skip calls without valid phone numbers during sync to prevent fake/unknown logs
                    }
                    val number = rawNumber

                    var name = if (nameCol >= 0) c.getString(nameCol) ?: "" else ""
                    if (name.isBlank()) {
                        name = com.example.util.ContactUtils.resolveContactName(context, number)
                    }
                    val typeInt = if (typeCol >= 0) c.getInt(typeCol) else CallLog.Calls.MISSED_TYPE
                    val duration = if (durationCol >= 0) c.getInt(durationCol) else 0
                    val date = if (dateCol >= 0) c.getLong(dateCol) else System.currentTimeMillis()

                    val callType = mapCallType(typeInt)
                    val callId = generateCallId(number, date, callType)

                    val existing = callDao.getByCallId(callId)
                    if (existing == null) {
                        val entity = CallQueueEntity(
                            callId = callId,
                            phoneNumber = number,
                            contactName = name,
                            callType = callType.name,
                            durationSeconds = duration,
                            timestamp = date,
                            simSlot = 1,
                            status = QueueStatus.PENDING.name,
                            retryCount = 0
                        )
                        callDao.insert(entity)

                        val canTryCloud = com.example.util.NetworkUtils.shouldAttemptCloudImmediate(context)
                        val matchedRec = if (canTryCloud && (callType == CallType.INCOMING || callType == CallType.OUTGOING) && duration > 0) {
                            val treeUri = preferencesRepository.callRecordingsTreeUriFlow.firstOrNull()
                            com.example.recording.CallRecordingLocator.findRecordingForCall(
                                context = context,
                                treeUriString = treeUri,
                                callId = callId,
                                phoneNumber = number,
                                contactName = name,
                                callTimestampMs = date,
                                durationSeconds = duration
                            )
                        } else null

                        val record = CallRecord(
                            callId = callId,
                            phoneNumber = number,
                            contactName = name,
                            callType = callType,
                            durationSeconds = duration,
                            timestamp = date,
                            uploadedAt = System.currentTimeMillis(),
                            clientUid = clientUid,
                            clientDeviceName = clientDeviceName,
                            simSlot = 1,
                            read = false,
                            hasRecording = matchedRec != null,
                            recordingFileName = matchedRec?.fileName ?: "",
                            recordingSizeBytes = matchedRec?.sizeBytes ?: 0L,
                            recordingDurationMs = matchedRec?.durationMs ?: 0L,
                            recordingMimeType = matchedRec?.mimeType ?: ""
                        )

                        val uploaded = if (canTryCloud) {
                            firestoreSource.uploadCallFast(hostUid, record, timeoutMs = 2_200L).isSuccess
                        } else {
                            false
                        }

                        if (uploaded) {
                            callDao.updateStatus(callId, QueueStatus.UPLOADED.name)
                        } else {
                            // If this call just happened within the last 2 minutes, failover to cellular SMS immediately!
                            val isBrandNewCall = kotlin.math.abs(System.currentTimeMillis() - (date + duration * 1000L)) < 120_000L
                            if (isBrandNewCall) {
                                sendCallFallbackDeduplicated(
                                    phoneNumber = number,
                                    contactName = name,
                                    callType = callType,
                                    durationSeconds = duration,
                                    timestamp = date
                                )
                            }
                            enqueueUploadWorker(callId)
                        }
                        count++
                    }
                }
            }
            count
        } catch (e: Exception) {
            Log.e(TAG, "Error in syncLatestRecentCalls", e)
            0
        }
    }

    // ----------------- Host Observation APIs -----------------

    fun startHostSync(hostCode: String, force: Boolean = false) {
        if (hostCode.isBlank()) return
        synchronized(hostCallSyncJobs) {
            if (force) {
                hostCallSyncJobs.remove(hostCode)?.cancel()
            }
            hostCallSyncJobs.keys.filter { it != hostCode }.forEach { oldCode ->
                hostCallSyncJobs.remove(oldCode)?.cancel()
            }
            if (hostCallSyncJobs[hostCode]?.isActive == true) return
            hostCallSyncJobs[hostCode] = repoScope.launch {
                try {
                    firestoreSource.observeCallBatch(hostCode, limit = 25).collect { batch ->
                        if (batch.upserted.isNotEmpty()) {
                            val entities = batch.upserted.map { HostCallEntity.fromCallRecord(hostCode, it) }
                            hostCallDao.insertAll(entities)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in host call live sync", e)
                }
            }
        }
    }

    suspend fun syncLatestCallsFromCloud(hostCode: String, limit: Long = 25): Result<Int> {
        if (hostCode.isBlank()) return Result.success(0)
        return try {
            val fetchResult = firestoreSource.fetchLatestCalls(hostCode, limit = limit)
            if (fetchResult.isFailure) {
                return Result.failure(fetchResult.exceptionOrNull() ?: Exception("Failed to fetch latest calls"))
            }
            val calls = fetchResult.getOrNull() ?: emptyList()
            if (calls.isNotEmpty()) {
                val entities = calls.map { HostCallEntity.fromCallRecord(hostCode, it) }
                hostCallDao.insertAll(entities)
            }
            Result.success(calls.size)
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing latest calls from cloud", e)
            Result.failure(e)
        }
    }

    fun observeHostCallList(hostUid: String): Flow<List<CallRecord>> {
        startHostSync(hostUid)
        return hostCallDao.observeCalls(hostUid).map { entities ->
            entities.map { it.toCallRecord() }
        }
    }

    suspend fun loadOlderCallsFromCloud(hostCode: String, pageSize: Long = 25): Result<Int> {
        return try {
            val oldestTimestamp = hostCallDao.getOldestTimestamp(hostCode) ?: System.currentTimeMillis()
            val fetchResult = firestoreSource.fetchOlderCalls(hostCode, beforeTimestamp = oldestTimestamp, limit = pageSize)
            if (fetchResult.isFailure) {
                return Result.failure(fetchResult.exceptionOrNull() ?: Exception("Failed to fetch older calls"))
            }
            val calls = fetchResult.getOrNull() ?: emptyList()
            if (calls.isNotEmpty()) {
                val entities = calls.map { HostCallEntity.fromCallRecord(hostCode, it) }
                hostCallDao.insertAll(entities)
            }
            Result.success(calls.size)
        } catch (e: Exception) {
            Log.e(TAG, "Error loading older calls from cloud", e)
            Result.failure(e)
        }
    }

    suspend fun markCallAsRead(hostUid: String, callId: String): Result<Unit> {
        hostCallDao.markAsRead(callId)
        return firestoreSource.markCallAsRead(hostUid, callId)
    }

    suspend fun markAllCallsAsRead(hostUid: String): Result<Unit> {
        hostCallDao.markAllAsRead(hostUid)
        return firestoreSource.markAllCallsAsRead(hostUid)
    }

    suspend fun deleteCall(hostUid: String, callId: String): Result<Unit> {
        val call = hostCallDao.getById(callId)
        val idsToDelete = mutableSetOf(callId)
        if (call != null) {
            val minTs = call.timestamp - 6_000L
            val maxTs = call.timestamp + 6_000L
            val duplicates = hostCallDao.findMatchingCallIds(call.hostCode, call.phoneNumber, minTs, maxTs)
            idsToDelete.addAll(duplicates)
        }
        val finalIds = idsToDelete.toList()
        // Delete from local Room cache immediately in chunks of 450 to avoid SQLite variable limits
        finalIds.chunked(450).forEach { chunk ->
            hostCallDao.deleteMultiple(chunk)
            callDao.deleteMultiple(chunk)
        }
        // Delete from Firestore cloud DB
        return firestoreSource.deleteMultipleCalls(hostUid, finalIds)
    }

    suspend fun deleteMultipleCalls(hostUid: String, callIds: List<String>): Result<Unit> {
        val allIdsToDelete = callIds.toMutableSet()
        for (id in callIds) {
            val call = hostCallDao.getById(id)
            if (call != null) {
                val minTs = call.timestamp - 6_000L
                val maxTs = call.timestamp + 6_000L
                val duplicates = hostCallDao.findMatchingCallIds(call.hostCode, call.phoneNumber, minTs, maxTs)
                allIdsToDelete.addAll(duplicates)
            }
        }
        val finalIds = allIdsToDelete.toList()
        // Delete from local Room cache immediately in chunks of 450 to avoid SQLite variable limits
        finalIds.chunked(450).forEach { chunk ->
            hostCallDao.deleteMultiple(chunk)
            callDao.deleteMultiple(chunk)
        }
        // Delete from Firestore cloud DB
        return firestoreSource.deleteMultipleCalls(hostUid, finalIds)
    }

    suspend fun uploadPendingCall(callId: String): Result<Unit> {
        val hostUid = preferencesRepository.linkedUidFlow.firstOrNull()
        if (hostUid.isNullOrEmpty()) {
            return Result.failure(Exception("No linked Host UID found"))
        }
        val item = callDao.getByCallId(callId) ?: return Result.failure(Exception("Call not found in queue: $callId"))
        if (item.status == QueueStatus.UPLOADED.name) {
            return Result.success(Unit)
        }

        val clientUid = preferencesRepository.getOrCreateDeviceUid()
        val clientDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}"
        val callType = CallType.fromString(item.callType)
        val treeUri = preferencesRepository.callRecordingsTreeUriFlow.firstOrNull()
        val matchedRec = if ((callType == CallType.INCOMING || callType == CallType.OUTGOING) && item.durationSeconds > 0) {
            com.example.recording.CallRecordingLocator.findRecordingForCall(
                context = context,
                treeUriString = treeUri,
                callId = item.callId,
                phoneNumber = item.phoneNumber,
                contactName = item.contactName,
                callTimestampMs = item.timestamp,
                durationSeconds = item.durationSeconds
            )
        } else null

        val record = CallRecord(
            callId = item.callId,
            phoneNumber = item.phoneNumber,
            contactName = item.contactName,
            callType = callType,
            durationSeconds = item.durationSeconds,
            timestamp = item.timestamp,
            uploadedAt = System.currentTimeMillis(),
            clientUid = clientUid,
            clientDeviceName = clientDeviceName,
            simSlot = item.simSlot,
            read = false,
            hasRecording = matchedRec != null,
            recordingFileName = matchedRec?.fileName ?: "",
            recordingSizeBytes = matchedRec?.sizeBytes ?: 0L,
            recordingDurationMs = matchedRec?.durationMs ?: 0L,
            recordingMimeType = matchedRec?.mimeType ?: ""
        )

        val res = firestoreSource.uploadCall(hostUid, record)
        return if (res.isSuccess) {
            callDao.updateStatus(item.callId, QueueStatus.UPLOADED.name)
            Result.success(Unit)
        } else {
            callDao.incrementRetryCount(item.callId)
            callDao.updateStatus(item.callId, QueueStatus.FAILED.name)
            Result.failure(res.exceptionOrNull() ?: Exception("Upload failed"))
        }
    }

    fun enqueueUploadWorker(callId: String) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val inputData = Data.Builder()
            .putString(CallUploadWorker.KEY_CALL_ID, callId)
            .build()

        val uploadRequest = OneTimeWorkRequestBuilder<CallUploadWorker>()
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
}
