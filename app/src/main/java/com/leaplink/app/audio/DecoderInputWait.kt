package com.leaplink.app.audio

/** Drain once before a bounded input retry, as in DiPlay's audio decoder. */
internal object DecoderInputWait {
    const val AUDIO_TIMEOUT_NS = 100_000_000L
    fun acquire(running: () -> Boolean, dequeue: () -> Int, drain: () -> Unit,
                now: () -> Long = System::nanoTime): Int {
        if (!running()) return -1
        val deadline = now() + AUDIO_TIMEOUT_NS
        val immediate = dequeue()
        if (immediate >= 0) return immediate
        drain()
        while (running() && now() < deadline) {
            val index = dequeue()
            if (index >= 0) return index
        }
        return -1
    }
}
