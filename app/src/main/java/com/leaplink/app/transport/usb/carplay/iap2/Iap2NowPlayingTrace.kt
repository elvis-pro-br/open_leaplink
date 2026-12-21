package com.leaplink.app.transport.usb.carplay.iap2

/**
 * Traduz o NowPlayingUpdate (0x5001) em eventos curtos para o log: faixa trocou,
 * play/pausa, salto de posição.
 *
 * Serve para ver as teclas do volante quando o áudio vai pelo Bluetooth do carro:
 * aí o carro manda AVRCP direto ao iPhone e nada passa pelo app — o que aparece é
 * o efeito no iPhone (11/10/2026). O log não leva título, artista nem álbum: só que
 * o item mudou. A música em si vai ao painel por [Iap2NowPlaying].
 *
 * Campos pedidos em [Iap2ControlMessages.subscriptions]: grupo 0 = atributos do
 * item, grupo 1 = reprodução (0 estado, 1 posição em ms).
 */
class Iap2NowPlayingTrace {
    // Only compare retained identity fields. A cover transfer or playback
    // position is not a new track. Values stay in memory and never reach logs.
    private val itemFields = mutableMapOf<Int, ByteArray>()
    private var lastStatus: Int? = null
    private var lastElapsedMs: Long? = null
    private var lastElapsedAtMs = 0L

    /** A música para o painel; só o retrato vai adiante, o log segue sem títulos. */
    private val nowPlaying = Iap2NowPlaying()

    /** Um texto para o log, ou `null` se nada relevante mudou. */
    fun observe(frame: Iap2Frame, nowMs: Long = System.currentTimeMillis(),
                onItemChanged: () -> Unit = {}): String? = runCatching {
        if (frame.messageId != MESSAGE_ID) return null
        nowPlaying.observe(frame, nowMs)?.let(com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying::publish)
        val body = Iap2BodyReader.of(frame)
        val events = ArrayList<String>(3)
        body.optionalGroup(GROUP_ITEM)?.let { item ->
            var changed = false
            for (id in ITEM_IDENTITY_FIELDS) {
                val value = item.optionalRaw(id) ?: continue
                val previous = itemFields.put(id, value.copyOf())
                if (previous != null && !previous.contentEquals(value)) changed = true
            }
            if (changed) {
                events += "item-changed"
                onItemChanged()
                lastElapsedMs = null
            }
        }
        body.optionalGroup(GROUP_PLAYBACK)?.let { playback ->
            val status = if (playback.has(PLAYBACK_STATUS)) {
                runCatching { playback.u8(PLAYBACK_STATUS) }.getOrNull()
            } else null
            if (status != null) {
                com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying.publishPlaybackStatus(status)
                if (status != lastStatus) {
                    events += "status=${statusName(status)}"
                    lastStatus = status
                }
            }
            val elapsed = if (playback.has(PLAYBACK_ELAPSED_MS)) {
                runCatching { playback.u32(PLAYBACK_ELAPSED_MS) }.getOrNull()
            } else null
            if (elapsed != null) {
                val previous = lastElapsedMs
                if (previous != null && lastStatus == STATUS_PLAYING) {
                    val expected = previous + (nowMs - lastElapsedAtMs)
                    val jump = elapsed - expected
                    if (jump > SEEK_THRESHOLD_MS || jump < -SEEK_THRESHOLD_MS) events += "seek=${jump}ms"
                }
                lastElapsedMs = elapsed
                lastElapsedAtMs = nowMs
            }
        }
        if (events.isEmpty()) null else "nowplaying ${events.joinToString(" ")}"
    }.getOrNull()

    private fun statusName(status: Int): String = when (status) {
        0 -> "stopped"
        STATUS_PLAYING -> "playing"
        2 -> "paused"
        3 -> "seek-forward"
        4 -> "seek-backward"
        else -> "unknown($status)"
    }

    companion object {
        const val MESSAGE_ID = 0x5001
        private const val GROUP_ITEM = 0
        // Same fields retained by DiPlay's CarPlayPlaybackStatus: title, album, artist.
        private val ITEM_IDENTITY_FIELDS = listOf(1, 6, 12)
        private const val GROUP_PLAYBACK = 1
        private const val PLAYBACK_STATUS = 0
        private const val PLAYBACK_ELAPSED_MS = 1
        private const val STATUS_PLAYING = 1
        private const val SEEK_THRESHOLD_MS = 3_000L
    }
}
