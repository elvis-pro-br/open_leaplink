package com.leaplink.app.input

import com.leaplink.app.input.MultiFingerTapGate.Action
import com.leaplink.app.input.MultiFingerTapGate.Sample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiFingerTapGateTest {

    private val forwarded = ArrayList<String>()
    private val discarded = ArrayList<String>()
    private val gestures = ArrayList<MultiFingerTapGate.Detail>()
    private var holdArmed = false

    private val gate = MultiFingerTapGate<String>(
        forward = { forwarded += it },
        discard = { discarded += it },
        scheduleHold = { holdArmed = true },
        cancelHold = { holdArmed = false },
        onGesture = { gestures += it },
    )

    private fun send(name: String, action: Action, pointers: Int, t: Long, x: Float = 100f, y: Float = 100f) =
        gate.onEvent(Sample(action, pointers, t, x, y), name)

    /** Um toque de três dedos começando em [t]: dedos a 0/20/40 ms, solta aos 150 ms. */
    private fun threeFingerTap(t: Long, tag: String) {
        send("$tag-d", Action.DOWN, 1, t)
        send("$tag-p2", Action.POINTER_DOWN, 2, t + 20)
        send("$tag-p3", Action.POINTER_DOWN, 3, t + 40)
        send("$tag-u3", Action.POINTER_UP, 3, t + 140)
        send("$tag-u2", Action.POINTER_UP, 2, t + 145)
        send("$tag-u", Action.UP, 1, t + 150)
    }

    @Test
    fun `tres toques de tres dedos disparam e nada chega ao telefone`() {
        threeFingerTap(1_000, "a")
        threeFingerTap(1_300, "b")
        threeFingerTap(1_600, "c")
        assertEquals(1, gestures.size)
        assertEquals(listOf(40L, 40L, 40L), gestures[0].spreadsMs)
        assertTrue(forwarded.isEmpty())
        assertEquals(18, discarded.size)
    }

    @Test
    fun `dois toques de tres dedos nao disparam`() {
        threeFingerTap(1_000, "a")
        threeFingerTap(1_300, "b")
        assertTrue(gestures.isEmpty())
    }

    @Test
    fun `pausa longa entre toques recomeca a contagem`() {
        threeFingerTap(1_000, "a")
        threeFingerTap(1_300, "b")
        threeFingerTap(2_500, "c")
        assertTrue(gestures.isEmpty())
    }

    @Test
    fun `toque de um dedo curto chega inteiro na soltura`() {
        send("d", Action.DOWN, 1, 0)
        assertTrue(forwarded.isEmpty())
        send("u", Action.UP, 1, 50)
        assertEquals(listOf("d", "u"), forwarded)
    }

    @Test
    fun `retencao vencida entrega o retido e o resto passa direto`() {
        send("d", Action.DOWN, 1, 0)
        assertTrue(holdArmed)
        gate.onHoldExpired()
        assertEquals(listOf("d"), forwarded)
        send("m", Action.MOVE, 1, 120, x = 101f)
        send("u", Action.UP, 1, 200)
        assertEquals(listOf("d", "m", "u"), forwarded)
    }

    @Test
    fun `arrastar sai da retencao na hora`() {
        send("d", Action.DOWN, 1, 0)
        send("m", Action.MOVE, 1, 16, x = 160f)
        assertEquals(listOf("d", "m"), forwarded)
    }

    @Test
    fun `pinca de dois dedos e do telefone`() {
        send("d", Action.DOWN, 1, 0)
        send("p2", Action.POINTER_DOWN, 2, 20)
        gate.onHoldExpired()
        send("m", Action.MOVE, 2, 100, x = 200f)
        assertEquals(listOf("d", "p2", "m"), forwarded)
        assertTrue(gestures.isEmpty())
    }

    @Test
    fun `terceiro dedo depois da retencao e do telefone`() {
        send("d", Action.DOWN, 1, 0)
        gate.onHoldExpired()
        send("p2", Action.POINTER_DOWN, 2, 100)
        send("p3", Action.POINTER_DOWN, 3, 120)
        assertEquals(listOf("d", "p2", "p3"), forwarded)
    }

    @Test
    fun `tres dedos arrastando nao conta como toque`() {
        repeat(3) { i ->
            val t = 1_000L + i * 300
            send("d$i", Action.DOWN, 1, t)
            send("p2$i", Action.POINTER_DOWN, 2, t + 10)
            send("p3$i", Action.POINTER_DOWN, 3, t + 20)
            send("m$i", Action.MOVE, 3, t + 80, x = 200f)
            send("u$i", Action.UP, 1, t + 150)
        }
        assertTrue(gestures.isEmpty())
        assertTrue(forwarded.isEmpty())
    }

    @Test
    fun `toque do telefone no meio quebra a serie`() {
        threeFingerTap(1_000, "a")
        threeFingerTap(1_300, "b")
        send("d", Action.DOWN, 1, 1_500)
        send("u", Action.UP, 1, 1_540)
        threeFingerTap(1_700, "c")
        assertTrue(gestures.isEmpty())
    }

    @Test
    fun `reset descarta o retido`() {
        send("d", Action.DOWN, 1, 0)
        gate.reset()
        assertEquals(listOf("d"), discarded)
        assertTrue(forwarded.isEmpty())
    }
}
