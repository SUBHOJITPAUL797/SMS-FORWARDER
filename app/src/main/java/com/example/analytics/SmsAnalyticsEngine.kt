package com.example.analytics

import com.example.data.local.QueueStatus
import com.example.data.local.SmsQueueEntity
import com.example.domain.model.CallRecord
import com.example.domain.model.SmsMessage
import com.example.util.OtpExtractor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AnalyticsTimeRange(
    val label: String,
    val description: String,
    val bucketCount: Int,
    val bucketMillis: Long
) {
    HOURS_24("24H", "Last 24 hours", 12, 2L * 60L * 60L * 1000L),
    DAYS_7("7D", "Last 7 days", 7, 24L * 60L * 60L * 1000L),
    DAYS_30("30D", "Last 30 days", 10, 3L * 24L * 60L * 60L * 1000L);

    val totalWindowMillis: Long
        get() = bucketCount * bucketMillis
}

enum class DeliveryChannel {
    CLOUD_DIRECT,
    CELLULAR_FALLBACK,
    PENDING_OR_FAILED
}

data class AnalyticsSample(
    val timestampMs: Long,
    val sender: String,
    val body: String,
    val deviceName: String,
    val channel: DeliveryChannel,
    val latencyMs: Long?
)

data class AnalyticsBucket(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val label: String,
    val fullLabel: String,
    val cloudCount: Int,
    val cellularFallbackCount: Int,
    val pendingOrFailedCount: Int,
    val otpCount: Int
) {
    val totalCount: Int get() = cloudCount + cellularFallbackCount + pendingOrFailedCount
    val successCount: Int get() = cloudCount + cellularFallbackCount
    val successRatePercent: Float?
        get() = if (totalCount > 0) (successCount * 100f) / totalCount else null
}

data class SenderStat(
    val sender: String,
    val count: Int,
    val otpCount: Int,
    val shareFraction: Float
)

data class DeviceStat(
    val deviceName: String,
    val count: Int,
    val shareFraction: Float
)

data class SmsAnalyticsSnapshot(
    val range: AnalyticsTimeRange,
    val totalSms: Int,
    val successfulSms: Int,
    val cloudDeliveredCount: Int,
    val cellularFallbackCount: Int,
    val pendingOrFailedCount: Int,
    val otpCount: Int,
    val normalCount: Int,
    val successRatePercent: Float,
    val cloudSharePercent: Float,
    val avgLatencyMs: Long?,
    val totalCallsInRange: Int,
    val buckets: List<AnalyticsBucket>,
    val topSenders: List<SenderStat>,
    val deviceBreakdown: List<DeviceStat>,
    val peakBucketLabel: String,
    val peakBucketCount: Int
) {
    companion object {
        fun empty(range: AnalyticsTimeRange): SmsAnalyticsSnapshot = SmsAnalyticsSnapshot(
            range = range,
            totalSms = 0,
            successfulSms = 0,
            cloudDeliveredCount = 0,
            cellularFallbackCount = 0,
            pendingOrFailedCount = 0,
            otpCount = 0,
            normalCount = 0,
            successRatePercent = 0f,
            cloudSharePercent = 0f,
            avgLatencyMs = null,
            totalCallsInRange = 0,
            buckets = emptyList(),
            topSenders = emptyList(),
            deviceBreakdown = emptyList(),
            peakBucketLabel = "—",
            peakBucketCount = 0
        )
    }
}

object SmsAnalyticsEngine {

    private const val MAX_REASONABLE_LATENCY_MS = 10L * 60L * 1000L // Ignore stale clock-skew outliers > 10m

