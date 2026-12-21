package com.leaplink.app.carlinkit.car

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** O que toca agora, como o player da central mostra. */
data class NowPlaying(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val app: String? = null,
    val durationMs: Long = 0,
    val positionMs: Long = 0,
    val playing: Boolean = false,
    val cover: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean = other is NowPlaying && title == other.title &&
        artist == other.artist && album == other.album && app == other.app &&
        durationMs == other.durationMs && positionMs == other.positionMs && playing == other.playing &&
        cover.contentEquals(other.cover)

    override fun hashCode(): Int = listOf(title, artist, album, app, durationMs, positionMs, playing).hashCode() +
        (cover?.contentHashCode() ?: 0)
}

/**
 * Junta os metadados que o celular manda aos pedaços.
 *
 * O dongle repassa só o que mudou, e de um jeito próprio (carro, 16/10 15:03,
 * comparado com o CarPlay direto na mesma música):
 *
 * - **Título na "letra"**: em metade das músicas do CarPlay o título vem em
 *   `MediaLyrics`, sem `MediaSongName` nem álbum. É o título mesmo: o mesmo hash
 *   que o CarPlay direto mostrou. Uma linha curta na letra vira o título.
 * - **Campo repetido não vem**: duas músicas do mesmo artista chegam sem o
 *   artista; voltar a uma música de "letra" traz só o artista, porque a letra
 *   guardada no dongle é a mesma. O artista continua; o título dessa volta sai
 *   da letra que já veio com esse artista ([lyricTitles]).
 * - **Capa provisória**: antes da capa certa vem às vezes sempre a mesma imagem
 *   (`225b8b34`, em 10 músicas diferentes). A capa trocada por outra em menos de
 *   [PLACEHOLDER_MS] na mesma música vira provisória e é ignorada dali em diante.
 * - **Texto sujo**: espaços, quebras e caracteres de controle saem ([clean]).
 *
 * Uma música nova (título novo depois de duração nova, de próxima/anterior —
 * [expectNewTrack] — ou com artista novo) apaga título, álbum e capa da anterior;
 * o artista fica até vir outro. A letra que muda sozinha só troca o texto.
 * Um artista novo sem título e sem letra conhecida apaga o título que já tem mais
 * de [STALE_TITLE_MS] (carro, 15/10 23:22). A duração sozinha não é metadado
 * novo: ela chega antes do nome e abriria o painel com a música pela metade.
 */
class CarlinkitMediaState(private val nowMs: () -> Long = System::currentTimeMillis) {
    private var titleAtMs = 0L
    private var boundary = false
    private var coverAtMs = 0L
    private var coverTrack = -1
    private val placeholders = mutableSetOf<Int>()
    private val lyricTitles = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 64
    }

    var current = NowPlaying()
        private set

    /** Muda a cada música nova; a capa é dela. */
    var track = 0
        private set

    sealed class Change {
        /** Título, artista, álbum, app ou capa mudaram. */
        data class Metadata(val now: NowPlaying) : Change()

        /** Só tocando/pausado, a posição ou a duração mudaram. */
        data class Playback(val playing: Boolean, val positionMs: Long) : Change()

        data object None : Change()
    }

    /** Próxima ou anterior foi pedida: o próximo nome que chegar é de outra música. */
    @Synchronized fun expectNewTrack() {
        boundary = true
    }

    @Synchronized fun onSong(fields: JsonObject): Change {
        val old = current
        val now = nowMs()
        val songName = fields.text("MediaSongName")
        val lyric = fields.text("MediaLyrics")?.takeIf { it.length <= MAX_LYRIC_TITLE && '\n' !in it }
        val artist = fields.text("MediaArtistName")
        val duration = fields.long("MediaSongDuration")
        if (duration != null && old.durationMs > 0 && duration != old.durationMs) boundary = true
        if (lyric != null && artist != null) lyricTitles[artist] = lyric
        val artistChanged = artist != null && artist != old.artist
        val title = songName ?: lyric ?: artist?.takeIf { artistChanged }?.let(lyricTitles::get)
        val newTrack = when {
            title != null -> title != old.title && (songName != null || boundary || artistChanged)
            artistChanged -> old.title != null && now - titleAtMs > STALE_TITLE_MS
            else -> false
        }
        if (songName != null || lyric != null || artist != null) boundary = false
        if (title != null) titleAtMs = now
        var base = old
        if (newTrack) {
            track++
            base = base.copy(title = null, album = null, cover = null)
        }
        base = base.copy(
            title = title ?: base.title,
            artist = artist ?: base.artist,
            album = fields.text("MediaAlbumName") ?: base.album,
            app = fields.text("MediaAPPName") ?: base.app,
            durationMs = duration ?: base.durationMs,
            positionMs = fields.long("MediaSongPlayTime") ?: base.positionMs,
            playing = fields.int("MediaPlayStatus")?.let { it == 1 } ?: base.playing,
        )
        current = base
        return classify(old, base)
    }

    @Synchronized fun onCover(image: ByteArray): Change {
        val old = current
        val now = nowMs()
        val hash = image.contentHashCode()
        if (hash in placeholders) return Change.None
        val replaced = old.cover
        if (replaced != null && coverTrack == track && now - coverAtMs < PLACEHOLDER_MS && !replaced.contentEquals(image)) {
            placeholders += replaced.contentHashCode()
        }
        coverTrack = track
        coverAtMs = now
        current = old.copy(cover = image)
        return if (old.cover.contentEquals(image)) Change.None else Change.Metadata(current)
    }

    @Synchronized fun reset() {
        current = NowPlaying()
        titleAtMs = 0L
        boundary = false
        track++
    }

    private fun classify(old: NowPlaying, new: NowPlaying): Change = when {
        old.title != new.title || old.artist != new.artist || old.album != new.album ||
            old.app != new.app || !old.cover.contentEquals(new.cover) ->
            Change.Metadata(new)
        old.playing != new.playing || old.positionMs != new.positionMs || old.durationMs != new.durationMs ->
            Change.Playback(new.playing, new.positionMs)
        else -> Change.None
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.let(::clean)?.takeIf { it.isNotEmpty() }

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        private const val STALE_TITLE_MS = 2_000L
        private const val PLACEHOLDER_MS = 1_500L
        private const val MAX_LYRIC_TITLE = 120

        /**
         * O texto do dongle sem sujeira: NUL e outros caracteres de controle (menos a
         * quebra de linha, que separa letra de título), caracteres invisíveis, a
         * troca U+FFFD de byte quebrado e espaços repetidos ou nas pontas.
         */
        fun clean(raw: String): String = raw
            .replace(Regex("[\\u0000-\\u0009\\u000B-\\u001F\\u007F\\u200B-\\u200F\\u2028-\\u202E\\u2060\\uFEFF\\uFFFD]"), "")
            .lines().joinToString("\n") { it.replace(Regex("\\s+"), " ").trim() }
            .trim()
    }
}
