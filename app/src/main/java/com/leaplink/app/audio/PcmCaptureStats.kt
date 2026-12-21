package com.leaplink.app.audio

/** Aggregate voice levels without retaining or logging the captured voice. PCM16 little endian. */
internal class PcmCaptureStats {
    var bytes = 0L; private set
    var frames = 0L; private set
    var silentFrames = 0L; private set
    private var samples = 0L
    private var energy = 0.0
    private var peak = 0
    fun capture(pcm: ByteArray, count: Int = pcm.size) {
        require(count in 0..pcm.size && count % 2 == 0)
        bytes += count
        frames++
        var framePeak = 0
        var i = 0
        while (i < count) {
            val value = (pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)
            val magnitude = kotlin.math.abs(value)
            framePeak = maxOf(framePeak, magnitude)
            energy += value.toDouble() * value
            samples++
            i += 2
        }
        if (framePeak == 0) silentFrames++
        peak = maxOf(peak, framePeak)
    }
    fun levels(): String {
        val rms = if (samples == 0L) 0 else kotlin.math.sqrt(energy / samples).toInt()
        val result = "rms=$rms peak=$peak"
        energy = 0.0; samples = 0; peak = 0
        return result
    }
}
