package com.leaplink.app.cluster.panel

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A música para a tela "tocando agora" do painel do motorista.
 *
 * Espelho do que [com.leaplink.app.media.OalMediaSessionManager] já publica para o
 * card da central (a capa já vem reduzida), mais o app de origem, que o card não tem.
 */
object PanelNowPlaying {
    data class Track(
        val title: String,
        val artist: String?,
        val album: String?,
        val durationMs: Long?,
        val art: Bitmap?,
        val playing: Boolean = false,
        val positionMs: Long = 0L,
        /** Quando [positionMs] valia; a tela anda a barra a partir daqui enquanto [playing]. */
        val positionAtMs: Long = System.currentTimeMillis(),
    )

    private val trackMutable = MutableStateFlow<Track?>(null)
    val track: StateFlow<Track?> = trackMutable.asStateFlow()

    private val appMutable = MutableStateFlow<String?>(null)
    /** "Spotify", "Música"...; `null` quando o protocolo não disse. */
    val app: StateFlow<String?> = appMutable.asStateFlow()

    fun metadata(title: String?, artist: String?, album: String?, durationMs: Long?, art: Bitmap?) {
        if (title.isNullOrBlank()) {
            trackMutable.value = null
            return
        }
        val previous = trackMutable.value
        val sameTrack = previous?.title == title && previous.artist == artist
        trackMutable.value = Track(
            title = title,
            artist = artist?.takeIf { it.isNotBlank() },
            album = album?.takeIf { it.isNotBlank() },
            durationMs = durationMs?.takeIf { it > 0 } ?: previous?.durationMs?.takeIf { sameTrack },
            art = art,
            playing = previous?.playing ?: false,
            positionMs = if (sameTrack) previous!!.positionMs else 0L,
            positionAtMs = if (sameTrack) previous!!.positionAtMs else System.currentTimeMillis(),
        )
    }

    fun playback(playing: Boolean, positionMs: Long) {
        val current = trackMutable.value ?: return
        trackMutable.value = current.copy(playing = playing, positionMs = positionMs, positionAtMs = System.currentTimeMillis())
    }

    fun app(name: String?) {
        appMutable.value = name?.takeIf { it.isNotBlank() }
    }

    fun clear() {
        trackMutable.value = null
        appMutable.value = null
    }
}
