package com.example.ui.host

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.analytics.AnalyticsBucket
import com.example.analytics.AnalyticsTimeRange
import com.example.analytics.DeviceStat
import com.example.analytics.SenderStat
import com.example.analytics.SmsAnalyticsSnapshot
import com.example.ui.theme.AmberSurface
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.CrimsonSurface
import com.example.ui.theme.CyanSurface
import com.example.ui.theme.CyanTertiary
import com.example.ui.theme.EmeraldBright
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.EmeraldSurface
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.ObsidianElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import java.util.Locale

@Composable
fun HostAnalyticsTab(
    snapshot: SmsAnalyticsSnapshot,
    selectedRange: AnalyticsTimeRange,
    onSelectRange: (AnalyticsTimeRange) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedVolumeIdx by remember(selectedRange, snapshot.totalSms) { mutableStateOf<Int?>(null) }
    var selectedTrendIdx by remember(selectedRange, snapshot.totalSms) { mutableStateOf<Int?>(null) }

    val selectedVolumeBucket = selectedVolumeIdx?.let { snapshot.buckets.getOrNull(it) }
    val selectedTrendBucket = selectedTrendIdx?.let { snapshot.buckets.getOrNull(it) }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val isWide = maxWidth >= 680.dp

        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 880.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 12.dp)
                .testTag("sms_analytics_screen"),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header row + Refresh
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "SMS Analytics",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = TextPrimary
                    )
                    Text(
                        text = "${selectedRange.description} · Live delivery metrics",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                }
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("analytics_refresh_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Refresh analytics",
                        tint = EmeraldBright
                    )
                }
            }

            // Time range selector chips (24 Hours / 7 Days / 30 Days)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AnalyticsTimeRange.entries.forEach { range ->
                    val selected = range == selectedRange
                    val chipText = when (range) {
                        AnalyticsTimeRange.HOURS_24 -> "24 Hours"
                        AnalyticsTimeRange.DAYS_7 -> "7 Days"
                        AnalyticsTimeRange.DAYS_30 -> "30 Days"
                    }
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectRange(range) },
                        label = {
                            Text(
                                text = chipText,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Medium,
                                maxLines = 1,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = EmeraldSurface,
                            selectedLabelColor = EmeraldBright,
                            containerColor = ObsidianCard,
                            labelColor = TextSecondary
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = selected,
                            borderColor = ObsidianBorder,
                            selectedBorderColor = EmeraldPrimary
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("analytics_range_${range.label.lowercase()}")
                    )
                }
            }

            // 2x2 KPI Bento Grid
            val successColor = when {
                snapshot.totalSms == 0 -> TextSecondary
                snapshot.successRatePercent >= 95f -> EmeraldBright
                snapshot.successRatePercent >= 80f -> AmberWarning
                else -> CrimsonError
            }
            val successBg = when {
                snapshot.totalSms == 0 -> ObsidianElevated
                snapshot.successRatePercent >= 95f -> EmeraldSurface
                snapshot.successRatePercent >= 80f -> AmberSurface
                else -> CrimsonSurface
            }
            val latencyText = snapshot.avgLatencyMs?.let { formatLatency(it) } ?: "—"
            val successText = if (snapshot.totalSms > 0) {
                String.format(Locale.US, "%.1f%%", snapshot.successRatePercent)
            } else "—"
            val cloudText = if (snapshot.totalSms > 0) {
                String.format(Locale.US, "%.0f%%", snapshot.cloudSharePercent)
            } else "—"

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AnalyticsKpiCard(
                    title = "Forwarded SMS",
                    value = snapshot.totalSms.toString(),
                    subtitle = "${snapshot.otpCount} OTPs · ${snapshot.totalCallsInRange} Calls",
                    icon = Icons.Default.Sms,
                    accent = EmeraldBright,
                    badgeBg = EmeraldSurface,
                    modifier = Modifier.weight(1f)
                )
                AnalyticsKpiCard(
                    title = "Success Rate",
                    value = successText,
                    subtitle = "${snapshot.successfulSms} of ${snapshot.totalSms} delivered",
                    icon = Icons.Default.CheckCircle,
                    accent = successColor,
                    badgeBg = successBg,
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AnalyticsKpiCard(
                    title = "Cloud Direct",
                    value = cloudText,
                    subtitle = "${snapshot.cellularFallbackCount} via SMS fallback",
                    icon = Icons.Default.CloudDone,
                    accent = CyanTertiary,
                    badgeBg = CyanSurface,
                    modifier = Modifier.weight(1f)
                )
                AnalyticsKpiCard(
                    title = "Avg Sync Speed",
                    value = latencyText,
                    subtitle = if (snapshot.peakBucketCount > 0) {
                        "Peak: ${snapshot.peakBucketCount} (${snapshot.peakBucketLabel})"
                    } else {
                        "No peak yet"
                    },
                    icon = Icons.Default.Speed,
                    accent = AmberWarning,
                    badgeBg = AmberSurface,
                    modifier = Modifier.weight(1f)
                )
            }

            if (snapshot.totalSms == 0) {
                EmptyAnalyticsCard(range = selectedRange)
            } else {
                // Chart 1: Stacked Volume Bar Chart
                AnalyticsSectionCard(
                    title = "Forwarded SMS Volume",
                    subtitle = "Tap any bar to inspect delivery breakdown"
                ) {
                    StackedVolumeBarChart(
                        buckets = snapshot.buckets,
                        selectedIndex = selectedVolumeIdx,
                        onSelectIndex = { selectedVolumeIdx = it }
                    )
                    AnimatedVisibility(
                        visible = selectedVolumeBucket != null,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        selectedVolumeBucket?.let { bucket ->
                            Spacer(modifier = Modifier.height(10.dp))
                            BucketTooltipCard(bucket = bucket)
                        }
                    }
                }

                // Chart 2: Success Rate Over Time Line/Area Chart
                AnalyticsSectionCard(
                    title = "Success Rate Trend",
                    subtitle = "Percentage of SMS delivered via Cloud or SMS Fallback"
                ) {
                    SuccessRateTrendChart(
                        buckets = snapshot.buckets,
                        selectedIndex = selectedTrendIdx,
                        onSelectIndex = { selectedTrendIdx = it }
                    )
                    AnimatedVisibility(
                        visible = selectedTrendBucket != null,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        selectedTrendBucket?.let { bucket ->
                            Spacer(modifier = Modifier.height(10.dp))
                            BucketTooltipCard(bucket = bucket)
                        }
                    }
                }

                // Chart 3: Dual Donut Breakdown Cards (responsive side-by-side on wide screens)
                val channelDonut: @Composable (Modifier) -> Unit = { mod ->
                    DonutRingChartCard(
                        title = "Delivery Channels",
                        centerLabel = successText,
                        centerSublabel = "Success",
                        slices = listOf(
                            DonutSlice("Cloud", snapshot.cloudDeliveredCount, EmeraldPrimary),
                            DonutSlice("Fallback", snapshot.cellularFallbackCount, AmberWarning),
                            DonutSlice("Pending", snapshot.pendingOrFailedCount, CrimsonError)
                        ),
                        modifier = mod
                    )
                }
                val typeDonut: @Composable (Modifier) -> Unit = { mod ->
                    DonutRingChartCard(
                        title = "Message Types",
                        centerLabel = snapshot.totalSms.toString(),
                        centerSublabel = "Total",
                        slices = listOf(
                            DonutSlice("OTP Codes", snapshot.otpCount, CyanTertiary),
                            DonutSlice("Regular", snapshot.normalCount, EmeraldBright)
                        ),
                        modifier = mod
                    )
                }

                if (isWide) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        channelDonut(Modifier.weight(1f))
                        typeDonut(Modifier.weight(1f))
                    }
                } else {
                    channelDonut(Modifier.fillMaxWidth())
                    typeDonut(Modifier.fillMaxWidth())
                }

                // Top Senders Leaderboard
                if (snapshot.topSenders.isNotEmpty()) {
                    AnalyticsSectionCard(
                        title = "Top Senders",
                        subtitle = "Most active SMS senders in ${selectedRange.description.lowercase()}"
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            snapshot.topSenders.forEachIndexed { idx, stat ->
                                SenderStatRow(rank = idx + 1, stat = stat)
                            }
                        }
                    }
                }

                // Connected Device Share
                if (snapshot.deviceBreakdown.isNotEmpty()) {
                    AnalyticsSectionCard(
                        title = "Device Activity",
                        subtitle = "Forwarded SMS share per linked device or channel"
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            snapshot.deviceBreakdown.forEach { dev ->
                                DeviceStatRow(stat = dev)
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun AnalyticsKpiCard(
    title: String,
    value: String,
    subtitle: String,
    icon: ImageVector,
    accent: Color,
    badgeBg: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = ObsidianCard,
        border = BorderStroke(1.dp, ObsidianBorder),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .background(badgeBg, RoundedCornerShape(9.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = value,
                fontSize = 23.sp,
                fontWeight = FontWeight.ExtraBold,
                color = accent,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                fontSize = 11.sp,
                color = TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun AnalyticsSectionCard(
    title: String,
    subtitle: String,
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = ObsidianCard,
        border = BorderStroke(1.dp, ObsidianBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.ExtraBold,
                color = TextPrimary
            )
            Text(
                text = subtitle,
                fontSize = 11.5.sp,
                color = TextSecondary
            )
            Spacer(modifier = Modifier.height(14.dp))
            content()
        }
    }
}

@Composable
private fun BucketTooltipCard(bucket: AnalyticsBucket) {
    val rateStr = bucket.successRatePercent?.let {
        String.format(Locale.US, "%.1f%%", it)
    } ?: "No data"

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = ObsidianElevated,
        border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = bucket.fullLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
                val details = buildString {
                    append("Cloud ${bucket.cloudCount} · Fallback ${bucket.cellularFallbackCount}")
                    if (bucket.pendingOrFailedCount > 0) {
                        append(" · Failed ${bucket.pendingOrFailedCount}")
                    }
                    append(" · OTP ${bucket.otpCount}")
                }
                Text(
                    text = details,
                    fontSize = 11.sp,
                    color = TextSecondary
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = rateStr,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = if ((bucket.successRatePercent ?: 0f) >= 95f) EmeraldBright else AmberWarning
                )
                Text(
                    text = "${bucket.totalCount} total",
                    fontSize = 10.5.sp,
                    color = TextMuted
                )
            }
        }
    }
}

@Composable
private fun SenderStatRow(rank: Int, stat: SenderStat) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .background(if (rank == 1) EmeraldSurface else ObsidianElevated, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = rank.toString(),
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = if (rank == 1) EmeraldBright else TextSecondary
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stat.sender,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (stat.otpCount > 0) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = CyanSurface
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Bolt,
                                contentDescription = null,
                                tint = CyanTertiary,
                                modifier = Modifier.size(10.dp)
                            )
                            Text(
                                text = "${stat.otpCount}",
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = CyanTertiary
                            )
                        }
                    }
                }
            }
            Text(
                text = "${stat.count} (${(stat.shareFraction * 100).toInt()}%)",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                color = TextSecondary
            )
        }
        LinearProgressIndicator(
            progress = { stat.shareFraction.coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
            color = if (rank == 1) EmeraldPrimary else CyanTertiary,
            trackColor = ObsidianElevated,
            strokeCap = StrokeCap.Round
        )
    }
}

