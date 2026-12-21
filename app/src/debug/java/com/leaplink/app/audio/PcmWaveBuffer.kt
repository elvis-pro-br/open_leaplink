package com.leaplink.app.audio

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/** Preallocated, bounded capture; the audio thread never writes files or waits. */
internal class PcmWaveBuffer(capacity: Int) {
    private val pcm = ByteArray(capacity)
    private val lock = ReentrantLock()
    private val contentionBytes = AtomicLong()
    @Volatile private var closed = false
    private var size = 0
    private var seenBytes = 0L
    private var firstNs = 0L
    private var lastNs = 0L
    private var maxGapNs = 0L
    private var chunks = 0L

    fun offer(data: ByteArray, offset: Int, length: Int, nowNs: Long) {
        if (closed || length <= 0) return
        if (!lock.tryLock()) { contentionBytes.addAndGet(length.toLong()); return }
        try {
            if (closed) return
            seenBytes += length
            if (chunks == 0L) firstNs = nowNs
            else maxGapNs = maxOf(maxGapNs, (nowNs - lastNs).coerceAtLeast(0L))
            lastNs = nowNs
            chunks++
            val count = minOf(length, pcm.size - size)
            data.copyInto(pcm, size, offset, offset + count)
            size += count
        } finally { lock.unlock() }
    }

    fun finish(): Snapshot {
        closed = true
        lock.lock()
        try {
            return Snapshot(pcm, size, seenBytes, contentionBytes.get(), firstNs, lastNs, maxGapNs, chunks)
        } finally { lock.unlock() }
    }

    data class Snapshot(val pcm: ByteArray, val bytes: Int, val seenBytes: Long,
                        val contentionBytes: Long, val firstNs: Long, val lastNs: Long,
                        val maxGapNs: Long, val chunks: Long) {
        fun writeWave(output: OutputStream, sampleRate: Int, channels: Int): Int {
            require(sampleRate > 0 && channels in 1..2)
            val frameBytes = channels * 2
            val alignedBytes = bytes - bytes % frameBytes
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + alignedBytes)
            header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
            header.putShort(1).putShort(channels.toShort()).putInt(sampleRate)
            header.putInt(sampleRate * frameBytes).putShort(frameBytes.toShort()).putShort(16)
            header.put("data".toByteArray(Charsets.US_ASCII)).putInt(alignedBytes)
            output.write(header.array())
            output.write(pcm, 0, alignedBytes)
            return alignedBytes
        }
    }
}
