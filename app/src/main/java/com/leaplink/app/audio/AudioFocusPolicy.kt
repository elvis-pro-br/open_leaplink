package com.leaplink.app.audio

import com.leaplink.app.transport.AudioPurpose

internal object AudioFocusPolicy {
    // Navigation/alerts share and duck without replacing the projection's focus.
    fun primary(active: Set<AudioPurpose>): AudioPurpose? =
        listOf(AudioPurpose.PHONE_CALL, AudioPurpose.ASSISTANT, AudioPurpose.MEDIA).firstOrNull { it in active }
}
