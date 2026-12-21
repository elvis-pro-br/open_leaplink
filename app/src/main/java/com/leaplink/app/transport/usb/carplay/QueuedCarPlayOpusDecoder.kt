package com.leaplink.app.transport.usb.carplay

import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One codec owner; UDP reception never waits for MediaCodec or for its teardown. */
internal class QueuedCarPlayOpusDecoder(
    private val factory: () -> CarPlayOpusDecoder,
    private val onPcm: (ByteArray) -> Unit,
    private val onFailure: (Throwable) -> Unit,
    private val nowNanos: () -> Long = System::nanoTime,
) : CarPlayOpusDecoder {
    private data class Packet(val bytes: ByteArray, val sample: Int, val arrived: Long)
    private val queue = LinkedBlockingDeque<Packet>(MAX_PACKETS)
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val worker = Thread(::run, "leaplink-carplay-opus").apply { isDaemon = true }

    override fun decode(packet: ByteArray): ByteArray = decode(packet, 0)

    override fun decode(packet: ByteArray, sample: Int): ByteArray {
        if (!closed.get()) {
            val item = Packet(packet, sample, nowNanos())
            if (!queue.offerLast(item)) { queue.pollFirst(); queue.offerLast(item) }
            if (started.compareAndSet(false, true)) worker.start()
        }
        return EMPTY
    }

    private fun run() {
        var decoder: CarPlayOpusDecoder? = null
        try {
            decoder = factory()
            while (!closed.get()) {
                val item = queue.pollFirst(5, TimeUnit.MILLISECONDS)
                if (item != null && nowNanos() - item.arrived <= MAX_AGE_NANOS) {
                    deliver(decoder.decode(item.bytes, item.sample))
                }
                // Also after a short navigation/Siri burst has ended.
                if (!closed.get()) deliver(decoder.drain())
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            if (!closed.get()) onFailure(error)
        } finally {
            closed.set(true)
            queue.clear()
            decoder?.let { runCatching { it.close() } }
        }
    }

    private fun deliver(pcm: ByteArray) { if (!closed.get() && pcm.isNotEmpty()) onPcm(pcm) }

    override fun close() {
        closed.set(true)
        queue.clear()
        worker.interrupt()
        // No join under the sink's audio monitor: callbacks take that same monitor.
    }

    internal fun awaitStopped(timeoutMillis: Long): Boolean {
        if (worker !== Thread.currentThread()) worker.join(timeoutMillis)
        return !worker.isAlive
    }

    private companion object {
        const val MAX_PACKETS = 16
        const val MAX_AGE_NANOS = 200_000_000L
        val EMPTY = ByteArray(0)
    }
}
