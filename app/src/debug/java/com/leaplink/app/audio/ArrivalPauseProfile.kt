package com.leaplink.app.audio

import java.util.Random

/** Seeded pause schedule shared by the JVM model and the debug packet gate. */
internal class ArrivalPauseProfile(profile: String, seed: Long = 2L) {
    private val pauses = if (profile == "11out") intArrayOf(61, 67, 79, 90, 110, 456)
        else intArrayOf(profile.toInt().coerceIn(1, 1000))
    private val random = Random(seed)
    private var index = 0
    private var startMs = nextInterval()
    private var endMs = startMs + pauses[0]
    val events = mutableListOf<Pair<Long, Int>>()

    private fun nextInterval() = 2000L + random.nextInt(6001)

    /** Returns the release deadline; time outside a pause is delivered immediately. */
    fun releaseAt(elapsedMs: Long): Long {
        while (elapsedMs >= endMs) {
            index++
            startMs = endMs + nextInterval()
            endMs = startMs + pauses[index % pauses.size]
        }
        if (elapsedMs < startMs) return elapsedMs
        if (events.lastOrNull()?.first != startMs) events += startMs to pauses[index % pauses.size]
        return endMs
    }
}
