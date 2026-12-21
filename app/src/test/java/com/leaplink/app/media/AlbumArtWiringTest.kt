package com.leaplink.app.media

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A capa chega ao painel pelos cinco caminhos: Android Auto com e sem fio (o mesmo
 * `AasdkSession`), Carlinkit e CarPlay direto com e sem fio (os canais iAP2 do cabo,
 * do túnel e do RFCOMM). E sempre por link, que é o que o AAOS lê.
 */
class AlbumArtWiringTest {

    @Test fun `served names are the generated ones only`() {
        assertEquals("art-1a.png", AlbumArtProvider.fileName(0x1a))
        assertTrue(AlbumArtProvider.isServedName(AlbumArtProvider.fileName(-1)))
        assertFalse(AlbumArtProvider.isServedName("../shared_prefs/app.xml"))
        assertFalse(AlbumArtProvider.isServedName("art-1a.png.tmp"))
        assertFalse(AlbumArtProvider.isServedName(null))
    }

    @Test fun `the session publishes the art as a link and the provider is declared`() {
        val manager = source("app/src/main/java/com/leaplink/app/media/OalMediaSessionManager.kt")
        assertTrue(manager.contains("METADATA_KEY_ALBUM_ART_URI"))
        assertTrue(manager.contains("METADATA_KEY_DISPLAY_ICON_URI"))
        val manifest = source("app/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains(".media.AlbumArtProvider"))
        assertTrue(manifest.contains("\${applicationId}.albumart"))
        // O painel desenha o ícone do serviço de mídia sobre a capa: vazio, não aparece.
        assertTrue(manifest.contains("android:icon=\"@drawable/ic_media_source_none\""))
    }

    @Test fun `every CarPlay iAP2 channel hands the artwork over`() {
        val carplay = "app/src/main/java/com/leaplink/app/transport/usb/carplay"
        val wired = source("$carplay/CarPlayUsbWiredStack.kt")
        val wireless = source("$carplay/CarPlayWirelessStack.kt")
        assertEquals(1, Regex("Iap2Session\\.open\\(").findAll(wired).count())
        assertEquals(1, Regex("artworkSink").findAll(wired).count())
        assertEquals(2, Regex("Iap2Session\\.open(Tunnel|Wireless)\\(").findAll(wireless).count())
        assertEquals(2, Regex("artworkSink").findAll(wireless).count())
    }

    @Test fun `Android Auto drops the previous track's art, Carlinkit and CarPlay only until the new one arrives`() {
        val session = source("app/src/main/java/com/leaplink/app/session/SessionManager.kt")
        // Android Auto (mensagem e reenvio); o CarPlay segura a anterior só com a nova a caminho.
        assertEquals(2, Regex("keepPreviousArt = false").findAll(session).count())
        assertTrue(session.contains("keepPreviousArt = pending"))
        assertTrue(session.contains("CarPlayNowPlaying.artworkFor("))
        val carlinkit = source("app/src/main/java/com/leaplink/app/carlinkit/session/CarlinkitSession.kt")
        assertTrue(carlinkit.contains("keepPreviousArt = keepPreviousArt"))
    }

    private fun source(path: String): String {
        val file = listOf(File(path), File("..", path)).firstOrNull(File::exists)
            ?: error("arquivo não encontrado: $path")
        return file.readText()
    }
}
