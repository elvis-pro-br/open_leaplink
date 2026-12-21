package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.*
import org.junit.Test

/**
 * A fila de vídeo do CarPlay: limites de quantidade, bytes e idade, e o contrato
 * da cadeia de referência — perda nunca deixa passar um quadro cujo pai sumiu.
 */
class CarPlayVideoQueueTest {
    @Test fun wirelessCapacityAbsorbsTwelveFreshFramesWithoutBreakingReferences() {
        val queue = CarPlayVideoQueue(maxFrames = CarPlayVideoQueue.WIRELESS_MAX_FRAMES,
            nowNanos = { now })
        repeat(12) { n -> queue.offerFrame(byteArrayOf(n.toByte()), n == 0, n.toLong(), now) }
        assertEquals(0L, queue.capacityBreaks)
        assertEquals(0L, queue.chainBreaks)
        assertEquals(12, queue.pendingItems)
        now = 149_000_000L
        repeat(12) { assertNotNull(queue.take(0)) }
        assertEquals(0L, queue.ageBreaks)
    }
    @Test fun wirelessBurstCapacityDoesNotRelaxTheVideoAgeLimit() {
        val queue = CarPlayVideoQueue(maxFrames = CarPlayVideoQueue.WIRELESS_MAX_FRAMES,
            nowNanos = { now })
        queue.offerFrame(byteArrayOf(1), true, 0L, now)
        now = 151_000_000L
        assertNull(queue.take(0))
        assertEquals(1L, queue.ageBreaks)
        assertTrue(queue.awaitingRandomAccess)
    }
    private var now = 0L
    private val queue = CarPlayVideoQueue(maxFrames = 4, maxBytes = 1_000, maxAgeNanos = 100, nowNanos = { now })

    private fun frame(tag: Int, randomAccess: Boolean = false, size: Int = 10) =
        queue.offerFrame(ByteArray(size) { tag.toByte() }, randomAccess, ptsMs = tag.toLong(), arrivalNanos = now)

    private fun drain(): List<String> {
        val out = mutableListOf<String>()
        while (true) {
            when (val item = queue.take(0) ?: break) {
                is CarPlayVideoQueue.Item.Config -> out += "config"
                is CarPlayVideoQueue.Item.Frame -> out += (if (item.randomAccess) "K" else "P") + item.ptsMs
                CarPlayVideoQueue.Item.Pause -> out += "pause"
            }
        }
        return out
    }

    @Test fun nothingButAKeyFrameOpensTheChain() {
        assertFalse(frame(1))
        assertTrue(queue.awaitingRandomAccess)
        assertTrue(frame(2, randomAccess = true))
        assertTrue(frame(3))
        assertFalse(queue.awaitingRandomAccess)
        assertEquals(listOf("K2", "P3"), drain())
    }

    @Test fun aNewConfigurationStartsANewChainAndDropsTheOldFrames() {
        frame(1, randomAccess = true)
        frame(2)
        queue.offerConfig(byteArrayOf(9), com.leaplink.app.transport.usb.carplay.airplay.VideoCodec.H264)
        assertTrue(queue.awaitingRandomAccess)
        assertFalse(frame(3))
        frame(4, randomAccess = true)
        assertEquals(listOf("config", "K4"), drain())
    }

    /** Fila cheia: os dependentes saem até o último ponto de entrada, que fica. */
    @Test fun overflowKeepsTheNewestKeyFrameAndItsDependents() {
        frame(1, randomAccess = true)
        frame(2)
        frame(3, randomAccess = true)
        frame(4)
        frame(5) // quinto quadro: estoura o teto de 4
        assertEquals(listOf("K3", "P4", "P5"), drain())
        assertFalse(queue.awaitingRandomAccess)
        assertEquals(2L, queue.droppedFrames)
    }

    /** Sem ponto de entrada na fila, a perda fecha a porta até o próximo. */
    @Test fun overflowWithoutAKeyFrameClosesTheChain() {
        frame(1, randomAccess = true)
        assertEquals(listOf("K1"), drain())
        repeat(5) { frame(10 + it) }
        assertTrue(queue.awaitingRandomAccess)
        assertTrue(drain().isEmpty())
        assertFalse("dependente sem pai não entra", frame(20))
        assertTrue(frame(21, randomAccess = true))
        assertEquals(listOf("K21"), drain())
    }

    @Test fun theByteBudgetCountsToo() {
        frame(1, randomAccess = true, size = 600)
        frame(2, size = 600) // 1.200 bytes > 1.000
        assertTrue(queue.awaitingRandomAccess)
        assertTrue(drain().isEmpty())
    }

    /** Quadro velho não vai para a tela, e leva os dependentes com ele. */
    @Test fun aFrameOlderThanTheBudgetBreaksTheChainOnTheWayOut() {
        frame(1, randomAccess = true)
        frame(2)
        now = 500
        assertTrue(drain().isEmpty())
        assertTrue(queue.awaitingRandomAccess)
        assertEquals(1L, queue.chainBreaks)
        assertTrue(queue.maxObservedAgeMs >= 0)
    }

    /** A configuração nunca é descartada: sem ela nada decodifica. */
    @Test fun configurationSurvivesOverflowAndAge() {
        queue.offerConfig(byteArrayOf(1), com.leaplink.app.transport.usb.carplay.airplay.VideoCodec.H264)
        frame(1, randomAccess = true)
        repeat(5) { frame(2 + it) }
        now = 500
        assertEquals(listOf("config"), drain())
    }

    @Test fun closeWakesTheConsumerAndRefusesNewFrames() {
        queue.close()
        assertNull(queue.take(1_000_000_000L))
        assertFalse(frame(1, randomAccess = true))
    }

    /** A pausa leva o que estava pendente do fluxo que acabou e entra uma vez só. */
    @Test fun pauseClearsThePendingStreamAndIsNotDuplicated() {
        queue.offerConfig(byteArrayOf(1), com.leaplink.app.transport.usb.carplay.airplay.VideoCodec.H264)
        frame(1, randomAccess = true)
        queue.offerPause()
        queue.offerPause()
        assertEquals(listOf("pause"), drain())
        assertTrue(queue.awaitingRandomAccess)
    }

    /** Falha do decoder: a cadeia acaba, como numa perda da fila. */
    @Test fun invalidatingTheChainKeepsOnlyTheNewestKeyFrame() {
        frame(1, randomAccess = true)
        frame(2)
        frame(3, randomAccess = true)
        frame(4)
        queue.invalidateChain()
        assertEquals(listOf("K3", "P4"), drain())
        frame(5, randomAccess = false)
        queue.invalidateChain()
        assertTrue(drain().isEmpty())
        assertTrue(queue.awaitingRandomAccess)
    }
}
