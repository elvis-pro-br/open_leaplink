package com.leaplink.app.diagnostics.system

import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/** Texto de diagnóstico lido de um comando ou arquivo, com marca de truncamento. */
internal data class DiagnosticText(val bytes: ByteArray, val truncated: Boolean) {
    val text: String get() = bytes.toString(Charsets.UTF_8)
}

/** Lê no máximo limit+1 bytes; um único leitor, snapshots de timeout não esperam I/O. */
internal class DiagnosticTextProgress(private val limit: Int) {
    init { require(limit > 0 && limit < Int.MAX_VALUE) }
    private val buffer = ByteArray(limit + 1)
    private val published = AtomicInteger(0)

    fun read(input: InputStream, checkRunning: () -> Unit): DiagnosticText {
        var used = 0
        while (used < buffer.size) {
            checkRunning()
            val count = input.read(buffer, used, minOf(8192, buffer.size - used))
            if (count < 0) break
            if (count == 0) throw java.io.IOException("No progress reading diagnostic source")
            used += count
            published.set(used)
        }
        return snapshot()
    }

    fun snapshot(): DiagnosticText {
        val used = published.get()
        return DiagnosticText(buffer.copyOf(minOf(used, limit)), used > limit)
    }
}

/** Sinaliza que uma captura foi interrompida (timeout ou cancelamento). */
internal class VehicleProbeStopped(val status: String) : RuntimeException()
