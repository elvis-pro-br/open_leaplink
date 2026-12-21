package com.leaplink.app.audio

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Depois de uma abertura que travou o serviço de áudio, o app espera antes de tentar de novo. */
class MicrophoneGuardTest {
    @After fun reset() = MicrophoneGuard.resetForTest()

    @Test fun `a trip pauses opens for a minute`() {
        assertNull(MicrophoneGuard.blockedReason(now = 1_000))
        MicrophoneGuard.trip("teste", now = 1_000)
        assertNotNull(MicrophoneGuard.blockedReason(now = 1_000 + MicrophoneGuard.PAUSE_MS - 1))
        assertNull(MicrophoneGuard.blockedReason(now = 1_000 + MicrophoneGuard.PAUSE_MS))
    }

    @Test fun `the reason says when it comes back`() {
        MicrophoneGuard.trip("abertura levou 6000ms", now = 0)
        assertEquals("abertura levou 6000ms; volta em 50s", MicrophoneGuard.blockedReason(now = 10_000))
    }
}
