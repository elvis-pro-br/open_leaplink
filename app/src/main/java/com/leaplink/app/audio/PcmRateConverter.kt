package com.leaplink.app.audio

/** Stateful PCM16 upsampling. Preserves interpolation across RTP boundaries. */
internal class PcmRateConverter(private val inputRate: Int, private val outputRate: Int, private val channels: Int) {
    init { require(inputRate in 8000..48000 && outputRate in inputRate..192000 && channels in 1..2) }
    private val previous = IntArray(channels)
    private var inputIndex = -1L
    private var nextOutput = 0L

    fun convert(pcm: ByteArray): ByteArray {
        require(pcm.size % (channels * 2) == 0)
        val count = pcm.size / (channels * 2)
        val output = ByteArray(((count.toLong() * outputRate / inputRate + 2) * channels * 2).toInt())
        var written = 0
        val current = IntArray(channels)
        for (frame in 0 until count) {
            for (channel in 0 until channels) {
                val offset = (frame * channels + channel) * 2
                current[channel] = ((pcm[offset].toInt() and 255) or (pcm[offset + 1].toInt() shl 8)).toShort().toInt()
            }
            inputIndex++
            if (inputIndex == 0L) current.copyInto(previous)
            val end = inputIndex * outputRate
            while (nextOutput <= end) {
                val fraction = if (inputIndex == 0L) 0 else nextOutput - (inputIndex - 1) * outputRate
                for (channel in 0 until channels) {
                    val sample = (previous[channel] + (current[channel] - previous[channel]).toLong() * fraction / outputRate).toInt()
                    output[written++] = sample.toByte()
                    output[written++] = (sample shr 8).toByte()
                }
                nextOutput += inputRate
            }
            current.copyInto(previous)
        }
        return output.copyOf(written)
    }
}
