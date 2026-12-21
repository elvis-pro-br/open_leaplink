package com.leaplink.app.audio

/**
 * Suaviza as bordas de um buraco curto da música sem fio.
 *
 * No teste35 (carro, 17/10) tudo o que faltou depois do reenvio veio em buracos de 7
 * pacotes (~150 ms) que o iPhone nunca reenviou. O receptor põe ali quadros AAC de
 * silêncio, para o buffer e o decoder seguirem no tempo. O buraco continua em
 * silêncio, mas a música desce até zero no primeiro quadro dele e volta subindo de
 * zero no primeiro quadro bom depois, em vez de cortar e voltar de uma vez.
 *
 * No teste36 o buraco era preenchido com o último trecho bom espelhado; no carro isso
 * soou pior que o silêncio e saiu. Ficou só o fade.
 */
class PcmConcealer(private val channels: Int) {
    /** O último quadro foi de preenchimento: o próximo bom entra subindo. */
    private var afterHole = false

    var applied = 0L
        private set

    /** Saída normal do decoder; depois de um buraco, os primeiros [FADE_IN_FRAMES] sobem de zero. */
    fun onGood(pcm: ByteArray) {
        if (!afterHole) return
        afterHole = false
        val frames = pcm.size / (2 * channels)
        val ramp = minOf(frames, FADE_IN_FRAMES)
        for (f in 0 until ramp) scale(pcm, f, (f + 1).toFloat() / (ramp + 1))
    }

    /**
     * Saída do quadro [mark] de um buraco. O primeiro ainda traz o fim da música (a
     * janela do AAC) e desce até zero; os outros ficam em silêncio.
     */
    fun conceal(pcm: ByteArray, mark: AacConcealment.Mark): Boolean {
        val frames = pcm.size / (2 * channels)
        if (frames == 0) return false
        for (f in 0 until frames) {
            val gain = if (mark.index == 0) 1f - (f + 1).toFloat() / frames else 0f
            scale(pcm, f, gain)
        }
        afterHole = true
        applied++
        return true
    }

    private fun scale(pcm: ByteArray, frame: Int, gain: Float) {
        for (c in 0 until channels) {
            val i = 2 * (frame * channels + c)
            val v = (((pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)).toShort() * gain).toInt()
            pcm[i] = v.toByte()
            pcm[i + 1] = (v shr 8).toByte()
        }
    }

    companion object {
        /** ~10 ms a 48 kHz: a volta depois do buraco. */
        const val FADE_IN_FRAMES = 480
    }
}

/**
 * A marca de um quadro de preenchimento, da recepção até o decoder AAC. A entrega é
 * síncrona (AudioStream → ponte do CarPlay → AudioPurposeSlot → AacDecoder na mesma
 * thread), então a marca vai por thread: sem ela, o quadro segue como silêncio puro.
 */
object AacConcealment {
    data class Mark(val index: Int, val run: Int)

    private val current = ThreadLocal<Mark?>()

    fun currentMark(): Mark? = current.get()

    inline fun <T> marked(index: Int, run: Int, block: () -> T): T {
        set(Mark(index, run))
        try { return block() } finally { set(null) }
    }

    @PublishedApi internal fun set(mark: Mark?) = current.set(mark)
}
