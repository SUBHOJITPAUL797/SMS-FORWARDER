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
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

data class LocalCallRecording(
    val uri: Uri,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val durationMs: Long,
    val lastModifiedMs: Long
)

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
 *
 * Audio files stay strictly on the Client device and are NEVER uploaded to Firestore DB.
 */
object CallRecordingLocator {
    private const val TAG = "CallRecordingLocator"
    private const val MAX_SAF_DEPTH = 4
    private const val MAX_SCAN_FILES = 5_000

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

    internal data class ParsedTimestampResult(
        val timestampMs: Long?,
        val textWithoutTimestamp: String
    )

    // Precompiled regexes for OEM filename timestamp formats (ordered most-specific -> least-specific)
    // 1. YYYY[-_./ ]MM[-_./ ]DD[-_T ]HH[-_.:]MM([-_.:]SS)?
    private val REGEX_YMD_DELIM = Regex(
        """(?<!\d)(20\d{2})[-_./ ](\d{2})[-_./ ](\d{2})[-_T ](\d{2})[-_.:](\d{2})(?:[-_.:](\d{2}))?(?!\d)"""
    )
    // 2. DD[-_./]MM[-_./]YYYY[-_ ]HH[-_.:]MM([-_.:]SS)?
    private val REGEX_DMY_DELIM = Regex(
        """(?<!\d)(\d{2})[-_./](\d{2})[-_./](20\d{2})[-_ ](\d{2})[-_.:](\d{2})(?:[-_.:](\d{2}))?(?!\d)"""
    )
    // 3. HH[-_.:]MM[-_.:]SS[-_ ]DD[-_./]MM[-_./]YYYY (time-first)
    private val REGEX_HMS_DMY = Regex(
        """(?<!\d)(\d{2})[-_.:](\d{2})[-_.:](\d{2})[-_ ](\d{2})[-_./](\d{2})[-_./](20\d{2})(?!\d)"""
    )
    // 4. YYYYMMDD[-_ ]HHMMSS or YYYYMMDD[-_ ]HHMM (Xiaomi / Vivo / Cube ACR / Google Dialer)
    private val REGEX_YMD_COMPACT_SPLIT = Regex(
        """(?<!\d)(20\d{2})(\d{2})(\d{2})[-_T ](\d{2})(\d{2})(\d{2})?(?!\d)"""
    )
    // 5. YYYYMMDDHHMMSS (14-digit compact, MIUI/HyperOS)
    private val REGEX_YMDHMS_14 = Regex(
        """(?<!\d)(20\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(?!\d)"""
    )
    // 6. YYMMDD[-_ ]HHMMSS or YYMMDD[-_ ]HHMM (Samsung One UI: _261215_143022)
    private val REGEX_YYMD_SPLIT = Regex(
        """(?<!\d)(\d{2})(\d{2})(\d{2})[-_ ](\d{2})(\d{2})(\d{2})?(?!\d)"""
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
    // Phone number token extractor (allows +, spaces, dashes, parens inside a single number sequence)
    private val REGEX_PHONE_CANDIDATE = Regex("""\+?\d[\d\s\-()]{5,20}\d""")
    private val REGEX_NON_ALNUM = Regex("""[^\p{L}\p{N}]+""")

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
            else -> "Pick your phone's Call Recordings folder (Recordings/Call, MIUI/call_rec, etc.)"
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
     * Scans local & SAF recording folders ONCE and returns an in-memory index
     * so bulk call-log syncs never repeat SAF queries per call.
     */
    fun loadRecordingIndex(context: Context, treeUriString: String?): CallRecordingIndex {
        return CallRecordingIndex(collectCandidates(context, treeUriString))
    }

    /**
     * Counts audio files available across the linked SAF folder and app-private recordings folder.
     */
    fun countAvailableRecordings(context: Context, treeUriString: String?): Int {
        return collectCandidates(context, treeUriString).size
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
        durationSeconds: Int
    ): LocalCallRecording? {
        val index = loadRecordingIndex(context, treeUriString)
        return findRecordingInIndex(
            context = context,
            index = index,
            callId = callId,
            phoneNumber = phoneNumber,
            contactName = contactName,
            callTimestampMs = callTimestampMs,
            durationSeconds = durationSeconds
        )
    }

    fun findRecordingInIndex(
        context: Context,
        index: CallRecordingIndex,
        callId: String,
        phoneNumber: String,
        contactName: String,
        callTimestampMs: Long,
        durationSeconds: Int
    ): LocalCallRecording? {
        val winner = selectBestCandidate(
            candidates = index.candidates,
            callId = callId,
            phoneNumber = phoneNumber,
            contactName = contactName,
            callTimestampMs = callTimestampMs,
            durationSeconds = durationSeconds
        ) ?: return null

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

    /**
     * Pure JVM-testable candidate selector supporting all major OEM naming, subfolder, and timestamp formats.
     */
    internal fun selectBestCandidate(
        candidates: List<CandidateFile>,
        callId: String,
        phoneNumber: String,
        contactName: String,
        callTimestampMs: Long,
        durationSeconds: Int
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
                durationSeconds = durationSeconds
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
        durationSeconds: Int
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

        val callEndMs = callTimestampMs + (durationSeconds.coerceAtLeast(0) * 1000L)

        // 2. Parse embedded timestamp from filename (and strip timestamp so its digits aren't confused with phone numbers)
        val parsedNameTs = parseEmbeddedTimestamp(baseName, referenceYearMs = callTimestampMs)
        val parsedPathTs = if (parsedNameTs.timestampMs == null && parentPath.isNotBlank()) {
            parseEmbeddedTimestamp(parentPath, referenceYearMs = callTimestampMs)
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

        if (lastModifiedMs > 0L) {
            val dStart = abs(lastModifiedMs - callTimestampMs)
            val dEnd = abs(lastModifiedMs - callEndMs)
            timeDeltas.add(minOf(dStart, dEnd))
            if (lastModifiedMs in (callTimestampMs - 15_000L)..(callEndMs + 90_000L)) {
                inCallTimeWindow = true
            }
        }
        if (embeddedTsMs != null) {
            val dStart = abs(embeddedTsMs - callTimestampMs)
            val dEnd = abs(embeddedTsMs - callEndMs)
            timeDeltas.add(minOf(dStart, dEnd))
            // Filename timestamps are often minute-precision (e.g. ColorOS YYMMDDHHMM), allow 65s tolerance
            if (embeddedTsMs in (callTimestampMs - 65_000L)..(callEndMs + 90_000L)) {
                inCallTimeWindow = true
            }
        }

        val minTimeDeltaMs = timeDeltas.minOrNull() ?: Long.MAX_VALUE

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
            // Tier 5: Wider clock/timezone skew fallback when phone number or full contact clearly matches (within 2h)
            matchesNumber && minTimeDeltaMs <= 2 * 60 * 60_000L -> {
                320_000L - (minTimeDeltaMs / 10L)
            }
            contactMatchStrength == 2 && !hasConflictingPhoneNumber && minTimeDeltaMs <= 2 * 60 * 60_000L -> {
                260_000L - (minTimeDeltaMs / 10L)
            }
            else -> Long.MIN_VALUE
        }
    }

    /**
     * Parses embedded date/time from any major OEM call recording filename and returns both
     * the epoch timestamp (local timezone) and the remaining filename with the timestamp stripped.
     */
    internal fun parseEmbeddedTimestamp(
        text: String,
        referenceYearMs: Long = System.currentTimeMillis()
    ): ParsedTimestampResult {
        if (text.isBlank()) return ParsedTimestampResult(null, text)

        fun tryBuild(year: Int, month: Int, day: Int, hour: Int, min: Int, sec: Int): Long? {
            if (year !in 2015..2099 || month !in 1..12 || day !in 1..31 || hour !in 0..23 || min !in 0..59 || sec !in 0..59) {
                return null
            }
            val cal = Calendar.getInstance().apply {
                isLenient = false
                set(Calendar.YEAR, year)
                set(Calendar.MONTH, month - 1)
                set(Calendar.DAY_OF_MONTH, day)
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, min)
                set(Calendar.SECOND, sec)
                set(Calendar.MILLISECOND, 0)
            }
            return try {
                val ms = cal.timeInMillis
                // Reject obviously bogus dates > 5 years away from call reference if 2-digit year heuristic collided
                if (abs(ms - referenceYearMs) > 5L * 366 * 24 * 60 * 60_000L) null else ms
            } catch (_: Exception) {
                null
            }
        }

        // 1. YYYY-MM-DD HH:MM(:SS)
        REGEX_YMD_DELIM.findAll(text).forEach { m ->
            val ts = tryBuild(
                m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(), m.groupValues[6].toIntOrNull() ?: 0
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 2. DD-MM-YYYY HH:MM(:SS)
        REGEX_DMY_DELIM.findAll(text).forEach { m ->
            val ts = tryBuild(
                m.groupValues[3].toInt(), m.groupValues[2].toInt(), m.groupValues[1].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(), m.groupValues[6].toIntOrNull() ?: 0
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 3. HH-MM-SS_DD-MM-YYYY
        REGEX_HMS_DMY.findAll(text).forEach { m ->
            val ts = tryBuild(
                m.groupValues[6].toInt(), m.groupValues[5].toInt(), m.groupValues[4].toInt(),
                m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()
            )
            if (ts != null) return ParsedTimestampResult(ts, text.removeRange(m.range))
        }

        // 4. YYYYMMDD_HHMMSS / YYYYMMDD HHMM
        REGEX_YMD_COMPACT_SPLIT.findAll(text).forEach { m ->
            val ts = tryBuild(
                m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(), m.groupValues[6].toIntOrNull() ?: 0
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

        // 6. YYMMDD_HHMMSS (Samsung One UI: _261215_143022)
        REGEX_YYMD_SPLIT.findAll(text).forEach { m ->
            val ts = tryBuild(
                2000 + m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(), m.groupValues[6].toIntOrNull() ?: 0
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
    private fun matchContactName(contactName: String, candidateText: String): Int {
        val normContact = normalizeForTextMatch(contactName)
        if (normContact.length < 3) return 0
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

    private fun collectCandidates(context: Context, treeUriString: String?): List<CandidateFile> {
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
                    out = result
                )
            } catch (e: Exception) {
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
        out: MutableList<CandidateFile>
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

        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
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

                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    // Skip hidden system/cache folders like .thumbnails
                    if (name.startsWith(".")) continue
                    val nextPath = if (parentPath.isBlank()) name else "$parentPath/$name"
                    scanSafDirectory(context, treeUri, docId, nextPath, depth + 1, out)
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
