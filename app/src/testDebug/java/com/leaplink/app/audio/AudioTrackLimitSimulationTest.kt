package com.leaplink.app.audio

import com.leaplink.app.transport.AudioPurpose
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque

/** Discrete fake clock. Mixer quantum is an explicit assumption, not a HAL measurement. */
class AudioTrackLimitSimulationTest {
    private data class Result(val received: Long, val played: Long, val dropped: Long,
                              val windows: List<String>, val pauses: List<Pair<Long, Int>>)

    private fun simulate(legacy: Boolean, jitter: Boolean, quantumMs: Int): Result {
        val rate = 48000
        val frameBytes = 4
        val nativeFrames = rate * 150 / 1000
        // Historical resize comparison has no preroll/recovery and a 60 ms queue.
        // The new aggregate reserve is tested separately through the real slot.
        val policy = AudioBufferPolicy.plan(AudioPurpose.MEDIA, false, rate, 2, 15376, 1000)
            .copy(pendingMs = 60, prerollMs = 0)
        val trackFrames = if (legacy) rate * 20 / 1000 else maxOf(policy.targetFrames, nativeFrames)
        val queueFrames = rate * policy.pendingMs / 1000
        val queue = ArrayDeque<Int>()
        val held = ArrayDeque<Int>()
        val pauses = if (jitter) ArrivalPauseProfile("11out") else null
        val flow = AudioFlowWindow(rate.toLong() * frameBytes)
        var queued = 0
        var buffer = 0
        var current = 0
        var claimedAt = 0
        var generated = 0
        var received = 0L
        var played = 0L
        var playedAtTick = 0L
        var dropped = 0L
        fun discard(frames: Int) { dropped += frames; flow.recordDrop(frames * frameBytes) }
        fun offer(frames: Int) {
            received += frames
            flow.recordIn(frames * frameBytes)
            while (queue.isNotEmpty() && queued + frames > queueFrames) {
                val old = queue.removeFirst(); queued -= old; discard(old)
            }
            queue.addLast(frames); queued += frames
        }
        // Source and writer advance independently on the same deterministic clock.
        for (now in 0..26000) {
            if (now > 0 && now % quantumMs == 0) {
                val consumed = minOf(buffer, rate * quantumMs / 1000)
                buffer -= consumed; played += consumed
            }
            while (generated < rate * 24 && generated * 1000L <= now.toLong() * rate) {
                val packet = minOf(354, rate * 24 - generated)
                held.addLast(packet); generated += packet
            }
            if (pauses == null || pauses.releaseAt(now.toLong()) <= now) {
                while (held.isNotEmpty()) offer(held.removeFirst())
            }
            while (true) {
                if (current == 0) {
                    if (queue.isEmpty()) break
                    current = queue.removeFirst(); queued -= current; claimedAt = now
                }
                val written = minOf(current, trackFrames - buffer)
                current -= written; buffer += written
                flow.recordLevel((buffer + queued).toLong() * frameBytes)
                if (current == 0) continue
                if (now - claimedAt > policy.pendingMs) { discard(current); current = 0; continue }
                break
            }
            if (now > 0 && now % 1000 == 0) {
                flow.tick((played - playedAtTick) * frameBytes, (buffer + queued).toLong() * frameBytes)
                playedAtTick = played
            }
        }
        assertEquals("Every frame must be accounted after draining", received, played + dropped)
        assertEquals(0, buffer + queued + current + held.sum())
        return Result(received, played, dropped,
            flow.drainLines("Audio window: model quantumMs=$quantumMs legacy=$legacy jitter=$jitter"),
            pauses?.events?.toList().orEmpty())
    }

    @Test fun `corrected 150 ms floor avoids steady loss at different mixer quanta`() {
        for (quantum in listOf(1, 20, 40)) {
            val result = simulate(false, false, quantum)
            assertEquals(0L, result.dropped)
        }
    }

    @Test fun `old 20 ms resize loses half only when mixer quantum exceeds capacity`() {
        val coarse = simulate(true, false, 40)
        val fine = simulate(true, false, 1)
        assertTrue(coarse.dropped.toDouble() / coarse.received in 0.45..0.55)
        assertEquals(0L, fine.dropped)
    }

    @Test fun `all six pauses keep corrected total discard below eight percent`() {
        val result = simulate(false, true, 40)
        assertEquals(listOf(61, 67, 79, 90, 110, 456), result.pauses.take(6).map { it.second })
        assertTrue(result.dropped > 0)
        assertTrue(result.dropped.toDouble() / result.received < 0.08)
    }

    @Test fun `emit reproducible comparison table and production flow windows`() {
        for (quantum in listOf(1, 40)) for (legacy in listOf(true, false)) for (jitter in listOf(false, true)) {
            val result = simulate(legacy, jitter, quantum)
            println("AUDIO_SIM quantumMs=$quantum legacy=$legacy jitter=$jitter receivedFrames=${result.received} " +
                "playedFrames=${result.played} droppedFrames=${result.dropped}")
            result.windows.forEach(::println)
        }
    }
}
