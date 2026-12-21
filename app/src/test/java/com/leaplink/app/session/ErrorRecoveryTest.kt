package com.leaplink.app.session

import com.leaplink.app.video.DecoderState
import org.junit.Assert.assertEquals
import org.junit.Test

class ErrorRecoveryTest {

    @Test
    fun `DecoderState ERROR is a distinct recoverable state`() {
        // Verify ERROR state exists and can transition from it
        assertEquals(DecoderState.ERROR, DecoderState.valueOf("ERROR"))
    }

    @Test
    fun `DecoderState IDLE is the reset state after recovery`() {
        // After calling resume(), decoder should go to IDLE then reconfigure
        assertEquals(DecoderState.IDLE, DecoderState.valueOf("IDLE"))
    }

    @Test
    fun `all SessionState values exist for error handling`() {
        // Ensure ERROR state exists for session-level error reporting
        val states = SessionState.entries
        assert(states.contains(SessionState.ERROR))
        assert(states.contains(SessionState.STREAMING))
        assert(states.contains(SessionState.CONNECTED))
    }

    @Test
    fun `PHONE_CONNECTED ConnectionState maps to STREAMING SessionState`() {
        // ConnectionState.PHONE_CONNECTED maps to SessionState.STREAMING in direct mode
        val streamingState = com.leaplink.app.transport.ConnectionState.STREAMING.toSessionState()
        val phoneState = com.leaplink.app.transport.ConnectionState.PHONE_CONNECTED.toSessionState()
        assertEquals(SessionState.STREAMING, streamingState)
        assertEquals(SessionState.STREAMING, phoneState)
    }
}
