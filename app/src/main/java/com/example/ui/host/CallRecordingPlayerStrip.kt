package com.example.ui.host

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.domain.model.CallRecord
import com.example.recording.RecordingPlaybackPhase
import com.example.recording.RecordingStreamUiState
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.CrimsonSurface
import com.example.ui.theme.CyanSurface
import com.example.ui.theme.CyanTertiary
import com.example.ui.theme.EmeraldBright
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.EmeraldSurface
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

/**
 * Inline Spotify-style adaptive P2P call recording player rendered directly below a Call Record card.
 * Streams audio directly from the Client phone in progressive chunks via WebRTC DataChannel
 * with zero database audio storage.
 */
@Composable
fun CallRecordingPlayerStrip(
    call: CallRecord,
    streamState: RecordingStreamUiState,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onStop: () -> Unit,
    onConfigureClientFolder: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val isActiveForThisCall = streamState.activeCallId == call.callId &&
        streamState.phase != RecordingPlaybackPhase.IDLE

    AnimatedContent(
        targetState = isActiveForThisCall,
        label = "p2p_recording_strip",
        modifier = modifier.fillMaxWidth()
    ) { expanded ->
        if (!expanded) {
            CollapsedRecordingStrip(
                call = call,
                onTogglePlay = onTogglePlay
            )
        } else {
            ExpandedRecordingPlayer(
                call = call,
                streamState = streamState,
                onTogglePlay = onTogglePlay,
                onSeek = onSeek,
                onStop = onStop,
                onConfigureClientFolder = onConfigureClientFolder
            )
        }
    }
}

@Composable
private fun CollapsedRecordingStrip(
    call: CallRecord,
    onTogglePlay: () -> Unit
) {
    val accent = if (call.hasRecording) EmeraldPrimary else CyanTertiary
    val accentBright = if (call.hasRecording) EmeraldBright else CyanTertiary
    val accentSurface = if (call.hasRecording) EmeraldSurface else CyanSurface
    val durationHint = when {
        call.recordingDurationMs > 0L -> formatAudioMs(call.recordingDurationMs)
        call.durationSeconds > 0 -> call.formattedDuration()
        else -> null
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = ObsidianSurface,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.32f)),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onTogglePlay)
            .testTag("p2p_play_recording_${call.callId}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .background(accentSurface, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = "Play P2P Call Recording",
                        tint = accentBright,
                        modifier = Modifier.size(19.dp)
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = buildString {
                            append(if (call.hasRecording) "Listen P2P Recording" else "Stream Recording P2P")
                            if (!durationHint.isNullOrBlank()) {
                                append(" • ")
                                append(durationHint)
                            }
                        },
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (call.hasRecording && call.recordingFileName.isNotBlank()) {
                            "Adaptive chunks • ${call.recordingFileName}"
                        } else {
                            "Adaptive chunked stream • Zero DB storage"
                        },
                        fontSize = 10.5.sp,
                        color = TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = accentSurface
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = null,
                        tint = accentBright,
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (call.hasRecording) "P2P Ready" else "P2P",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = accentBright
                    )
                }
            }
        }
    }
}

