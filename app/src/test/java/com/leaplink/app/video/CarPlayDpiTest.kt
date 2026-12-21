package com.leaplink.app.video

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayDpiTest {
    @After fun reset() = CarPlayVideoSettings.updateDpi(0)

    @Test fun `automatic uses the panel dpi`() {
        CarPlayVideoSettings.updateDpi(0)
        assertEquals(160, CarPlayVideoSettings.effectiveDpi(160))
    }

    @Test fun `a chosen dpi replaces the panel dpi`() {
        CarPlayVideoSettings.updateDpi(240)
        assertEquals(240, CarPlayVideoSettings.effectiveDpi(160))
    }

    @Test fun `slider runs from 120 to 320 in steps of 20`() {
        assertEquals(9, CarPlayVideoSettings.DPI_SLIDER_STEPS) // 11 posições: 120, 140 … 320
        assertEquals(120, CarPlayVideoSettings.snapDpi(100f))
        assertEquals(140, CarPlayVideoSettings.snapDpi(131f))
        assertEquals(320, CarPlayVideoSettings.snapDpi(400f))
        // A faixa do Android Auto, pela mesma regra do slider.
        assertEquals(240, snapToStep(249f, 120, 360, 20))
        assertEquals(360, snapToStep(999f, 120, 360, 20))
        assertEquals(true, CarPlayVideoSettings.isValidDpi(260))
        assertEquals(false, CarPlayVideoSettings.isValidDpi(250))
    }

    @Test fun `legacy automatic shows the default on the slider`() {
        assertEquals(160, CarPlayVideoSettings.sliderDpi(0))
        assertEquals(200, CarPlayVideoSettings.sliderDpi(200))
    }
}
