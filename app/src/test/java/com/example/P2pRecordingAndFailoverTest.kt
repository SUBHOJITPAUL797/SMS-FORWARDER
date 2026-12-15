package com.example

import com.example.data.local.HostCallEntity
import com.example.domain.model.CallRecord
import com.example.domain.model.CallType
import com.example.recording.CallRecordingLocator
import com.example.recording.P2pChunkedMediaDataSource
import com.example.recording.RecordingPlaybackPhase
import com.example.recording.RecordingStreamSession
import com.example.recording.RecordingStreamStatus
import com.example.recording.RecordingStreamUiState
import com.example.util.NetworkUtils
import com.example.util.SimSlotInfo
import com.example.util.SimUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class P2pRecordingAndFailoverTest {

    @Test
    fun networkCircuitBreaker_tripsAndRecoversImmediately() {
        NetworkUtils.markCloudSuccess()
        assertFalse(NetworkUtils.isCloudCircuitOpen())

        NetworkUtils.markCloudFailure()
        assertTrue(NetworkUtils.isCloudCircuitOpen())

        NetworkUtils.markCloudSuccess()
        assertFalse(NetworkUtils.isCloudCircuitOpen())
    }

    @Test
    fun p2pChunkedMediaDataSource_mergesOutOfOrderChunksAndTriggersSeek() {
        val tempFile = File.createTempFile("p2p_chunk_test_", ".tmp")
        val totalSize = 100L
        val requestedSeekOffset = AtomicLong(-1L)
        val seekLatch = CountDownLatch(1)

        val ds = P2pChunkedMediaDataSource(
            tempFile = tempFile,
            totalSizeBytes = totalSize,
            onNeedByteOffset = { offset ->
                requestedSeekOffset.set(offset)
                seekLatch.countDown()
            }
        )

        try {
            val firstChunk = ByteArray(16) { it.toByte() }
            ds.writeChunk(0L, firstChunk)
            assertEquals(16L, ds.totalBufferedBytes())

            val readBuf = ByteArray(16)
            val readCount = ds.readAt(0L, readBuf, 0, 16)
            assertEquals(16, readCount)
            assertArrayEquals(firstChunk, readBuf)

            val tailResult = ByteArray(20)
            var tailReadCount = -1
            val readerDone = CountDownLatch(1)
            Thread {
                tailReadCount = ds.readAt(64L, tailResult, 0, 20)
                readerDone.countDown()
            }.start()

            assertTrue("Expected onNeedByteOffset SEEK callback", seekLatch.await(2, TimeUnit.SECONDS))
            assertEquals(64L, requestedSeekOffset.get())

            val soughtChunk = ByteArray(20) { (64 + it).toByte() }
            ds.writeChunk(64L, soughtChunk)

            assertTrue("Expected reader thread to unblock after sought chunk arrived", readerDone.await(2, TimeUnit.SECONDS))
            assertEquals(20, tailReadCount)
            assertArrayEquals(soughtChunk, tailResult)
            assertEquals(36L, ds.totalBufferedBytes())
        } finally {
            ds.close()
        }

        assertFalse("Temp cache file must be deleted on close()", tempFile.exists())
    }

    @Test
    fun p2pChunkedMediaDataSource_survivesM4aMoovEofJumpAndSeeksBackToMiddle() {
        val tempFile = File.createTempFile("p2p_m4a_moov_test_", ".tmp")
        val totalSize = 100L
        val seekRequests = CopyOnWriteArrayList<Long>()
        val midSeekLatch = CountDownLatch(1)

        val ds = P2pChunkedMediaDataSource(
            tempFile = tempFile,
            totalSizeBytes = totalSize,
            onNeedByteOffset = { offset ->
                seekRequests.add(offset)
                if (offset == 16L) midSeekLatch.countDown()
            }
        )

        try {
            // 1. Header bytes arrive, then Client jumps to EOF (moov atom) and signals sequential EOF
            ds.writeChunk(0L, ByteArray(16) { it.toByte() })
            ds.writeChunk(84L, ByteArray(16) { (84 + it).toByte() })
            ds.markEof()

            // 2. MediaPlayer now seeks back to byte 16 (unbuffered gap!) — must NOT return -1!
            val midResult = ByteArray(24)
            var midReadCount = -1
            val doneLatch = CountDownLatch(1)
            Thread {
                midReadCount = ds.readAt(16L, midResult, 0, 24)
                doneLatch.countDown()
            }.start()

            assertTrue("Expected SEEK back to byte 16 after moov EOF", midSeekLatch.await(2, TimeUnit.SECONDS))
            val expectedMid = ByteArray(24) { (16 + it).toByte() }
            ds.writeChunk(16L, expectedMid)

            assertTrue("Reader should unblock once mid chunk arrives", doneLatch.await(2, TimeUnit.SECONDS))
            assertEquals(24, midReadCount)
            assertArrayEquals(expectedMid, midResult)

            // 3. When DataChannel truly closes, reading an unbuffered offset returns -1 immediately
            ds.markChannelClosed()
            assertEquals(-1, ds.readAt(50L, ByteArray(10), 0, 10))
        } finally {
            ds.close()
        }
    }

    @Test
    fun simUtils_selectsSim2WithZeroBasedSlotIndexAndRollsOver() {
        val sims = listOf(
            SimSlotInfo(slotIndex = 0, subscriptionId = 101, displayName = "Jio", carrierName = "Jio"),
            SimSlotInfo(slotIndex = 1, subscriptionId = 102, displayName = "Airtel", carrierName = "Airtel")
        )

        // UI passes 0-based slotIndex (1 for SIM 2)
        val sim2Pick = SimUtils.selectSimForQuota(
            availableSims = sims,
            preferredSlot = 1,
            sim1Count = 0,
            sim1Limit = 100,
            sim2Count = 10,
            sim2Limit = 100,
            isRolloverEnabled = true
        )
        assertNotNull(sim2Pick)
        assertEquals(1, sim2Pick!!.slotIndex)
        assertEquals(102, sim2Pick.simInfo.subscriptionId)

        // When SIM 2 quota is exhausted, rolls over to SIM 1
        val rolloverPick = SimUtils.selectSimForQuota(
            availableSims = sims,
            preferredSlot = 1,
            sim1Count = 5,
            sim1Limit = 100,
            sim2Count = 100,
            sim2Limit = 100,
            isRolloverEnabled = true
        )
        assertNotNull(rolloverPick)
        assertEquals(0, rolloverPick!!.slotIndex)
        assertEquals(101, rolloverPick.simInfo.subscriptionId)

        // Outgoing fallback SMS preserves call duration for Host P2P eligibility
        val formattedOut = SimUtils.formatForwardedCall("+919876543210", "Rahul", CallType.OUTGOING, 45)
        assertTrue(formattedOut.contains("(45s)"))
    }

    @Test
    fun callRecord_canStreamRecordingAndMetadataRoundTrip() {
        val answered = CallRecord(
            callId = "call_123",
            phoneNumber = "+919876543210",
            contactName = "Rahul",
            callType = CallType.INCOMING,
            durationSeconds = 95,
            hasRecording = true,
            recordingFileName = "Call_Rahul.m4a",
            recordingSizeBytes = 240_000L,
            recordingDurationMs = 95_000L,
            recordingMimeType = "audio/mp4"
        )
        assertTrue(answered.canStreamRecording())

        val fromMap = CallRecord.fromMap(answered.toMap())
        assertEquals(answered.hasRecording, fromMap.hasRecording)
        assertEquals(answered.recordingFileName, fromMap.recordingFileName)
        assertEquals(answered.recordingSizeBytes, fromMap.recordingSizeBytes)
        assertEquals(answered.recordingDurationMs, fromMap.recordingDurationMs)
        assertEquals(answered.recordingMimeType, fromMap.recordingMimeType)

        val entityRoundTrip = HostCallEntity.fromCallRecord("HOST01", answered).toCallRecord()
        assertEquals(answered.hasRecording, entityRoundTrip.hasRecording)
        assertEquals(answered.recordingFileName, entityRoundTrip.recordingFileName)
        assertEquals(answered.recordingSizeBytes, entityRoundTrip.recordingSizeBytes)

        val missed = CallRecord(
            callId = "call_missed",
            phoneNumber = "+919876543210",
            callType = CallType.MISSED,
            durationSeconds = 0
        )
        assertFalse(missed.canStreamRecording())
    }

    @Test
    fun recordingStreamModels_serializeAndComputeFractions() {
        val session = RecordingStreamSession(
            sessionId = "stream_abc",
            hostCode = "HOST01",
            hostUid = "h1",
            targetClientUid = "c1",
            callId = "call_1",
            status = RecordingStreamStatus.ACTIVE,
            fileName = "rec.m4a",
            fileSizeBytes = 500_000L,
            durationMs = 60_000L
        )
        val restored = RecordingStreamSession.fromMap(session.toMap())
        assertEquals(session.sessionId, restored.sessionId)
        assertEquals(RecordingStreamStatus.ACTIVE, restored.status)
        assertEquals(500_000L, restored.fileSizeBytes)

        val uiState = RecordingStreamUiState(
            activeCallId = "call_1",
            phase = RecordingPlaybackPhase.PLAYING,
            positionMs = 15_000L,
            durationMs = 60_000L,
            bufferedBytes = 250_000L,
            totalBytes = 500_000L
        )
        assertEquals(0.25f, uiState.playbackFraction, 0.001f)
        assertEquals(0.50f, uiState.bufferedFraction, 0.001f)
    }

    private fun localTimeMs(year: Int, month: Int, day: Int, hour: Int, min: Int, sec: Int): Long {
        return Calendar.getInstance().apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, min)
            set(Calendar.SECOND, sec)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun callRecordingLocator_matchesAllMajorOemFormatsEvenWithZeroLastModified() {
        val callStartMs = localTimeMs(2026, 12, 15, 14, 30, 22)
        val phone = "+91 98765 43210"
        val contact = "Dr. Rahul Sharma (Work)"

        // 1. Samsung One UI (YYMMDD_HHMMSS, spaces in number, lastModified=0 from SAF)
        val samsungScore = CallRecordingLocator.scoreCandidate(
            displayName = "Call recording +91 98765 43210_261215_143022.m4a",
            parentPath = "Call",
            sizeBytes = 128_000L,
            lastModifiedMs = 0L,
            callId = "c1",
            phoneNumber = phone,
            contactName = contact,
            callTimestampMs = callStartMs,
            durationSeconds = 90
        )
        assertTrue("Samsung format should match top tier", samsungScore > 1_000_000L)

        // 2. Xiaomi / Redmi / POCO (MIUI/HyperOS 14-digit YYYYMMDDHHMMSS + 0091 prefix)
        val xiaomiScore = CallRecordingLocator.scoreCandidate(
            displayName = "Dr_Rahul_Sharma(00919876543210)_20261215143025.mp3",
            parentPath = "call_rec",
            sizeBytes = 96_000L,
            lastModifiedMs = 0L,
            callId = "c2",
            phoneNumber = phone,
            contactName = contact,
            callTimestampMs = callStartMs,
            durationSeconds = 90
        )
        assertTrue("Xiaomi MIUI format should match top tier", xiaomiScore > 1_000_000L)

        // 3. OnePlus / OPPO / Realme (ColorOS / ODialer 10-digit YYMMDDHHMM + contact name)
        val colorOsScore = CallRecordingLocator.scoreCandidate(
            displayName = "Dr Rahul Sharma-2612151430.amr",
            parentPath = "Call Recordings",
            sizeBytes = 42_000L,
            lastModifiedMs = 0L,
            callId = "c3",
            phoneNumber = phone,
            contactName = contact,
            callTimestampMs = callStartMs,
            durationSeconds = 90
        )
        assertTrue("OnePlus/OPPO/Realme ColorOS format should match", colorOsScore > 700_000L)

        // 4. Vivo / iQOO (nested contact folder + dot-delimited time 14.30.22)
        val vivoScore = CallRecordingLocator.scoreCandidate(
            displayName = "2026-12-15 14.30.22.m4a",
            parentPath = "Call/Dr Rahul Sharma Work",
            sizeBytes = 84_000L,
            lastModifiedMs = 0L,
            callId = "c4",
            phoneNumber = phone,
            contactName = contact,
            callTimestampMs = callStartMs,
            durationSeconds = 90
        )
        assertTrue("Vivo nested contact folder + dot-time should match", vivoScore > 900_000L)

        // 5. Huawei / Tecno / Infinix (DD-MM-YYYY + .3ga extension)
        assertTrue(CallRecordingLocator.isAudioFile("call_15-12-2026_14-30-22.3ga", ""))
        val huaweiScore = CallRecordingLocator.scoreCandidate(
            displayName = "call_15-12-2026_14-30-22.3ga",
            parentPath = "CallRecord",
            sizeBytes = 64_000L,
            lastModifiedMs = 0L,
            callId = "c5",
            phoneNumber = phone,
            contactName = contact,
            callTimestampMs = callStartMs,
            durationSeconds = 90
        )
        assertTrue("Timestamp-only OEM file in call window should match", huaweiScore > 400_000L)
    }

    @Test
    fun callRecordingLocator_preventsCrossCallerStealingAndMissedCallMismatch() {
        val aliceCallMs = localTimeMs(2026, 12, 15, 10, 0, 0)
        val bobCallEndMs = localTimeMs(2026, 12, 15, 10, 1, 10)

        // Bob's recording happened 70s after Alice's call and explicitly has Bob's phone number
        val crossCallerScore = CallRecordingLocator.scoreCandidate(
            displayName = "Call recording +91 77777 88888_261215_100110.m4a",
            parentPath = "Call",
            sizeBytes = 120_000L,
            lastModifiedMs = bobCallEndMs,
            callId = "alice_call",
            phoneNumber = "+91 98765 43210",
            contactName = "Alice",
            callTimestampMs = aliceCallMs,
            durationSeconds = 60
        )
        assertEquals("Must NOT steal another caller's numbered recording", Long.MIN_VALUE, crossCallerScore)

        // Alice had a 0s missed call at 10:00:00; an unnamed timestamp-only recording was saved at 10:01:10
        val missedCallScore = CallRecordingLocator.scoreCandidate(
            displayName = "Record_20261215_100110.m4a",
            parentPath = "Call",
            sizeBytes = 120_000L,
            lastModifiedMs = bobCallEndMs,
            callId = "alice_missed",
            phoneNumber = "+91 98765 43210",
            contactName = "Alice",
            callTimestampMs = aliceCallMs,
            durationSeconds = 0
        )
        assertEquals("0s missed call must NOT grab an unrelated recording 70s later", Long.MIN_VALUE, missedCallScore)
    }
}