@Composable
private fun DeviceStatRow(stat: DeviceStat) {
    val isFallback = stat.deviceName.startsWith("Offline Cellular", ignoreCase = true)
    val accent = if (isFallback) AmberWarning else EmeraldBright
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = if (isFallback) Icons.Default.Call else Icons.Default.Devices,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stat.deviceName,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = "${stat.count} SMS · ${(stat.shareFraction * 100).toInt()}%",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                color = TextSecondary
            )
        }
        LinearProgressIndicator(
            progress = { stat.shareFraction.coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
            color = accent,
            trackColor = ObsidianElevated,
            strokeCap = StrokeCap.Round
        )
    }
}

@Composable
private fun EmptyAnalyticsCard(range: AnalyticsTimeRange) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = ObsidianCard,
        border = BorderStroke(1.dp, ObsidianBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 34.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(ObsidianElevated, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.BarChart,
                    contentDescription = null,
                    tint = TextMuted,
                    modifier = Modifier.size(28.dp)
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "No SMS Data in ${range.description}",
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Charts, delivery success rates, and sender insights appear automatically as forwarded SMS arrive.",
                fontSize = 12.5.sp,
                color = TextSecondary,
                textAlign = TextAlign.Center
            )
        }
    }
}

private fun formatLatency(ms: Long): String {
    return when {
        ms < 1_000L -> "${ms}ms"
        ms < 60_000L -> String.format(Locale.US, "%.1fs", ms / 1_000f)
        else -> String.format(Locale.US, "%.1fm", ms / 60_000f)
    }
}
