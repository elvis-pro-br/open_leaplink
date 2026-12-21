package com.leaplink.app.transport.usb.carplay.network

import com.leaplink.app.transport.usb.carplay.NcmUsbBridge
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * Ponte com fio, adaptada de network/Ipv6NcmBridge do DiPlay shared (GPL-3.0).
 *
 * Desde 28/10/2026 (docs/CABO-GC-USB-20261028.md, itens 5 e 6) nenhum sentido aloca por
 * pacote, e as duas threads rodam com prioridade de exibição.
 */
class Ipv6NcmBridge(
    private val ncm: NcmUsbBridge,
    private val input: InputStream,
    private val output: OutputStream,
    hostMac: ByteArray,
    private val closeTun: () -> Unit,
    private val onError: (Throwable) -> Unit,
) : Closeable {
    private val packets = NcmIpv6Packets(hostMac)
    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val threads = mutableListOf<Thread>()

    @Synchronized
    fun start() {
        check(!closed.get() && running.compareAndSet(false, true))
        // Entrada: do bloco remontado direto para o túnel, sem array por pacote (28/10/2026).
        threads += Thread({
            raisePriority()
            pump {
                ncm.receive(1000) { frame, offset, length ->
                    val writeStart = System.nanoTime()
                    val ipv6Length = packets.ipv6InFrame(frame, offset, length)
                    if (ipv6Length > 0) output.write(frame, offset + ETHERNET_HEADER, ipv6Length)
                    val now = System.nanoTime()
                    com.leaplink.app.diagnostics.LinkHealthMonitor.ncmInFrame(now, now - writeStart)
                }
            }
        }, "leaplink-ncm-in")
        val buffer = ByteArray(TUN_READ_BYTES)
        val multicastMac = ByteArray(6)
        // Saída: o pacote do túnel vira quadro e bloco NTB direto no buffer da ponte. Só o
        // Neighbor Advertisement (raro) ainda passa pela reescrita com cópia.
        threads += Thread({
            raisePriority()
            pump {
                val count = input.read(buffer)
                if (count < 0) throw java.io.EOFException("túnel NCM fechado")
                if (count == 0) LockSupport.parkNanos(1_000_000L)
                else if (!packets.validTunPacket(buffer, count)) ncm.onTunPacketDropped(buffer.copyOf(count))
                else if (packets.needsRewrite(buffer, count)) {
                    val packet = buffer.copyOf(count)
                    val frame = packets.fromTun(packet)
                    if (frame != null) ncm.send(frame, WRITE_TIMEOUT_MS) else ncm.onTunPacketDropped(packet)
                } else {
                    val destination = packets.destinationMac(buffer, multicastMac)
                    if (destination != null) ncm.sendIpv6(destination, packets.localMac, buffer, 0, count, WRITE_TIMEOUT_MS)
                    else ncm.onTunPacketDropped(buffer.copyOf(count))
                }
            }
        }, "leaplink-ncm-out")
        threads.forEach { it.isDaemon = true; it.start() }
    }

    /**
     * Item 6 de docs/CABO-GC-USB-20261028.md: as duas threads levam todo o áudio e vídeo por cabo
     * e não podem esperar a vez atrás da interface. URGENT_DISPLAY fica abaixo do áudio
     * (URGENT_AUDIO) e acima do resto do app.
     */
    private fun raisePriority() {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY) }
    }

    private companion object {
        const val ETHERNET_HEADER = 14
        /** Um pacote do túnel; a MTU do NCM é 1500. */
        const val TUN_READ_BYTES = 4096
        const val WRITE_TIMEOUT_MS = 2000
    }

    private fun pump(step: () -> Unit) {
        try {
            while (running.get()) step()
        } catch (error: Exception) {
            if (running.get()) onError(error)
        }
    }

    override fun close() {
        val toJoin = synchronized(this) {
            if (!closed.compareAndSet(false, true)) return
            running.set(false)
            threads.toList()
        }
        runCatching { ncm.close() }
        runCatching { closeTun() }
        toJoin.filter { it !== Thread.currentThread() }.forEach {
            try { it.join(2000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            if (it.isAlive) it.interrupt()
        }
    }
}
