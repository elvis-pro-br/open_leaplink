package com.leaplink.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PcmConcealerTest {
    private fun pcm(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, v -> out[2 * i] = v.toByte(); out[2 * i + 1] = (v shr 8).toByte() }
        return out
    }
    private fun samples(pcm: ByteArray) = IntArray(pcm.size / 2) {
        ((pcm[2 * it].toInt() and 0xff) or (pcm[2 * it + 1].toInt() shl 8)).toShort().toInt()
    }

    @Test fun `the first hole frame fades the music tail down to zero`() {
        val c = PcmConcealer(channels = 1)
        val tail = pcm(8000, 8000, 8000, 8000)
        c.conceal(tail, AacConcealment.Mark(0, 7))
        val s = samples(tail)
        assertTrue(s.zip(s.drop(1)).all { (a, b) -> b <= a })
        assertEquals(0, s.last())
    }

    @Test fun `the rest of the hole is silence and nothing is repeated`() {
        val c = PcmConcealer(channels = 1)
        c.onGood(pcm(5000, 5000))
        val second = pcm(3000, -3000)
        c.conceal(second, AacConcealment.Mark(1, 7))
        assertTrue(samples(second).all { it == 0 })
    }

    @Test fun `the music comes back rising from zero after a hole`() {
        val c = PcmConcealer(channels = 2)
        c.conceal(pcm(0, 0, 0, 0), AacConcealment.Mark(0, 1))
        val back = pcm(*IntArray(2 * 600) { if (it % 2 == 0) 10000 else -10000 })
        c.onGood(back)
        val s = samples(back)
        assertTrue(abs(s[0]) < 100 && abs(s[1]) < 100)
        assertTrue(s[0] > 0 && s[1] < 0)
        // Depois da rampa de ~10 ms, intacto.
        assertEquals(10000, s[2 * PcmConcealer.FADE_IN_FRAMES])
    }

    @Test fun `good audio without a hole before passes untouched`() {
        val c = PcmConcealer(channels = 1)
        val good = pcm(1234, -1234)
        c.onGood(good)
        assertEquals(listOf(1234, -1234), samples(good).toList())
    }

    @Test fun `the mark only exists while the filler frame is delivered`() {
        assertNull(AacConcealment.currentMark())
        val seen = AacConcealment.marked(3, 7) { AacConcealment.currentMark() }
        assertEquals(AacConcealment.Mark(3, 7), seen)
        assertNull(AacConcealment.currentMark())
    }
}
