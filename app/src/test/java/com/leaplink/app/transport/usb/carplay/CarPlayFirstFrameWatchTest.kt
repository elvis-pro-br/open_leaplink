package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.transport.usb.carplay.CarPlayFirstFrameWatch.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayFirstFrameWatchTest {
    private val limit = 45_000L

    /** Avança de segundo em segundo até [untilMs], com mídia chegando se [media]. */
    private fun CarPlayFirstFrameWatch.run(fromMs: Long, untilMs: Long, visible: Boolean, media: Boolean): Verdict {
        var verdict = Verdict.WAITING
        var t = fromMs
        while (t < untilMs && verdict == Verdict.WAITING) {
            t += 1_000
            if (media) onMedia(t)
            verdict = tick(t, visible)
        }
        return verdict
    }

    @Test
    fun `com a tela a vista e sem quadro, cai no prazo como antes`() {
        val watch = CarPlayFirstFrameWatch(limit, 0)
        assertEquals(Verdict.WAITING, watch.run(0, 44_000, visible = true, media = true))
        assertEquals(Verdict.NO_FRAME_ON_SCREEN, watch.run(44_000, 46_000, visible = true, media = true))
    }

    @Test
    fun `em segundo plano com o video chegando, espera sem prazo`() {
        // Teste107: dez minutos com outro app na frente e o vídeo chegando não derrubam.
        val watch = CarPlayFirstFrameWatch(limit, 0)
        assertEquals(Verdict.WAITING, watch.run(0, 600_000, visible = false, media = true))
        // Ao voltar para o LeapLink, o prazo começa do zero.
        assertEquals(Verdict.WAITING, watch.run(600_000, 644_000, visible = true, media = true))
        assertEquals(Verdict.NO_FRAME_ON_SCREEN, watch.run(644_000, 646_000, visible = true, media = true))
    }

    @Test
    fun `em segundo plano sem midia nenhuma, o enlace morreu`() {
        val watch = CarPlayFirstFrameWatch(limit, 0)
        assertEquals(Verdict.WAITING, watch.run(0, 44_000, visible = false, media = false))
        assertEquals(Verdict.NO_MEDIA, watch.run(44_000, 46_000, visible = false, media = false))
    }
}
