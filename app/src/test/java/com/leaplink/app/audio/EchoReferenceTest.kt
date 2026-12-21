package com.leaplink.app.audio

import org.junit.Assert.*
import org.junit.Test

class EchoReferenceTest {
    private fun pcm(vararg samples: Int): ByteArray = ByteArray(samples.size * 2).also { out ->
        samples.forEachIndexed { i, s -> out[i * 2] = s.toByte(); out[i * 2 + 1] = (s shr 8).toByte() }
    }
    @Test fun `reference follows playback clock rather than queued write clock`() {
        val ref = EchoReference(1000)
        val data = pcm(10, 20, 30, 40)
        ref.append(data, 0, data.size, 1, 2, 10_000_000)
        val out = ShortArray(2)
        assertTrue(ref.read(out, 10_000_000))
        assertArrayEquals(shortArrayOf(10, 20), out)
        ref.read(out, 12_000_000)
        assertArrayEquals(shortArrayOf(30, 40), out)
    }
    @Test fun `stereo signed PCM is mixed without changing polarity`() {
        val ref = EchoReference(1000)
        val data = pcm(-32000, -16000, 30000, 10000)
        ref.append(data, 0, data.size, 2, 0, 2_000_000)
        val out = ShortArray(2)
        ref.read(out, 2_000_000)
        assertArrayEquals(shortArrayOf(-24000, 20000), out)
    }
    @Test fun `resampling supports different playback and microphone rates`() {
        val ref = EchoReference(1000)
        val data = pcm(0, 1000, 2000, 3000)
        ref.append(data, 0, data.size, 1, 0, 4_000_000)
        val out = ShortArray(6)
        ref.read(out, 3_000_000, 2000)
        assertArrayEquals(shortArrayOf(0, 500, 1000, 1500, 2000, 2500), out)
    }
    @Test fun `ring wrap and future or unavailable samples produce silence`() {
        val ref = EchoReference(1000, 4)
        val data = pcm(10, 20, 30, 40, 50, 60)
        ref.append(data, 0, data.size, 1, 0, 6_000_000)
        val out = ShortArray(6)
        ref.read(out, 6_000_000)
        assertArrayEquals(shortArrayOf(0, 0, 30, 40, 50, 60), out)
        assertFalse(ref.read(out, 20_000_000))
        assertArrayEquals(ShortArray(6), out)
    }
    @Test fun `retired playback cannot overwrite or reset a new call reference`() {
        val ref = EchoReference(1000)
        val old = ref.claim(1000)
        val current = ref.claim(2000)
        val data = pcm(11, 22)
        ref.append(data, 0, data.size, 1, 0, 1_000_000, current)
        ref.append(pcm(99), 0, 2, 1, 0, 1_000_000, old)
        ref.reset(old)
        val out = ShortArray(2)
        assertTrue(ref.read(out, 1_000_000))
        assertArrayEquals(shortArrayOf(11, 22), out)
        ref.reset(current)
        assertFalse(ref.read(out, 1_000_000))
    }
}
