package com.leaplink.app.cluster.panel

import com.leaplink.app.audio.AudioStreamFormats
import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.session.ProjectionPhoneLabel
import com.leaplink.app.video.ProjectionDensity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClusterHostScreensTest {
    @Test fun `connection time reads as minutes and seconds, then hours`() {
        assertEquals("0 min 00 s", duration(0))
        assertEquals("12 min 05 s", duration(725_000))
        assertEquals("1 h 03 min", duration(3_780_000))
        assertEquals("0 min 00 s", duration(-5_000))
    }

    @Test fun `video bitrate reads in kbit or Mbit per second`() {
        assertEquals("691 kbit/s", bitrate(691))
        assertEquals("2,7 Mbit/s", bitrate(2663))
    }

    @Test fun `audio format reads as rate and layout`() {
        assertEquals("48 kHz estéreo", AudioStreamFormats.describe(AudioStreamFormats.Format(48_000, 2)))
        assertEquals("44,1 kHz estéreo", AudioStreamFormats.describe(AudioStreamFormats.Format(44_100, 2)))
        assertEquals("16 kHz mono", AudioStreamFormats.describe(AudioStreamFormats.Format(16_000, 1)))
    }

    @Test fun `announced dpi follows the chosen resolution when the layout width is fixed`() {
        assertEquals(240, ProjectionDensity.dpiFor(ProjectionDensity.Announced(240), 1920))
        assertEquals(160, ProjectionDensity.dpiFor(ProjectionDensity.Announced(320, layoutWidthDp = 1280), 1280))
        assertNull(ProjectionDensity.dpiFor(null, 1280))
    }

    @Test fun `phone name only applies to the same protocol and route`() {
        val chosen = ProjectionPhoneLabel.Chosen("iPhone de Fulano", ProtocolKind.CARPLAY, wireless = true)
        assertEquals("iPhone de Fulano", ProjectionPhoneLabel.nameFor(chosen, ProtocolKind.CARPLAY, wireless = true))
        assertNull(ProjectionPhoneLabel.nameFor(chosen, ProtocolKind.CARPLAY, wireless = false))
        assertNull(ProjectionPhoneLabel.nameFor(chosen, ProtocolKind.ANDROID_AUTO, wireless = true))
    }
}
