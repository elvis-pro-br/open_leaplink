package com.leaplink.app.audio

/** Recovery rules follow DiPlay's PCM-preserving music renderer. */
internal object MediaPlaybackReserve {
    const val WRITE_CHUNK_BYTES = 2048
    const val TAIL_TIMEOUT_MS = 500L
    fun startBytes(desired: Int, capacity: Int, frameBytes: Int): Int {
        require(capacity >= frameBytes && frameBytes > 0 && desired >= 0)
        val chunk = minOf(WRITE_CHUNK_BYTES, capacity).coerceAtLeast(frameBytes)
        return minOf(desired, (capacity - chunk).coerceAtLeast(chunk))
            .coerceIn(frameBytes, capacity) / frameBytes * frameBytes
    }
    fun shouldRecover(newUnderrun: Boolean, queuedInput: Int, inTrack: Long, startBytes: Int): Boolean =
        newUnderrun && queuedInput == 0 && inTrack <= startBytes / 2
    fun shortTailReady(inTrack: Long, queuedInput: Int, sinceIngressMs: Long): Boolean =
        inTrack > 0 && queuedInput == 0 && sinceIngressMs >= TAIL_TIMEOUT_MS

    /** Includes queued, claimed and native PCM even when the HAL buffer is small. */
    fun accumulatedReady(nativeBytes: Long, totalBytes: Long, targetBytes: Int): Boolean =
        nativeBytes > 0 && totalBytes >= targetBytes

    fun accumulatedTailReady(nativeBytes: Long, sinceIngressMs: Long): Boolean =
        nativeBytes > 0 && sinceIngressMs >= TAIL_TIMEOUT_MS
}
