package com.example.recording

import android.media.MediaDataSource
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Progressive, random-access MediaDataSource backed by incoming WebRTC P2P chunks.
 * Works like Spotify/YouTube progressive streaming:
 *  - Playback starts immediately as soon as the first chunks arrive (never waits for full file).
 *  - If MediaPlayer seeks to an unbuffered offset (e.g., M4A moov atom at EOF or user seekbar scrub),
 *    it triggers [onNeedByteOffset] OUTSIDE the lock so the Client jumps and streams from that offset.
 *  - Distinguishes sequential EOF (Client stays alive for further seeks) from channel closure.
 *  - Temporary cache file lives strictly in app cacheDir and is deleted automatically on close().
 */
class P2pChunkedMediaDataSource(
    private val tempFile: File,
    private val totalSizeBytes: Long,
    private val onNeedByteOffset: (Long) -> Unit
) : MediaDataSource() {

    companion object {
        private const val TAG = "P2pMediaDataSource"
        private const val READ_WAIT_TIMEOUT_MS = 12_000L
        private const val SEEK_COOLDOWN_MS = 350L
    }

    private data class ByteRange(var start: Long, var end: Long)

    private val lock = ReentrantLock()
    private val dataAvailable = lock.newCondition()
    private val ranges = mutableListOf<ByteRange>()

    private val raf: RandomAccessFile = RandomAccessFile(tempFile, "rw").apply {
        if (totalSizeBytes > 0L) {
            setLength(totalSizeBytes)
        }
    }

    @Volatile
    private var closed = false
    @Volatile
    private var channelClosed = false
    @Volatile
    private var streamError = false
    private var lastRequestedSeekOffset: Long = -1L
    private var lastSeekRequestAtMs: Long = 0L

    /**
     * Writes an incoming P2P chunk at its exact byte offset and wakes any blocked MediaPlayer read.
     */
    fun writeChunk(offset: Long, data: ByteArray) {
        if (closed || data.isEmpty() || offset < 0L || offset >= totalSizeBytes) return
        val clampedLen = minOf(data.size.toLong(), totalSizeBytes - offset).toInt()
        if (clampedLen <= 0) return

        lock.withLock {
            if (closed) return
            try {
                raf.seek(offset)
                raf.write(data, 0, clampedLen)
                addRangeLocked(offset, offset + clampedLen)
                dataAvailable.signalAll()
            } catch (e: Exception) {
                runCatching { Log.e(TAG, "Error writing P2P chunk at offset=$offset", e) }
            }
        }
    }

    /**
     * Signals that the Client's current sequential read reached EOF.
     * Note: Does NOT abort unbuffered earlier gaps (e.g. after M4A moov-atom jump to EOF),
     * because the Client stays connected and continues serving SEEK requests.
     */
    fun markEof() {
        lock.withLock {
            dataAvailable.signalAll()
        }
    }

    /**
     * Signals that the P2P DataChannel genuinely closed and no further chunks can arrive.
     */
    fun markChannelClosed() {
        lock.withLock {
            channelClosed = true
            dataAvailable.signalAll()
        }
    }

    fun markError() {
        lock.withLock {
            streamError = true
            dataAvailable.signalAll()
        }
    }

    fun totalBufferedBytes(): Long {
        lock.withLock {
            var sum = 0L
            for (r in ranges) {
                sum += (r.end - r.start)
            }
            return sum.coerceAtMost(totalSizeBytes)
        }
    }

    override fun getSize(): Long = totalSizeBytes

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || streamError) return -1
        if (position < 0L || position >= totalSizeBytes) return -1
        if (size <= 0) return 0

        val maxReadable = minOf(size.toLong(), totalSizeBytes - position).toInt()
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(READ_WAIT_TIMEOUT_MS)

        while (!closed && !streamError) {
            var seekPositionToRequest = -1L

            val readResult = lock.withLock {
                if (closed || streamError) return@withLock -2

                val availableEnd = availableContiguousEndLocked(position)
                if (availableEnd > position) {
                    val toRead = minOf(maxReadable.toLong(), availableEnd - position).toInt()
                    return@withLock try {
                        raf.seek(position)
                        raf.read(buffer, offset, toRead)
                    } catch (e: Exception) {
                        runCatching { Log.e(TAG, "Error reading cached P2P bytes at $position", e) }
                        -2
                    }
                }

                if (channelClosed) {
                    return@withLock -2
                }

                // Decide if we should trigger a SEEK request (executed outside the lock)
                val now = System.currentTimeMillis()
                val farFromLastSeek = kotlin.math.abs(position - lastRequestedSeekOffset) > 65_536L
                if (farFromLastSeek || (now - lastSeekRequestAtMs) > SEEK_COOLDOWN_MS) {
                    lastRequestedSeekOffset = position
                    lastSeekRequestAtMs = now
                    seekPositionToRequest = position
                }
                0 // Need to wait
            }

            if (readResult == -2) return -1
            if (readResult > 0) return readResult

            if (seekPositionToRequest >= 0L) {
                runCatching { onNeedByteOffset(seekPositionToRequest) }
            }

            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) {
                runCatching { Log.w(TAG, "Timed out waiting for P2P audio chunk at offset=$position") }
                return -1
            }

            lock.withLock {
                if (closed || streamError) return -1
                if (availableContiguousEndLocked(position) > position) return@withLock
                if (channelClosed) return -1
                try {
                    dataAvailable.awaitNanos(minOf(remainingNs, TimeUnit.MILLISECONDS.toNanos(250L)))
                } catch (_: InterruptedException) {
                    return -1
                }
            }
        }
        return -1
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            channelClosed = true
            dataAvailable.signalAll()
            try {
                raf.close()
            } catch (_: Exception) {}
            try {
                if (tempFile.exists()) tempFile.delete()
            } catch (_: Exception) {}
        }
    }

    private fun availableContiguousEndLocked(position: Long): Long {
        for (r in ranges) {
            if (position in r.start until r.end) {
                return r.end
            }
            if (r.start > position) break
        }
        return position
    }

    private fun addRangeLocked(start: Long, end: Long) {
        if (end <= start) return
        ranges.add(ByteRange(start, end))
        ranges.sortBy { it.start }
        var writeIdx = 0
        for (i in 1 until ranges.size) {
            val prev = ranges[writeIdx]
            val curr = ranges[i]
            if (curr.start <= prev.end) {
                if (curr.end > prev.end) prev.end = curr.end
            } else {
                writeIdx++
                ranges[writeIdx] = curr
            }
        }
        while (ranges.size > writeIdx + 1) {
            ranges.removeAt(ranges.lastIndex)
        }
    }
}
