package com.leaplink.app.video

import org.junit.Assert.assertEquals
import org.junit.Test

class UiScaleLevelTest {

    @Test fun `the scale runs from 120 to 360 ppp in five steps`() {
        assertEquals(
            listOf(120, 180, 240, 300, 360),
            UiScaleLevel.ordered.map { it.dpi },
        )
        assertEquals(
            listOf(-2, -1, 0, 1, 2),
            UiScaleLevel.ordered.map { it.step },
        )
    }

    @Test fun `the default is the middle step and matches the stored default`() {
        assertEquals(UiScaleLevel.MEDIO, UiScaleLevel.DEFAULT)
        assertEquals(0, UiScaleLevel.DEFAULT.step)
        assertEquals(UiScaleLevel.DEFAULT.dpi, UiScaleLevel.DEFAULT_DPI)
    }

    @Test fun `a stored density resolves to its own step`() {
        UiScaleLevel.entries.forEach { level ->
            assertEquals(level, UiScaleLevel.fromDpi(level.dpi))
        }
    }

    @Test fun `densities from older installs snap to the nearest step`() {
        // 160 era o padrão manual anterior; 131 foi o que o auto-DPI mediu na
        // LeapOS do C10 em campo. Nenhum dos dois pode cair silenciosamente no
        // padrão — o usuário veria o controle apontando para "Médio" com a
        // tela ainda pequena.
        assertEquals(UiScaleLevel.PEQUENO, UiScaleLevel.fromDpi(160))
        assertEquals(UiScaleLevel.MUITO_PEQUENO, UiScaleLevel.fromDpi(131))
        assertEquals(UiScaleLevel.MUITO_GRANDE, UiScaleLevel.fromDpi(480))
    }

    @Test fun `an unset density falls back to the default`() {
        assertEquals(UiScaleLevel.DEFAULT, UiScaleLevel.fromDpi(0))
        assertEquals(UiScaleLevel.DEFAULT, UiScaleLevel.fromDpi(-1))
    }

    @Test fun `steps outside the scale resolve to the default`() {
        assertEquals(UiScaleLevel.GRANDE, UiScaleLevel.fromStep(1))
        assertEquals(UiScaleLevel.DEFAULT, UiScaleLevel.fromStep(7))
    }

    @Test fun `the summary names the level and the density`() {
        assertEquals("Médio · 240 ppp", UiScaleLevel.MEDIO.summary)
    }
}
