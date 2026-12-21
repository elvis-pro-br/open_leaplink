// Adapted from DiPlay/xcertplay media/EchoReference.kt (GPL-3.0).
package com.leaplink.app.audio

/** Actual far-end PCM accepted by AudioTrack, aligned to playback; no audio is persisted. */
class EchoReference(sampleRate: Int, private val capacityMillis: Int = 2000) {
    var sampleRate: Int = sampleRate
        private set
    private var ring = ShortArray(sampleRate * capacityMillis / 1000)
    private var written = 0L
    private var anchorSample = Long.MIN_VALUE
    private var anchorNs = 0L
    private var generation = 0L
    init { require(sampleRate > 0 && capacityMillis > 0 && ring.isNotEmpty()) }
    @Synchronized fun configure(rate: Int) {
        require(rate > 0)
        if (rate == sampleRate) return
        sampleRate = rate
        ring = ShortArray(rate * capacityMillis / 1000)
        reset()
    }
    @Synchronized fun claim(rate: Int): Long { configure(rate); generation++; reset(); return generation }
    @Synchronized fun append(pcm: ByteArray, offset: Int, length: Int, channels: Int,
                             pendingFrames: Long, nowNs: Long, owner: Long? = null) {
        if (owner != null && owner != generation) return
        require(channels in 1..2 && offset >= 0 && length >= 0 && offset + length <= pcm.size)
        val frameBytes = 2 * channels
        for (frame in 0 until length / frameBytes) {
            var sum = 0
            for (channel in 0 until channels) {
                val at = offset + frame * frameBytes + channel * 2
                sum += (pcm[at + 1].toInt() shl 8) or (pcm[at].toInt() and 255)
            }
            ring[(written % ring.size).toInt()] = (sum / channels).toShort()
            written++
        }
        anchorSample = written - pendingFrames.coerceIn(0L, written)
        anchorNs = nowNs
    }
    @Synchronized fun reset(owner: Long? = null) {
        if (owner != null && owner != generation) return
        written = 0; anchorSample = Long.MIN_VALUE
    }
    @Synchronized fun read(out: ShortArray, endNs: Long, captureRate: Int = sampleRate): Boolean {
        require(captureRate > 0)
        if (anchorSample == Long.MIN_VALUE) { out.fill(0); return false }
        val end = anchorSample.toDouble() + (endNs - anchorNs).toDouble() * sampleRate / 1_000_000_000.0
        val step = sampleRate.toDouble() / captureRate
        val start = end - out.size * step
        val oldest = maxOf(0L, written - ring.size)
        var heard = false
        for (i in out.indices) {
            val position = start + i * step
            val first = kotlin.math.floor(position).toLong()
            if (first in oldest until written) {
                heard = true
                val a = ring[(first % ring.size).toInt()].toInt()
                val b = if (first + 1 < written) ring[((first + 1) % ring.size).toInt()].toInt() else a
                out[i] = (a + (b - a) * (position - first)).toInt().coerceIn(-32768, 32767).toShort()
            } else out[i] = 0
        }
        return heard
    }
}
