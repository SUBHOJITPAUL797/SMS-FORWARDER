package com.example.util

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.SmsBridgeApp
import com.example.domain.model.CallRecord
import com.example.domain.model.CallType
import com.example.receiver.NotificationActionReceiver
import com.example.service.SmsBridgeFcmService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object HostNotificationManager {

    private const val TAG = "HostNotificationManager"
    private const val DEDUP_PREFS_NAME = "host_notif_dedup_prefs"
    private const val DEDUP_PREFS_KEY = "entries_json"

    internal const val EXACT_ID_WINDOW_MS = 24 * 60 * 60 * 1000L // 24 hours
    internal const val SMS_CONTENT_WINDOW_MS = 10 * 60 * 1000L   // 10 minutes
    internal const val CALL_CONTENT_WINDOW_MS = 90_000L          // 90 seconds sliding window
    internal const val MAX_DEDUP_ENTRIES = 250

    internal interface DedupPersistence {
        fun load(): Map<String, Long>
        fun save(entries: Map<String, Long>)
    }

    internal class NotificationDeduplicator(
        private val persistence: DedupPersistence? = null,
        private val clock: () -> Long = { System.currentTimeMillis() }
    ) {
        private val lock = Any()
        private var loaded = false
        private val entries = LinkedHashMap<String, Long>(64, 0.75f, true)

        private fun ensureLoadedLocked() {
            if (loaded) return
            loaded = true
            persistence?.let { store ->
                runCatching {
                    entries.putAll(store.load())
                }
            }
        }

        private fun pruneAndPersistLocked(now: Long) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val ttl = when {
                    entry.key.startsWith("id|") -> EXACT_ID_WINDOW_MS
                    entry.key.startsWith("sms_fp|") -> SMS_CONTENT_WINDOW_MS
                    entry.key.startsWith("call_fp|") -> CALL_CONTENT_WINDOW_MS
                    else -> SMS_CONTENT_WINDOW_MS
                }
                if (now - entry.value >= ttl) {
                    iterator.remove()
                }
            }
            while (entries.size > MAX_DEDUP_ENTRIES) {
                val eldest = entries.entries.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                } else {
                    break
                }
            }
            persistence?.let { store ->
                val snapshot = LinkedHashMap(entries)
                runCatching { store.save(snapshot) }
            }
        }

        fun shouldNotifySms(
            messageId: String,
            sender: String,
            body: String,
            otpCode: String = ""
        ): Boolean {
            val now = clock()
            val trimmedId = messageId.trim()
            val idKey = if (trimmedId.isNotEmpty()) "id|sms|$trimmedId" else null
            val contentKey = buildSmsContentKey(sender, body, otpCode)

            synchronized(lock) {
                ensureLoadedLocked()
                val idSeen = idKey?.let { entries[it] }
                if (idSeen != null && (now - idSeen) < EXACT_ID_WINDOW_MS) {
                    return false
                }
                val contentSeen = entries[contentKey]
                if (contentSeen != null && (now - contentSeen) < SMS_CONTENT_WINDOW_MS) {
                    // Record the alternate messageId too so future retries/restarts skip immediately
                    if (idKey != null) {
                        entries[idKey] = now
                        pruneAndPersistLocked(now)
                    }
                    return false
                }
                if (idKey != null) entries[idKey] = now
                entries[contentKey] = now
                pruneAndPersistLocked(now)
                return true
            }
        }

        fun shouldNotifyCall(
            callId: String,
            phoneNumber: String,
            callType: CallType
        ): Boolean {
            val now = clock()
            val trimmedId = callId.trim()
            val idKey = if (trimmedId.isNotEmpty()) "id|call|$trimmedId|${callType.name}" else null
            val contentKey = buildCallContentKey(phoneNumber, callType)

            synchronized(lock) {
                ensureLoadedLocked()
                val idSeen = idKey?.let { entries[it] }
                if (idSeen != null && (now - idSeen) < EXACT_ID_WINDOW_MS) {
                    return false
                }
                val contentSeen = entries[contentKey]
                if (contentSeen != null && (now - contentSeen) < CALL_CONTENT_WINDOW_MS) {
                    if (idKey != null) {
                        entries[idKey] = now
                        pruneAndPersistLocked(now)
                    }
                    return false
                }
                if (idKey != null) entries[idKey] = now
                entries[contentKey] = now
                pruneAndPersistLocked(now)
                return true
            }
        }

        fun clear() {
            synchronized(lock) {
                entries.clear()
                loaded = true
                persistence?.let { runCatching { it.save(emptyMap()) } }
            }
        }
    }

    private class SharedPrefsDedupPersistence(context: Context) : DedupPersistence {
        private val prefs = context.applicationContext.getSharedPreferences(DEDUP_PREFS_NAME, Context.MODE_PRIVATE)

        override fun load(): Map<String, Long> {
            val raw = prefs.getString(DEDUP_PREFS_KEY, null) ?: return emptyMap()
            val result = LinkedHashMap<String, Long>()
            runCatching {
                val json = JSONObject(raw)
                val keys = json.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val ts = json.optLong(key, 0L)
                    if (ts > 0L) {
                        result[key] = ts
                    }
                }
            }
            return result
        }

        override fun save(entries: Map<String, Long>) {
            runCatching {
                val json = JSONObject()
                entries.forEach { (k, v) -> json.put(k, v) }
                prefs.edit().putString(DEDUP_PREFS_KEY, json.toString()).apply()
            }
        }
    }

    @Volatile
    private var sharedDeduplicator: NotificationDeduplicator? = null

    private fun getDeduplicator(context: Context): NotificationDeduplicator {
        sharedDeduplicator?.let { return it }
        return synchronized(this) {
            sharedDeduplicator ?: NotificationDeduplicator(
                persistence = SharedPrefsDedupPersistence(context)
            ).also { sharedDeduplicator = it }
        }
    }

    internal fun normalizeSender(sender: String): String {
        val trimmed = sender.trim().lowercase(Locale.US)
        val digitsOnly = trimmed.filter { it.isDigit() }
        // If sender looks like a phone number, normalize to last 10 digits to match "+91..." and "0..." forms
        return if (digitsOnly.length >= 7 && trimmed.all { it.isDigit() || it in "+- ()" }) {
            digitsOnly.takeLast(10)
        } else {
            trimmed.replace(Regex("\\s+"), " ")
        }
    }

    internal fun normalizeBody(body: String): String {
        return body.trim()
            .replace(Regex("\\s+"), " ")
            .lowercase(Locale.US)
    }

    internal fun normalizeCallerDigits(phoneNumber: String): String {
        val digits = phoneNumber.filter { it.isDigit() }
        return if (digits.length >= 7) {
            digits.takeLast(8)
        } else {
            phoneNumber.trim().lowercase(Locale.US).ifBlank { "unknown" }
        }
    }

    internal fun buildSmsContentKey(sender: String, body: String, otpCode: String = ""): String {
        val normSender = normalizeSender(sender)
        val normBody = normalizeBody(body)
        val otpPart = if (otpCode.isNotBlank()) "|otp=${otpCode.trim()}" else ""
        return "sms_fp|$normSender|${normBody.hashCode()}$otpPart"
    }

    internal fun buildCallContentKey(phoneNumber: String, callType: CallType): String {
        return "call_fp|${normalizeCallerDigits(phoneNumber)}|${callType.name}"
    }

    internal fun computeStableSmsNotifId(sender: String, body: String, otpCode: String = ""): Int {
        val stableKey = buildSmsContentKey(sender, body, otpCode)
        return (stableKey.hashCode() and 0x3FFFFFFF) + 10_000
    }

    internal fun computeStableCallNotifId(callId: String, phoneNumber: String): Int {
        val callerKey = normalizeCallerDigits(phoneNumber)
        val baseKey = if (callerKey != "unknown") "call_notif|$callerKey" else "call_notif|id|$callId"
        return (baseKey.hashCode() and 0x3FFFFFFF) + 20_000
    }

    fun showSmsNotification(
        context: Context,
        sender: String,
        body: String,
        messageId: String,
        hostCode: String? = null
    ) {
        val cleanSender = sender.ifBlank { "SMS Bridge" }
        val cleanBody = body.ifBlank { "New SMS received." }
        val otpResult = OtpExtractor.extractOtp(cleanBody)

        // Persistent + content-based deduplication prevents duplicates across FCM, Firestore,
        // offline [FWD:...] cellular SMS, and service restarts — while letting distinct OTPs through.
        val shouldShow = getDeduplicator(context).shouldNotifySms(
            messageId = messageId,
            sender = cleanSender,
            body = cleanBody,
            otpCode = if (otpResult.isOtp) otpResult.otp else ""
        )
        if (!shouldShow) {
            runCatching {
                Log.d(TAG, "Duplicate SMS notification suppressed: id=$messageId, sender=$cleanSender")
            }
            return
        }

        val cleanMsgId = messageId.ifBlank { "${normalizeSender(cleanSender)}_${System.currentTimeMillis()}" }
        val notifId = computeStableSmsNotifId(
            sender = cleanSender,
            body = cleanBody,
            otpCode = if (otpResult.isOtp) otpResult.otp else ""
        )
        val timeString = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())

        val title = if (otpResult.isOtp) {
            "OTP from $cleanSender"
        } else {
            "📩 $cleanSender"
        }

        // Optional Truecaller-style Floating OTP Overlay Window with user-configured duration
        if (otpResult.isOtp) {
            try {
                val app = context.applicationContext as? SmsBridgeApp
                val prefs = app?.preferencesRepository ?: SmsBridgeApp.instance.preferencesRepository
                CoroutineScope(Dispatchers.IO).launch {
                    val isFloatingEnabled = prefs.isFloatingOtpEnabledFlow.firstOrNull() ?: false
                    val durationSeconds = prefs.floatingOtpDurationSecondsFlow.firstOrNull()
                        ?: FloatingOtpManager.DEFAULT_DURATION_SECONDS
                    if (isFloatingEnabled && FloatingOtpManager.canDrawOverlays(context)) {
                        FloatingOtpManager.showFloatingOtp(
                            context = context,
                            sender = cleanSender,
                            otp = otpResult.otp,
                            formattedOtp = otpResult.formattedOtp,
                            timeString = timeString,
                            durationSeconds = durationSeconds
                        )
                    }
                }
            } catch (e: Exception) {
                runCatching { Log.e(TAG, "Failed to launch floating OTP overlay", e) }
            }
        }

        // 1. Content PendingIntent (tapping opens Host screen in MainActivity)
        val contentIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("extra_msg_id", cleanMsgId)
            putExtra("extra_open_host", true)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 2. Action PendingIntents
        val copyOtpPendingIntent = if (otpResult.isOtp) {
            val copyIntent = Intent(context, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_COPY_OTP
                putExtra(NotificationActionReceiver.EXTRA_OTP, otpResult.otp)
                putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
            }
            PendingIntent.getBroadcast(
                context,
                notifId + 1,
                copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else null

        val copySmsIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_COPY_SMS
            putExtra(NotificationActionReceiver.EXTRA_BODY, cleanBody)
            putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val copySmsPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 2,
            copySmsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val markReadIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_MARK_READ
            putExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID, cleanMsgId)
            putExtra(NotificationActionReceiver.EXTRA_HOST_CODE, hostCode)
            putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val markReadPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 3,
            markReadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dismissIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_DISMISS
            putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val dismissPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 4,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 3. Build RemoteViews Layouts
        val packageName = context.packageName
        val remoteCollapsed: RemoteViews
        val remoteExpanded: RemoteViews

        if (otpResult.isOtp) {
            remoteCollapsed = RemoteViews(packageName, R.layout.notification_otp_collapsed).apply {
                setTextViewText(R.id.notif_title, title)
                setTextViewText(R.id.notif_time, timeString)
                setTextViewText(R.id.notif_otp_text, otpResult.formattedOtp)
                setTextViewText(R.id.notif_preview_text, cleanBody)
                copyOtpPendingIntent?.let {
                    setOnClickPendingIntent(R.id.btn_copy_otp, it)
                }
            }

            remoteExpanded = RemoteViews(packageName, R.layout.notification_otp_expanded).apply {
                setTextViewText(R.id.notif_title, title)
                setTextViewText(R.id.notif_time, timeString)
                setTextViewText(R.id.notif_otp_text, otpResult.formattedOtp)
                setTextViewText(R.id.notif_full_body, cleanBody)
                copyOtpPendingIntent?.let {
                    setOnClickPendingIntent(R.id.btn_copy_otp, it)
                }
            }
        } else {
            remoteCollapsed = RemoteViews(packageName, R.layout.notification_normal_collapsed).apply {
                setTextViewText(R.id.notif_title, title)
                setTextViewText(R.id.notif_time, timeString)
                setTextViewText(R.id.notif_body, cleanBody)
            }

            remoteExpanded = RemoteViews(packageName, R.layout.notification_normal_expanded).apply {
                setTextViewText(R.id.notif_title, title)
                setTextViewText(R.id.notif_time, timeString)
                setTextViewText(R.id.notif_full_body, cleanBody)
            }
        }

        // 4. Build Notification with Custom Views and Standard Actions
        val defaultSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        val notificationBuilder = NotificationCompat.Builder(context, SmsBridgeFcmService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(if (otpResult.isOtp) "OTP: ${otpResult.otp}" else cleanBody)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(remoteCollapsed)
            .setCustomBigContentView(remoteExpanded)
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSound(defaultSoundUri)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        if (otpResult.isOtp && copyOtpPendingIntent != null) {
            notificationBuilder.addAction(R.drawable.ic_copy, "Copy OTP", copyOtpPendingIntent)
        } else {
            notificationBuilder.addAction(R.drawable.ic_copy, "Copy SMS", copySmsPendingIntent)
        }
        notificationBuilder.addAction(R.drawable.ic_check, "Mark as read", markReadPendingIntent)
        notificationBuilder.addAction(R.drawable.ic_close, "Dismiss", dismissPendingIntent)

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        notificationManager.notify(notifId, notificationBuilder.build())
        runCatching {
            Log.d(TAG, "Notification displayed: id=$notifId, sender=$cleanSender, isOtp=${otpResult.isOtp}")
        }
    }

    /**
     * Displays a rich call forward notification (Ringing, Missed, Received, Outgoing) on the Host device.
     */
    fun showCallNotification(
        context: Context,
        callRecord: CallRecord,
        hostCode: String? = null
    ) {
        val callerName = callRecord.getDisplayName()
        val phoneNumber = callRecord.phoneNumber
        val callType = callRecord.callType
        val durationStr = callRecord.formattedDuration()
        val cleanCallId = callRecord.callId.ifBlank { "${normalizeCallerDigits(phoneNumber)}_${callRecord.timestamp}" }

        // Persistent + sliding-window caller fingerprint prevents duplicates across
        // PhoneCallReceiver, CallLogObserver, offline [CALL ALERT] SMS, and Firestore listeners.
        val shouldShow = getDeduplicator(context).shouldNotifyCall(
            callId = cleanCallId,
            phoneNumber = phoneNumber,
            callType = callType
        )
        if (!shouldShow) {
            runCatching {
                Log.d(TAG, "Duplicate call notification suppressed: id=$cleanCallId, number=$phoneNumber, type=$callType")
            }
            return
        }

        // Stable caller-based notification ID ensures RINGING smoothly updates in-place to MISSED/INCOMING
        val notifId = computeStableCallNotifId(cleanCallId, phoneNumber)
        val timeString = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(callRecord.timestamp))
        val hasContactName = callRecord.contactName.isNotBlank() && !callRecord.contactName.equals(phoneNumber, ignoreCase = true)

        val typeEmoji = when (callType) {
            CallType.RINGING -> "📞 Incoming Call (Ringing...)"
            CallType.MISSED -> "📵 Missed Call"
            CallType.INCOMING -> "📞 Received Call"
            CallType.OUTGOING -> "📲 Outgoing Call"
            CallType.REJECTED -> "🚫 Declined Call"
        }

        val title = if (hasContactName) {
            "$typeEmoji: ${callRecord.contactName}"
        } else {
            "$typeEmoji: $phoneNumber"
        }

        val contentText = if (hasContactName) {
            "$phoneNumber · $durationStr · $timeString"
        } else {
            "$durationStr · $timeString"
        }

        val bigText = buildString {
            if (hasContactName) {
                append("👤 Contact: ${callRecord.contactName}\n")
            }
            append("📞 Phone: $phoneNumber\n")
            append("⏱ Duration: $durationStr\n")
            append("🕒 Time: $timeString\n")
            val dev = callRecord.clientDeviceName.ifBlank { "Client Phone" }
            append("📱 Device: $dev (SIM ${callRecord.simSlot})")
        }

        val contentIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("extra_call_id", cleanCallId)
            putExtra("extra_open_host", true)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dialIntent = Intent(Intent.ACTION_DIAL).apply {
            data = android.net.Uri.parse("tel:$phoneNumber")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val dialPendingIntent = PendingIntent.getActivity(
            context,
            notifId + 1,
            dialIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val copyIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_COPY_CALL_NUMBER
            putExtra(NotificationActionReceiver.EXTRA_PHONE_NUMBER, phoneNumber)
            putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val copyPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 2,
            copyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val markReadIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_MARK_CALL_READ
            putExtra(NotificationActionReceiver.EXTRA_CALL_ID, cleanCallId)
            putExtra(NotificationActionReceiver.EXTRA_HOST_CODE, hostCode)
            putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val markReadPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 3,
            markReadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val defaultSoundUri = if (callType == CallType.RINGING) {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        } else {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        }
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        val builder = NotificationCompat.Builder(context, "call_forward_alerts")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(title)
                    .setSummaryText(if (callRecord.clientDeviceName.isNotBlank()) callRecord.clientDeviceName else "Forwarded Call")
                    .bigText(bigText)
            )
            .setColor(if (callType == CallType.RINGING) 0xFF2563EB.toInt() else 0xFF0284C7.toInt())
            .setPriority(if (callType == CallType.RINGING) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setOnlyAlertOnce(callType != CallType.RINGING)
            .setSound(defaultSoundUri)
            .setContentIntent(contentPendingIntent)
            .addAction(R.drawable.ic_notification, "Call Back", dialPendingIntent)
            .addAction(R.drawable.ic_copy, "Copy Number", copyPendingIntent)
            .addAction(R.drawable.ic_check, "Mark Read", markReadPendingIntent)

        notificationManager.notify(notifId, builder.build())
        runCatching {
            Log.d(TAG, "Call notification displayed: id=$notifId, caller=$callerName, type=$callType")
        }
    }
}
