package com.leaplink.app.ui.theme

import com.leaplink.app.data.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AppUiScaleTest {

    @Test fun `default is sized for the C10 panel and is the app default`() {
        assertEquals(AppUiScale.MUITO_PEQUENO, AppUiScale.DEFAULT)
        assertEquals(220, AppUiScale.DEFAULT_DPI)
        assertEquals(AppUiScale.DEFAULT_DPI, AppPreferences.DEFAULT_UI_DENSITY_DPI)
    }

    @Test fun `app screens and projection have independent scales`() {
        // A projecao usa 180 desde 21/10/2026 (240 ficava grande em 1280x720); as
        // telas do app tem o proprio valor e nao herdam o da projecao.
        assertEquals(180, AppPreferences.DEFAULT_AA_DPI)
        assertNotEquals(AppPreferences.DEFAULT_AA_DPI, AppPreferences.DEFAULT_UI_DENSITY_DPI)
    }

    @Test fun `steps are ordered and round-trip`() {
        assertEquals(listOf(-2, -1, 0, 1, 2), AppUiScale.ordered.map { it.step })
        AppUiScale.entries.forEach { assertEquals(it, AppUiScale.fromDpi(it.dpi)) }
    }

    @Test fun `values saved by older versions land on the nearest step`() {
        assertEquals(AppUiScale.MUITO_PEQUENO, AppUiScale.fromDpi(240))  // padrao da 0.3.5
        assertEquals(AppUiScale.GRANDE, AppUiScale.fromDpi(360))
        assertEquals(AppUiScale.DEFAULT, AppUiScale.fromDpi(0))
    }
}
