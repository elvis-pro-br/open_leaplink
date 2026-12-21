package com.leaplink.app.audio

import com.leaplink.app.transport.AudioPurpose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidAutoWirelessAudioSettingsTest {
    @Test fun `AA wireless matches WCP 500 1000 1500 2000, 1000 default, 3000 ms ceiling`() {
        assertEquals(listOf(500 to "Baixo", 1000 to "Médio", 1500 to "Alto", 2000 to "Máximo"), AndroidAutoWirelessAudioSettings.OPTIONS)
        assertEquals(1000, AndroidAutoWirelessAudioSettings.DEFAULT_TARGET_MS)
        assertEquals(3000, AndroidAutoWirelessAudioSettings.MAX_PENDING_MS)
        assertEquals(500, AndroidAutoWirelessAudioSettings.sanitize(Int.MIN_VALUE))
        assertEquals(2000, AndroidAutoWirelessAudioSettings.sanitize(Int.MAX_VALUE))
        assertTrue(AndroidAutoWirelessAudioSettings.OPTIONS.all {
            it.first >= CarPlayWirelessAudioSettings.RESUME_MS && it.first < AndroidAutoWirelessAudioSettings.MAX_PENDING_MS
        })
    }

    @Test fun `AA wireless plan keeps its own target and ceiling`() {
        for ((target, _) in AndroidAutoWirelessAudioSettings.OPTIONS) {
            val plan = AudioBufferPolicy.plan(AudioPurpose.MEDIA, true, 48000, 2, 32768, 600,
                boundedWirelessCarPlay = true, wirelessTargetMs = target,
                wirelessCeilingMs = AndroidAutoWirelessAudioSettings.MAX_PENDING_MS)
            assertEquals(target, plan.prerollMs)
            assertEquals(3000, plan.pendingMs)
            assertEquals(576000, plan.trackBytes)
        }
    }
}
