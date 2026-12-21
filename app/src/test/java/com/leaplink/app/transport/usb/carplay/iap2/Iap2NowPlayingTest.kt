package com.leaplink.app.transport.usb.carplay.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2NowPlayingTest {

    private fun update(block: Iap2BodyBuilder.() -> Unit) = Iap2Messages.buildRaw(0x5001, block)

    @Test fun `partial updates add up to the whole track`() {
        val now = Iap2NowPlaying()
        val first = now.observe(update { group(0) { string(1, "You Were Right") } }, 0)!!
        assertEquals("You Were Right", first.title)
        assertNull(first.artist)
        val second = now.observe(update {
            group(0) { string(12, "RÜFÜS DU SOL"); string(6, "Bloom"); u32(4, 245_000) }
            group(1) { u8(0, 1) }
        }, 1)!!
        assertEquals("You Were Right", second.title)
        assertEquals("RÜFÜS DU SOL", second.artist)
        assertEquals("Bloom", second.album)
        assertEquals(245_000L, second.durationMs)
        assertTrue(second.playing)
    }

    @Test fun `steady position ticks are not news, a pause and a seek are`() {
        val now = Iap2NowPlaying()
        now.observe(update { group(0) { string(1, "Faixa") }; group(1) { u8(0, 1); u32(1, 10_000) } }, 0)
        assertNull(now.observe(update { group(1) { u32(1, 10_500) } }, 500))
        val paused = now.observe(update { group(1) { u8(0, 2) } }, 600)!!
        assertFalse(paused.playing)
        val seek = now.observe(update { group(1) { u32(1, 60_000) } }, 700)!!
        assertEquals(60_000L, seek.positionMs)
    }

    @Test fun `the artwork transfer follows the track and stays when the iPhone does not resend it`() {
        val now = Iap2NowPlaying()
        val first = now.observe(update { group(0) { string(1, "Uma"); u8(26, 7) } }, 0)!!
        assertEquals(7, first.artworkId)
        // O artista chega depois, sem repetir o id: a capa continua a mesma.
        assertEquals(7, now.observe(update { group(0) { string(12, "Artista") } }, 1)!!.artworkId)
        assertEquals(9, now.observe(update { group(0) { string(1, "Outra"); u8(26, 9) } }, 2)!!.artworkId)
        // Radio Garden: outra estação na mesma cidade, a mesma imagem, nenhum id novo.
        assertEquals(9, now.observe(update { group(0) { string(1, "Mesma cidade") } }, 3)!!.artworkId)
    }

    @Test fun `artwork is matched to the track by transfer id`() {
        val store = com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying
        store.clear()
        val track = Iap2NowPlaying.Snapshot("T", null, null, null, true, 0, artworkId = 3)
        assertNull(store.artworkFor(track, store.artwork.value))
        assertTrue(store.artworkPending(track, store.artwork.value))
        store.publishArtwork(Iap2ArtworkTransfer(2, byteArrayOf(1)))
        assertNull(store.artworkFor(track, store.artwork.value))
        store.publishArtwork(Iap2ArtworkTransfer(3, byteArrayOf(4, 5)))
        assertEquals(2, store.artworkFor(track, store.artwork.value)!!.size)
        val withArt = store.panelKey(track, store.artwork.value)
        assertEquals(withArt, store.panelKey(track.copy(playing = false, positionMs = 9_000), store.artwork.value))
        store.publishArtwork(Iap2ArtworkTransfer(3, ByteArray(0)))
        assertNull(store.artworkFor(track, store.artwork.value))
        // Vazia é "sem capa", não "a caminho": limpa em vez de segurar a anterior.
        assertFalse(store.artworkPending(track, store.artwork.value))
        assertTrue(withArt != store.panelKey(track, store.artwork.value))
        assertNull(store.artworkFor(track.copy(artworkId = null), store.artwork.value))
        store.clear()
        assertTrue(store.artwork.value.isEmpty())
    }

    @Test fun `nothing to show before any text and other messages are ignored`() {
        val now = Iap2NowPlaying()
        assertNull(now.observe(update { group(1) { u8(0, 1) } }, 0))
        assertNull(now.observe(Iap2Messages.buildRaw(0x5201) {}, 0))
    }
}
