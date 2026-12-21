package com.leaplink.app.video

/** DiPlay's ordered fallback: optional rate, tuned, then minimal on the same hardware. */
internal data class VideoCodecAttempt(val tuned: Boolean, val operatingRate: Int = 0) {
    companion object {
        fun forRate(rate: Int): List<VideoCodecAttempt> = buildList {
            if (rate > 0) add(VideoCodecAttempt(tuned = true, operatingRate = rate))
            add(VideoCodecAttempt(tuned = true))
            add(VideoCodecAttempt(tuned = false))
        }
    }
}
