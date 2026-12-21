package com.leaplink.app.video

/** Keeps Kotlin touch scaling aligned with native auto-negotiation tier ordering. */
object AutoVideoTouchPolicy {
    fun resolve(
        autoNegotiate: Boolean,
        codec: String,
        panelWidth: Int,
        panelHeight: Int,
        selectedWidth: Int,
        selectedHeight: Int,
    ): Pair<Int, Int> {
        if (!autoNegotiate) {
            return when (selectedWidth to selectedHeight) {
                3840 to 2160 -> 2560 to 1440
                2160 to 3840 -> 1440 to 2560
                else -> selectedWidth to selectedHeight
            }
        }
        val portrait = panelWidth > 0 && panelHeight > 0 && panelWidth < panelHeight
        val hevc = codec.equals("h265", ignoreCase = true) ||
            codec.equals("hevc", ignoreCase = true)
        val maxLong = minOf(if (hevc) 2560 else 1920, maxOf(selectedWidth, selectedHeight))
        val maxShort = minOf(if (hevc) 1440 else 1080, minOf(selectedWidth, selectedHeight))
        val tiers = if (portrait) listOf(1440 to 2560, 1080 to 1920, 720 to 1280)
            else listOf(2560 to 1440, 1920 to 1080, 1280 to 720, 800 to 480)
        return tiers.firstOrNull { (w, h) -> maxOf(w, h) <= maxLong && minOf(w, h) <= maxShort }
            ?: tiers.last()
    }
}