@Composable
private fun ExpandedRecordingPlayer(
    call: CallRecord,
    streamState: RecordingStreamUiState,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onStop: () -> Unit,
    onConfigureClientFolder: (() -> Unit)? = null
) {
    val isError = streamState.phase == RecordingPlaybackPhase.ERROR
    val isBusy = streamState.phase == RecordingPlaybackPhase.CONNECTING ||
        streamState.phase == RecordingPlaybackPhase.BUFFERING
    val isPlaying = streamState.phase == RecordingPlaybackPhase.PLAYING

    val borderColor = when (streamState.phase) {
        RecordingPlaybackPhase.PLAYING -> EmeraldPrimary.copy(alpha = 0.7f)
        RecordingPlaybackPhase.CONNECTING, RecordingPlaybackPhase.BUFFERING -> CyanTertiary.copy(alpha = 0.65f)
        RecordingPlaybackPhase.ERROR -> CrimsonError.copy(alpha = 0.7f)
        else -> ObsidianBorder
    }

    val containerBg = if (isError) CrimsonSurface.copy(alpha = 0.5f) else ObsidianSurface

    var isScrubbing by remember(call.callId) { mutableStateOf(false) }
    var scrubFraction by remember(call.callId) { mutableFloatStateOf(0f) }

    val animatedBuffered by animateFloatAsState(
        targetValue = streamState.bufferedFraction,
        animationSpec = tween(durationMillis = 220),
        label = "buffered_fraction"
    )
    val displayedProgress = if (isScrubbing) scrubFraction else streamState.playbackFraction
    val durationMs = streamState.durationMs.coerceAtLeast(call.durationSeconds * 1000L)
    val displayedPosMs = if (isScrubbing) {
        (scrubFraction * durationMs.toFloat()).toLong()
    } else {
        streamState.positionMs
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = containerBg,
        border = BorderStroke(1.2.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Play / Pause / Retry / Loading button (48dp touch target)
                IconButton(
                    onClick = onTogglePlay,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("p2p_toggle_playback_${call.callId}")
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .background(
                                color = when {
                                    isError -> CrimsonError
                                    isPlaying -> EmeraldPrimary
                                    else -> CyanTertiary
                                },
                                shape = CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        when {
                            isBusy -> {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.2.dp,
                                    color = ObsidianBg
                                )
                            }
                            isPlaying -> {
                                Icon(
                                    imageVector = Icons.Default.Pause,
                                    contentDescription = "Pause Recording",
                                    tint = ObsidianBg,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            isError -> {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "Retry P2P Stream",
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            else -> {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = "Resume Recording",
                                    tint = ObsidianBg,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.width(6.dp))

                Column(modifier = Modifier.weight(1f)) {
                    val headline = when (streamState.phase) {
                        RecordingPlaybackPhase.CONNECTING -> "Opening P2P stream..."
                        RecordingPlaybackPhase.BUFFERING -> "Buffering adaptive chunks..."
                        RecordingPlaybackPhase.PLAYING -> "Streaming P2P Live"
                        RecordingPlaybackPhase.PAUSED -> "Paused • P2P Ready"
                        RecordingPlaybackPhase.COMPLETED -> "Playback Complete"
                        RecordingPlaybackPhase.ERROR -> "P2P Recording Unavailable"
                        RecordingPlaybackPhase.IDLE -> ""
                    }
                    Text(
                        text = headline,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = if (isError) CrimsonError else TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    val subtitle = if (isError) {
                        streamState.errorMessage ?: "Ensure Client phone is online and folder is linked."
                    } else if (streamState.phase == RecordingPlaybackPhase.CONNECTING && streamState.statusDetail.isNotBlank()) {
                        streamState.statusDetail
                    } else {
                        val bufferedPct = (streamState.bufferedFraction * 100f).toInt().coerceIn(0, 100)
                        if (streamState.throughputKbps > 0 && bufferedPct < 100) {
                            "${streamState.currentChunkKb}KB chunks • ${streamState.throughputKbps} KB/s"
                        } else if (bufferedPct >= 100) {
                            "100% streamed P2P • Zero DB"
                        } else if (streamState.statusDetail.isNotBlank()) {
                            streamState.statusDetail
                        } else {
                            "${streamState.currentChunkKb}KB adaptive chunks • Zero DB"
                        }
                    }
                    Text(
                        text = subtitle,
                        fontSize = 11.sp,
                        color = if (isError) TextPrimary.copy(alpha = 0.85f) else CyanTertiary,
                        maxLines = if (isError) 5 else 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = onStop,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("p2p_stop_recording_${call.callId}")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close P2P Recording Player",
                        tint = TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (isError && onConfigureClientFolder != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = CyanSurface.copy(alpha = 0.85f),
                    border = BorderStroke(1.dp, CyanTertiary.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onConfigureClientFolder)
                        .testTag("set_client_folder_from_error_${call.callId}")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = androidx.compose.material.icons.Icons.Default.FolderOpen,
                            contentDescription = "Set Recording Folder on Client",
                            tint = CyanTertiary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Set Recording Folder on Client",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = CyanTertiary
                        )
                    }
                }
            }

            if (!isError) {
                Spacer(modifier = Modifier.height(4.dp))

                // Dual-layer Spotify-style track: Buffered chunk progress + Interactive Seek Slider
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .height(5.dp)
                    ) {
                        val trackHeight = size.height
                        val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)
                        // Base track
                        drawRoundRect(
                            color = ObsidianBorder,
                            topLeft = Offset.Zero,
                            size = Size(size.width, trackHeight),
                            cornerRadius = corner
                        )
                        // Buffered P2P chunk track
                        val bufWidth = (size.width * animatedBuffered.coerceIn(0f, 1f))
                        if (bufWidth > 0f) {
                            drawRoundRect(
                                color = CyanTertiary.copy(alpha = 0.45f),
                                topLeft = Offset.Zero,
                                size = Size(bufWidth, trackHeight),
                                cornerRadius = corner
                            )
                        }
                        // Active playback progress
                        val playWidth = (size.width * displayedProgress.coerceIn(0f, 1f))
                        if (playWidth > 0f) {
                            drawRoundRect(
                                color = EmeraldPrimary,
                                topLeft = Offset.Zero,
                                size = Size(playWidth, trackHeight),
                                cornerRadius = corner
                            )
                        }
                    }

                    Slider(
                        value = displayedProgress.coerceIn(0f, 1f),
                        onValueChange = { fraction ->
                            isScrubbing = true
                            scrubFraction = fraction
                        },
                        onValueChangeFinished = {
                            if (durationMs > 0L) {
                                onSeek((scrubFraction * durationMs.toFloat()).toLong())
                            }
                            isScrubbing = false
                        },
                        enabled = !isBusy && durationMs > 0L,
                        colors = SliderDefaults.colors(
                            thumbColor = EmeraldBright,
                            activeTrackColor = Color.Transparent,
                            inactiveTrackColor = Color.Transparent,
                            disabledThumbColor = CyanTertiary,
                            disabledActiveTrackColor = Color.Transparent,
                            disabledInactiveTrackColor = Color.Transparent
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("p2p_seek_slider_${call.callId}")
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = formatAudioMs(displayedPosMs),
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary
                    )
                    Text(
                        text = "Buffered ${(streamState.bufferedFraction * 100f).toInt().coerceIn(0, 100)}% • P2P",
                        fontSize = 10.sp,
                        color = TextMuted,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = formatAudioMs(durationMs),
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = TextSecondary
                    )
                }
            }
        }
    }
}

private fun formatAudioMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format("%d:%02d", mins, secs)
}
