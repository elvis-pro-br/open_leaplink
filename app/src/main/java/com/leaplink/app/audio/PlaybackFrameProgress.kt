package com.leaplink.app.audio

/** Unsigned AudioTrack head extended across wraps; a flush explicitly resets the epoch. */
internal class PlaybackFrameProgress {
    private var previous = 0L
    private var epoch = 0L
    private var value = 0L
    @Synchronized fun sample(rawPosition: Int): Long {
        val raw = rawPosition.toLong() and 0xffffffffL
        if (raw < previous && previous - raw > 0x80000000L) epoch += 0x100000000L
        previous = raw
        value = maxOf(value, epoch + raw)
        return value
    }
    @Synchronized fun reset() { previous = 0; epoch = 0; value = 0 }
    @Synchronized fun current(): Long = value
}
