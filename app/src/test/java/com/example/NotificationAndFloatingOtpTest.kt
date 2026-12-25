package com.example

import com.example.data.datastore.UserPreferencesRepository
import com.example.domain.model.CallType
import com.example.util.HostNotificationManager
import com.example.util.NetworkUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationAndFloatingOtpTest {

    private class FakeDedupPersistence : HostNotificationManager.DedupPersistence {
        var backing: MutableMap<String, Long> = LinkedHashMap()
        override fun load(): Map<String, Long> = LinkedHashMap(backing)
        override fun save(entries: Map<String, Long>) {
            backing = LinkedHashMap(entries)
        }
    }

    @Test
    fun smsDedup_blocksDuplicateAcrossFcmFirestoreAndOfflineFallback() {
        var now = 1_000_000L
        val store = FakeDedupPersistence()
        val dedup = HostNotificationManager.NotificationDeduplicator(
            persistence = store,
            clock = { now }
        )

        // 1. FCM arrives first with blank msgId
        assertTrue(
            dedup.shouldNotifySms(
                messageId = "",
                sender = "VM-HDFCBK",
                body = "Your OTP is 482910 for login.",
                otpCode = "482910"
            )
        )

        // 2. Firestore listener arrives 2s later with real document msgId
        now += 2_000L
        assertFalse(
            dedup.shouldNotifySms(
                messageId = "fs_doc_abc123",
                sender = "VM-HDFCBK",
                body = "Your OTP is 482910 for login.",
                otpCode = "482910"
            )
        )

        // 3. Offline cellular [FWD:...] arrives 45s later with totally different msgId + extra whitespace
        now += 45_000L
        assertFalse(
            dedup.shouldNotifySms(
                messageId = "sms_cell_998877",
                sender = "  vm-hdfcbk ",
                body = "Your OTP is 482910  for login.",
                otpCode = "482910"
            )
        )

        // 4. Service restarts with a fresh deduplicator reading from persisted store
        val restartedDedup = HostNotificationManager.NotificationDeduplicator(
            persistence = store,
            clock = { now + 5_000L }
        )
        assertFalse(
            restartedDedup.shouldNotifySms(
                messageId = "fs_doc_abc123",
                sender = "VM-HDFCBK",
                body = "Your OTP is 482910 for login.",
                otpCode = "482910"
            )
        )
    }

    @Test
    fun smsDedup_allowsDistinctOtpFromSameSenderImmediately() {
        var now = 2_000_000L
        val dedup = HostNotificationManager.NotificationDeduplicator(clock = { now })

        assertTrue(
            dedup.shouldNotifySms(
                messageId = "msg_1",
                sender = "HDFCBK",
                body = "Your OTP is 111222.",
                otpCode = "111222"
            )
        )

        now += 3_000L
        assertTrue(
            dedup.shouldNotifySms(
                messageId = "msg_2",
                sender = "HDFCBK",
                body = "Your OTP is 333444.",
                otpCode = "333444"
            )
        )
    }

    @Test
    fun smsDedup_allowsSameSmsAgainAfterContentWindowExpires() {
        var now = 3_000_000L
        val dedup = HostNotificationManager.NotificationDeduplicator(clock = { now })

        assertTrue(
            dedup.shouldNotifySms(
                messageId = "msg_old",
                sender = "ALERT",
                body = "Balance checked",
                otpCode = ""
            )
        )

        // After 10 minutes + 1s, a brand-new message ID with the same text should notify again
        now += HostNotificationManager.SMS_CONTENT_WINDOW_MS + 1_000L
        assertTrue(
            dedup.shouldNotifySms(
                messageId = "msg_new",
                sender = "ALERT",
                body = "Balance checked",
                otpCode = ""
            )
        )
    }

    @Test
    fun callDedup_blocksDuplicateSourcesButAllowsRingingToMissedUpdateWithSameNotifId() {
        var now = 5_000_000L
        val store = FakeDedupPersistence()
        val dedup = HostNotificationManager.NotificationDeduplicator(
            persistence = store,
            clock = { now }
        )

        // 1. Incoming RINGING call notifies
        assertTrue(
            dedup.shouldNotifyCall(
                callId = "ring_1",
                phoneNumber = "+91 98765 43210",
                callType = CallType.RINGING
            )
        )

        // 2. Same call transitions to MISSED -> MUST notify (updates the existing notification card)
        now += 10_000L
        assertTrue(
            dedup.shouldNotifyCall(
                callId = "call_log_1",
                phoneNumber = "09876543210",
                callType = CallType.MISSED
            )
        )

        // 3. Duplicate MISSED event from offline [CALL ALERT] SMS 20s later -> MUST be suppressed
        now += 20_000L
        assertFalse(
            dedup.shouldNotifyCall(
                callId = "cell_call_999",
                phoneNumber = "9876543210",
                callType = CallType.MISSED
            )
        )

        // 4. Both RINGING and MISSED share the exact same stable notification ID so only 1 card appears
        val ringingId = HostNotificationManager.computeStableCallNotifId("ring_1", "+91 98765 43210")
        val missedId = HostNotificationManager.computeStableCallNotifId("call_log_1", "09876543210")
        assertEquals(ringingId, missedId)

        // 5. A different caller gets a different notification ID
        val otherCallerId = HostNotificationManager.computeStableCallNotifId("call_log_2", "+91 99999 11111")
        assertNotEquals(missedId, otherCallerId)
    }

    @Test
    fun networkCircuitState_transitionsBetweenClosedAndOpen() {
        NetworkUtils.markCloudSuccess()
        assertEquals(NetworkUtils.CloudCircuitState.CLOSED, NetworkUtils.getCircuitState())

        NetworkUtils.markCloudFailure()
        assertEquals(NetworkUtils.CloudCircuitState.OPEN, NetworkUtils.getCircuitState())

        // After 16 seconds it automatically reports CLOSED
        assertEquals(
            NetworkUtils.CloudCircuitState.CLOSED,
            NetworkUtils.getCircuitState(nowMs = System.currentTimeMillis() + 16_000L)
        )

        NetworkUtils.markCloudSuccess()
        assertEquals(NetworkUtils.CloudCircuitState.CLOSED, NetworkUtils.getCircuitState())
    }

    @Test
    fun floatingOtpDurationBounds_defaultIs15Seconds() {
        assertEquals(15, UserPreferencesRepository.DEFAULT_FLOATING_OTP_DURATION_SECONDS)
        assertEquals(5, UserPreferencesRepository.MIN_FLOATING_OTP_DURATION_SECONDS)
        assertEquals(60, UserPreferencesRepository.MAX_FLOATING_OTP_DURATION_SECONDS)
    }
}
