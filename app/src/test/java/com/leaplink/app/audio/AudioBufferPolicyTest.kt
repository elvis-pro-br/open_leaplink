package com.leaplink.app.audio

import com.leaplink.app.transport.AudioPurpose
import org.junit.Assert.*
import org.junit.Test

class AudioBufferPolicyTest {
    @Test fun `WCP defaults to 1000 with one fixed 3000 ms ceiling`() {
        val plan = AudioBufferPolicy.plan(AudioPurpose.MEDIA, true, 48000, 2, 32768, 600, true)
        assertEquals(1000, plan.prerollMs)
        assertEquals(3000, plan.pendingMs)
        assertEquals(576000, plan.trackBytes)
        assertEquals(48000, AudioBufferPolicy.wirelessReserveFrames(plan, 48000))
    }
    @Test fun `WCP targets change the reserve without changing the ceiling`() {
        for (target in listOf(500, 1000, 1500, 2000)) {
            val plan = AudioBufferPolicy.plan(AudioPurpose.MEDIA, true, 48000, 2, 32768, 600,
                boundedWirelessCarPlay = true, wirelessTargetMs = target)
            assertEquals(target, plan.prerollMs)
            assertEquals(3000, plan.pendingMs)
            assertEquals(576000, plan.trackBytes)
            assertEquals(48 * target, AudioBufferPolicy.wirelessReserveFrames(plan, 48000))
        }
    }
    @Test fun `WCP names defaults and invalid saved values use the new target semantics`() {
        assertEquals(listOf(500 to "Baixo", 1000 to "Médio", 1500 to "Alto", 2000 to "Máximo"), CarPlayWirelessAudioSettings.OPTIONS)
        assertEquals(1000, CarPlayWirelessAudioSettings.DEFAULT_TARGET_MS)
        assertEquals(500, CarPlayWirelessAudioSettings.sanitize(Int.MIN_VALUE))
        assertEquals(2000, CarPlayWirelessAudioSettings.sanitize(Int.MAX_VALUE))
        assertEquals(1500, CarPlayWirelessAudioSettings.sanitize(1300))
        assertEquals(500, CarPlayWirelessAudioSettings.sanitize(600))
    }
    @Test fun `WCP resumes after an underrun below every target and keeps the late burst under the ceiling`() {
        assertTrue(CarPlayWirelessAudioSettings.OPTIONS.all { it.first >= CarPlayWirelessAudioSettings.RESUME_MS })
        // 29/10/2026: teto de 3000 ms, o maior alvo mais 1 s de travada.
        assertTrue(CarPlayWirelessAudioSettings.OPTIONS.all { it.first + 1000 <= CarPlayWirelessAudioSettings.MAX_PENDING_MS })
    }
    @Test fun `WCP native floor remains aligned when it exceeds the desired budget`() {
        val plan = AudioBufferPolicy.plan(AudioPurpose.MEDIA, true, 48000, 2, 700001, 600, true)
        assertEquals(700004, plan.trackBytes)
        assertTrue(AudioBufferPolicy.wirelessReserveFrames(plan, 48000) * 4 >= 700001)
    }
    @Test fun `Android Auto keeps its independent 500 1000 reserve and 2000 native request`() {
        val plan = AudioBufferPolicy.plan(AudioPurpose.MEDIA, true, 48000, 2, 32768, 1000, false)
        assertEquals(500, plan.prerollMs)
        assertEquals(1000, plan.pendingMs)
        assertEquals(384000, plan.trackBytes)
    }
    @Test fun `USB music has automatic 200 ms total budget and 100 ms desired reserve`() {
        val plan = AudioBufferPolicy.plan(AudioPurpose.MEDIA, false, 48000, 2, 3840, 1500)
        assertEquals(100, plan.prerollMs)
        assertEquals(200, plan.pendingMs)
        assertEquals(3840, plan.trackBytes)
        assertEquals(960, plan.targetFrames)
    }
    @Test fun `wireless music keeps configured tolerant accumulation`() {
        for (ms in listOf(500, 1000, 1500)) {
            val plan = AudioBufferPolicy.plan(AudioPurpose.MEDIA, true, 48000, 2, 32768, ms)
            assertEquals(ms, plan.pendingMs)
            assertEquals(ms / 2, plan.prerollMs)
            assertTrue(plan.trackBytes >= 192 * (ms + 1000))
        }
    }
    @Test fun `voice never inherits music buffer in either transport`() {
        for (purpose in AudioPurpose.entries.filter { it != AudioPurpose.MEDIA }) {
            for (buffered in listOf(false, true)) {
                val plan = AudioBufferPolicy.plan(purpose, buffered, 16000, 1, 640, 1500)
                assertEquals(0, plan.prerollMs)
                assertEquals(AudioBufferPolicy.queueMs(purpose), plan.pendingMs)
                assertEquals(640, plan.trackBytes)
            }
        }
    }
    @Test fun `speech gets a longer queue than calls`() {
        assertEquals(400, AudioBufferPolicy.queueMs(AudioPurpose.NAVIGATION))
        assertEquals(400, AudioBufferPolicy.queueMs(AudioPurpose.ASSISTANT))
        assertEquals(60, AudioBufferPolicy.queueMs(AudioPurpose.PHONE_CALL))
        assertEquals(60, AudioBufferPolicy.queueMs(AudioPurpose.ALERT))
    }

    @Test fun `HAL minimum remains authoritative and is frame aligned`() {
        val plan = AudioBufferPolicy.plan(AudioPurpose.MEDIA, false, 48000, 2, 32769, 1000)
        assertEquals(32772, plan.trackBytes)
        assertEquals(8193, plan.targetFrames)
        assertEquals(plan.trackBytes, plan.targetFrames * 4)
    }

    @Test fun `C10 observed music and voice formats cannot shrink below their reported minimum`() {
        val formats = listOf(
            Triple(AudioPurpose.MEDIA, Pair(48000, 2), 15376),
            Triple(AudioPurpose.PHONE_CALL, Pair(32000, 1), 5136),
            Triple(AudioPurpose.NAVIGATION, Pair(8000, 2), 2592),
        )
        for ((purpose, format, minimum) in formats) {
            val (rate, channels) = format
            val plan = AudioBufferPolicy.plan(purpose, false, rate, channels, minimum, 1000)
            assertEquals(minimum, plan.targetFrames * channels * 2)
            assertEquals(if (purpose == AudioPurpose.MEDIA) 100 else 0, plan.prerollMs)
            assertEquals(when (purpose) {
                AudioPurpose.MEDIA -> 200
                AudioPurpose.NAVIGATION -> 400
                else -> 60
            }, plan.pendingMs)
        }
    }

    @Test fun `effective real time frame limit stays aligned and never below creation minimum`() {
        for (rate in listOf(8000, 16000, 24000, 32000, 44100, 48000)) {
            for (channels in 1..2) {
                for (minimum in listOf(1, 639, 640, 3840, 5136, 15376, 32769)) {
                    val plan = AudioBufferPolicy.plan(AudioPurpose.MEDIA, false, rate, channels, minimum, 500)
                    val effectiveBytes = plan.targetFrames * channels * 2
                    assertTrue(effectiveBytes >= minimum)
                    assertEquals(plan.trackBytes, effectiveBytes)
                }
            }
        }
    }
}
