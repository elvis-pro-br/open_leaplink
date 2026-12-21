package com.leaplink.app.transport.usb.carplay.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** O log de chamada do CarPlay mostra estado e direção, nunca o número nem o nome. */
class Iap2CallStateTraceTest {

    @Test fun `call state shows status and direction without the caller`() {
        val update = Iap2ParameterList.of(
            Iap2Parameter(0, "+5511999990000".toByteArray()),
            Iap2Parameter(1, "Fulano".toByteArray()),
            Iap2Parameter(2, byteArrayOf(4)),
            Iap2Parameter(3, byteArrayOf(1)),
        )
        val text = Iap2FrameFormatter.callState(update)
        assertEquals(" call status=4(active) direction=1(incoming) service=- disconnectReason=- ids=0,1,2,3", text)
        assertFalse(text.contains("5511"))
        assertFalse(text.contains("Fulano"))
    }

    @Test fun `a bare update has no fields`() {
        assertEquals(" call status=- direction=- service=- disconnectReason=- ids=",
            Iap2FrameFormatter.callState(Iap2ParameterList.of()))
    }
}
