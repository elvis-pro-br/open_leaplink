package com.leaplink.app.ui.projection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiScanWarningTest {
    @Test fun `shows at three percent with wifi on in wireless only`() {
        val w = WifiScanWarning()
        assertFalse(w.update(0, wireless = false, wifiOn = true, windowFull = true, lossPct = 10f))
        assertFalse(w.update(0, wireless = true, wifiOn = false, windowFull = true, lossPct = 10f))
        assertFalse(w.update(0, wireless = true, wifiOn = true, windowFull = true, lossPct = 2.9f))
        assertFalse(w.update(0, wireless = true, wifiOn = true, windowFull = false, lossPct = 3f))
        assertTrue(w.update(0, wireless = true, wifiOn = true, windowFull = true, lossPct = 3f))
    }

    @Test fun `stays while degraded and hides after thirty stable seconds`() {
        val w = WifiScanWarning()
        assertTrue(w.update(0, true, true, true, 5f))
        // Degradada por muito tempo: continua.
        assertTrue(w.update(120_000, true, true, true, 5f))
        assertTrue(w.update(121_000, true, true, true, 1f))
        // Uma recaída zera a contagem de estabilidade.
        assertTrue(w.update(140_000, true, true, true, 4f))
        assertTrue(w.update(141_000, true, true, true, 0f))
        assertTrue(w.update(141_000 + WifiScanWarning.STABLE_MS - 1, true, true, true, 0f))
        assertFalse(w.update(141_000 + WifiScanWarning.STABLE_MS, true, true, true, 0f))
        assertEquals("30 s estável", w.lastHideReason)
        // Sem espera depois de sumir por estabilidade: degradou de novo, volta.
        assertTrue(w.update(200_000, true, true, true, 6f))
    }

    @Test fun `turning wifi off hides it`() {
        val w = WifiScanWarning()
        assertTrue(w.update(0, true, true, true, 5f))
        assertFalse(w.update(1_000, true, false, true, 5f))
        assertEquals("Wi-Fi desligado", w.lastHideReason)
    }

    @Test fun `a tap waits before coming back and a new wireless session resets it`() {
        val w = WifiScanWarning()
        assertTrue(w.update(0, true, true, true, 5f))
        w.dismiss(1_000)
        assertFalse(w.update(2_000, true, true, true, 5f))
        assertFalse(w.update(1_000 + WifiScanWarning.COOLDOWN_MS - 1, true, true, true, 5f))
        assertTrue(w.update(1_000 + WifiScanWarning.COOLDOWN_MS, true, true, true, 5f))
        w.dismiss(400_000)
        assertFalse(w.update(401_000, false, false, false, 0f))
        assertTrue(w.update(402_000, true, true, true, 5f))
    }
}
