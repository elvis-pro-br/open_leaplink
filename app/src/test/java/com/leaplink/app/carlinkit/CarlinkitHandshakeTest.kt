package com.leaplink.app.carlinkit

import com.leaplink.app.carlinkit.CarlinkitHandshake.Outcome
import com.leaplink.app.carlinkit.CarlinkitHandshake.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarlinkitHandshakeTest {

    private val lines = mutableListOf<Pair<Boolean, String>>()
    private var now = 1_000L
    private val recorder = CarlinkitHandshake.Recorder(
        clock = { now },
        sink = { warn, line -> lines += warn to line },
    )

    @Test fun `each stage logs its delta and total time`() {
        now = 1_120
        recorder.record(Stage.USB_OPENED, Outcome.OK)
        now = 1_150
        recorder.record(Stage.HEARTBEAT_OK, Outcome.OK, "fw=2025.10")
        assertEquals("USB_OPENED OK (+120ms, t=120ms)", lines[0].second)
        assertEquals("HEARTBEAT_OK OK (+30ms, t=150ms) · fw=2025.10", lines[1].second)
        assertFalse(lines.any { it.first })
    }

    @Test fun `a failure is a warning and the summary names where it stopped`() {
        recorder.record(Stage.INIT_SENT, Outcome.FAILED)
        recorder.finish(Stage.INIT_SENT)
        assertTrue(lines[0].first)
        assertTrue(lines.last().second.startsWith("resumo: conexão parou em INIT_SENT"))
    }

    @Test fun `stopping without a failure is reported as interrupted`() {
        recorder.record(Stage.PHONE_PLUGGED, Outcome.OK, "phone=CarPlay")
        recorder.finish(Stage.PHONE_PLUGGED)
        assertTrue(lines.last().second.contains("interrompida em PHONE_PLUGGED"))
    }

    @Test fun `a deliberate stop carries its own conclusion`() {
        recorder.record(Stage.PHONE_PLUGGED, Outcome.OK)
        recorder.finish(Stage.PHONE_PLUGGED, "sondagem concluída")
        assertTrue(lines.last().second.startsWith("resumo: sondagem concluída"))
    }

    @Test fun `a failure wins over the conclusion`() {
        recorder.record(Stage.INIT_SENT, Outcome.FAILED)
        recorder.finish(Stage.INIT_SENT, "sondagem concluída")
        assertTrue(lines.last().second.startsWith("resumo: conexão parou em INIT_SENT"))
    }

    @Test fun `the first frame is the success summary`() {
        recorder.finish(Stage.FIRST_FRAME)
        assertTrue(lines.last().second.startsWith("resumo: imagem do dongle na tela"))
    }
}
