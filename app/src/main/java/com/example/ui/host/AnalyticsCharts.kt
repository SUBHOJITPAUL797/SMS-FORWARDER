package com.example.ui.host

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.analytics.AnalyticsBucket
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.CyanTertiary
import com.example.ui.theme.EmeraldBright
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlin.math.ceil

@Composable
internal fun StackedVolumeBarChart(
    buckets: List<AnalyticsBucket>,
    selectedIndex: Int?,
    onSelectIndex: (Int?) -> Unit,
    modifier: Modifier = Modifier
) {
    var revealed by remember(buckets) { mutableStateOf(false) }
    LaunchedEffect(buckets) { revealed = true }
    val progress by animateFloatAsState(
        targetValue = if (revealed) 1f else 0f,
        animationSpec = tween(durationMillis = 650, easing = FastOutSlowInEasing),
        label = "volume_bars_progress"
    )

    val maxRaw = remember(buckets) { buckets.maxOfOrNull { it.totalCount } ?: 0 }
    val yMax = remember(maxRaw) {
        when {
            maxRaw <= 4 -> 4
            maxRaw <= 10 -> ceil(maxRaw / 2.0).toInt() * 2
            else -> ceil(maxRaw / 5.0).toInt() * 5
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(190.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            // Y-axis scale labels
            Column(
                modifier = Modifier
                    .width(28.dp)
                    .height(170.dp)
                    .padding(bottom = 4.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End
            ) {
                Text(text = yMax.toString(), fontSize = 10.sp, color = TextMuted)
                Text(text = (yMax / 2).toString(), fontSize = 10.sp, color = TextMuted)
                Text(text = "0", fontSize = 10.sp, color = TextMuted)
            }

            Spacer(modifier = Modifier.width(8.dp))

            Canvas(
                modifier = Modifier
                    .weight(1f)
                    .height(170.dp)
                    .pointerInput(buckets) {
                        detectTapGestures { offset ->
                            if (buckets.isEmpty()) return@detectTapGestures
                            val slotWidth = size.width / buckets.size.toFloat()
                            val tapped = (offset.x / slotWidth).toInt().coerceIn(0, buckets.lastIndex)
                            onSelectIndex(if (selectedIndex == tapped) null else tapped)
                        }
                    }
            ) {
                val count = buckets.size
                if (count == 0) return@Canvas

                val chartH = size.height - 6.dp.toPx()
                val slotW = size.width / count.toFloat()
                val barW = (slotW * 0.56f).coerceIn(8.dp.toPx(), 28.dp.toPx())
                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)

                // Horizontal reference gridlines
                listOf(0f, 0.5f, 1f).forEach { frac ->
                    val y = chartH * frac
                    drawLine(
                        color = ObsidianBorder.copy(alpha = if (frac == 1f) 0.9f else 0.45f),
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = if (frac == 1f) null else dashEffect
                    )
                }

                // Stacked bars
                buckets.forEachIndexed { idx, bucket ->
                    val centerX = idx * slotW + slotW / 2f
                    val left = centerX - barW / 2f
                    val isSelected = selectedIndex == idx

                    // Subtle column highlight on selection
                    if (isSelected) {
                        drawRoundRect(
                            color = EmeraldPrimary.copy(alpha = 0.14f),
                            topLeft = Offset(idx * slotW + 2.dp.toPx(), 0f),
                            size = Size((slotW - 4.dp.toPx()).coerceAtLeast(1f), chartH),
                            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                        )
                    }

                    var currentTopY = chartH
                    val segments = listOf(
                        bucket.cloudCount to EmeraldPrimary,
                        bucket.cellularFallbackCount to AmberWarning,
                        bucket.pendingOrFailedCount to CrimsonError
                    )
                    val totalBarPx = ((bucket.totalCount.toFloat() / yMax.toFloat()) * chartH * progress)
                        .coerceAtMost(chartH)

                    if (bucket.totalCount == 0) {
                        // Minimal baseline pill for visual rhythm
                        drawRoundRect(
                            color = ObsidianBorder.copy(alpha = 0.45f),
                            topLeft = Offset(left, chartH - 2.dp.toPx()),
                            size = Size(barW, 2.dp.toPx()),
                            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                        )
                    } else {
                        segments.forEach { (segValue, color) ->
                            if (segValue <= 0) return@forEach
                            val segH = (segValue.toFloat() / bucket.totalCount.toFloat()) * totalBarPx
                            if (segH < 0.75.dp.toPx()) return@forEach
                            val clampedH = segH.coerceAtMost(currentTopY)
                            currentTopY -= clampedH
                            drawRoundRect(
                                color = if (selectedIndex != null && !isSelected) color.copy(alpha = 0.42f) else color,
                                topLeft = Offset(left, currentTopY),
                                size = Size(barW, clampedH),
                                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                            )
                        }
                    }
                }
            }
        }

        // X-axis tick labels aligned dead-center directly beneath each bar column
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 36.dp)
        ) {
            val step = when {
                buckets.size <= 7 -> 1
                buckets.size <= 10 -> 2
                else -> 3
            }
            buckets.forEachIndexed { idx, bucket ->
                val showLabel = idx == 0 || idx == buckets.lastIndex || idx % step == 0
                Text(
                    text = if (showLabel) bucket.label else "",
                    fontSize = 9.5.sp,
                    color = if (selectedIndex == idx) EmeraldBright else TextMuted,
                    fontWeight = if (selectedIndex == idx) FontWeight.Bold else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Visible,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Legend row
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ChartLegendDot(color = EmeraldPrimary, label = "Cloud")
            ChartLegendDot(color = AmberWarning, label = "SMS Fallback")
            ChartLegendDot(color = CrimsonError, label = "Pending/Failed")
        }
    }
}

@Composable
internal fun SuccessRateTrendChart(
    buckets: List<AnalyticsBucket>,
    selectedIndex: Int?,
    onSelectIndex: (Int?) -> Unit,
    modifier: Modifier = Modifier
) {
    var revealed by remember(buckets) { mutableStateOf(false) }
    LaunchedEffect(buckets) { revealed = true }
    val progress by animateFloatAsState(
        targetValue = if (revealed) 1f else 0f,
        animationSpec = tween(durationMillis = 700, easing = FastOutSlowInEasing),
        label = "success_trend_progress"
    )

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(165.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .width(34.dp)
                    .height(150.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End
            ) {
                Text("100%", fontSize = 10.sp, color = TextMuted)
                Text("50%", fontSize = 10.sp, color = TextMuted)
                Text("0%", fontSize = 10.sp, color = TextMuted)
            }

            Spacer(modifier = Modifier.width(8.dp))

            Canvas(
                modifier = Modifier
                    .weight(1f)
                    .height(150.dp)
                    .pointerInput(buckets) {
                        detectTapGestures { offset ->
                            if (buckets.isEmpty()) return@detectTapGestures
                            val denom = (buckets.size - 1).coerceAtLeast(1)
                            val slotW = size.width / denom.toFloat()
                            val tapped = ((offset.x + slotW / 2f) / slotW).toInt().coerceIn(0, buckets.lastIndex)
                            onSelectIndex(if (selectedIndex == tapped) null else tapped)
                        }
                    }
            ) {
                val count = buckets.size
                if (count == 0) return@Canvas

                val padV = 8.dp.toPx()
                val usableH = (size.height - padV * 2).coerceAtLeast(1f)
                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)

                // Horizontal percentage reference lines
                listOf(0f, 0.5f, 1f).forEach { frac ->
                    val y = padV + usableH * frac
                    drawLine(
                        color = ObsidianBorder.copy(alpha = if (frac == 1f) 0.85f else 0.45f),
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = if (frac == 1f) null else dashEffect
                    )
                }

                val dataPoints = buckets.mapIndexedNotNull { idx, bucket ->
                    val pct = bucket.successRatePercent ?: return@mapIndexedNotNull null
                    val x = if (count == 1) size.width / 2f else (idx.toFloat() / (count - 1).toFloat()) * size.width
                    val targetY = padV + usableH * (1f - (pct / 100f).coerceIn(0f, 1f))
                    val animatedY = (padV + usableH) - ((padV + usableH) - targetY) * progress
                    Triple(idx, Offset(x, animatedY), pct)
                }

                if (dataPoints.isEmpty()) return@Canvas

                // Build smooth cubic bezier line path & area fill
                val linePath = Path()
                val areaPath = Path()
                dataPoints.forEachIndexed { i, (_, pt, _) ->
                    if (i == 0) {
                        linePath.moveTo(pt.x, pt.y)
                        areaPath.moveTo(pt.x, padV + usableH)
                        areaPath.lineTo(pt.x, pt.y)
                    } else {
                        val prev = dataPoints[i - 1].second
                        val ctrlX = (prev.x + pt.x) / 2f
                        linePath.cubicTo(ctrlX, prev.y, ctrlX, pt.y, pt.x, pt.y)
                        areaPath.cubicTo(ctrlX, prev.y, ctrlX, pt.y, pt.x, pt.y)
                    }
                }
                val lastPt = dataPoints.last().second
                areaPath.lineTo(lastPt.x, padV + usableH)
                areaPath.close()

                if (dataPoints.size >= 2) {
                    drawPath(
                        path = areaPath,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                EmeraldBright.copy(alpha = 0.28f),
                                CyanTertiary.copy(alpha = 0.06f),
                                Color.Transparent
                            ),
                            startY = padV,
                            endY = padV + usableH
                        )
                    )
                    drawPath(
                        path = linePath,
                        brush = Brush.horizontalGradient(listOf(CyanTertiary, EmeraldBright)),
                        style = Stroke(
                            width = 2.8.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )
                }

                // Draw glowing node dots
                dataPoints.forEach { (bucketIdx, pt, _) ->
                    val isSelected = selectedIndex == bucketIdx
                    if (isSelected) {
                        drawLine(
                            color = EmeraldBright.copy(alpha = 0.45f),
                            start = Offset(pt.x, padV),
                            end = Offset(pt.x, padV + usableH),
                            strokeWidth = 1.2.dp.toPx(),
                            pathEffect = dashEffect
                        )
                        drawCircle(
                            color = EmeraldBright.copy(alpha = 0.28f),
                            radius = 10.dp.toPx(),
                            center = pt
                        )
                    }
                    drawCircle(
                        color = ObsidianElevated,
                        radius = if (isSelected) 5.5.dp.toPx() else 4.dp.toPx(),
                        center = pt
                    )
                    drawCircle(
                        color = if (isSelected) EmeraldBright else CyanTertiary,
                        radius = if (isSelected) 3.5.dp.toPx() else 2.5.dp.toPx(),
                        center = pt
                    )
                }
            }
        }

        // Sparse X-axis labels
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 42.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            val first = buckets.firstOrNull()?.label.orEmpty()
            val mid = buckets.getOrNull(buckets.size / 2)?.label.orEmpty()
            val last = buckets.lastOrNull()?.label.orEmpty()
            Text(first, fontSize = 10.sp, color = TextMuted)
            if (buckets.size >= 3) Text(mid, fontSize = 10.sp, color = TextMuted)
            if (buckets.size >= 2) Text(last, fontSize = 10.sp, color = TextMuted)
        }
    }
}

