package com.example.recording

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.Log
import java.io.File
import java.io.InputStream
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

data class LocalCallRecording(
    val uri: Uri,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val durationMs: Long,
    val lastModifiedMs: Long
)

data class FolderScanSummary(
    val isFolderLinked: Boolean,
    val permissionValid: Boolean,
    val fileCount: Int,
    val folderError: String? = null
)

data class RecordingFolderPreset(
    val label: String,
    val relativePath: String,
    val note: String = ""
)

sealed class RecordingMatchResult {
    data class Found(val recording: LocalCallRecording) : RecordingMatchResult()
    data class NotFound(
        val message: String,
        val totalFilesScanned: Int,
        val permissionValid: Boolean,
        val closestFileName: String? = null
    ) : RecordingMatchResult()
}

/**
 * Universal multi-OEM Call Recording Locator (100% Google Play Policy compliant — zero broad storage permissions).
 *
 * Discovers call recordings on the Client device across:
 * 1. App-private call_recordings folder (zero permissions).
 * 2. User-linked Android SAF DocumentTree (OpenDocumentTree) pointing to ANY OEM dialer or third-party
 *    call recorder folder:
 *    - Samsung One UI: `Recordings/Call` (`Call recording +91 98765 43210_261215_143022.m4a`, `.3ga`)
 *    - Xiaomi / Redmi / POCO (MIUI / HyperOS): `MIUI/sound_recorder/call_rec` (`John(+919876543210)_20261215143022.mp3`)
 *    - OnePlus / OPPO / Realme (OxygenOS / ColorOS / ODialer): `Music/Recordings/Call Recordings` (`John-2612151430.amr`)
 *    - Vivo / iQOO (FuntouchOS / OriginOS): `Record/Call` (flat or nested contact folders, `14.30.22` dot times)
 *    - Huawei / Honor / Asus / Tecno / Infinix / Motorola / Cube ACR / ACR Phone: nested date or contact folders
 *    - Supports 24-hour and 12-hour AM/PM filenames, US/EU date orders, Unix epoch names, and UTC timezone skew.
 *
 * Audio files stay strictly on the Client device and are NEVER uploaded to Firestore DB.
 */
object CallRecordingLocator {
    private const val TAG = "CallRecordingLocator"
    private const val MAX_SAF_DEPTH = 5
    private const val MAX_SCAN_FILES = 8_000

    private val AUDIO_EXTENSIONS = setOf(
        "m4a", "mp3", "amr", "awb", "wav", "aac", "ogg", "oga",
        "3gp", "3gpp", "3ga", "opus", "flac", "mp4", "qcp", "wma", "mka", "webm", "caf"
    )

    internal data class CandidateFile(
        val uri: Uri,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
        val parentPath: String = ""
    )

    private data class ScanStats(
        var rootSucceeded: Boolean = false,
        var folderError: String? = null
    )

    internal data class ParsedTimestampResult(
        val timestampMs: Long?,
        val textWithoutTimestamp: String
    )

    // Precompiled regexes for OEM filename timestamp formats (ordered most-specific -> least-specific)
    // 1. YYYY[-_./ ]MM[-_./ ]DD[-_T ]HH[-_.:]MM([-_.:]SS)? (optional AM/PM suffix)
    private val REGEX_YMD_DELIM = Regex(
        """(?<!\d)(20\d{2})[-_./ ](\d{2})[-_./ ](\d{2})[-_T ](\d{1,2})[-_.:](\d{2})(?:[-_.:](\d{2}))?(?:\s*[-_.]?\s*(AM|PM)(?![A-Za-z]))?(?!\d)""",
        RegexOption.IGNORE_CASE
    )
    // 2. DD[-_./]MM[-_./]YYYY[-_ ]HH[-_.:]MM([-_.:]SS)? (also handles US MM-DD-YYYY when second > 12; optional AM/PM)
    private val REGEX_DMY_DELIM = Regex(
        """(?<!\d)(\d{2})[-_./](\d{2})[-_./](20\d{2})[-_ ](\d{1,2})[-_.:](\d{2})(?:[-_.:](\d{2}))?(?:\s*[-_.]?\s*(AM|PM)(?![A-Za-z]))?(?!\d)""",
        RegexOption.IGNORE_CASE
    )
    // 3. HH[-_.:]MM[-_.:]SS[-_ ]DD[-_./]MM[-_./]YYYY (time-first; optional AM/PM)
    private val REGEX_HMS_DMY = Regex(
        """(?<!\d)(\d{1,2})[-_.:](\d{2})[-_.:](\d{2})(?:\s*[-_.]?\s*(AM|PM)(?![A-Za-z]))?[-_ ](\d{2})[-_./](\d{2})[-_./](20\d{2})(?!\d)""",
        RegexOption.IGNORE_CASE
    )
    // 0. BCR (Basic Call Recorder) ISO compact with optional fractional sec & TZ offset:
    //    e.g. 20261227_210420.739+0530_IN_sim2_+918927408840_Babai❤️_.oga
    private val REGEX_BCR_ISO = Regex(
        """(?<!\d)(20\d{2})(\d{2})(\d{2})[_T-](\d{2})(\d{2})(\d{2})(?:\.(\d{1,6}))?(Z|[+-]\d{2}:?\d{2})?(?!\d)""",
        RegexOption.IGNORE_CASE
    )
    // 4. YYYYMMDD[-_ ]HHMMSS or YYYYMMDD[-_ ]HHMM (Xiaomi / Vivo / Cube ACR / Google Dialer)
    private val REGEX_YMD_COMPACT_SPLIT = Regex(
        """(?<!\d)(20\d{2})(\d{2})(\d{2})[-_T ](\d{2})(\d{2})(\d{2})?(?:\s*[-_.]?\s*(AM|PM)(?![A-Za-z]))?(?!\d)""",
        RegexOption.IGNORE_CASE
    )
    // 5. YYYYMMDDHHMMSS (14-digit compact, MIUI/HyperOS)
    private val REGEX_YMDHMS_14 = Regex(
        """(?<!\d)(20\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(?!\d)"""
    )
    // 6. YYMMDD[-_ ]HHMMSS or YYMMDD[-_ ]HHMM (Samsung One UI: _261215_143022)
    private val REGEX_YYMD_SPLIT = Regex(
        """(?<!\d)(\d{2})(\d{2})(\d{2})[-_ ](\d{2})(\d{2})(\d{2})?(?:\s*[-_.]?\s*(AM|PM)(?![A-Za-z]))?(?!\d)""",
        RegexOption.IGNORE_CASE
    )
    // 7. YYYYMMDDHHMM (12-digit compact, 4-digit year)
    private val REGEX_YMDHM_12 = Regex(
        """(?<!\d)(20\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(?!\d)"""
    )
    // 8. YYMMDDHHMMSS (12-digit compact, 2-digit year, OnePlus/ColorOS/Vivo)
    private val REGEX_YYMDHMS_12 = Regex(
        """(?<!\d)(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(?!\d)"""
    )
    // 9. YYMMDDHHMM (10-digit compact, ColorOS/ODialer: Name-2612151430.amr)
    private val REGEX_YYMDHM_10 = Regex(
        """(?<![\d+])(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(?!\d)"""
    )
    // 10. Unix epoch seconds (10 digits starting with 15-25) or millis (13 digits starting with 15-25)
    private val REGEX_UNIX_EPOCH_MS = Regex("""(?<![\d+])(1[5-9]\d{11}|2[0-5]\d{11})(?!\d)""")
    private val REGEX_UNIX_EPOCH_SEC = Regex("""(?<![\d+])(1[5-9]\d{8}|2[0-5]\d{8})(?!\d)""")
    // Phone number token extractor (allows +, spaces, dashes, parens inside a single number sequence)
    private val REGEX_PHONE_CANDIDATE = Regex("""\+?\d[\d\s\-()]{5,20}\d""")
    private val REGEX_NON_ALNUM = Regex("""[^\p{L}\p{N}]+""")
    private val SKIP_SYSTEM_DIRS = setOf("android", "dcim", "pictures", "movies")