    fun computeFromHostMessages(
        messages: List<SmsMessage>,
        calls: List<CallRecord>,
        range: AnalyticsTimeRange,
        nowMs: Long = System.currentTimeMillis()
    ): SmsAnalyticsSnapshot {
        val windowStartMs = nowMs - range.totalWindowMillis
        val samples = messages.mapNotNull { msg ->
            if (msg.receivedAt < windowStartMs || msg.receivedAt > nowMs + 60_000L) return@mapNotNull null
            val isFallback = msg.clientUid.equals("cellular_fallback", ignoreCase = true) ||
                msg.clientDeviceName.startsWith("Offline Cellular", ignoreCase = true)
            val channel = if (isFallback) DeliveryChannel.CELLULAR_FALLBACK else DeliveryChannel.CLOUD_DIRECT
            val latency = if (!isFallback && msg.uploadedAt > msg.receivedAt) {
                val delta = msg.uploadedAt - msg.receivedAt
                if (delta <= MAX_REASONABLE_LATENCY_MS) delta else null
            } else {
                null
            }
            AnalyticsSample(
                timestampMs = msg.receivedAt.coerceAtMost(nowMs),
                sender = msg.sender.trim().ifBlank { "Unknown" },
                body = msg.body,
                deviceName = msg.clientDeviceName.trim().ifBlank {
                    if (isFallback) "Offline Cellular" else "Client Device"
                },
                channel = channel,
                latencyMs = latency
            )
        }
        val callsInRange = calls.count { it.timestamp in windowStartMs..(nowMs + 60_000L) }
        return compute(samples, callsInRange, range, nowMs)
    }

    fun computeFromClientQueue(
        queueItems: List<SmsQueueEntity>,
        range: AnalyticsTimeRange,
        nowMs: Long = System.currentTimeMillis()
    ): SmsAnalyticsSnapshot {
        val windowStartMs = nowMs - range.totalWindowMillis
        val samples = queueItems.mapNotNull { item ->
            if (item.receivedAt < windowStartMs || item.receivedAt > nowMs + 60_000L) return@mapNotNull null
            val channel = when (item.status) {
                QueueStatus.UPLOADED.name -> DeliveryChannel.CLOUD_DIRECT
                else -> DeliveryChannel.PENDING_OR_FAILED
            }
            AnalyticsSample(
                timestampMs = item.receivedAt.coerceAtMost(nowMs),
                sender = item.sender.trim().ifBlank { "Unknown" },
                body = item.body,
                deviceName = "This Device",
                channel = channel,
                latencyMs = null
            )
        }
        return compute(samples, totalCallsInRange = 0, range = range, nowMs = nowMs)
    }

