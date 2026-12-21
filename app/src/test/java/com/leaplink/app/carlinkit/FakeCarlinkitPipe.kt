package com.leaplink.app.carlinkit

import com.leaplink.app.carlinkit.transport.CarlinkitBytePipe
import java.util.ArrayDeque
import java.util.Collections

/**
 * Cano dublê: o que o "dongle" manda entra por [deliver] e sai em leituras do
 * tamanho que o leitor pedir; o que a central escreve fica em [writes].
 */
class FakeCarlinkitPipe : CarlinkitBytePipe {
    private val lock = Object()
    private val inbound = ArrayDeque<ByteArray>()

    // Copy-on-write: os testes iteram (count, toList) enquanto a thread do batimento escreve.
    val writes: MutableList<ByteArray> = java.util.concurrent.CopyOnWriteArrayList()

    /** Tamanho de cada pedido de leitura, para conferir que ninguém lê além da mensagem. */
    val readRequests: MutableList<Int> = Collections.synchronizedList(mutableListOf())

    @Volatile var closed = false
        private set

    fun deliver(vararg chunks: ByteArray) = synchronized(lock) {
        chunks.forEach { inbound.addLast(it) }
        lock.notifyAll()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        readRequests += length
        synchronized(lock) {
            val until = System.currentTimeMillis() + timeoutMs
            while (inbound.isEmpty() && !closed) {
                val left = until - System.currentTimeMillis()
                if (left <= 0) return -1
                lock.wait(left)
            }
            if (closed) return -1
            val chunk = inbound.removeFirst()
            val n = minOf(length, chunk.size)
            System.arraycopy(chunk, 0, buffer, offset, n)
            if (n < chunk.size) inbound.addFirst(chunk.copyOfRange(n, chunk.size))
            return n
        }
    }

    override fun write(data: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        writes += data.copyOf()
        return data.size
    }

    override fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }
}