    fun getAppRecordingsDir(context: Context): File {
        val base = context.getExternalFilesDir("call_recordings")
            ?: File(context.filesDir, "call_recordings")
        if (!base.exists()) {
            base.mkdirs()
        }
        return base
    }

    /**
     * Returns a friendly manufacturer-specific folder hint so users know where their OEM stores recordings.
     */
    fun getOemFolderHint(manufacturer: String = Build.MANUFACTURER ?: ""): String {
        return when (manufacturer.lowercase(Locale.US)) {
            "samsung" -> "Samsung: pick Recordings → Call"
            "xiaomi", "redmi", "poco" -> "Xiaomi/MIUI: pick MIUI → sound_recorder → call_rec"
            "oneplus", "oppo", "realme" -> "OnePlus/OPPO/Realme: pick Music → Recordings → Call Recordings"
            "vivo", "iqoo" -> "Vivo/iQOO: pick Record → Call"
            "huawei", "honor" -> "Huawei/Honor: pick Sounds → CallRecord"
            "asus" -> "Asus: pick CallRecordings"
            "tecno", "infinix", "itel" -> "Pick PhoneRecord or Recordings → Call"
            else -> "Pick your Call Recordings folder (Recordings/Call, MIUI/call_rec; for BCR change Output directory from Android/data to Recordings/Call)"
        }
    }

    private fun decodeUriSafe(raw: String): String {
        return runCatching { Uri.decode(raw) }.getOrNull()
            ?: runCatching {
                java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
            }.getOrNull()
            ?: raw
    }

    /**
     * Detects Android 11+ scoped-storage restricted SAF URIs like `Android/data/com.chiller3.bcr/files`
     * where Android hides contents from third-party apps.
     */
    fun isRestrictedAndroidDataUri(treeUriString: String?): Boolean {
        if (treeUriString.isNullOrBlank()) return false
        val decoded = decodeUriSafe(treeUriString)
        val lower = decoded.lowercase(Locale.US)
        val rawLower = treeUriString.lowercase(Locale.US)
        return lower.contains("android/data") ||
            lower.contains("android/obb") ||
            rawLower.contains("android%2fdata") ||
            rawLower.contains("android%2fobb")
    }

    val FOLDER_PRESETS: List<RecordingFolderPreset> = listOf(
        RecordingFolderPreset(
            label = "BCR / Call",
            relativePath = "Recordings/Call",
            note = "In BCR → Settings → Output directory, pick Recordings/Call first (Android blocks Android/data)."
        ),
        RecordingFolderPreset(
            label = "Xiaomi / MIUI",
            relativePath = "MIUI/sound_recorder/call_rec",
            note = "Default built-in Xiaomi / Redmi / POCO dialer folder."
        ),
        RecordingFolderPreset(
            label = "Samsung",
            relativePath = "Recordings/Call",
            note = "Default Samsung One UI dialer folder."
        ),
        RecordingFolderPreset(
            label = "OnePlus / OPPO",
            relativePath = "Music/Recordings/Call Recordings",
            note = "Default ColorOS / OxygenOS / ODialer folder."
        ),
        RecordingFolderPreset(
            label = "Vivo / iQOO",
            relativePath = "Record/Call",
            note = "Default FuntouchOS / OriginOS dialer folder."
        ),
        RecordingFolderPreset(
            label = "Cube ACR",
            relativePath = "CubeCallRecorder/All",
            note = "Default Cube ACR third-party recorder folder."
        )
    )

