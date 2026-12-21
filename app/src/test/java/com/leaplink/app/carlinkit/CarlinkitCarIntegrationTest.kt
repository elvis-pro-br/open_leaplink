package com.leaplink.app.carlinkit

import android.view.KeyEvent
import com.leaplink.app.carlinkit.car.CarlinkitKeys
import com.leaplink.app.carlinkit.car.CarlinkitMediaState
import com.leaplink.app.carlinkit.protocol.CarlinkitMessage
import com.leaplink.app.carlinkit.protocol.CarlinkitParser
import com.leaplink.app.carlinkit.protocol.Command
import com.leaplink.app.carlinkit.protocol.MessageType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CarlinkitCarIntegrationTest {

    private fun media(subtype: Int, body: ByteArray): CarlinkitMessage.Media {
        val payload = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(subtype).array() + body
        return CarlinkitParser.parse(MessageType.MEDIA_DATA.id, payload) as CarlinkitMessage.Media
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    // ── Mídia ─────────────────────────────────────────────────────────────

    @Test fun `media messages carry json or an image`() {
        val song = media(1, """{"MediaSongName":"We Like To Party","MediaPlayStatus":1}""".toByteArray() + byteArrayOf(0))
        assertEquals("We Like To Party", song.fields?.get("MediaSongName")?.toString()?.trim('"'))
        val cover = media(3, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2))
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2), cover.image)
        assertNull(media(1, "não é json".toByteArray()).fields)
    }

    @Test fun `a broken song packet still gives title and album`() {
        fun text(m: CarlinkitMessage.Media, key: String) = (m.fields?.get(key) as? JsonPrimitive)?.content
        // Restos do buffer depois do NUL.
        val tail = media(1, """{"MediaSongName":"Faixa","MediaAlbumName":"Disco"}""".toByteArray() +
            byteArrayOf(0) + """me":"x"}""".toByteArray())
        assertEquals("Faixa", text(tail, "MediaSongName"))
        assertFalse(tail.loose)
        // Aspas e barra sem escape no nome.
        val quoted = media(1, """{"MediaSongName":"Song (12" Mix)","MediaArtistName":"AC\DC","MediaAlbumName":"Disco","MediaSongDuration":215000}""".toByteArray() + byteArrayOf(0))
        assertTrue(quoted.loose)
        assertEquals("Song (12\" Mix)", text(quoted, "MediaSongName"))
        assertEquals("AC\\DC", text(quoted, "MediaArtistName"))
        assertEquals("Disco", text(quoted, "MediaAlbumName"))
        assertEquals(215000L, (quoted.fields?.get("MediaSongDuration") as JsonPrimitive).long)
        val state = CarlinkitMediaState()
        val now = (state.onSong(quoted.fields!!) as CarlinkitMediaState.Change.Metadata).now
        assertEquals("Song (12\" Mix)", now.title)
        assertEquals(215000L, now.durationMs)
    }

    @Test fun `metadata arriving in pieces is assembled`() {
        val state = CarlinkitMediaState()
        state.onSong(json("""{"MediaSongName":"Faixa 1"}"""))
        val change = state.onSong(json("""{"MediaArtistName":"Artista"}"""))
        val now = (change as CarlinkitMediaState.Change.Metadata).now
        assertEquals("Faixa 1", now.title)
        assertEquals("Artista", now.artist)
    }

    @Test fun `a new song by the same artist keeps the artist the dongle did not resend`() {
        val state = CarlinkitMediaState()
        state.onSong(json("""{"MediaSongName":"Faixa 1","MediaArtistName":"A","MediaAlbumName":"D","MediaAPPName":"Spotify"}"""))
        state.onCover(byteArrayOf(1))
        val track = state.track
        // O que o dongle mandou no carro (16/10 14:26): título e álbum, sem o artista.
        val now = (state.onSong(json("""{"MediaSongName":"Faixa 2","MediaAlbumName":"E","MediaSongDuration":1000}""")) as CarlinkitMediaState.Change.Metadata).now
        assertEquals("A", now.artist)
        assertEquals("E", now.album)
        assertNull("a capa é da música anterior", now.cover)
        assertEquals("Spotify", now.app)
        assertEquals(track + 1, state.track)
    }

    @Test fun `a new artist without a title drops a title from another song`() {
        var now = 0L
        val state = CarlinkitMediaState { now }
        state.onSong(json("""{"MediaSongName":"Do It Again","MediaArtistName":"A"}"""))
        state.onCover(byteArrayOf(1))
        now = 28_000
        val next = (state.onSong(json("""{"MediaArtistName":"B"}""")) as CarlinkitMediaState.Change.Metadata).now
        assertNull(next.title)
        assertNull(next.cover)
        assertEquals("B", next.artist)
        // Título e artista em quadros seguidos são a mesma música: o título fica.
        state.onSong(json("""{"MediaSongName":"Faixa 2"}"""))
        now += 300
        val same = (state.onSong(json("""{"MediaArtistName":"C"}""")) as CarlinkitMediaState.Change.Metadata).now
        assertEquals("Faixa 2", same.title)
        assertEquals("C", same.artist)
    }

    @Test fun `position ticks are playback, not new metadata`() {
        val state = CarlinkitMediaState()
        state.onSong(json("""{"MediaSongName":"Faixa","MediaPlayStatus":1,"MediaSongPlayTime":1000}"""))
        val tick = state.onSong(json("""{"MediaSongPlayTime":2000}"""))
        assertEquals(CarlinkitMediaState.Change.Playback(true, 2000), tick)
        assertEquals(CarlinkitMediaState.Change.None, state.onSong(json("""{"MediaSongPlayTime":2000}""")))
        assertEquals(CarlinkitMediaState.Change.None, state.onSong(json("""{"MediaSongName":""}""")))
    }

    // ── Teclas ────────────────────────────────────────────────────────────

    @Test fun `media keys fire on press only`() {
        assertEquals(listOf(Command.NEXT), CarlinkitKeys.commands(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN))
        assertEquals(emptyList<Command>(), CarlinkitKeys.commands(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_UP))
        assertEquals(emptyList<Command>(), CarlinkitKeys.commands(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, repeat = 1))
    }

    @Test fun `voice and select send press and release`() {
        assertEquals(listOf(Command.SIRI), CarlinkitKeys.commands(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN))
        assertEquals(listOf(Command.SIRI_BUTTON_UP), CarlinkitKeys.commands(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_UP))
        assertEquals(listOf(Command.SELECT_UP), CarlinkitKeys.commands(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.ACTION_UP))
    }

    @Test fun `keys that are not the dongle's pass through`() {
        assertNull(CarlinkitKeys.commands(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN))
        assertNull(CarlinkitKeys.commands(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN))
        assertEquals(Command.PLAY_PAUSE, CarlinkitKeys.mediaCommand(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertNull(CarlinkitKeys.mediaCommand(KeyEvent.KEYCODE_VOLUME_UP))
    }

}
