package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.transport.usb.carplay.iap2.Iap2ArtworkTransfer
import com.leaplink.app.transport.usb.carplay.iap2.Iap2NowPlaying
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A música atual do CarPlay direto (cabo ou sem fio), para o painel do carro.
 *
 * Os clientes iAP2 publicam aqui ([Iap2NowPlayingTrace]); o `SessionManager`,
 * dono da sessão de mídia, leva ao painel enquanto o CarPlay projeta e limpa
 * quando ele termina.
 *
 * A capa vem à parte, pela sessão de transferência de arquivo do iAP2
 * ([publishArtwork]), e vale para a música cujo [Iap2NowPlaying.Snapshot.artworkId]
 * aponta para ela ([artworkFor]).
 */
object CarPlayNowPlaying {
    private const val KEPT_ARTWORK = 4

    private val _current = MutableStateFlow<Iap2NowPlaying.Snapshot?>(null)
    val current: StateFlow<Iap2NowPlaying.Snapshot?> = _current.asStateFlow()

    /** As últimas capas recebidas, por id da transferência; um mapa novo a cada mudança. */
    private val _artwork = MutableStateFlow<Map<Int, ByteArray>>(emptyMap())
    val artwork: StateFlow<Map<Int, ByteArray>> = _artwork.asStateFlow()

    fun publish(snapshot: Iap2NowPlaying.Snapshot) {
        _current.value = snapshot
    }

    /**
     * O último estado de reprodução que o iPhone informou (iAP2 0x5001, grupo 1, campo 0:
     * 0 parado, 1 tocando, 2 pausado, 3/4 avançando/voltando); `null` antes do primeiro.
     * Vale mesmo sem título, que pode vir depois. Decide o play/pausa do volante
     * ([CarPlayKeys.resolvePlayPause]).
     */
    @Volatile var playbackStatus: Int? = null
        private set

    fun publishPlaybackStatus(status: Int) {
        playbackStatus = status
    }

    /** Uma transferência vazia é uma música sem capa (ou uma capa recusada). */
    fun publishArtwork(transfer: Iap2ArtworkTransfer) {
        synchronized(this) {
            val next = LinkedHashMap(_artwork.value)
            next.remove(transfer.id)
            next[transfer.id] = transfer.bytes
            while (next.size > KEPT_ARTWORK) next.remove(next.keys.first())
            _artwork.value = next
        }
    }

    /** Para os canais iAP2 (cabo, túnel e RFCOMM do sem fio): publica e registra no log. */
    fun artworkSink(onDiagnostic: (String) -> Unit): (Iap2ArtworkTransfer) -> Unit = { transfer ->
        publishArtwork(transfer)
        onDiagnostic("carplay capa recebida id=${transfer.id} bytes=${transfer.bytes.size}")
    }

    /** A capa de [snapshot], ou `null` se ela não tem ou ainda não chegou. */
    fun artworkFor(snapshot: Iap2NowPlaying.Snapshot, artwork: Map<Int, ByteArray>): ByteArray? =
        snapshot.artworkId?.let(artwork::get)?.takeIf { it.isNotEmpty() }

    /** A capa de [snapshot] foi anunciada e ainda não chegou. */
    fun artworkPending(snapshot: Iap2NowPlaying.Snapshot, artwork: Map<Int, ByteArray>): Boolean =
        snapshot.artworkId?.let { it !in artwork } ?: false

    /** O que o painel mostra de [snapshot]: texto e capa, sem reprodução nem posição. */
    fun panelKey(snapshot: Iap2NowPlaying.Snapshot, artwork: Map<Int, ByteArray>): List<Any?> =
        listOf(snapshot.title, snapshot.artist, snapshot.album, snapshot.artworkId,
            snapshot.artworkId?.let { artwork[it]?.size })

    fun clear() {
        _current.value = null
        _artwork.value = emptyMap()
        playbackStatus = null
    }
}