    /**
     * Normalizes a user-entered folder path into a safe relative path under internal storage
     * (strips `/storage/emulated/0/`, leading/trailing slashes, backslashes, and `..` segments).
     */
    fun sanitizeRelativeFolderPath(raw: String): String {
        val cleaned = raw.trim()
            .replace('\\', '/')
            .removePrefix("file://")
            .replace(Regex("^/storage/emulated/\\d+/", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^/sdcard/", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^internal storage/", RegexOption.IGNORE_CASE), "")
            .removePrefix("primary:")
            .trim('/')

        val safeSegments = cleaned.split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
        return safeSegments.joinToString("/")
    }

    /**
     * Extracts a human-readable relative folder path (e.g. `Recordings/Call`) from a SAF tree URI string.
     */
    fun extractReadableFolderPath(treeUriString: String?): String {
        if (treeUriString.isNullOrBlank()) return ""
        val decoded = decodeUriSafe(treeUriString)
        val treePart = decoded.substringAfter("/tree/", decoded)
        return sanitizeRelativeFolderPath(treePart)
    }

    /**
     * Builds an Android SAF initial URI so OpenDocumentTree opens directly inside [relativePath].
     */
    fun buildDocumentTreeInitialUri(relativePath: String): Uri? {
        val safePath = sanitizeRelativeFolderPath(relativePath)
        if (safePath.isBlank()) return getSuggestedOemInitialUri()
        return try {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:$safePath"
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Returns an Android SAF initial document URI for OpenDocumentTree so the system picker opens
     * directly near the device OEM's default Call Recordings directory (zero extra permissions).
     */
    fun getSuggestedOemInitialUri(manufacturer: String = Build.MANUFACTURER ?: ""): Uri? {
        val relativePath = when (manufacturer.lowercase(Locale.US)) {
            "samsung" -> "Recordings/Call"
            "xiaomi", "redmi", "poco" -> "MIUI/sound_recorder/call_rec"
            "oneplus", "oppo", "realme" -> "Music/Recordings/Call Recordings"
            "vivo", "iqoo" -> "Record/Call"
            "huawei", "honor" -> "Sounds/CallRecord"
            "asus" -> "CallRecordings"
            else -> "Recordings"
        }
        return try {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:$relativePath"
            )
        } catch (_: Exception) {
            null
        }
    }

    class CallRecordingIndex internal constructor(
        internal val candidates: List<CandidateFile>
    ) {
        val count: Int get() = candidates.size
    }

    /**
     * Checks whether this app still holds a persisted SAF read permission for the linked folder URI.
     */
    fun hasPersistedReadPermission(context: Context, treeUriString: String?): Boolean {
        if (treeUriString.isNullOrBlank()) return false
        return try {
            val targetUri = Uri.parse(treeUriString)
            context.contentResolver.persistedUriPermissions.any { perm ->
                perm.uri == targetUri && perm.isReadPermission
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Inspects the linked folder permission state and audio file count for Client UI health display.
     */
    fun inspectFolderStatus(context: Context, treeUriString: String?): FolderScanSummary {
        val isLinked = !treeUriString.isNullOrBlank()
        val permValid = if (isLinked) hasPersistedReadPermission(context, treeUriString) else true
        val stats = ScanStats()
        val candidates = collectCandidates(context, treeUriString, stats)
        return FolderScanSummary(
            isFolderLinked = isLinked,
            permissionValid = permValid,
            fileCount = candidates.size,
            folderError = stats.folderError
        )
    }

    /**
     * Scans local & SAF recording folders ONCE and returns an in-memory index
     * so bulk call-log syncs never repeat SAF queries per call.
     */
    fun loadRecordingIndex(context: Context, treeUriString: String?): CallRecordingIndex {
        return CallRecordingIndex(collectCandidates(context, treeUriString, ScanStats()))
    }

    /**
     * Counts audio files available across the linked SAF folder and app-private recordings folder.
     */
    fun countAvailableRecordings(context: Context, treeUriString: String?): Int {
        return collectCandidates(context, treeUriString, ScanStats()).size
    }

    /**
     * Finds the best matching local audio recording for a given call event.
     */
    fun findRecordingForCall(
        context: Context,
        treeUriString: String?,
        callId: String,
        phoneNumber: String,
        contactName: String,
        callTimestampMs: Long,
        durationSeconds: Int,
        preferredFileName: String = ""
    ): LocalCallRecording? {
        return when (
            val result = findRecordingWithDiagnostics(
                context = context,
                treeUriString = treeUriString,
                callId = callId,
                phoneNumber = phoneNumber,
                contactName = contactName,
                callTimestampMs = callTimestampMs,
                durationSeconds = durationSeconds,
                preferredFileName = preferredFileName
            )
        ) {
            is RecordingMatchResult.Found -> result.recording
            is RecordingMatchResult.NotFound -> null
        }
    }

    /**
     * Finds the best matching recording OR returns a specific diagnostic reason explaining why
     * nothing matched (missing folder link, expired permission, 0 files, or caller/time mismatch).
     */
    fun findRecordingWithDiagnostics(
        context: Context,
        treeUriString: String?,
        callId: String,
        phoneNumber: String,
        contactName: String,
        callTimestampMs: Long,
        durationSeconds: Int,
        preferredFileName: String = ""
    ): RecordingMatchResult {
        val isLinked = !treeUriString.isNullOrBlank()
        val permissionValid = if (isLinked) hasPersistedReadPermission(context, treeUriString) else true
        val stats = ScanStats()
        val candidates = collectCandidates(context, treeUriString, stats)

        val winner = selectBestCandidate(
            candidates = candidates,
            callId = callId,
            phoneNumber = phoneNumber,
            contactName = contactName,
            callTimestampMs = callTimestampMs,
            durationSeconds = durationSeconds,
            preferredFileName = preferredFileName
        )

        if (winner != null) {
            val resolved = buildLocalRecording(context, winner, phoneNumber, durationSeconds)
            if (resolved != null) {
                return RecordingMatchResult.Found(resolved)
            }
        }

        val closestSample = findClosestFileHint(candidates, callTimestampMs)
        val message = buildNotFoundDiagnosticMessage(
            isFolderLinked = isLinked,
            permissionValid = permissionValid,
            totalFilesScanned = candidates.size,
            folderError = stats.folderError,
            phoneNumber = phoneNumber,
            contactName = contactName,
            callTimestampMs = callTimestampMs,
            closestFileName = closestSample
        )
        return RecordingMatchResult.NotFound(
            message = message,
            totalFilesScanned = candidates.size,
            permissionValid = permissionValid,
            closestFileName = closestSample
        )
    }

    fun findRecordingInIndex(
        context: Context,
        index: CallRecordingIndex,
        callId: String,
        phoneNumber: String,
        contactName: String,
        callTimestampMs: Long,
        durationSeconds: Int,
        preferredFileName: String = ""
    ): LocalCallRecording? {
        val winner = selectBestCandidate(
            candidates = index.candidates,
            callId = callId,
            phoneNumber = phoneNumber,
            contactName = contactName,
            callTimestampMs = callTimestampMs,
            durationSeconds = durationSeconds,
            preferredFileName = preferredFileName
        ) ?: return null

        return buildLocalRecording(context, winner, phoneNumber, durationSeconds)
    }

    private fun buildLocalRecording(
        context: Context,
        winner: CandidateFile,
        phoneNumber: String,
        durationSeconds: Int
    ): LocalCallRecording? {
        val resolvedSize = if (winner.sizeBytes > 0L) {
            winner.sizeBytes
        } else {
            resolveFileSize(context, winner.uri)
        }
        if (resolvedSize in 1L..256L) return null

        val durationMs = extractDurationMs(context, winner.uri).let { measured ->
            if (measured > 0L) measured else durationSeconds.coerceAtLeast(0) * 1000L
        }

        runCatching {
            Log.i(
                TAG,
                "Matched local call recording '${winner.displayName}' ($resolvedSize bytes, ${durationMs}ms) for $phoneNumber"
            )
        }
        return LocalCallRecording(
            uri = winner.uri,
            fileName = winner.displayName,
            sizeBytes = resolvedSize,
            mimeType = resolveMimeType(winner.displayName, winner.mimeType),
            durationMs = durationMs,
            lastModifiedMs = winner.lastModifiedMs
        )
    }

    private fun findClosestFileHint(candidates: List<CandidateFile>, callTimestampMs: Long): String? {
        if (candidates.isEmpty()) return null
        if (callTimestampMs <= 0L) return candidates.first().displayName
        return candidates.minByOrNull { file ->
            val embedded = parseEmbeddedTimestamp(
                file.displayName.substringBeforeLast('.', file.displayName),
                referenceYearMs = callTimestampMs
            ).timestampMs
            val bestTs = listOfNotNull(
                file.lastModifiedMs.takeIf { it > 0L },
                embedded
            ).minByOrNull { abs(it - callTimestampMs) }
            if (bestTs != null) abs(bestTs - callTimestampMs) else Long.MAX_VALUE
        }?.displayName
    }

    internal fun buildNotFoundDiagnosticMessage(
        isFolderLinked: Boolean,
        permissionValid: Boolean,
        totalFilesScanned: Int,
        folderError: String?,
        phoneNumber: String,
        contactName: String,
        callTimestampMs: Long,
        closestFileName: String?
    ): String {
        if (!isFolderLinked && totalFilesScanned == 0) {
            return "No local recording found. Link your Call Recordings folder on the Client phone (${getOemFolderHint()})."
        }
        if (isFolderLinked && !permissionValid) {
            return "Call Recordings folder permission expired on Client. Open SMS Bridge on Client and re-link the folder."
        }
        if (totalFilesScanned == 0) {
            val errSuffix = if (!folderError.isNullOrBlank()) " ($folderError)" else ""
            return "0 audio files found in the linked folder on Client$errSuffix. Make sure you picked the exact folder containing recordings (${getOemFolderHint()})."
        }
        val callerLabel = contactName.ifBlank { phoneNumber }.ifBlank { "this call" }
        val timeLabel = if (callTimestampMs > 0L) {
            runCatching {
                SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(callTimestampMs))
            }.getOrDefault("")
        } else {
            ""
        }
        val whenPart = if (timeLabel.isNotBlank()) " at $timeLabel" else ""
        val closestPart = if (!closestFileName.isNullOrBlank()) " • Nearest: ${closestFileName.take(42)}" else ""
        return "Scanned $totalFilesScanned recording(s) on Client, none matched $callerLabel$whenPart$closestPart."
    }

    /**
     * Pure JVM-testable candidate selector supporting all major OEM naming, subfolder, and timestamp formats.
     */
    internal fun selectBestCandidate(
        candidates: List<CandidateFile>,
        callId: String,
        phoneNumber: String,
        contactName: String,
        callTimestampMs: Long,
        durationSeconds: Int,
        preferredFileName: String = ""
    ): CandidateFile? {
        if (candidates.isEmpty()) return null

        var bestCandidate: CandidateFile? = null
        var bestScore = Long.MIN_VALUE

        for (file in candidates) {
            val score = scoreCandidate(
                displayName = file.displayName,
                parentPath = file.parentPath,
                sizeBytes = file.sizeBytes,
                lastModifiedMs = file.lastModifiedMs,
                callId = callId,
                phoneNumber = phoneNumber,
                contactName = contactName,
                callTimestampMs = callTimestampMs,
                durationSeconds = durationSeconds,
                preferredFileName = preferredFileName
            )
            if (score > bestScore) {
                bestScore = score
                bestCandidate = file
                if (score == Long.MAX_VALUE) break
            }
        }
        return bestCandidate
    }

    internal fun scoreCandidate(
        displayName: String,
        parentPath: String,
        sizeBytes: Long,
        lastModifiedMs: Long,
        callId: String,
        phoneNumber: String,
        contactName: String,
        callTimestampMs: Long,
        durationSeconds: Int,
        preferredFileName: String = ""
    ): Long {
        // Skip tiny corrupt files (1..256 B), but keep sizeBytes==0L because some SAF providers omit COLUMN_SIZE
        if (sizeBytes in 1L..256L) return Long.MIN_VALUE

        val baseName = displayName.substringBeforeLast('.', displayName)
        val combinedNameAndPath = if (parentPath.isNotBlank()) "$parentPath/$baseName" else baseName
        val combinedLower = combinedNameAndPath.lowercase(Locale.US)

        // 1. Exact callId match (highest priority)
        if (callId.isNotBlank() && combinedLower.contains(callId.lowercase(Locale.US))) {
            return Long.MAX_VALUE
        }

        // 1b. Exact preferredFileName match (passed from previously matched CallRecord metadata)
        val trimmedPreferred = preferredFileName.trim()
        if (trimmedPreferred.isNotBlank() && displayName.equals(trimmedPreferred, ignoreCase = true)) {
            return Long.MAX_VALUE - 1L
        }

        val effectiveCallTsMs = if (callTimestampMs > 0L) callTimestampMs else System.currentTimeMillis()
        val callEndMs = callTimestampMs + (durationSeconds.coerceAtLeast(0) * 1000L)

        // 2. Parse embedded timestamp from filename (and strip timestamp so its digits aren't confused with phone numbers)
        val parsedNameTs = parseEmbeddedTimestamp(baseName, referenceYearMs = effectiveCallTsMs)
        val parsedPathTs = if (parsedNameTs.timestampMs == null && parentPath.isNotBlank()) {
            parseEmbeddedTimestamp(parentPath, referenceYearMs = effectiveCallTsMs)
        } else {
            null
        }
        val embeddedTsMs = parsedNameTs.timestampMs ?: parsedPathTs?.timestampMs
        val cleanedForIdentity = buildString {
            if (parentPath.isNotBlank()) {
                append(parsedPathTs?.textWithoutTimestamp ?: parentPath)
                append(' ')
            }
            append(parsedNameTs.textWithoutTimestamp)
        }

        // Compute best time proximity across BOTH file.lastModifiedMs and filename embedded timestamp
        val timeDeltas = mutableListOf<Long>()
        var inCallTimeWindow = false

        if (callTimestampMs > 0L && lastModifiedMs > 0L) {
            val dStart = abs(lastModifiedMs - callTimestampMs)
            val dEnd = abs(lastModifiedMs - callEndMs)
            timeDeltas.add(minOf(dStart, dEnd))
            // Allow up to 3m post-call flush delay for slow OEM encoders / file finalization
            if (lastModifiedMs in (callTimestampMs - 30_000L)..(callEndMs + 180_000L)) {
                inCallTimeWindow = true
            }
        }
        if (callTimestampMs > 0L && embeddedTsMs != null) {
            val dStart = abs(embeddedTsMs - callTimestampMs)
            val dEnd = abs(embeddedTsMs - callEndMs)
            timeDeltas.add(minOf(dStart, dEnd))
            // Filename timestamps are often minute-precision (e.g. ColorOS YYMMDDHHMM), allow 90s before / 3m after
            if (embeddedTsMs in (callTimestampMs - 90_000L)..(callEndMs + 180_000L)) {
                inCallTimeWindow = true
            }
        }

        val minTimeDeltaMs = timeDeltas.minOrNull() ?: Long.MAX_VALUE

        // Whole/half-hour timezone skew check (e.g. UTC filename vs IST +05:30 call log)
        val tzAlignedRemainderMs = if (callTimestampMs > 0L && embeddedTsMs != null) {
            val signedDelta = minOf(
                abs(embeddedTsMs - callTimestampMs),
                abs(embeddedTsMs - callEndMs)
            )
            if (signedDelta in (2 * 60 * 60_000L)..(14 * 60 * 60_000L)) {
                val halfHourMs = 30 * 60_000L
                val rem = signedDelta % halfHourMs
                minOf(rem, halfHourMs - rem)
            } else {
                Long.MAX_VALUE
            }
        } else {
            Long.MAX_VALUE
        }

        // 3. Phone number extraction & cross-caller conflict detection
        val cleanTargetDigits = phoneNumber.filter { it.isDigit() }
        val tail10 = if (cleanTargetDigits.length >= 10) cleanTargetDigits.takeLast(10) else cleanTargetDigits
        val tail8 = if (cleanTargetDigits.length >= 8) cleanTargetDigits.takeLast(8) else cleanTargetDigits
        val tail7 = if (cleanTargetDigits.length >= 7) cleanTargetDigits.takeLast(7) else cleanTargetDigits

        val candidatePhoneTokens = extractPhoneDigitTokens(cleanedForIdentity)
        val allIdentityDigits = cleanedForIdentity.filter { it.isDigit() }

        val matchesNumber = when {
            tail10.length >= 10 && (candidatePhoneTokens.any { it.endsWith(tail10) || it.contains(tail10) } || allIdentityDigits.contains(tail10)) -> true
            tail8.length >= 8 && candidatePhoneTokens.any { it.endsWith(tail8) || it.contains(tail8) } -> true
            tail7.length >= 7 && (candidatePhoneTokens.any { it.endsWith(tail7) } || allIdentityDigits.contains(tail7)) -> true
            cleanTargetDigits.length in 4..6 && candidatePhoneTokens.any { it == cleanTargetDigits } -> true
            else -> false
        }

        // Cross-caller conflict guard: if the file explicitly names ANOTHER 7+ digit phone number, never steal it!
        val hasConflictingPhoneNumber = !matchesNumber &&
            cleanTargetDigits.length >= 7 &&
            candidatePhoneTokens.any { token ->
                token.length >= 7 &&
                    !(tail7.length >= 7 && token.endsWith(tail7)) &&
                    !(tail7.length >= 7 && cleanTargetDigits.endsWith(token.takeLast(7)))
            }

        // 4. Normalized contact name matching (handles underscores, emojis, diacritics, truncation, parent folder)
        val contactMatchStrength = matchContactName(contactName, cleanedForIdentity)

        // 5. Evaluate weighted match score
        return when {
            // Tier 1: Phone number matches + close timestamp (within 15 min)
            matchesNumber && minTimeDeltaMs <= 15 * 60_000L -> {
                1_200_000L - minTimeDeltaMs
            }
            // Tier 2: Full normalized contact name matches + close timestamp (within 15 min)
            contactMatchStrength == 2 && !hasConflictingPhoneNumber && minTimeDeltaMs <= 15 * 60_000L -> {
                950_000L - minTimeDeltaMs
            }
            // Tier 3: Partial/truncated contact token match + tight timestamp (within 3 min)
            contactMatchStrength == 1 && !hasConflictingPhoneNumber && minTimeDeltaMs <= 3 * 60_000L -> {
                750_000L - minTimeDeltaMs
            }
            // Tier 4: Timestamp-only OEM recordings (e.g. Record_20261215_051022.m4a)
            // Guarded: NEVER steal a file containing a different phone number, and protect 0s missed calls
            !hasConflictingPhoneNumber && inCallTimeWindow && (durationSeconds > 0 || minTimeDeltaMs <= 20_000L) -> {
                500_000L - minTimeDeltaMs
            }
            // Tier 5: Wider clock skew fallback when phone number or full contact clearly matches (within 2h)
            matchesNumber && minTimeDeltaMs <= 2 * 60 * 60_000L -> {
                320_000L - (minTimeDeltaMs / 10L)
            }
            contactMatchStrength == 2 && !hasConflictingPhoneNumber && minTimeDeltaMs <= 2 * 60 * 60_000L -> {
                260_000L - (minTimeDeltaMs / 10L)
            }
            // Tier 5.5: UTC vs local whole/half-hour timezone offset in filename (within 5 min of a 30m boundary)
            matchesNumber && tzAlignedRemainderMs <= 5 * 60_000L -> {
                220_000L - (tzAlignedRemainderMs / 10L)
            }
            contactMatchStrength == 2 && !hasConflictingPhoneNumber && tzAlignedRemainderMs <= 5 * 60_000L -> {
                190_000L - (tzAlignedRemainderMs / 10L)
            }
            // Tier 6: Phone-matched file with zero available timestamp metadata (both filename & SAF lastModified missing)
            matchesNumber && embeddedTsMs == null && lastModifiedMs <= 0L -> {
                120_000L
            }
            else -> Long.MIN_VALUE
        }
    }

    /**
     * Parses embedded date/time from any major OEM call recording filename and returns both
     * the epoch timestamp (local timezone) and the remaining filename with the timestamp stripped.
     * Supports 24-hour, 12-hour AM/PM, EU DD-MM-YYYY, US MM-DD-YYYY, compact OEM formats, and Unix epochs.
     */
    internal fun parseEmbeddedTimestamp(
        text: String,
        referenceYearMs: Long = System.currentTimeMillis()
    ): ParsedTimestampResult {
        if (text.isBlank()) return ParsedTimestampResult(null, text)

        fun adjustAmPm(hour: Int, amPm: String?): Int? {
            if (amPm.isNullOrBlank()) return hour
            if (hour !in 1..12) return null
            return when (amPm.uppercase(Locale.US)) {
                "AM" -> if (hour == 12) 0 else hour
                "PM" -> if (hour == 12) 12 else hour + 12
                else -> hour
            }
        }

        fun resolveTimeZone(tzToken: String?): TimeZone {
            if (tzToken.isNullOrBlank()) return TimeZone.getDefault()
            if (tzToken.equals("Z", ignoreCase = true)) return TimeZone.getTimeZone("UTC")
            val sign = if (tzToken.startsWith("-")) "-" else "+"
            val digits = tzToken.drop(1).replace(":", "")
            if (digits.length != 4) return TimeZone.getDefault()
            return TimeZone.getTimeZone("GMT$sign${digits.substring(0, 2)}:${digits.substring(2, 4)}")
        }

        fun tryBuild(
            year: Int,
            month: Int,
            day: Int,
            rawHour: Int,
            min: Int,
            sec: Int,
            amPm: String? = null,
            millis: Int = 0,
            tzToken: String? = null
        ): Long? {
            val hour = adjustAmPm(rawHour, amPm) ?: return null
            if (year !in 2015..2099 || month !in 1..12 || day !in 1..31 || hour !in 0..23 || min !in 0..59 || sec !in 0..59) {
                return null
            }
            val cal = Calendar.getInstance(resolveTimeZone(tzToken)).apply {
                isLenient = false
                set(Calendar.YEAR, year)
                set(Calendar.MONTH, month - 1)
                set(Calendar.DAY_OF_MONTH, day)
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, min)
                set(Calendar.SECOND, sec)
                set(Calendar.MILLISECOND, millis.coerceIn(0, 999))
            }
            return try {
                val ms = cal.timeInMillis
                // Reject obviously bogus dates > 5 years away from call reference if 2-digit year heuristic collided
                if (referenceYearMs > 0L && abs(ms - referenceYearMs) > 5L * 366 * 24 * 60 * 60_000L) null else ms
            } catch (_: Exception) {
                null
            }
        }

        // 0. BCR ISO-8601 compact with fractional seconds & timezone offset (e.g. 20261227_210420.739+0530)
        REGEX_BCR_ISO.findAll(text).forEach { m ->
            val fracRaw = m.groupValues[7]
            val millis = if (fracRaw.isNotEmpty()) {
                fracRaw.take(3).padEnd(3, '0').toIntOrNull() ?: 0
            } else 0
            val tzToken = m.groupValues[8].ifBlank { null }
            val ts = tryBuild(
                m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(), m.groupValues[6].toInt(),
                millis = millis,
                tzToken = tzToken
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 1. YYYY-MM-DD HH:MM(:SS) [AM/PM]
        REGEX_YMD_DELIM.findAll(text).forEach { m ->
            val ts = tryBuild(
                m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(),
                m.groupValues[6].toIntOrNull() ?: 0,
                m.groupValues[7].ifBlank { null }
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 2. DD-MM-YYYY HH:MM(:SS) [AM/PM] (and US MM-DD-YYYY when second > 12)
        REGEX_DMY_DELIM.findAll(text).forEach { m ->
            val first = m.groupValues[1].toInt()
            val second = m.groupValues[2].toInt()
            val year = m.groupValues[3].toInt()
            val hour = m.groupValues[4].toInt()
            val min = m.groupValues[5].toInt()
            val sec = m.groupValues[6].toIntOrNull() ?: 0
            val amPm = m.groupValues[7].ifBlank { null }
            val ts = tryBuild(year, second, first, hour, min, sec, amPm)
                ?: if (first in 1..12 && second in 13..31) {
                    tryBuild(year, first, second, hour, min, sec, amPm)
                } else {
                    null
                }
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 3. HH-MM-SS [AM/PM] DD-MM-YYYY
        REGEX_HMS_DMY.findAll(text).forEach { m ->
            val ts = tryBuild(
                m.groupValues[7].toInt(), m.groupValues[6].toInt(), m.groupValues[5].toInt(),
                m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].ifBlank { null }
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 4. YYYYMMDD_HHMMSS / YYYYMMDD HHMM [AM/PM]
        REGEX_YMD_COMPACT_SPLIT.findAll(text).forEach { m ->
            val ts = tryBuild(
                m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(),
                m.groupValues[6].toIntOrNull() ?: 0,
                m.groupValues[7].ifBlank { null }
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 5. YYYYMMDDHHMMSS (14 digits — Xiaomi MIUI / HyperOS)
        REGEX_YMDHMS_14.findAll(text).forEach { m ->
            val ts = tryBuild(
                m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(), m.groupValues[6].toInt()
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 6. YYMMDD_HHMMSS [AM/PM] (Samsung One UI: _261215_143022)
        REGEX_YYMD_SPLIT.findAll(text).forEach { m ->
            val ts = tryBuild(
                2000 + m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(),
                m.groupValues[6].toIntOrNull() ?: 0,
                m.groupValues[7].ifBlank { null }
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 7. YYYYMMDDHHMM (12 digits, 4-digit year)
        REGEX_YMDHM_12.findAll(text).forEach { m ->
            val ts = tryBuild(
                m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(), 0
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 8. YYMMDDHHMMSS (12 digits, 2-digit year)
        REGEX_YYMDHMS_12.findAll(text).forEach { m ->
            val ts = tryBuild(
                2000 + m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(), m.groupValues[6].toInt()
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 9. YYMMDDHHMM (10 digits — OnePlus / OPPO / Realme / ODialer: Name-2612151430)
        // Prefer the LAST match so an earlier 10-digit phone number isn't mistaken for YYMMDDHHMM
        val yymdhmMatches = REGEX_YYMDHM_10.findAll(text).toList().asReversed()
        for (m in yymdhmMatches) {
            val ts = tryBuild(
                2000 + m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(), 0
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 10. Unix epoch millis/seconds (ACR / Boldbeast / custom recorders) — guarded to ±2 years of reference
        val maxEpochSkewMs = 2L * 366 * 24 * 60 * 60_000L
        REGEX_UNIX_EPOCH_MS.findAll(text).forEach { m ->
            val epochMs = m.groupValues[1].toLongOrNull() ?: return@forEach
            if (referenceYearMs <= 0L || abs(epochMs - referenceYearMs) <= maxEpochSkewMs) {
                return ParsedTimestampResult(epochMs, text.removeRange(m.range))
            }
        }
        REGEX_UNIX_EPOCH_SEC.findAll(text).forEach { m ->
            val epochMs = (m.groupValues[1].toLongOrNull() ?: return@forEach) * 1000L
            if (referenceYearMs <= 0L || abs(epochMs - referenceYearMs) <= maxEpochSkewMs) {
                return ParsedTimestampResult(epochMs, text.removeRange(m.range))
            }
        }

        return ParsedTimestampResult(null, text)
    }

    private fun extractPhoneDigitTokens(text: String): List<String> {
        return REGEX_PHONE_CANDIDATE.findAll(text)
            .map { it.value.filter { ch -> ch.isDigit() } }
            .filter { it.length >= 4 }
            .toList()
    }

    private fun normalizeForTextMatch(raw: String): String {
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFKD)
        val noMarks = decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return noMarks.lowercase(Locale.US)
            .replace(REGEX_NON_ALNUM, " ")
            .trim()
    }

    /**
     * Returns:
     * - 2 for strong/full normalized contact match
     * - 1 for partial/truncated multi-token or long-prefix match
     * - 0 for no match
     */
    private val PLACEHOLDER_CONTACT_NAMES = setOf(
        "unknown", "unknown caller", "unknown number", "private", "private number",
        "no caller id", "blocked", "withheld", "voicemail", "spam"
    )

    private fun matchContactName(contactName: String, candidateText: String): Int {
        val normContact = normalizeForTextMatch(contactName)
        if (normContact.length < 3 || normContact in PLACEHOLDER_CONTACT_NAMES) return 0
        val normCandidate = normalizeForTextMatch(candidateText)
        if (normCandidate.isEmpty()) return 0

        if (normCandidate.contains(normContact)) return 2

        val contactTokens = normContact.split(' ').filter { it.length >= 3 }
        if (contactTokens.isEmpty()) return 0

        val candidateTokens = normCandidate.split(' ').toSet()
        val matchedTokens = contactTokens.count { token ->
            token in candidateTokens || normCandidate.contains(token)
        }

        return when {
            contactTokens.size >= 2 && matchedTokens == contactTokens.size -> 2
            contactTokens.size >= 2 && matchedTokens >= 1 && contactTokens.first().length >= 4 && normCandidate.contains(contactTokens.first()) -> 1
            contactTokens.size == 1 && normContact.length >= 5 && normCandidate.contains(normContact.take(5)) -> 1
            else -> 0
        }
    }

    private fun resolveFileSize(context: Context, uri: Uri): Long {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                pfd.statSize.coerceAtLeast(0L)
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun openFileDescriptor(context: Context, uri: Uri): ParcelFileDescriptor? {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "Failed opening ParcelFileDescriptor for $uri", e) }
            null
        }
    }

    fun openInputStream(context: Context, uri: Uri): InputStream? {
        return try {
            context.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "Failed opening InputStream for $uri", e) }
            null
        }
    }

    private fun collectCandidates(
        context: Context,
        treeUriString: String?,
        stats: ScanStats
    ): List<CandidateFile> {
        val result = mutableListOf<CandidateFile>()

        // 1. App-private call recordings directory (recursive up to 3 levels)
        try {
            val dir = getAppRecordingsDir(context)
            scanLocalDirectory(dir, parentPath = "", depth = 0, out = result)
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Error scanning app-private call_recordings dir", e) }
        }

        // 2. User-selected SAF DocumentTree (OEM Call Recordings folder — supports deep nested folders)
        if (!treeUriString.isNullOrBlank()) {
            try {
                val treeUri = Uri.parse(treeUriString)
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                scanSafDirectory(
                    context = context,
                    treeUri = treeUri,
                    parentDocId = rootDocId,
                    parentPath = "",
                    depth = 0,
                    out = result,
                    stats = stats
                )
            } catch (e: Exception) {
                if (!stats.rootSucceeded) {
                    stats.folderError = e.javaClass.simpleName
                }
                runCatching { Log.w(TAG, "Error scanning SAF call recordings tree URI: $treeUriString", e) }
            }
        }

        // Sort newest-first so recent recordings are evaluated first
        result.sortByDescending { it.lastModifiedMs }
        return result
    }

    private fun scanLocalDirectory(
        dir: File,
        parentPath: String,
        depth: Int,
        out: MutableList<CandidateFile>
    ) {
        if (depth > 3 || out.size >= MAX_SCAN_FILES) return
        dir.listFiles()?.forEach { file ->
            if (out.size >= MAX_SCAN_FILES) return
            if (file.isDirectory) {
                val nextPath = if (parentPath.isBlank()) file.name else "$parentPath/${file.name}"
                scanLocalDirectory(file, nextPath, depth + 1, out)
            } else if (file.isFile && isAudioFile(file.name, "")) {
                out.add(
                    CandidateFile(
                        uri = Uri.fromFile(file),
                        displayName = file.name,
                        mimeType = resolveMimeType(file.name, ""),
                        sizeBytes = file.length(),
                        lastModifiedMs = file.lastModified(),
                        parentPath = parentPath
                    )
                )
            }
        }
    }

    private fun scanSafDirectory(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        parentPath: String,
        depth: Int,
        out: MutableList<CandidateFile>,
        stats: ScanStats
    ) {
        if (depth > MAX_SAF_DEPTH || out.size >= MAX_SCAN_FILES) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                if (depth == 0) stats.rootSucceeded = true
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext() && out.size < MAX_SCAN_FILES) {
                    val docId = if (idIdx >= 0) cursor.getString(idIdx) ?: continue else continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "" else ""
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "" else ""
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val lastMod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L

                    if (mime.equals(DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true)) {
                        // Skip hidden/system/media folders that never hold call recordings
                        if (name.startsWith(".") || name.lowercase(Locale.US) in SKIP_SYSTEM_DIRS) continue
                        val nextPath = if (parentPath.isBlank()) name else "$parentPath/$name"
                        scanSafDirectory(context, treeUri, docId, nextPath, depth + 1, out, stats)
                    } else if (isAudioFile(name, mime)) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        out.add(
                            CandidateFile(
                                uri = docUri,
                                displayName = name,
                                mimeType = resolveMimeType(name, mime),
                                sizeBytes = size,
                                lastModifiedMs = lastMod,
                                parentPath = parentPath
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            // Isolate per-directory failures so one restricted subfolder never aborts the whole scan
            if (depth == 0 && !stats.rootSucceeded) {
                stats.folderError = e.javaClass.simpleName
            }
            runCatching { Log.w(TAG, "Skipping unreadable SAF folder '$parentPath' (depth=$depth): ${e.message}") }
        }
    }

    internal fun isAudioFile(name: String, mime: String): Boolean {
        if (mime.startsWith("audio/", ignoreCase = true)) return true
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in AUDIO_EXTENSIONS
    }

    internal fun resolveMimeType(name: String, existingMime: String): String {
        if (existingMime.startsWith("audio/", ignoreCase = true)) return existingMime
        return when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
            "m4a", "mp4" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "amr" -> "audio/amr"
            "awb" -> "audio/amr-wb"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "ogg", "oga", "opus" -> "audio/ogg"
            "3gp", "3gpp", "3ga" -> "audio/3gpp"
            "flac" -> "audio/flac"
            "webm" -> "audio/webm"
            "mka" -> "audio/x-matroska"
            "wma" -> "audio/x-ms-wma"
            "qcp" -> "audio/qcelp"
            "caf" -> "audio/x-caf"
            else -> "audio/mp4"
        }
    }

    private fun extractDurationMs(context: Context, uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {}
        }
    }
}
