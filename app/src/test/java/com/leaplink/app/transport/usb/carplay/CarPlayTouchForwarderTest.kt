package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.transport.usb.carplay.airplay.AirPlayContact
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * O toque do CarPlay: a geometria pelo retângulo efetivamente desenhado (F17) e o
 * envio serial fora da UI, que funde movimentos mas nunca perde DOWN/UP (F02).
 */
class CarPlayTouchForwarderTest {

    private fun contact(id: Int, x: Double, down: Boolean = true) = AirPlayContact(id = id, x = x, y = 0.5, down = down)

    @Test fun sameAspectIsTheFullSurface() {
        val rect = CarPlayTouchForwarder.fitRect(1920, 720, 1920, 720)
        assertEquals(TouchContentRect(0f, 0f, 1920f, 720f), rect)
        val (x, y) = CarPlayTouchForwarder.normalize(960f, 360f, rect)
        assertEquals(0.5, x, 1e-9)
        assertEquals(0.5, y, 1e-9)
    }

    /** Vídeo 16:9 numa Surface mais larga: barras laterais, e o toque desconta a margem. */
    @Test fun pillarboxSubtractsTheSideBars() {
        val rect = CarPlayTouchForwarder.fitRect(2000, 720, 1280, 720)
        assertEquals(360f, rect.left, 0.01f)
        assertEquals(1280f, rect.width, 0.01f)
        val (x, _) = CarPlayTouchForwarder.normalize(360f, 0f, rect)
        assertEquals(0.0, x, 1e-6)
        val (right, _) = CarPlayTouchForwarder.normalize(1640f, 0f, rect)
        assertEquals(1.0, right, 1e-6)
        // A escala linear antiga daria 0,18 aqui; o certo é a borda esquerda do vídeo.
    }

    @Test fun aTouchOnTheBarClampsToTheNearestEdge() {
        val rect = CarPlayTouchForwarder.fitRect(2000, 720, 1280, 720)
        assertEquals(0.0, CarPlayTouchForwarder.normalize(10f, 0f, rect).first, 1e-9)
        assertEquals(1.0, CarPlayTouchForwarder.normalize(1990f, 0f, rect).first, 1e-9)
    }

    @Test fun anExplicitDrawRectWins() {
        val rect = TouchContentRect(left = 100f, top = 50f, width = 800f, height = 400f)
        val (x, y) = CarPlayTouchForwarder.normalize(500f, 250f, rect)
        assertEquals(0.5, x, 1e-9)
        assertEquals(0.5, y, 1e-9)
    }

    /** Movimentos pendentes se fundem; DOWN e UP passam todos, na ordem. */
    @Test fun movesCoalesceButDownAndUpAreNeverLost() {
        val sent = mutableListOf<List<AirPlayContact>>()
        val forwarder = CarPlayTouchForwarder(sendTouch = { sent += it; true }, threaded = false)
        forwarder.enqueue(listOf(contact(0, 0.1)), isMove = false) // DOWN
        forwarder.enqueue(listOf(contact(0, 0.2)), isMove = true)
        forwarder.enqueue(listOf(contact(0, 0.3)), isMove = true)
        forwarder.enqueue(listOf(contact(0, 0.4)), isMove = true)
        forwarder.enqueue(listOf(contact(0, 0.4, down = false)), isMove = false) // UP
        forwarder.flush()

        assertEquals(listOf(0.1, 0.4, 0.4), sent.map { it.single().x })
        assertEquals(listOf(true, true, false), sent.map { it.single().down })
    }

    /** Mudou o conjunto de dedos: não é o mesmo estado, não se funde. */
    @Test fun aMoveWithADifferentFingerSetIsNotMerged() {
        val sent = mutableListOf<List<AirPlayContact>>()
        val forwarder = CarPlayTouchForwarder(sendTouch = { sent += it; true }, threaded = false)
        forwarder.enqueue(listOf(contact(0, 0.1)), isMove = true)
        forwarder.enqueue(listOf(contact(0, 0.2), contact(1, 0.8)), isMove = true)
        forwarder.flush()
        assertEquals(2, sent.size)
    }

    @Test fun aFullQueueDropsOnlyStaleMoves() {
        val sent = mutableListOf<List<AirPlayContact>>()
        val forwarder = CarPlayTouchForwarder(sendTouch = { sent += it; true }, threaded = false)
        repeat(CarPlayTouchForwarder.MAX_PENDING) { index ->
            // Alterna o dedo para nada se fundir: enche a fila de movimentos distintos.
            forwarder.enqueue(listOf(contact(index % 2, 0.1)), isMove = true)
        }
        forwarder.enqueue(listOf(contact(5, 0.9, down = false)), isMove = false) // UP com a fila cheia
        forwarder.flush()
        assertEquals(CarPlayTouchForwarder.MAX_PENDING, sent.size)
        assertFalse("o UP tem de sair", sent.last().single().down)
    }

    /** F02: o envio não acontece na thread que chamou — que no app é a da UI. */
    @Test fun sendingHappensOffTheCallingThreadAndInOrder() {
        val threads = Collections.synchronizedList(mutableListOf<Thread>())
        val xs = Collections.synchronizedList(mutableListOf<Double>())
        val done = CountDownLatch(3)
        val forwarder = CarPlayTouchForwarder(sendTouch = {
            threads += Thread.currentThread()
            xs += it.single().x
            done.countDown()
            true
        })
        try {
            forwarder.enqueue(listOf(contact(0, 0.1)), isMove = false)
            forwarder.enqueue(listOf(contact(0, 0.2)), isMove = false)
            forwarder.enqueue(listOf(contact(0, 0.3, down = false)), isMove = false)
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertTrue(threads.none { it === Thread.currentThread() })
            assertEquals(listOf(0.1, 0.2, 0.3), xs.toList())
        } finally {
            forwarder.close()
        }
    }

    /** Fim da sessão com o dedo na tela: o iPhone recebe a soltura, não fica com dedo preso. */
    @Test fun closeReleasesAFingerTheIphoneStillSeesDown() {
        val sent = mutableListOf<List<AirPlayContact>>()
        val forwarder = CarPlayTouchForwarder(sendTouch = { sent += it; true }, threaded = false)
        forwarder.enqueue(listOf(contact(0, 0.3), contact(1, 0.6)), isMove = false)
        forwarder.flush()
        forwarder.close()

        assertEquals(2, sent.size)
        assertTrue(sent.last().none { it.down })
        assertEquals(listOf(0, 1), sent.last().map { it.id })
        // Fechado, não envia mais nada.
        forwarder.enqueue(listOf(contact(0, 0.5)), isMove = false)
        forwarder.flush()
        assertEquals(2, sent.size)
    }

    @Test fun closeWithNoFingerDownSendsNothing() {
        val sent = mutableListOf<List<AirPlayContact>>()
        val forwarder = CarPlayTouchForwarder(sendTouch = { sent += it; true }, threaded = false)
        forwarder.enqueue(listOf(contact(0, 0.3, down = false)), isMove = false)
        forwarder.flush()
        forwarder.close()
        assertEquals(1, sent.size)
    }
}