internal data class DonutSlice(
    val label: String,
    val value: Int,
    val color: Color
)

@Composable
internal fun DonutRingChartCard(
    title: String,
    centerLabel: String,
    centerSublabel: String,
    slices: List<DonutSlice>,
    modifier: Modifier = Modifier
) {
    val total = remember(slices) { slices.sumOf { it.value } }
    var revealed by remember(slices) { mutableStateOf(false) }
    LaunchedEffect(slices) { revealed = true }
    val sweepScale by animateFloatAsState(
        targetValue = if (revealed) 1f else 0f,
        animationSpec = tween(durationMillis = 700, easing = FastOutSlowInEasing),
        label = "donut_sweep"
    )

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = ObsidianElevated,
        border = BorderStroke(1.dp, ObsidianBorder),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier.size(86.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val strokeW = 11.dp.toPx()
                        val inset = strokeW / 2f
                        val arcSize = Size(size.width - strokeW, size.height - strokeW)
                        if (total <= 0) {
                            drawArc(
                                color = ObsidianBorder,
                                startAngle = 0f,
                                sweepAngle = 360f,
                                useCenter = false,
                                topLeft = Offset(inset, inset),
                                size = arcSize,
                                style = Stroke(width = strokeW, cap = StrokeCap.Round)
                            )
                        } else {
                            var startAngle = -90f
                            val nonZeroCount = slices.count { it.value > 0 }
                            val baseGap = if (nonZeroCount > 1) 4f else 0f
                            slices.forEach { slice ->
                                if (slice.value <= 0) return@forEach
                                val rawSweep = (slice.value.toFloat() / total.toFloat()) * 360f * sweepScale
                                val sliceGap = if (rawSweep > baseGap + 2f) baseGap else 0f
                                val drawSweep = (rawSweep - sliceGap).coerceAtLeast(0.5f)
                                drawArc(
                                    color = slice.color,
                                    startAngle = startAngle + sliceGap / 2f,
                                    sweepAngle = drawSweep,
                                    useCenter = false,
                                    topLeft = Offset(inset, inset),
                                    size = arcSize,
                                    style = Stroke(width = strokeW, cap = StrokeCap.Butt)
                                )
                                startAngle += rawSweep
                            }
                        }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = centerLabel,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = TextPrimary
                        )
                        Text(
                            text = centerSublabel,
                            fontSize = 9.5.sp,
                            color = TextMuted
                        )
                    }
                }

                Column(
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    slices.forEach { slice ->
                        val pct = if (total > 0) (slice.value * 100) / total else 0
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
                                        .size(8.dp)
                                        .background(slice.color, CircleShape)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = slice.label,
                                    fontSize = 11.5.sp,
                                    color = TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "${slice.value} ($pct%)",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChartLegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(color, RoundedCornerShape(3.dp))
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(text = label, fontSize = 11.sp, color = TextSecondary)
    }
}
