package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.video.CarPlayResolution
import com.leaplink.app.video.CarPlayVideoSettings
import com.leaplink.app.video.ProjectionFrameRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Resolução e FPS escolhidos pelo usuário, cada protocolo com o seu (18/10/2026). */
class CarPlayVideoFormatTest {
    @Test fun `automatic keeps the old caps for cable and wireless`() {
        assertEquals(2560 to 1176, CarPlayAccessory.videoSizeFor(2560, 1176, resolution = CarPlayResolution.AUTO))
        assertEquals(1920 to 882, CarPlayAccessory.videoSizeFor(2560, 1176, wireless = true, resolution = CarPlayResolution.AUTO))
    }

    @Test fun `a chosen resolution caps both transports and keeps the screen proportion`() {
        assertEquals(1280 to 588, CarPlayAccessory.videoSizeFor(2560, 1176, resolution = CarPlayResolution.HD))
        assertEquals(1920 to 882, CarPlayAccessory.videoSizeFor(2560, 1176, resolution = CarPlayResolution.FULL_HD))
        // 2K também no sem fio, se o usuário pedir; nunca acima do quadro da tela.
        assertEquals(2560 to 1176, CarPlayAccessory.videoSizeFor(2560, 1176, wireless = true, resolution = CarPlayResolution.QHD))
        assertEquals(1340 to 800, CarPlayAccessory.videoSizeFor(1340, 800, resolution = CarPlayResolution.QHD))
    }

    @Test fun `each protocol has its own frame rate default`() {
        assertEquals(60, CarPlayVideoSettings.DEFAULT_FPS)
        assertEquals(30, ProjectionFrameRate.DEFAULT_ANDROID_AUTO_FPS)
        assertEquals(listOf(30, 60), CarPlayVideoSettings.FPS_OPTIONS)
        assertEquals(listOf(30, 60), ProjectionFrameRate.OPTIONS)
    }

    @Test fun `CarPlay announces its own frame rate, not the Android Auto one`() {
        val accessory = projectFile("app/src/main/java/com/leaplink/app/transport/usb/carplay/CarPlayAccessory.kt").readText()
        assertTrue(accessory.contains("fps = com.leaplink.app.video.CarPlayVideoSettings.fps.value"))
        val info = projectFile("app/src/main/java/com/leaplink/app/transport/usb/carplay/airplay/AirPlayInfoPlist.kt").readText()
        assertTrue(!info.contains("ProjectionFrameRate.cap("))
        val session = projectFile("app/src/main/java/com/leaplink/app/session/SessionManager.kt").readText()
        assertTrue(session.contains("ProjectionFrameRate.capAndroidAuto(videoFps)"))
    }

    private fun projectFile(path: String): File {
        var dir = File(System.getProperty("user.dir") ?: error("user.dir unavailable"))
        repeat(8) {
            val candidate = File(dir, path)
            if (candidate.isFile) return candidate
            dir = dir.parentFile ?: return@repeat
        }
        error("Could not locate $path")
    }
}
