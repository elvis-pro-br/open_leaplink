package com.leaplink.app.audio

import org.junit.Assert.*
import org.junit.Test

class PcmRateConverterTest {
    @Test fun `packet splits produce the same interpolation as contiguous pcm`() {
        val data = ByteArray(800 * 4) { (it * 3).toByte() }
        val expected = PcmRateConverter(8000, 48000, 2).convert(data)
        val converter = PcmRateConverter(8000, 48000, 2)
        val actual = data.asList().chunked(240).flatMap { converter.convert(it.toByteArray()).asList() }.toByteArray()
        assertArrayEquals(expected, actual)
        assertEquals(4795 * 4, actual.size)
    }
    @Test fun `upsampling preserves mono dc level without gain or channel changes`() {
        val pcm = ByteArray(2000).also { for (i in it.indices step 2) { it[i] = 0x34; it[i + 1] = 0x12 } }
        val converted = PcmRateConverter(32000, 48000, 1).convert(pcm)
        for (i in converted.indices step 2) { assertEquals(0x34.toByte(), converted[i]); assertEquals(0x12.toByte(), converted[i + 1]) }
        assertTrue(converted.size in 2996..3000)
    }
    @Test fun `empty pcm does not alter converter clock`() {
        val converter = PcmRateConverter(8000, 48000, 1)
        assertEquals(0, converter.convert(ByteArray(0)).size)
        assertArrayEquals(byteArrayOf(0, 0), converter.convert(byteArrayOf(0, 0)))
    }
}
