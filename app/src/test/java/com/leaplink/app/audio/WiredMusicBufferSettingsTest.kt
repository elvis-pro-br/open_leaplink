package com.leaplink.app.audio

import com.leaplink.app.transport.AudioPurpose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WiredMusicBufferSettingsTest {
    @Test fun `wired targets are 200 500 1000 1500 with 1000 default and 2500 ms accumulator`() {
        assertEquals(listOf(200 to "Baixo", 500 to "Médio", 1000 to "Alto", 1500 to "Máximo"), WiredMusicBufferSettings.OPTIONS)
        assertEquals(1000, WiredMusicBufferSettings.DEFAULT_TARGET_MS)
        assertEquals(2500, WiredMusicBufferSettings.MAX_PENDING_MS)
        assertEquals(200, WiredMusicBufferSettings.sanitize(Int.MIN_VALUE))
        assertEquals(1500, WiredMusicBufferSettings.sanitize(5000))
        // Cada alvo aguenta mais 1 s de travada (pior coleta de lixo do C10: 983 ms) sem descartar.
        assertTrue(WiredMusicBufferSettings.OPTIONS.all { it.first + 1000 <= WiredMusicBufferSettings.MAX_PENDING_MS })
    }

    @Test fun `CarPlay and Android Auto keep separate files`() {
        assertEquals(2, WiredMusicBufferSettings.PREFS_FILES.toSet().size)
        assertNotEquals(CarPlayWiredAudioSettings, AndroidAutoWiredAudioSettings)
    }

    @Test fun `wired plan keeps the target under the 2500 ms accumulator`() {
        for ((target, _) in WiredMusicBufferSettings.OPTIONS) {
            val plan = AudioBufferPolicy.plan(AudioPurpose.MEDIA, true, 48000, 2, 32768, 600,
                boundedWirelessCarPlay = true, wirelessTargetMs = target,
                wirelessCeilingMs = WiredMusicBufferSettings.MAX_PENDING_MS)
            assertEquals(target, plan.prerollMs)
            assertEquals(2500, plan.pendingMs)
            assertEquals(480000, plan.trackBytes)
        }
    }
}
