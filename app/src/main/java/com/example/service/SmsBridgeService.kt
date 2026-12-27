package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.SmsBridgeApp
import com.example.util.NetworkUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

import android.app.AlarmManager
import android.os.SystemClock
import com.example.receiver.BootReceiver

class SmsBridgeService : Service() {

    companion object {
        const val CHANNEL_ID = "sms_bridge_service"
        const val NOTIFICATION_ID = 1001
        private const val TAG = "SmsBridgeService"
        const val ACTION_STOP_SERVICE = "com.example.service.STOP_SERVICE"
        @Volatile
        var isRunning: Boolean = false
            private set

        private val _isRunningFlow = MutableStateFlow(false)
        val isRunningFlow: StateFlow<Boolean> = _isRunningFlow.asStateFlow()

        internal fun markRunningState(running: Boolean) {
            isRunning = running
            _isRunningFlow.value = running
        }
    }

    private enum class ServiceLifecycleState {
        IDLE,
        RUNNING,
        STOPPING
    }

    private enum class NetworkRouteState {
        UNKNOWN,
        ONLINE_VALIDATED,
        OFFLINE_OR_STALLED
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var roleMonitorJob: kotlinx.coroutines.Job? = null
    private var hostListenerJob: kotlinx.coroutines.Job? = null
    private var clientRoleMonitorJob: kotlinx.coroutines.Job? = null
    private var callForwardingObserverJob: kotlinx.coroutines.Job? = null
    private var heartbeatJob: kotlinx.coroutines.Job? = null
    private var clientLinkObserverJob: kotlinx.coroutines.Job? = null
    @Volatile
    private var lifecycleState: ServiceLifecycleState = ServiceLifecycleState.IDLE

    // ── Network reconnect listener ────────────────────────────────────────────
    // Flushes any SMS/Call queue items that were buffered while the phone was offline.
    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var networkRouteState: NetworkRouteState = NetworkRouteState.UNKNOWN

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "SmsBridgeService onCreate()")

