package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Outcome
import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayHandshakeTest {

    private class CaptureSink : CarPlayHandshake.Sink {
        data class Line(val warn: Boolean, val text: String)
        val lines = mutableListOf<Line>()
        override fun emit(warn: Boolean, line: String) {
            lines.add(Line(warn, line))
        }
    }

    /** Relógio que avança um passo fixo a cada leitura, para deltas estáveis. */
    private class StepClock(private val stepMs: Long = 10L) : () -> Long {
        private var now = 1_000L
        override fun invoke(): Long {
            val value = now
            now += stepMs
            return value
        }
    }

    @Test fun `every step and its outcome reaches the sink in order`() {
        val sink = CaptureSink()
        val recorder = CarPlayHandshake.Recorder(clock = StepClock(), sink = sink)
        recorder.record(Stage.ENUMERATED, Outcome.OK)
        recorder.record(Stage.VENDOR_REQUEST_SENT, Outcome.OK)
        recorder.record(Stage.REENUMERATED, Outcome.OK)

        assertEquals(3, sink.lines.size)
        assertTrue(sink.lines[0].text.startsWith("ENUMERATED OK"))
        assertTrue(sink.lines[1].text.startsWith("VENDOR_REQUEST_SENT OK"))
        assertTrue(sink.lines[2].text.startsWith("REENUMERATED OK"))
    }

    @Test fun `a failed step is a warning, an ok step is not`() {
        val sink = CaptureSink()
        val recorder = CarPlayHandshake.Recorder(clock = StepClock(), sink = sink)
        recorder.record(Stage.ENUMERATED, Outcome.OK)
        recorder.record(Stage.REENUMERATED, Outcome.FAILED, detail = "sem reenumerar")

        assertFalse(sink.lines[0].warn)
        assertTrue(sink.lines[1].warn)
        assertTrue(sink.lines[1].text.contains("sem reenumerar"))
    }

    @Test fun `the detail is appended but the api has no way to pass raw bytes`() {
        // Privacidade por construcao: record so aceita etapa, resultado e um
        // texto curto. Nao ha parametro de ByteArray, entao chave, desafio e
        // assinatura nao tem por onde vazar para a telemetria.
        val sink = CaptureSink()
        CarPlayHandshake.Recorder(clock = StepClock(), sink = sink)
            .record(Stage.AUTH_SETUP_SENT, Outcome.OK, detail = "sig=64B")
        assertTrue(sink.lines.single().text.contains("sig=64B"))
    }

    @Test fun `timing is reported relative to start and to the previous step`() {
        val sink = CaptureSink()
        val recorder = CarPlayHandshake.Recorder(clock = StepClock(stepMs = 10L), sink = sink)
        recorder.record(Stage.ENUMERATED, Outcome.OK)       // t=0 (start lido no ctor)
        recorder.record(Stage.VENDOR_REQUEST_SENT, Outcome.OK)
        // Primeira etapa: +10ms do start. Segunda: +10ms da anterior, t=20ms.
        assertTrue(sink.lines[0].text.contains("t=10ms"))
        assertTrue(sink.lines[1].text.contains("t=20ms"))
        assertTrue(sink.lines[1].text.contains("+10ms"))
    }

    @Test fun `reaching the challenge is reported as the iPhone having handshaken`() {
        // O melhor resultado possivel sem a identidade autorizada: o iPhone
        // falou CarPlay ate a autenticacao e so parou na identidade.
        val sink = CaptureSink()
        val recorder = CarPlayHandshake.Recorder(clock = StepClock(), sink = sink)
        recorder.record(Stage.AIRPLAY_PAIRED, Outcome.OK)
        recorder.record(Stage.AUTH_SETUP_SENT, Outcome.REJECTED_AS_EXPECTED)
        recorder.finish(Stage.AUTH_SETUP_SENT)

        val summary = sink.lines.last().text
        assertTrue(summary.contains("resumo:"))
        assertTrue(summary.contains("fez o handshake"))
    }

    @Test fun `with the synthetic identity the ceiling is the iap2 mfi proof`() {
        // Com fio, a prova MFi vem primeiro no iAP2: a sintética é recusada
        // ali (0xAA04), antes de existir AirPlay. O resumo tem de dizer isso.
        val sink = CaptureSink()
        val recorder = CarPlayHandshake.Recorder(clock = StepClock(), sink = sink)
        recorder.record(Stage.IAP2_IDENTIFIED, Outcome.OK)
        recorder.record(Stage.IAP2_AUTH_SENT, Outcome.REJECTED_AS_EXPECTED, detail = "rx=0xaa04")
        recorder.finish(Stage.IAP2_AUTH_SENT)

        val summary = sink.lines.last().text
        assertTrue(summary.contains("pediu a prova MFi"))
    }

    @Test fun `stopping early without a terminal step reports no verdict`() {
        // Cabo saiu ou processo morreu no meio: o resumo nao pode fingir
        // veredito.
        val sink = CaptureSink()
        val recorder = CarPlayHandshake.Recorder(clock = StepClock(), sink = sink)
        recorder.record(Stage.REENUMERATED, Outcome.OK)
        recorder.finish(Stage.REENUMERATED)

        assertTrue(sink.lines.last().text.contains("sem veredito"))
    }

    @Test fun `acceptance is only ever reported when the reached stage says so`() {
        // AUTH_ACCEPTED e inalcancavel com a identidade sintetica; o resumo so
        // o anuncia se a etapa alcancada for essa (identidade autorizada ligada).
        val sink = CaptureSink()
        val recorder = CarPlayHandshake.Recorder(clock = StepClock(), sink = sink)
        recorder.record(Stage.AUTH_ACCEPTED, Outcome.OK)
        recorder.finish(Stage.AUTH_ACCEPTED)
        assertTrue(sink.lines.last().text.contains("iPhone aceitou"))
    }
}