    internal fun compute(
        samples: List<AnalyticsSample>,
        totalCallsInRange: Int,
        range: AnalyticsTimeRange,
        nowMs: Long
    ): SmsAnalyticsSnapshot {
        val windowStartMs = nowMs - range.totalWindowMillis

        val cloudArr = IntArray(range.bucketCount)
        val fallbackArr = IntArray(range.bucketCount)
        val pendingArr = IntArray(range.bucketCount)
        val otpArr = IntArray(range.bucketCount)

        var cloudTotal = 0
        var fallbackTotal = 0
        var pendingTotal = 0
        var otpTotal = 0
        var latencySum = 0L
        var latencyCount = 0

        val senderCounts = mutableMapOf<String, Pair<Int, Int>>() // total, otp
        val deviceCounts = mutableMapOf<String, Int>()

        for (sample in samples) {
            val offset = (sample.timestampMs - windowStartMs).coerceIn(0L, range.totalWindowMillis - 1L)
            val bucketIndex = (offset / range.bucketMillis).toInt().coerceIn(0, range.bucketCount - 1)
            val isOtp = runCatching { OtpExtractor.extractOtp(sample.body).isOtp }.getOrDefault(false)

            when (sample.channel) {
                DeliveryChannel.CLOUD_DIRECT -> {
                    cloudArr[bucketIndex]++
                    cloudTotal++
                }
                DeliveryChannel.CELLULAR_FALLBACK -> {
                    fallbackArr[bucketIndex]++
                    fallbackTotal++
                }
                DeliveryChannel.PENDING_OR_FAILED -> {
                    pendingArr[bucketIndex]++
                    pendingTotal++
                }
            }

            if (isOtp) {
                otpArr[bucketIndex]++
                otpTotal++
            }

            sample.latencyMs?.let {
                latencySum += it
                latencyCount++
            }

            val prevSender = senderCounts[sample.sender] ?: (0 to 0)
            senderCounts[sample.sender] = (prevSender.first + 1) to (prevSender.second + if (isOtp) 1 else 0)
            deviceCounts[sample.deviceName] = (deviceCounts[sample.deviceName] ?: 0) + 1
        }

        val shortFmt = when (range) {
            AnalyticsTimeRange.HOURS_24 -> SimpleDateFormat("ha", Locale.getDefault())
            AnalyticsTimeRange.DAYS_7 -> SimpleDateFormat("EEE", Locale.getDefault())
            AnalyticsTimeRange.DAYS_30 -> SimpleDateFormat("d MMM", Locale.getDefault())
        }
        val fullFmt = when (range) {
            AnalyticsTimeRange.HOURS_24 -> SimpleDateFormat("h:mm a", Locale.getDefault())
            AnalyticsTimeRange.DAYS_7 -> SimpleDateFormat("EEE, d MMM", Locale.getDefault())
            AnalyticsTimeRange.DAYS_30 -> SimpleDateFormat("d MMM", Locale.getDefault())
        }

        val buckets = (0 until range.bucketCount).map { idx ->
            val start = windowStartMs + idx * range.bucketMillis
            val end = start + range.bucketMillis
            val fullLabel = when (range) {
                AnalyticsTimeRange.HOURS_24 -> "${fullFmt.format(Date(start))} – ${fullFmt.format(Date(end))}"
                AnalyticsTimeRange.DAYS_7 -> fullFmt.format(Date(end - 1_000L))
                AnalyticsTimeRange.DAYS_30 -> "${fullFmt.format(Date(start))} – ${fullFmt.format(Date(end - 1_000L))}"
            }
            AnalyticsBucket(
                index = idx,
                startMs = start,
                endMs = end,
                label = shortFmt.format(Date(end - 1_000L)),
                fullLabel = fullLabel,
                cloudCount = cloudArr[idx],
                cellularFallbackCount = fallbackArr[idx],
                pendingOrFailedCount = pendingArr[idx],
                otpCount = otpArr[idx]
            )
        }

        val totalSms = cloudTotal + fallbackTotal + pendingTotal
        val successfulSms = cloudTotal + fallbackTotal
        val successRate = if (totalSms > 0) (successfulSms * 100f) / totalSms else 0f
        val cloudShare = if (totalSms > 0) (cloudTotal * 100f) / totalSms else 0f
        val avgLatency = if (latencyCount > 0) latencySum / latencyCount else null

        val topSenders = senderCounts.entries
            .sortedByDescending { it.value.first }
            .take(5)
            .map { (sender, pair) ->
                SenderStat(
                    sender = sender,
                    count = pair.first,
                    otpCount = pair.second,
                    shareFraction = if (totalSms > 0) pair.first.toFloat() / totalSms else 0f
                )
            }

        val deviceBreakdown = deviceCounts.entries
            .sortedByDescending { it.value }
            .take(5)
            .map { (device, count) ->
                DeviceStat(
                    deviceName = device,
                    count = count,
                    shareFraction = if (totalSms > 0) count.toFloat() / totalSms else 0f
                )
            }

        val peakBucket = buckets.maxByOrNull { it.totalCount }
        val peakCount = peakBucket?.totalCount ?: 0
        val peakLabel = if (peakCount > 0) peakBucket?.label ?: "—" else "—"

        return SmsAnalyticsSnapshot(
            range = range,
            totalSms = totalSms,
            successfulSms = successfulSms,
            cloudDeliveredCount = cloudTotal,
            cellularFallbackCount = fallbackTotal,
            pendingOrFailedCount = pendingTotal,
            otpCount = otpTotal,
            normalCount = (totalSms - otpTotal).coerceAtLeast(0),
            successRatePercent = successRate,
            cloudSharePercent = cloudShare,
            avgLatencyMs = avgLatency,
            totalCallsInRange = totalCallsInRange,
            buckets = buckets,
            topSenders = topSenders,
            deviceBreakdown = deviceBreakdown,
            peakBucketLabel = peakLabel,
            peakBucketCount = peakCount
        )
    }
}
