package com.leaplink.app.ui.settings

import com.leaplink.app.ui.theme.ThemeAccent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbientScaleTest {
    @Test fun `the marker comes back where the color was picked`() {
        listOf(0f, 0.04f, 0.1f, 0.29f, 0.45f, 0.6f, 0.79f, 0.9f, 1f).forEach { position ->
            val back = AmbientScale.positionOf(AmbientScale.accentAt(position))
            assertEquals("position $position", position, back, 0.01f)
        }
    }

    @Test fun `the left end is white and turns the theme neutral`() {
        val white = AmbientScale.colorAt(0f)
        assertEquals(1f, white.red, 0.001f)
        assertEquals(1f, white.green, 0.001f)
        assertEquals(1f, white.blue, 0.001f)
        assertEquals(0f, AmbientScale.accentAt(0f).chroma, 0.001f)
    }

    @Test fun `colored part keeps the theme saturation`() {
        assertEquals(1f, AmbientScale.accentAt(0.5f).chroma, 0.001f)
    }

    @Test fun `the original green sits on the teal end`() {
        assertTrue(AmbientScale.positionOf(null) > 0.9f)
        assertEquals(AmbientScale.positionOf(null), AmbientScale.positionOf(ThemeAccent(ThemeAccent.BASE_HUE)), 0f)
    }
}
