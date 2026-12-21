package com.leaplink.app.transport.usb.carplay.airplay

/**
 * Arrays de quadro de vídeo reaproveitados (item 7 de docs/CABO-GC-USB-20261028.md).
 *
 * Cada quadro do CarPlay era um array grande novo (~6 MB/s a 18 Mbps no C10, uma coleta de lixo
 * a cada ~1,25 s). O [ScreenStream] decifra direto num array daqui, a fila de vídeo o carrega
 * com o tamanho útil, e ele volta para cá depois do decoder ou de qualquer descarte.
 *
 * Guarda no máximo [maxPooled] arrays; um que sobra vai para a coleta, como antes. Thread-safe:
 * quem pega é a thread de recepção, quem devolve é a do decoder.
 */
class VideoFramePool(private val maxPooled: Int = DEFAULT_MAX_POOLED) {
    private val free = ArrayList<ByteArray>(maxPooled)

    /** O menor array livre com pelo menos [size] bytes, ou um novo (arredondado, para servir de novo). */
    fun acquire(size: Int): ByteArray {
        synchronized(free) {
            var best = -1
            for (i in free.indices) {
                val candidate = free[i]
                if (candidate.size >= size && (best < 0 || candidate.size < free[best].size)) best = i
            }
            if (best >= 0) return free.removeAt(best)
        }
        return ByteArray(roundUp(size))
    }

    fun release(array: ByteArray) {
        synchronized(free) {
            if (free.size < maxPooled) free.add(array)
        }
    }

    private fun roundUp(size: Int): Int {
        if (size <= MIN_BYTES) return MIN_BYTES
        // Próximo múltiplo de 64 KB: tamanhos parecidos caem no mesmo array.
        return ((size + GRANULE - 1) / GRANULE) * GRANULE
    }

    companion object {
        /** A fila de vídeo guarda até 12 quadros (sem fio); mais os que estão no decoder. */
        const val DEFAULT_MAX_POOLED = 16
        private const val MIN_BYTES = 64 * 1024
        private const val GRANULE = 64 * 1024
    }
}

/**
 * Um quadro de vídeo decifrado: os primeiros [length] bytes de [data]. Se veio de um
 * [VideoFramePool], quem fica com ele por último chama [release] (uma vez; repetir não faz
 * nada) e não toca mais em [data]. Quem precisa guardar o quadro usa [detach].
 */
class VideoPayload(val data: ByteArray, val length: Int, private val pool: VideoFramePool? = null) {
    @Volatile private var released = false

    val pooled: Boolean get() = pool != null

    /** Devolve o array ao pool. Idempotente. */
    fun release() {
        if (pool == null || released) return
        synchronized(this) {
            if (released) return
            released = true
        }
        pool.release(data)
    }

    /** Um array só do quadro, do tamanho exato; se veio do pool, copia e devolve. */
    fun detach(): ByteArray {
        if (pool == null && length == data.size) return data
        val exact = data.copyOf(length)
        release()
        return exact
    }

    companion object {
        /** Embrulha um array que já é só do quadro (sem pool). */
        fun of(data: ByteArray) = VideoPayload(data, data.size)
    }
}
