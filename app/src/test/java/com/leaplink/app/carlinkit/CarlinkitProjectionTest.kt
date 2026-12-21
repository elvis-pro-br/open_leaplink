package com.leaplink.app.carlinkit

import com.leaplink.app.carlinkit.input.CarlinkitTouch
import com.leaplink.app.carlinkit.input.CarlinkitTouchTracker
import com.leaplink.app.carlinkit.media.CarlinkitH264Renderer
import com.leaplink.app.carlinkit.media.CarlinkitVideoHeader
import com.leaplink.app.carlinkit.protocol.CarlinkitMessage
import com.leaplink.app.carlinkit.protocol.CarlinkitSerializer
import com.leaplink.app.carlinkit.protocol.CarlinkitWire
import com.leaplink.app.carlinkit.protocol.Command
import com.leaplink.app.carlinkit.protocol.MessageType
import com.leaplink.app.carlinkit.protocol.PhoneType
import com.leaplink.app.carlinkit.protocol.TouchAction
import com.leaplink.app.carlinkit.session.CarlinkitAdapterEvent
import com.leaplink.app.carlinkit.session.CarlinkitState
import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.video.ProjectionGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CarlinkitProjectionTest {

    // ── Quadro de projeção comum ──────────────────────────────────────────

    @Test fun `android auto through the dongle covers the frame with the bars cropped on both sides`() {
        // C10 com as barras: quadro 2560x1182. O dongle entrega 1920x1080 com o
        // conteúdo 1920x886 no meio e faixas pretas em cima e embaixo.
        val inner = CarlinkitSerializer.androidAutoSize(2560, 1182)
        assertEquals(1920 to 886, inner)
        val g = ProjectionGeometry.layout(ProtocolKind.CARLINKIT, 1920, 1080, 2560, 1182, centeredInner = inner)
        assertEquals(ProjectionGeometry.Fit.COVER, g.fit)
        assertEquals(ProjectionGeometry.Anchor.CENTER, g.anchor)
        // A superfície cresce na altura (faixas para fora do quadro), centralizada.
        // A largura pode passar 1 px: o conteúdo pedido é arredondado para par.
        assertTrue(g.surfaceWidth in 2560..2562)
        assertTrue(g.surfaceHeight > 1182)
        assertEquals((2560 - g.surfaceWidth) / 2, g.offsetX)
        assertEquals((1182 - g.surfaceHeight) / 2, g.offsetY)
        // Coberto: o quadro inteiro recebe toque.
        assertEquals(listOf(2560, 1182, 0, 0), ProjectionGeometry.touchTarget(g, 2560, 1182).toList())
    }

    @Test fun `carplay through the dongle fills the frame it asked for`() {
        val g = ProjectionGeometry.layout(ProtocolKind.CARLINKIT, 2560, 1182, 2560, 1182)
        assertEquals(2560, g.surfaceWidth)
        assertEquals(1182, g.surfaceHeight)
        assertEquals(0, g.offsetX)
        assertEquals(0, g.offsetY)
    }

    @Test fun `touch normalizes with the same denominators as the original`() {
        // CarPlay: o alvo de toque é a imagem.
        assertEquals(0.5f to 0.5f, CarlinkitTouch.normalize(1280f, 591f, false, 2560, 1182, 2560, 1182))
        // AA: dividido pela superfície esticada (2560x1440), como o carlink_native.
        assertEquals(0.5f to 591f / 1440f, CarlinkitTouch.normalize(1280f, 591f, true, 2560, 1182, 2560, 1440))
    }

    // ── Toque ─────────────────────────────────────────────────────────────

    private fun payload(message: ByteArray) =
        ByteBuffer.wrap(message, CarlinkitWire.HEADER_SIZE, message.size - CarlinkitWire.HEADER_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN)

    @Test fun `carplay sends every finger and forgets lifted ones`() {
        val t = CarlinkitTouchTracker()
        t.onEvent(TouchAction.DOWN, 0, 0.1f, 0.1f, androidAuto = false)
        val two = t.onEvent(TouchAction.DOWN, 1, 0.9f, 0.9f, androidAuto = false)!!
        assertEquals(MessageType.MULTI_TOUCH, CarlinkitWire.decodeHeader(two).type)
        assertEquals(32, two.size - CarlinkitWire.HEADER_SIZE)
        t.onEvent(TouchAction.UP, 1, 0.9f, 0.9f, androidAuto = false)
        val one = t.onEvent(TouchAction.UP, 0, 0.1f, 0.1f, androidAuto = false)!!
        assertEquals(16, one.size - CarlinkitWire.HEADER_SIZE)
    }

    @Test fun `a tremor below the deadband is not sent`() {
        val t = CarlinkitTouchTracker()
        t.onEvent(TouchAction.DOWN, 0, 0.5f, 0.5f, androidAuto = false)
        assertNull(t.onEvent(TouchAction.MOVE, 0, 0f, 0f, mapOf(0 to (0.501f to 0.5f)), androidAuto = false))
        assertNotNull(t.onEvent(TouchAction.MOVE, 0, 0f, 0f, mapOf(0 to (0.6f to 0.5f)), androidAuto = false))
    }

    @Test fun `android auto sends the primary finger in its range and throttles moves`() {
        var now = 0L
        val t = CarlinkitTouchTracker(nanoTime = { now })
        val down = t.onEvent(TouchAction.DOWN, 0, 0.25f, 0.5f, androidAuto = true, encoderType = 1)!!
        val p = payload(down)
        assertEquals(14, p.int)
        assertEquals(2500, p.int)
        assertEquals(5000, p.int)
        assertEquals(1, p.int)
        now = 100_000_000
        assertNotNull(t.onEvent(TouchAction.MOVE, 0, 0f, 0f, mapOf(0 to (0.3f to 0.5f)), androidAuto = true))
        now += 5_000_000
        assertNull(t.onEvent(TouchAction.MOVE, 0, 0f, 0f, mapOf(0 to (0.4f to 0.5f)), androidAuto = true))
        now += CarlinkitTouchTracker.AA_MOVE_INTERVAL_NS
        assertNotNull(t.onEvent(TouchAction.MOVE, 0, 0f, 0f, mapOf(0 to (0.5f to 0.5f)), androidAuto = true))
    }

    // ── Vídeo ─────────────────────────────────────────────────────────────

    @Test fun `the dongle video header`() {
        val b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1920).putInt(1080).putInt(0b0101).putInt(1234).putInt(0).putInt(0)
        val h = CarlinkitVideoHeader.parse(b.array(), 24)!!
        assertEquals(1920, h.width)
        assertEquals(1080, h.height)
        assertEquals(1, h.offScreen)
        assertEquals(1, h.encoderType) // bits 2-3 = 1 → H.264
        assertEquals(1234, h.ptsMs)
        assertNull(CarlinkitVideoHeader.parse(ByteArray(10), 10))
    }

    @Test fun `the decoder finds the first NAL of a dongle frame`() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 3)
        val idr = byteArrayOf(0, 0, 1, 0x65, 4, 5)
        val p = byteArrayOf(0, 0, 0, 1, 0x41, 6)
        // O dongle manda SPS+PPS+IDR num quadro só: o primeiro NAL é o SPS, o ponto de entrada.
        assertEquals(7, CarlinkitH264Renderer.nalType(sps + pps + idr, 0, sps.size + pps.size + idr.size))
        assertEquals(5, CarlinkitH264Renderer.nalType(idr, 0, idr.size))
        assertEquals(1, CarlinkitH264Renderer.nalType(p, 0, p.size))
        // Com o cabeçalho de 20 bytes do dongle na frente.
        val framed = ByteArray(20) + p
        assertEquals(1, CarlinkitH264Renderer.nalType(framed, 20, p.size))
        assertEquals(-1, CarlinkitH264Renderer.nalType(byteArrayOf(1, 2, 3, 4, 5), 0, 5))
    }

    // ── Textos da tela ────────────────────────────────────────────────────

    @Test fun `each stage says what is happening`() {
        assertEquals("Aguardando o celular…", CarlinkitStatus.text(CarlinkitState.WaitingPhone).first)
        assertEquals("Conectando iPhone de Fernando…",
            CarlinkitStatus.text(CarlinkitState.PhoneConnected(PhoneType.CARPLAY_WIRELESS, "iPhone de Fernando")).first)
        assertEquals("CarPlay",
            CarlinkitStatus.text(CarlinkitState.PhoneConnected(PhoneType.CARPLAY, null)).second)
        assertEquals("A projeção está com o Android Auto.",
            CarlinkitStatus.text(CarlinkitState.Blocked("ANDROID_AUTO")).second)
    }

    @Test fun `waiting for the phone shows the adapter's last notice`() {
        assertEquals("Procurando o celular…",
            CarlinkitStatus.text(CarlinkitState.WaitingPhone, CarlinkitAdapterEvent.SEARCHING).first)
        assertEquals("Celular conectado ao Wi-Fi do AutoKit",
            CarlinkitStatus.text(CarlinkitState.WaitingPhone, CarlinkitAdapterEvent.WIFI_CONNECTED).first)
        // Com o celular já conectando, só a recusa muda o texto.
        val connecting = CarlinkitState.PhoneConnected(PhoneType.CARPLAY_WIRELESS, "iPhone")
        assertEquals("Conectando iPhone…", CarlinkitStatus.text(connecting, CarlinkitAdapterEvent.PHONE_CONNECTING).first)
        assertEquals("O celular recusou a conexão", CarlinkitStatus.text(connecting, CarlinkitAdapterEvent.REJECTED).first)
        // A imagem e as etapas de abertura ignoram os avisos.
        assertEquals("CarPlay",
            CarlinkitStatus.text(CarlinkitState.Streaming(PhoneType.CARPLAY, null), CarlinkitAdapterEvent.SEARCHING).first)
    }

    @Test fun `adapter messages map to notices`() {
        fun command(c: Command) = CarlinkitMessage.CommandMessage(c, c.id)
        assertEquals(CarlinkitAdapterEvent.SEARCHING, CarlinkitAdapterEvent.from(command(Command.SCANNING_DEVICE)))
        assertEquals(CarlinkitAdapterEvent.BLUETOOTH_CONNECTED, CarlinkitAdapterEvent.from(command(Command.BT_CONNECTED)))
        assertEquals(CarlinkitAdapterEvent.FOUND, CarlinkitAdapterEvent.from(command(Command.DEVICE_FOUND)))
        assertEquals(CarlinkitAdapterEvent.WIFI_CONNECTED, CarlinkitAdapterEvent.from(command(Command.WIFI_CONNECTED)))
        assertEquals(CarlinkitAdapterEvent.NOT_FOUND, CarlinkitAdapterEvent.from(command(Command.DEVICE_NOT_FOUND)))
        assertEquals(CarlinkitAdapterEvent.REJECTED, CarlinkitAdapterEvent.from(CarlinkitMessage.Phase(13)))
        assertEquals(CarlinkitAdapterEvent.PHONE_LEFT, CarlinkitAdapterEvent.from(CarlinkitMessage.Unplugged))
        // O hotspot vazio chega o tempo todo e não é notícia.
        assertNull(CarlinkitAdapterEvent.from(command(Command.WIFI_DISCONNECTED)))
        assertNull(CarlinkitAdapterEvent.from(command(Command.AUTO_CONNECT_ENABLE)))
        assertNull(CarlinkitAdapterEvent.from(CarlinkitMessage.Phase(8)))
    }

    @Test fun `wifi connected only counts after the phone shows up`() {
        fun command(c: Command) = CarlinkitMessage.CommandMessage(c, c.id)
        // Na inicialização o dongle manda WIFI_CONNECTED sem celular: fica o aviso anterior.
        assertNull(CarlinkitAdapterEvent.next(null, command(Command.WIFI_CONNECTED)))
        assertEquals(CarlinkitAdapterEvent.SEARCHING,
            CarlinkitAdapterEvent.next(CarlinkitAdapterEvent.SEARCHING, command(Command.WIFI_CONNECTED)))
        assertEquals(CarlinkitAdapterEvent.WIFI_CONNECTED,
            CarlinkitAdapterEvent.next(CarlinkitAdapterEvent.FOUND, command(Command.WIFI_CONNECTED)))
        // O resto não interessa a esta regra, e o que não é aviso mantém o atual.
        assertEquals(CarlinkitAdapterEvent.FOUND,
            CarlinkitAdapterEvent.next(CarlinkitAdapterEvent.SEARCHING, command(Command.DEVICE_FOUND)))
        assertEquals(CarlinkitAdapterEvent.FOUND,
            CarlinkitAdapterEvent.next(CarlinkitAdapterEvent.FOUND, command(Command.MIC)))
    }
}
