package com.leaplink.app.video

import org.junit.Assert.assertEquals
import org.junit.Test

class C10VideoPolicyTest {
    private val hd = C10VideoProfile("h264", "1080p", 1920, 1080, 60)
    private val native = C10VideoProfile("h265", "1440p", 2560, 1440, 60)

    @Test fun `native C10 panel uses supported 1440p`() {
        assertEquals(native, C10VideoPolicy.select(2560, 1440, listOf(hd, native)))
    }
    @Test fun `4K decoder and panel never raise the C10 ceiling`() {
        val fourK = C10VideoProfile("h265", "4k", 3840, 2160, 60)
        assertEquals(native, C10VideoPolicy.select(3840, 2160, listOf(hd, native, fourK)))
    }
    @Test fun `smaller panel avoids unnecessary decoding and prefers HEVC`() {
        val hevcHd = hd.copy(codec = "h265")
        assertEquals(hevcHd, C10VideoPolicy.select(1920, 1080, listOf(native, hd, hevcHd)))
    }
    @Test fun `AVC only when no HEVC profile fits`() {
        assertEquals(hd, C10VideoPolicy.select(1920, 1080, listOf(native, hd)))
    }
    @Test fun `limited hardware falls back to supported resolution and rate`() {
        val limited = hd.copy(fps = 30)
        assertEquals(limited, C10VideoPolicy.select(2560, 1440, listOf(limited)))
    }
    @Test fun `empty capability list uses conservative baseline`() {
        assertEquals(C10VideoProfile("h264", "480p", 800, 480, 30),
            C10VideoPolicy.select(0, 0, emptyList()))
    }
}
