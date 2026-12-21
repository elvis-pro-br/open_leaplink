package com.leaplink.app.audio

import com.leaplink.app.transport.AudioPurpose
import org.junit.Assert.*
import org.junit.Test

class AudioFocusPolicyTest {
    @Test fun `call focus replaces media and returns to media when call ends`() {
        assertEquals(AudioPurpose.MEDIA, AudioFocusPolicy.primary(setOf(AudioPurpose.MEDIA)))
        assertEquals(AudioPurpose.PHONE_CALL, AudioFocusPolicy.primary(setOf(AudioPurpose.MEDIA, AudioPurpose.PHONE_CALL)))
        assertEquals(AudioPurpose.MEDIA, AudioFocusPolicy.primary(setOf(AudioPurpose.MEDIA, AudioPurpose.NAVIGATION)))
        assertNull(AudioFocusPolicy.primary(emptySet()))
    }
    @Test fun `navigation does not steal focus and assistant yields to calls`() {
        assertNull(AudioFocusPolicy.primary(setOf(AudioPurpose.NAVIGATION, AudioPurpose.ALERT)))
        assertEquals(AudioPurpose.ASSISTANT, AudioFocusPolicy.primary(setOf(AudioPurpose.MEDIA, AudioPurpose.ASSISTANT)))
        assertEquals(AudioPurpose.PHONE_CALL, AudioFocusPolicy.primary(AudioPurpose.entries.toSet()))
    }
}
