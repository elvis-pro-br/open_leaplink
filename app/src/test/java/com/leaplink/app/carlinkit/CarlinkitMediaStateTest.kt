package com.leaplink.app.carlinkit

import com.leaplink.app.carlinkit.car.CarlinkitMediaState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** As sequências do dongle no carro (16/10 15:03), na ordem em que chegaram. */
class CarlinkitMediaStateTest {
    private var now = 1_000L
    private val state = CarlinkitMediaState { now }

    private fun song(text: String) = state.onSong(Json.parseToJsonElement(text).jsonObject)

    @Test fun `the title that comes as lyrics is the title`() {
        song("""{"MediaSongName":"Faixa 1","MediaAlbumName":"Disco","MediaArtistName":"A","MediaSongDuration":200000}""")
        state.onCover(byteArrayOf(1))
        now += 5_000
        song("""{"MediaSongDuration":180000,"MediaSongPlayTime":0}""")
        song("""{"MediaLyrics":"Faixa 2","MediaArtistName":"B","MediaSongPlayTime":0}""")
        val shown = state.current
        assertEquals("Faixa 2", shown.title)
        assertEquals("B", shown.artist)
        assertNull("o álbum era da anterior", shown.album)
        assertNull(shown.cover)
    }

    @Test fun `going back to a lyrics song brings only the artist, and the title comes from memory`() {
        song("""{"MediaLyrics":"Faixa L","MediaArtistName":"L"}""")
        now += 5_000
        state.expectNewTrack()
        song("""{"MediaSongName":"Faixa S","MediaAlbumName":"Disco","MediaArtistName":"S"}""")
        now += 5_000
        state.expectNewTrack()
        song("""{"MediaArtistName":"L","MediaSongPlayTime":0}""")
        assertEquals("Faixa L", state.current.title)
        assertNull(state.current.album)
    }

    @Test fun `a lyric line changing on its own keeps the song and its cover`() {
        song("""{"MediaLyrics":"Linha 1","MediaArtistName":"A"}""")
        state.onCover(byteArrayOf(1))
        val track = state.track
        now += 3_000
        song("""{"MediaLyrics":"Linha 2"}""")
        assertEquals("Linha 2", state.current.title)
        assertEquals(track, state.track)
        assertTrue(state.current.cover != null)
    }

    @Test fun `a duration alone does not open the panel`() {
        song("""{"MediaSongName":"Faixa 1","MediaArtistName":"A","MediaSongDuration":200000}""")
        val change = song("""{"MediaSongDuration":180000,"MediaSongPlayTime":0}""")
        assertTrue(change is CarlinkitMediaState.Change.Playback)
    }

    @Test fun `the provisional cover is learned and ignored after that`() {
        val placeholder = byteArrayOf(9, 9)
        song("""{"MediaSongName":"Faixa 1","MediaArtistName":"A"}""")
        state.onCover(placeholder)
        now += 100
        state.onCover(byteArrayOf(1))
        now += 5_000
        song("""{"MediaSongName":"Faixa 2","MediaArtistName":"B"}""")
        assertEquals(CarlinkitMediaState.Change.None, state.onCover(placeholder))
        assertNull(state.current.cover)
        assertTrue(state.onCover(byteArrayOf(2)) is CarlinkitMediaState.Change.Metadata)
    }

    @Test fun `dirty text is cleaned and multi-line lyrics are not a title`() {
        assertEquals("Song A", CarlinkitMediaState.clean(" Song\u0000  A​\r "))
        song("""{"MediaLyrics":"verso 1\nverso 2","MediaArtistName":"A"}""")
        assertNull(state.current.title)
    }
}
