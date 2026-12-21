package com.leaplink.app.input

/** OEM actions are gestures, not Android keycodes. Keep remapping in a separate namespace. */
internal object LeapOsWheelPolicy {
    const val KEY_BASE = 20_000
    fun captureKey(action: Int): Int = KEY_BASE + action
    fun actionName(action: Int): String = when (action) {
        1 -> "left_click"; 2 -> "left_long"; 3 -> "left_double"
        4 -> "right_click"; 5 -> "right_long"; 6 -> "right_double"
        7 -> "click"; 8 -> "long"; 9 -> "double"; 10 -> "up"; 11 -> "down"
        else -> "unknown"
    }
    // Initial media mapping; individual gestures can be learned in Settings.
    fun keyCode(action: Int, custom: Map<Int, Int>): Int? {
        if (action !in 1..9) return null // OEM owns volume (10/11).
        return custom[captureKey(action)] ?: when (action) {
            1 -> 88 // previous
            4 -> 87 // next
            7 -> 85 // play/pause
            8 -> 84 // voice assistant
            else -> null // No guesses for left/right holds or double clicks.
        }
    }
}

/** Pair copies from different routes; preserve fast presses/repeats on the same route. */
internal class WheelEventDeduplicator(private val windowMs: Long = 150) {
    private data class Seen(val action: Int, val at: Long, val sources: MutableSet<String>)
    private val seen = ArrayDeque<Seen>()
    @Synchronized fun duplicate(action: Int, source: String, now: Long): Boolean {
        while (seen.isNotEmpty() && (now < seen.first().at || now - seen.first().at > windowMs)) seen.removeFirst()
        val copy = seen.firstOrNull { it.action == action && source !in it.sources }
        if (copy != null) { copy.sources += source; return true }
        if (seen.size == 32) seen.removeFirst()
        seen.addLast(Seen(action, now, mutableSetOf(source)))
        return false
    }
    @Synchronized fun clear() = seen.clear()
}
