package com.example

import com.example.analytics.AnalyticsTimeRange
import com.example.analytics.SmsAnalyticsEngine
import com.example.data.local.QueueStatus
import com.example.data.local.SmsQueueEntity
import com.example.domain.model.CallRecord
import com.example.domain.model.CallType
import com.example.domain.model.SmsMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsAnalyticsEngineTest {

    @Test
    fun computeFromHostMessages_emptyListReturnsCleanZeroSnapshot() {
        val snap = SmsAnalyticsEngine.computeFromHostMessages(
            messages = emptyList(),
            calls = emptyList(),
            range = AnalyticsTimeRange.DAYS_7,
            nowMs = 1_700_000_000_000L
        )
        assertEquals(0, snap.totalSms)
        assertEquals(0, snap.successfulSms)
        assertEquals(0f, snap.successRatePercent, 0.001f)
        assertNull(snap.avgLatencyMs)
        assertEquals(7, snap.buckets.size)
    }

    @Test
    fun computeFromHostMessages_classifiesCloudVsFallbackOtpAndLatency() {
        val now = 1_700_000_000_000L
        val messages = listOf(
            SmsMessage(
                messageId = "m1",
                sender = "VM-HDFCBK",
                body = "Your OTP is 482910 for login.",
                receivedAt = now - 3_600_000L,
                uploadedAt = now - 3_600_000L + 1_200L,
                clientUid = "dev_1",
                clientDeviceName = "Samsung S24"
            ),
            SmsMessage(
                messageId = "m2",
                sender = "VM-HDFCBK",
                body = "Debited INR 500 from account.",
                receivedAt = now - 2_000_000L,
                uploadedAt = now - 2_000_000L + 800L,
                clientUid = "dev_1",
                clientDeviceName = "Samsung S24"
            ),
            SmsMessage(
                messageId = "m3",
                sender = "AD-ICICIB",
                body = "Your verification code is 776655",
                receivedAt = now - 1_000_000L,
                uploadedAt = now - 900_000L,
                clientUid = "cellular_fallback",
                clientDeviceName = "Offline Cellular (+919876543210)"
            ),
            // Outside 24h window — MUST be ignored for HOURS_24
            SmsMessage(
                messageId = "m_old",
                sender = "OLD",
                body = "Old message",
                receivedAt = now - 48L * 3_600_000L,
                uploadedAt = now - 48L * 3_600_000L + 500L,
                clientUid = "dev_1",
                clientDeviceName = "Samsung S24"
            )
        )
        val calls = listOf(
            CallRecord(callId = "c1", phoneNumber = "9876543210", callType = CallType.MISSED, timestamp = now - 1_500_000L)
        )

        val snap = SmsAnalyticsEngine.computeFromHostMessages(
            messages = messages,
            calls = calls,
            range = AnalyticsTimeRange.HOURS_24,
            nowMs = now
        )

        assertEquals(3, snap.totalSms)
        assertEquals(3, snap.successfulSms)
        assertEquals(2, snap.cloudDeliveredCount)
        assertEquals(1, snap.cellularFallbackCount)
        assertEquals(0, snap.pendingOrFailedCount)
        assertEquals(2, snap.otpCount)
        assertEquals(1, snap.normalCount)
        assertEquals(100f, snap.successRatePercent, 0.01f)
        assertNotNull(snap.avgLatencyMs)
        assertEquals(1_000L, snap.avgLatencyMs) // (1200 + 800) / 2
        assertEquals(1, snap.totalCallsInRange)
        assertEquals("VM-HDFCBK", snap.topSenders.first().sender)
        assertEquals(2, snap.topSenders.first().count)
        assertEquals(1, snap.topSenders.first().otpCount)
        assertEquals(2, snap.deviceBreakdown.size)
        assertTrue(snap.peakBucketCount >= 1)
    }

    @Test
    fun computeFromClientQueue_calculatesPartialSuccessRateAccurately() {
        val now = 1_700_000_000_000L
        val items = listOf(
            SmsQueueEntity(messageId = "q1", sender = "A", body = "Hi", receivedAt = now - 1_000L, status = QueueStatus.UPLOADED.name),
            SmsQueueEntity(messageId = "q2", sender = "B", body = "Yo", receivedAt = now - 2_000L, status = QueueStatus.UPLOADED.name),
            SmsQueueEntity(messageId = "q3", sender = "C", body = "Ping", receivedAt = now - 3_000L, status = QueueStatus.UPLOADED.name),
            SmsQueueEntity(messageId = "q4", sender = "D", body = "Stuck", receivedAt = now - 4_000L, status = QueueStatus.FAILED.name)
        )

        val snap = SmsAnalyticsEngine.computeFromClientQueue(items, AnalyticsTimeRange.HOURS_24, nowMs = now)
        assertEquals(4, snap.totalSms)
        assertEquals(3, snap.successfulSms)
        assertEquals(1, snap.pendingOrFailedCount)
        assertEquals(75f, snap.successRatePercent, 0.01f)
    }

    @Test
    fun computeFromHostMessages_ignoresExtremeClockSkewLatency() {
        val now = 1_700_000_000_000L
        val messages = listOf(
            SmsMessage(
                messageId = "skew",
                sender = "TEST",
                body = "Skewed upload time",
                receivedAt = now - 60_000L,
                uploadedAt = now + 3_600_000L, // > 10m outlier
                clientUid = "dev_1",
                clientDeviceName = "Pixel"
            )
        )
        val snap = SmsAnalyticsEngine.computeFromHostMessages(messages, emptyList(), AnalyticsTimeRange.HOURS_24, nowMs = now)
        assertNull(snap.avgLatencyMs)
    }
}
