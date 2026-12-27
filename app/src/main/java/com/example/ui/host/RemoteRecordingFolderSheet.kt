package com.example.ui.host

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.domain.model.ConnectedDevice
import com.example.recording.CallRecordingLocator
import com.example.ui.theme.AmberSurface
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.CyanSurface
import com.example.ui.theme.CyanTertiary
import com.example.ui.theme.EmeraldBright
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.EmeraldSurface
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

/**
 * Host-side remote Call Recordings folder selector sheet.
 * Lets the Host choose or type the exact folder path for any linked Client phone, view live
 * folder health (file count, permission, Android/data block), and push a 1-tap folder prompt
 * directly to the Client phone.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RemoteRecordingFolderSheet(
    devices: List<ConnectedDevice>,
    initialClientUid: String,
    showRetryStreamButton: Boolean,
    onSendFolderRequest: (clientUid: String, folderPath: String, onDone: (Boolean) -> Unit) -> Unit,
    onRetryStream: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedClientUid by remember(initialClientUid, devices) {
        mutableStateOf(
            devices.firstOrNull { it.clientUid == initialClientUid }?.clientUid
                ?: devices.firstOrNull()?.clientUid
                ?: initialClientUid
        )
    }
    val targetDevice = devices.firstOrNull { it.clientUid == selectedClientUid }

    var pathDraft by remember(selectedClientUid) {
        mutableStateOf(
            targetDevice?.requestedRecordingFolderPath?.takeIf { it.isNotBlank() }
                ?: targetDevice?.recordingFolderPath?.takeIf {
                    it.isNotBlank() && !CallRecordingLocator.isRestrictedAndroidDataUri(it)
                }
                ?: "Recordings/Call"
        )
    }
    var selectedPresetLabel by remember(selectedClientUid) { mutableStateOf<String?>(null) }
    var isSending by remember { mutableStateOf(false) }
    var sentFeedback by remember(selectedClientUid) { mutableStateOf<Boolean?>(null) }

    val sanitizedPath = remember(pathDraft) {
        CallRecordingLocator.sanitizeRelativeFolderPath(pathDraft)
    }
    val isDraftRestricted = remember(sanitizedPath) {
        CallRecordingLocator.isRestrictedAndroidDataUri(sanitizedPath)
    }
    val activePresetNote = remember(selectedPresetLabel, isDraftRestricted, targetDevice?.recordingFolderRestricted) {
        when {
            isDraftRestricted || targetDevice?.recordingFolderRestricted == true ->
                "Android blocks reading Android/data folders (like BCR's default folder). First open BCR → Settings → Output directory and choose Recordings/Call, then send this folder below."
            selectedPresetLabel != null ->
                CallRecordingLocator.FOLDER_PRESETS.firstOrNull { it.label == selectedPresetLabel }?.note.orEmpty()
            else ->
                "Android requires one tap on the Client phone to grant folder access. After you send this, tap the notification on the Client phone and press \"Use this folder\"."
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ObsidianCard,
        contentColor = TextPrimary,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(CyanSurface, RoundedCornerShape(14.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.FolderOpen,
                        contentDescription = null,
                        tint = CyanTertiary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Client Recordings Folder",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = TextPrimary
                    )
                    Text(
                        text = "Pick where the Client phone saves call recordings",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                }
            }

            // Target Client selector (when multiple phones are linked)
            if (devices.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "SELECT CLIENT PHONE",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = TextMuted,
                        letterSpacing = 0.8.sp
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        devices.forEach { dev ->
                            val selected = dev.clientUid == selectedClientUid
                            Surface(
                                shape = RoundedCornerShape(100.dp),
                                color = if (selected) EmeraldSurface else ObsidianSurface,
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) EmeraldPrimary else ObsidianBorder
                                ),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(100.dp))
                                    .clickable { selectedClientUid = dev.clientUid }
                                    .testTag("remote_folder_device_${dev.clientUid}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.PhoneAndroid,
                                        contentDescription = null,
                                        tint = if (selected) EmeraldBright else TextSecondary,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = dev.clientDeviceName,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (selected) EmeraldBright else TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Live status card for selected Client phone
            if (targetDevice != null) {
                val (statusIcon, statusTint, statusBg, statusTitle, statusDetail) = when {
                    targetDevice.recordingFolderRestricted -> StatusDisplay(
                        Icons.Default.Warning,
                        AmberWarning,
                        AmberSurface,
                        "Android/data Folder Blocked",
                        "Current path is restricted by Android. Move BCR output to Recordings/Call."
                    )
                    targetDevice.recordingFolderLinked && !targetDevice.recordingPermissionValid -> StatusDisplay(
                        Icons.Default.Warning,
                        AmberWarning,
                        AmberSurface,
                        "Permission Expired on Client",
                        "Send a folder request below to re-grant access in 1 tap."
                    )
                    targetDevice.recordingFolderLinked && targetDevice.recordingFileCount > 0 -> StatusDisplay(
                        Icons.Default.CheckCircle,
                        EmeraldBright,
                        EmeraldSurface,
                        "Ready • ${targetDevice.recordingFileCount} audio file(s)",
                        targetDevice.recordingFolderPath.ifBlank { "Linked folder" }
                    )
                    targetDevice.recordingFolderLinked -> StatusDisplay(
                        Icons.Default.Warning,
                        AmberWarning,
                        AmberSurface,
                        "0 audio files found",
                        targetDevice.recordingFolderPath.ifBlank { "Linked folder is empty or wrong directory" }
                    )
                    targetDevice.hasPendingRecordingFolderRequest -> StatusDisplay(
                        Icons.Default.Info,
                        CyanTertiary,
                        CyanSurface,
                        "Waiting for Client Confirmation",
                        "Requested: ${targetDevice.requestedRecordingFolderPath}"
                    )
                    else -> StatusDisplay(
                        Icons.Default.FolderOpen,
                        TextSecondary,
                        ObsidianSurface,
                        "Folder Not Linked Yet",
                        "Choose a preset or enter a custom folder path below."
                    )
                }

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = statusBg,
                    border = BorderStroke(1.dp, statusTint.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = null,
                            tint = statusTint,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${targetDevice.clientDeviceName} • $statusTitle",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = statusTint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = statusDetail,
                                fontSize = 11.5.sp,
                                color = TextPrimary.copy(alpha = 0.85f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Quick Presets
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "QUICK FOLDER PRESETS",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = TextMuted,
                    letterSpacing = 0.8.sp
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CallRecordingLocator.FOLDER_PRESETS.forEach { preset ->
                        val isActive = selectedPresetLabel == preset.label ||
                            (selectedPresetLabel == null && sanitizedPath.equals(preset.relativePath, ignoreCase = true))
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isActive) CyanSurface else ObsidianSurface,
                            border = BorderStroke(
                                1.dp,
                                if (isActive) CyanTertiary else ObsidianBorder
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    selectedPresetLabel = preset.label
                                    pathDraft = preset.relativePath
                                    sentFeedback = null
                                }
                                .testTag("folder_preset_${preset.label.lowercase().replace(" ", "_")}")
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = preset.label,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isActive) CyanTertiary else TextPrimary,
                                    maxLines = 1
                                )
                                Text(
                                    text = preset.relativePath,
                                    fontSize = 9.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = TextMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // Custom folder path input
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "OR TYPE CUSTOM FOLDER PATH",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = TextMuted,
                    letterSpacing = 0.8.sp
                )
                OutlinedTextField(
                    value = pathDraft,
                    onValueChange = {
                        pathDraft = it
                        selectedPresetLabel = null
                        sentFeedback = null
                    },
                    singleLine = true,
                    placeholder = { Text("e.g. Recordings/Call or BCR", color = TextMuted, fontSize = 13.sp) },
                    label = { Text("Folder inside Internal Storage") },
                    supportingText = {
                        Text(
                            text = if (isDraftRestricted) {
                                "Android blocks Android/data — choose a normal folder like Recordings/Call"
                            } else {
                                "Target: /storage/emulated/0/${sanitizedPath.ifBlank { "Recordings/Call" }}"
                            },
                            color = if (isDraftRestricted) CrimsonError else TextMuted,
                            fontSize = 11.sp
                        )
                    },
                    isError = isDraftRestricted,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CyanTertiary,
                        unfocusedBorderColor = ObsidianBorder,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedLabelColor = CyanTertiary,
                        unfocusedLabelColor = TextSecondary
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_recording_folder_input")
                )
            }

            // Helpful guidance banner
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (isDraftRestricted || targetDevice?.recordingFolderRestricted == true) AmberSurface else ObsidianSurface,
                border = BorderStroke(
                    1.dp,
                    if (isDraftRestricted || targetDevice?.recordingFolderRestricted == true) {
                        AmberWarning.copy(alpha = 0.5f)
                    } else {
                        ObsidianBorder
                    }
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = if (isDraftRestricted || targetDevice?.recordingFolderRestricted == true) {
                            Icons.Default.Warning
                        } else {
                            Icons.Default.Info
                        },
                        contentDescription = null,
                        tint = if (isDraftRestricted || targetDevice?.recordingFolderRestricted == true) {
                            AmberWarning
                        } else {
                            CyanTertiary
                        },
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = activePresetNote,
                        fontSize = 11.5.sp,
                        color = TextPrimary.copy(alpha = 0.9f),
                        lineHeight = 16.sp
                    )
                }
            }

            // Feedback banner after sending
            when (sentFeedback) {
                true -> Text(
                    text = "Sent! Open the notification on the Client phone and tap \"Use this folder\" once.",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = EmeraldBright
                )
                false -> Text(
                    text = "Could not send request. Check internet connection on both phones.",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = CrimsonError
                )
                null -> {}
            }

            // Primary Send button
            Button(
                onClick = {
                    if (selectedClientUid.isNotBlank() && sanitizedPath.isNotBlank() && !isDraftRestricted && !isSending) {
                        isSending = true
                        sentFeedback = null
                        onSendFolderRequest(selectedClientUid, sanitizedPath) { ok ->
                            isSending = false
                            sentFeedback = ok
                        }
                    }
                },
                enabled = selectedClientUid.isNotBlank() && sanitizedPath.isNotBlank() && !isDraftRestricted && !isSending,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = EmeraldPrimary,
                    contentColor = ObsidianBg
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 50.dp)
                    .testTag("send_recording_folder_to_client_button")
            ) {
                if (isSending) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = ObsidianBg
                    )
                } else {
                    Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(17.dp))
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Send Folder Request to Client",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            }

            if (showRetryStreamButton) {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onRetryStream()
                    },
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, CyanTertiary.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("retry_stream_after_folder_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        tint = CyanTertiary,
                        modifier = Modifier.size(17.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Retry Playing Recording Now",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = CyanTertiary
                    )
                }
            }
        }
    }
}

private data class StatusDisplay(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val tint: androidx.compose.ui.graphics.Color,
    val bg: androidx.compose.ui.graphics.Color,
    val title: String,
    val detail: String
)
