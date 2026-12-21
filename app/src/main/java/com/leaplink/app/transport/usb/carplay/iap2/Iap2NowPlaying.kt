package com.leaplink.app.transport.usb.carplay.iap2

/**
 * A música atual do iPhone, montada a partir do NowPlayingUpdate (0x5001).
 *
 * O iPhone manda só o que mudou em cada mensagem (o título numa, o artista
 * noutra, a posição a cada meio segundo); aqui os campos se acumulam num
 * retrato completo para o painel do carro. Sem isso o CarPlay direto deixava
 * o painel em "LeapLink · Desconectado": o Android Auto e o Carlinkit
 * publicavam a música, o CarPlay nunca publicou.
 *
 * Campos pedidos em [Iap2ControlMessages.subscriptions]: grupo 0 = item
 * (1 título, 4 duração em ms, 6 álbum, 12 artista, 26 id da transferência da
 * capa); grupo 1 = reprodução (0 estado, 1 posição em ms). A capa chega à parte,
 * pela sessão de transferência de arquivo, e [Snapshot.artworkId] diz qual é a dela.
 */
class Iap2NowPlaying {

    data class Snapshot(
        val title: String?,
        val artist: String?,
        val album: String?,
        val durationMs: Long?,
        val playing: Boolean,
        val positionMs: Long,
        /** A transferência com a capa desta música; `null` enquanto o iPhone não disse. */
        val artworkId: Int? = null,
    )

    private var title: String? = null
    private var artist: String? = null
    private var album: String? = null
    private var durationMs: Long? = null
    private var artworkId: Int? = null
    private var status: Int? = null
    private var positionMs = 0L
    private var positionAtMs = 0L
    private var last: Snapshot? = null

    /**
     * O retrato novo depois de [frame], ou `null` quando nada que o painel
     * mostra mudou. A posição sozinha só conta num salto (seek): o andar
     * normal da música o painel calcula pelo estado de reprodução.
     */
    fun observe(frame: Iap2Frame, nowMs: Long = System.currentTimeMillis()): Snapshot? = runCatching {
        if (frame.messageId != MESSAGE_ID) return null
        val body = Iap2BodyReader.of(frame)
        var seek = false
        body.optionalGroup(GROUP_ITEM)?.let { item ->
            item.optionalString(ITEM_TITLE)?.let { title = it.ifBlank { null } }
            item.optionalString(ITEM_ALBUM)?.let { album = it.ifBlank { null } }
            item.optionalString(ITEM_ARTIST)?.let { artist = it.ifBlank { null } }
            // Sem o campo, a capa continua: o iPhone não reenvia a mesma imagem (o Radio
            // Garden troca de estação na mesma cidade, 15/10). Música sem capa vem com
            // uma transferência vazia, que limpa.
            item.optionalRaw(ITEM_ARTWORK_TRANSFER)?.let { artwork ->
                artworkId = artwork.firstOrNull()?.let { it.toInt() and 0xff }
            }
            if (item.has(ITEM_DURATION_MS)) {
                runCatching { item.u32(ITEM_DURATION_MS) }.getOrNull()?.let { durationMs = it.takeIf { d -> d > 0 } }
            }
        }
        body.optionalGroup(GROUP_PLAYBACK)?.let { playback ->
            if (playback.has(PLAYBACK_STATUS)) {
                runCatching { playback.u8(PLAYBACK_STATUS) }.getOrNull()?.let { status = it }
            }
            // O app que toca ("Música", "Spotify"); só a tela "tocando agora" do painel usa.
            playback.optionalString(PLAYBACK_APP_NAME)?.let {
                com.leaplink.app.cluster.panel.PanelNowPlaying.app(it)
            }
            if (playback.has(PLAYBACK_ELAPSED_MS)) {
                runCatching { playback.u32(PLAYBACK_ELAPSED_MS) }.getOrNull()?.let { elapsed ->
                    val expected = positionMs + if (status == STATUS_PLAYING) nowMs - positionAtMs else 0
                    if (last != null && kotlin.math.abs(elapsed - expected) > SEEK_THRESHOLD_MS) seek = true
                    positionMs = elapsed
                    positionAtMs = nowMs
                }
            }
        }
        if (title == null && artist == null && album == null) return null
        val snapshot = Snapshot(title, artist, album, durationMs, status == STATUS_PLAYING, positionMs, artworkId)
        val previous = last
        last = snapshot
        val changed = previous == null || seek ||
            previous.copy(positionMs = 0) != snapshot.copy(positionMs = 0)
        if (changed) snapshot else null
    }.getOrNull()

    companion object {
        const val MESSAGE_ID = 0x5001
        private const val GROUP_ITEM = 0
        private const val ITEM_TITLE = 1
        private const val ITEM_DURATION_MS = 4
        private const val ITEM_ALBUM = 6
        private const val ITEM_ARTIST = 12
        private const val ITEM_ARTWORK_TRANSFER = 26
        private const val GROUP_PLAYBACK = 1
        private const val PLAYBACK_STATUS = 0
        private const val PLAYBACK_ELAPSED_MS = 1
        private const val PLAYBACK_APP_NAME = 7
        private const val STATUS_PLAYING = 1
        private const val SEEK_THRESHOLD_MS = 3_000L
    }
}