        // 1. Acquire partial wake lock to keep background processing responsive
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SmsBridge:ServiceWakeLock"
            )
            wakeLock?.acquire(10 * 60 * 1000L) // 10 min fallback
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquire failed", e)
        }

        // 2. Immediately promote to foreground with multi-tier fallback for Android 14+
        ensureForegroundStarted()

        // 3a. Register network reconnect callback — flush offline queue the moment internet returns
        registerNetworkReconnectCallback()
    }

    private fun cancelClientJobs() {
        clientRoleMonitorJob?.cancel()
        clientRoleMonitorJob = null
        callForwardingObserverJob?.cancel()
        callForwardingObserverJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        clientLinkObserverJob?.cancel()
        clientLinkObserverJob = null
    }

    private fun startRoleMonitoringIfNeeded() {
        if (lifecycleState == ServiceLifecycleState.STOPPING || roleMonitorJob?.isActive == true) return

        // Record service active in preferences and handle role-specific monitoring
        roleMonitorJob = serviceScope.launch {
            val app = applicationContext as? SmsBridgeApp ?: return@launch
            app.preferencesRepository.setServiceActive(true)

            // distinctUntilChanged prevents unrelated DataStore edits (e.g. quota counters, popup duration)
            // from tearing down and restarting listeners and re-firing recent notifications.
            app.preferencesRepository.userRoleFlow.distinctUntilChanged().collect { role ->
                if (role == com.example.domain.model.UserRole.HOST) {
                    updateServiceNotification("SMS Bridge Host Active", "Listening for incoming forwarded SMS in real time")
                    cancelClientJobs()
                    app.clientRecordingStreamResponder.stop()
                    hostListenerJob?.cancel()
                    hostListenerJob = launch {
                        val hostCode = app.authRepository.getHostCode()
                        if (hostCode.isNotEmpty()) {
                            Log.i(TAG, "Host mode active ($hostCode). Starting real-time Firestore SMS and Call listeners...")

                            // 1. SMS Listener
                            launch {
                                var initialLoadComplete = false
                                val knownMessageIds = mutableSetOf<String>()

                                app.smsRepository.observeHostSmsList(hostCode).collect { messages ->
                                    if (!initialLoadComplete) {
                                        messages.forEach { knownMessageIds.add(it.messageId) }
                                        initialLoadComplete = true
                                        Log.d(TAG, "Host listener initialized with ${messages.size} existing messages.")
                                    } else {
                                        val now = System.currentTimeMillis()
                                        for (msg in messages) {
                                            if (knownMessageIds.add(msg.messageId)) {
                                                val isRecent = Math.abs(now - msg.receivedAt) < 15 * 60 * 1000L ||
                                                        (msg.uploadedAt > 0 && Math.abs(now - msg.uploadedAt) < 2 * 60 * 1000L)
                                                if (isRecent && !msg.read) {
                                                    Log.i(TAG, "New unread SMS detected on Host: ${msg.messageId} from ${msg.sender}")
                                                    com.example.util.HostNotificationManager.showSmsNotification(
                                                        context = this@SmsBridgeService,
                                                        sender = msg.sender,
                                                        body = msg.body,
                                                        messageId = msg.messageId,
                                                        hostCode = hostCode
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // 2. Calls Listener
                            launch {
                                var initialCallsLoadComplete = false
                                val knownCallEvents = mutableSetOf<String>()

                                app.callRepository.observeHostCallList(hostCode).collect { calls ->
                                    val now = System.currentTimeMillis()
                                    if (!initialCallsLoadComplete) {
                                        for (call in calls) {
                                            val eventKey = "${call.callId}_${call.callType.name}"
                                            knownCallEvents.add(eventKey)
                                            val isVeryRecent = (call.uploadedAt > 0 && Math.abs(now - call.uploadedAt) < 60_000L) ||
                                                    Math.abs(now - call.timestamp) < 60_000L
                                            if (isVeryRecent && !call.read) {
                                                // Safe with persistent content-fingerprint dedup: notifies once if missed during startup, never repeats
                                                com.example.util.HostNotificationManager.showCallNotification(
                                                    context = this@SmsBridgeService,
                                                    callRecord = call,
                                                    hostCode = hostCode
                                                )
                                            }
                                        }
                                        initialCallsLoadComplete = true
                                        Log.d(TAG, "Host call listener initialized with ${calls.size} existing calls.")
                                    } else {
                                        for (call in calls) {
                                            val eventKey = "${call.callId}_${call.callType.name}"
                                            if (knownCallEvents.add(eventKey)) {
                                                val isRecent = Math.abs(now - call.timestamp) < 15 * 60 * 1000L ||
                                                        (call.uploadedAt > 0 && Math.abs(now - call.uploadedAt) < 2 * 60 * 1000L)
                                                if (isRecent && !call.read) {
                                                    Log.i(TAG, "Call event detected on Host: ${call.callId} (${call.callType}, ${call.phoneNumber})")
                                                    com.example.util.HostNotificationManager.showCallNotification(
                                                        context = this@SmsBridgeService,
                                                        callRecord = call,
                                                        hostCode = hostCode
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (role == com.example.domain.model.UserRole.CLIENT) {
                    updateServiceNotification("SMS & Call Bridge Client Active", "Monitoring incoming SMS and Calls in real time")
                    hostListenerJob?.cancel()
                    hostListenerJob = null
                    cancelClientJobs()
                    app.smsRepository.syncAllPendingMessages()
                    app.callRepository.syncAllPendingCalls()
                    registerCallLogObserver()
                    callForwardingObserverJob = launch {
                        app.preferencesRepository.isCallForwardingEnabledFlow
                            .distinctUntilChanged()
                            .collect { enabled ->
                                if (enabled) {
                                    registerCallLogObserver()
                                }
                            }
                    }
                    // Reactively observe linked Host code changes so heartbeat & link monitor run as soon as paired
                    clientRoleMonitorJob = launch {
                        app.preferencesRepository.linkedUidFlow
                            .map { it?.trim()?.uppercase() ?: "" }
                            .distinctUntilChanged()
                            .collect { linkedHostCode ->
                                val clientUid = app.preferencesRepository.getOrCreateDeviceUid()

                            heartbeatJob?.cancel()
                            heartbeatJob = null
                            clientLinkObserverJob?.cancel()
                            clientLinkObserverJob = null

                            if (clientUid.isNotEmpty() && linkedHostCode.isNotEmpty()) {
                                Log.i(TAG, "Client linked to host: $linkedHostCode. Ensuring heartbeat, P2P recording responder, and link monitor are active.")

                                // 0. Ensure shared P2P Call Recording responder is active (idempotent)
                                app.clientRecordingStreamResponder.start(linkedHostCode, clientUid)

                                // 1. Start 5-minute heartbeat to update lastSeenAt on the link doc
                                heartbeatJob = launch {
                                    while (true) {
                                        try {
                                            app.smsRepository.updateClientLastSeen(linkedHostCode, clientUid)
                                            Log.d(TAG, "Client heartbeat: updated lastSeenAt for $clientUid")
                                        } catch (e: Exception) {
                                            Log.w(TAG, "Heartbeat failed", e)
                                        }
                                        kotlinx.coroutines.delay(5 * 60 * 1000L) // 5 minutes
                                    }
                                }

                                // 2. Real-time link monitor — triggers heads-up alert if Host disconnects this device, or responds to location requests
                                clientLinkObserverJob = launch {
                                    var lastHandledLocationReqTime = app.preferencesRepository.getLastHandledLocationReqAt()
                                    var lastHandledFolderReqTime = app.preferencesRepository.getLastHandledFolderReqAt()
                                    var hasSyncedInitialFolderStatus = false
                                    var hasObservedLinkDoc = false
                                    app.smsRepository.observeClientLink(linkedHostCode, clientUid).collect { doc ->
                                        val isDocDeletedAfterSeen = doc == null && hasObservedLinkDoc
                                        val isExplicitlyInactive = doc != null && (
                                            (doc["active"] as? Boolean ?: true).not() ||
                                                (doc["unlinked"] as? Boolean ?: false)
                                            )

                                        if (doc != null) {
                                            hasObservedLinkDoc = true
                                        }

                                        if (isDocDeletedAfterSeen || isExplicitlyInactive) {
                                            Log.i(TAG, "Client device disconnected by host ($linkedHostCode). Alerting user.")
                                            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                                            val disconnectNotif = NotificationCompat.Builder(this@SmsBridgeService, SmsBridgeFcmService.CHANNEL_ID)
                                                .setSmallIcon(R.drawable.ic_notification)
                                                .setContentTitle("⚠️ Disconnected by Host")
                                                .setContentText("Your device was unlinked by Host ($linkedHostCode). Forwarding paused.")
                                                .setStyle(NotificationCompat.BigTextStyle().bigText("Your device was unlinked by Host ($linkedHostCode). SMS and Call forwarding has been paused."))
                                                .setPriority(NotificationCompat.PRIORITY_HIGH)
                                                .setAutoCancel(true)
                                                .build()
                                            notificationManager?.notify(7771, disconnectNotif)

                                            app.preferencesRepository.clearLinkedDevice()
                                            updateServiceNotification("SMS Bridge: Unlinked", "Disconnected by Host ($linkedHostCode)")
                                            heartbeatJob?.cancel()
                                            heartbeatJob = null
                                            clientLinkObserverJob?.cancel()
                                            clientLinkObserverJob = null
                                            app.clientRecordingStreamResponder.stop()
                                            return@collect
                                        }

                                        if (doc != null) {
                                            // Remote GPS Location Request trigger via Internet / Firestore
                                            val locationReq = (doc["locationRequestedAt"] as? Number)?.toLong() ?: 0L
                                            val isRecentEnough = (System.currentTimeMillis() - locationReq) < 60 * 60 * 1000L
                                            if (locationReq > lastHandledLocationReqTime && isRecentEnough) {
                                                lastHandledLocationReqTime = locationReq
                                                app.preferencesRepository.setLastHandledLocationReqAt(locationReq)
                                                Log.i(TAG, "Remote location request received from Host via Firestore. Acquiring GPS fix...")
                                                launch {
                                                    try {
                                                        val isEnabled = app.preferencesRepository.isRemoteLocationEnabledFlow.firstOrNull() ?: true
                                                        if (isEnabled && com.example.util.LocationUtils.hasLocationPermission(this@SmsBridgeService)) {
                                                            val loc = com.example.util.LocationUtils.getCurrentLocation(this@SmsBridgeService)
                                                            val bat = com.example.util.LocationUtils.getBatteryInfo(this@SmsBridgeService)
                                                            val clientName = "${Build.MANUFACTURER} ${Build.MODEL}"

                                                            if (loc != null) {
                                                                val locData = mapOf(
                                                                    "latitude" to loc.latitude,
                                                                    "longitude" to loc.longitude,
                                                                    "accuracy" to loc.accuracy,
                                                                    "timestamp" to loc.timestamp,
                                                                    "provider" to loc.provider,
                                                                    "mapsUrl" to loc.mapsUrl,
                                                                    "battery" to bat.percentage,
                                                                    "isCharging" to bat.isCharging
                                                                )
                                                                app.smsRepository.updateClientLocation(linkedHostCode, clientUid, locData)

                                                                val formattedBody = com.example.util.LocationUtils.formatLocationSms(loc, bat, clientName, this@SmsBridgeService)
                                                                val msg = com.example.domain.model.SmsMessage(
                                                                    messageId = "loc_${System.currentTimeMillis()}",
                                                                    sender = "📍 Location Responder",
                                                                    body = formattedBody,
                                                                    receivedAt = System.currentTimeMillis(),
                                                                    uploadedAt = System.currentTimeMillis(),
                                                                    clientUid = clientUid,
                                                                    clientDeviceName = clientName,
                                                                    read = false
                                                                )
                                                                app.smsRepository.uploadPendingMessageDirect(linkedHostCode, msg)
                                                                Log.i(TAG, "Uploaded live GPS location to Host ($linkedHostCode)")
                                                            } else {
                                                                Log.w(TAG, "GPS location could not be acquired (disabled or timed out)")
                                                                val formattedBody = com.example.util.LocationUtils.formatLocationSms(null, bat, clientName, this@SmsBridgeService)
                                                                val msg = com.example.domain.model.SmsMessage(
                                                                    messageId = "loc_diag_${System.currentTimeMillis()}",
                                                                    sender = "📍 Location Alert",
                                                                    body = formattedBody,
                                                                    receivedAt = System.currentTimeMillis(),
                                                                    uploadedAt = System.currentTimeMillis(),
                                                                    clientUid = clientUid,
                                                                    clientDeviceName = clientName,
                                                                    read = false
                                                                )
                                                                app.smsRepository.uploadPendingMessageDirect(linkedHostCode, msg)
                                                            }
                                                        }
                                                    } catch (e: Exception) {
                                                        Log.e(TAG, "Error responding to remote location request", e)
                                                    }
                                                }
                                            }

                                            // Sync current recording folder health to Host once on connect
                                            if (!hasSyncedInitialFolderStatus) {
                                                hasSyncedInitialFolderStatus = true
                                                launch {
                                                    try {
                                                        val savedTreeUri = app.preferencesRepository.callRecordingsTreeUriFlow.firstOrNull()
                                                        val summary = com.example.recording.CallRecordingLocator.inspectFolderStatus(this@SmsBridgeService, savedTreeUri)
                                                        val isRestricted = com.example.recording.CallRecordingLocator.isRestrictedAndroidDataUri(savedTreeUri)
                                                        val statusMap = mapOf<String, Any>(
                                                            "path" to com.example.recording.CallRecordingLocator.extractReadableFolderPath(savedTreeUri),
                                                            "isLinked" to summary.isFolderLinked,
                                                            "permissionValid" to summary.permissionValid,
                                                            "isRestricted" to isRestricted,
                                                            "fileCount" to summary.fileCount,
                                                            "error" to (summary.folderError ?: ""),
                                                            "updatedAt" to System.currentTimeMillis()
                                                        )
                                                        app.smsRepository.updateClientRecordingStatus(linkedHostCode, clientUid, statusMap, clearRequest = false)
                                                    } catch (_: Exception) {}
                                                }
                                            }

                                            // Remote Call Recording Folder Request from Host
                                            val folderReqAt = (doc["recordingFolderRequestedAt"] as? Number)?.toLong() ?: 0L
                                            val rawReqPath = (doc["requestedRecordingFolderPath"] as? String).orEmpty()
                                            val safeReqPath = com.example.recording.CallRecordingLocator.sanitizeRelativeFolderPath(rawReqPath)
                                            val isFolderReqFresh = (System.currentTimeMillis() - folderReqAt) < 24 * 60 * 60 * 1000L
                                            if (folderReqAt > lastHandledFolderReqTime && safeReqPath.isNotBlank() && isFolderReqFresh) {
                                                lastHandledFolderReqTime = folderReqAt
                                                app.preferencesRepository.setRequestedRecordingFolder(safeReqPath, folderReqAt)
                                                Log.i(TAG, "Remote recording folder request from Host ($linkedHostCode): $safeReqPath")
                                                val openAppIntent = Intent(this@SmsBridgeService, com.example.MainActivity::class.java).apply {
                                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                                }
                                                val openAppPi = android.app.PendingIntent.getActivity(
                                                    this@SmsBridgeService,
                                                    7782,
                                                    openAppIntent,
                                                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                                                )
                                                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                                                val folderNotif = NotificationCompat.Builder(this@SmsBridgeService, SmsBridgeFcmService.CHANNEL_ID)
                                                    .setSmallIcon(R.drawable.ic_notification)
                                                    .setContentTitle("📁 Host set Call Recordings folder")
                                                    .setContentText("Tap to confirm access to: $safeReqPath")
                                                    .setStyle(
                                                        NotificationCompat.BigTextStyle()
                                                            .bigText("Host requested pulling call recordings from \"$safeReqPath\". Tap here and confirm once to grant Android access.")
                                                    )
                                                    .setContentIntent(openAppPi)
                                                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                                                    .setAutoCancel(true)
                                                    .build()
                                                nm?.notify(7782, folderNotif)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private var callLogObserver: android.database.ContentObserver? = null

    private fun registerCallLogObserver() {
        if (callLogObserver != null) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_CALL_LOG) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return
        }
        try {
            val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
                    super.onChange(selfChange, uri)
                    serviceScope.launch {
                        try {
                            val app = applicationContext as? SmsBridgeApp ?: return@launch
                            val isEnabled = app.preferencesRepository.isCallForwardingEnabledFlow.firstOrNull() ?: true
                            if (isEnabled) {
                                kotlinx.coroutines.delay(1500L) // Wait for system CallLog write completion
                                app.callRepository.syncLatestRecentCalls(limit = 5)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error in CallLogObserver onChange", e)
                        }
                    }
                }
            }
            contentResolver.registerContentObserver(android.provider.CallLog.Calls.CONTENT_URI, true, observer)
            callLogObserver = observer
            Log.i(TAG, "Registered real-time CallLogObserver on Client")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register CallLogObserver", e)
        }
    }

    private fun unregisterCallLogObserver() {
        callLogObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (e: Exception) {
                // Ignore
            }
            callLogObserver = null
        }
    }

    private fun ensureForegroundStarted() {
        val notification = createServiceNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (com.example.util.LocationUtils.hasLocationPermission(this)) {
                fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            try {
                startForeground(NOTIFICATION_ID, notification, fgType)
            } catch (se: Exception) {
                Log.w(TAG, "Location FGS type not permitted in current context; falling back to DATA_SYNC only", se)
                try {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } catch (e2: Exception) {
                    Log.w(TAG, "DATA_SYNC FGS fallback failed; using base startForeground", e2)
                    try {
                        startForeground(NOTIFICATION_ID, notification)
                    } catch (e3: Exception) {
                        Log.e(TAG, "Unable to call startForeground", e3)
                    }
                }
            }
        } else {
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to call startForeground on pre-Q", e)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // CRITICAL: Always call startForeground in onStartCommand as well as onCreate
        // so repeated ContextCompat.startForegroundService() calls never trigger ForegroundServiceDidNotStartInTimeException
        ensureForegroundStarted()

        if (intent?.action == ACTION_STOP_SERVICE) {
            lifecycleState = ServiceLifecycleState.STOPPING
            markRunningState(false)
            roleMonitorJob?.cancel()
            roleMonitorJob = null
            hostListenerJob?.cancel()
            hostListenerJob = null
            cancelClientJobs()

            serviceScope.launch {
                val app = applicationContext as? SmsBridgeApp
                app?.preferencesRepository?.setServiceActive(false)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            } catch (_: Exception) {}
            stopSelf()
            return START_NOT_STICKY
        }

        lifecycleState = ServiceLifecycleState.RUNNING
        markRunningState(true)
        startRoleMonitoringIfNeeded()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "SmsBridgeService onTaskRemoved() triggered (e.g. app cleared from Recents). Arming resurrection alarm...")
        try {
            val restartServiceIntent = Intent(applicationContext, BootReceiver::class.java).apply {
                action = "com.example.action.RESTART_SERVICE"
            }
            val restartPendingIntent = PendingIntent.getBroadcast(
                applicationContext,
                1001,
                restartServiceIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            val triggerTime = SystemClock.elapsedRealtime() + 1500L
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager?.canScheduleExactAlarms() == true) {
                    try {
                        alarmManager.setExactAndAllowWhileIdle(
                            AlarmManager.ELAPSED_REALTIME_WAKEUP,
                            triggerTime,
                            restartPendingIntent
                        )
                    } catch (se: SecurityException) {
                        alarmManager.setAndAllowWhileIdle(
                            AlarmManager.ELAPSED_REALTIME_WAKEUP,
                            triggerTime,
                            restartPendingIntent
                        )
                    }
                } else {
                    alarmManager?.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerTime,
                        restartPendingIntent
                    )
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager?.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerTime,
                    restartPendingIntent
                )
            } else {
                alarmManager?.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerTime,
                    restartPendingIntent
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to schedule resurrection alarm onTaskRemoved", e)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        Log.d(TAG, "SmsBridgeService onDestroy()")
        lifecycleState = ServiceLifecycleState.IDLE
        markRunningState(false)
        roleMonitorJob?.cancel()
        hostListenerJob?.cancel()
        cancelClientJobs()
        unregisterCallLogObserver()
        unregisterNetworkCallback()
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    // ── Network Reconnect Callback ────────────────────────────────────────────

    private fun registerNetworkReconnectCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return

            // Seed initial route state strictly using validated internet capability on the active default network
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            val initialValidated = caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            networkRouteState = if (initialValidated) {
                NetworkRouteState.ONLINE_VALIDATED
            } else {
                NetworkRouteState.OFFLINE_OR_STALLED
            }
            Log.d(TAG, "Default network callback registered. Initial routeState=$networkRouteState")

            fun handleValidatedReconnect() {
                NetworkUtils.markCloudSuccess()
                val wasOfflineOrStalled = networkRouteState != NetworkRouteState.ONLINE_VALIDATED
                networkRouteState = NetworkRouteState.ONLINE_VALIDATED
                if (wasOfflineOrStalled) {
                    Log.i(TAG, "📶 Validated internet restored! Circuit breaker reset — flushing offline SMS + Call queue immediately...")
                    serviceScope.launch {
                        try {
                            val app = applicationContext as? SmsBridgeApp ?: return@launch
                            kotlinx.coroutines.delay(1000L)
                            app.smsRepository.syncAllPendingMessages()
                            val callsFlushed = app.callRepository.syncAllPendingCalls()
                            Log.i(TAG, "Offline queue flush complete — callsFlushed=$callsFlushed")
                        } catch (e: Exception) {
                            Log.e(TAG, "Error flushing offline queue on reconnect", e)
                        }
                    }
                }
            }

            fun handleRouteOffline(reason: String) {
                if (networkRouteState != NetworkRouteState.OFFLINE_OR_STALLED) {
                    networkRouteState = NetworkRouteState.OFFLINE_OR_STALLED
                    NetworkUtils.markCloudFailure()
                    Log.d(TAG, "$reason — tripped fast-failover circuit breaker for instant SMS fallback.")
                }
            }

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val netCaps = cm.getNetworkCapabilities(network)
                    val isValidated = netCaps != null &&
                        netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                        !netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                    if (isValidated) {
                        handleValidatedReconnect()
                    }
                }

                override fun onLost(network: Network) {
                    handleRouteOffline("📵 Default network lost")
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val isValidated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                        !networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                    if (isValidated) {
                        handleValidatedReconnect()
                    } else {
                        handleRouteOffline("⚠️ Default network lost validation/internet")
                    }
                }
            }

            // Use registerDefaultNetworkCallback (API 24+) so losing a secondary/unused network
            // never falsely trips the offline SMS fallback circuit breaker while the primary route works.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(callback)
            } else {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(request, callback)
            }
            connectivityCallback = callback
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register network reconnect callback", e)
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            connectivityCallback?.let { cm?.unregisterNetworkCallback(it) }
            connectivityCallback = null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unregister network callback", e)
        }
    }

    private fun createServiceNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SMS Bridge Active")
            .setContentText("Monitoring incoming SMS and forwarding in real time")
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateServiceNotification(title: String, text: String) {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val updated = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        notificationManager?.notify(NOTIFICATION_ID, updated)
    }
}
