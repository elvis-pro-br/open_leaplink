package com.leaplink.app.transport.usb.carplay.airplay

/** Bounded handoff: the WCP UDP receiver never waits for codec initialization or a sink lock. */
internal class AudioDatagramInbox(
    private val maxAgeNanos: Long,
    private val maxPackets: Int = 64,
    private val maxBytes: Int = 512 * 1024,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    data class Packet(val bytes: ByteArray, val arrivalNanos: Long)
    private val lock = Object()
    private val packets = ArrayDeque<Packet>()
    private var bytes = 0
    private var closed = false
    @Volatile var overflowDropped = 0L
        private set
    @Volatile var staleDropped = 0L
        private set
    @Volatile var peakPackets = 0
        private set
    @Volatile var maxDeliveredAgeMs = 0L
        private set
    val pendingPackets: Int get() = synchronized(lock) { packets.size }

    init { require(maxAgeNanos > 0 && maxPackets > 0 && maxBytes > 0) }

    fun offer(data: ByteArray, arrivalNanos: Long): Boolean = synchronized(lock) {
        if (closed || data.isEmpty()) return@synchronized false
        if (data.size > maxBytes) { overflowDropped++; return@synchronized false }
        while (packets.isNotEmpty() && (packets.size >= maxPackets || bytes.toLong() + data.size > maxBytes)) {
            bytes -= packets.removeFirst().bytes.size
            overflowDropped++
        }
        packets.addLast(Packet(data, arrivalNanos))
        bytes += data.size
        peakPackets = maxOf(peakPackets, packets.size)
        lock.notifyAll()
        true
    }

    fun take(timeoutMs: Long): Packet? = synchronized(lock) {
        val deadline = nowNanos() + timeoutMs.coerceAtLeast(0) * 1_000_000L
        while (!closed) {
            while (packets.isNotEmpty()) {
                val packet = packets.removeFirst()
                bytes -= packet.bytes.size
                val age = (nowNanos() - packet.arrivalNanos).coerceAtLeast(0L)
                if (age > maxAgeNanos) { staleDropped++; continue }
                maxDeliveredAgeMs = maxOf(maxDeliveredAgeMs, age / 1_000_000L)
                return@synchronized packet
            }
            val remaining = deadline - nowNanos()
            if (remaining <= 0) return@synchronized null
            lock.wait(remaining / 1_000_000L, (remaining % 1_000_000L).toInt())
        }
        null
    }

    fun close() = synchronized(lock) {
        closed = true
        packets.clear()
        bytes = 0
        lock.notifyAll()
    }
}
