package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.diagnostics.OalLog
import java.util.concurrent.atomic.AtomicInteger

/**
 * Uma linha por operação USB concluída (escrita, leitura, falha; timeout de leitura não conta) nas primeiras
 * [MAX_LINES] de cada pipe (29/10/2026). É o que falta para saber, na falha do cabo da
 * 0.4.1h, se o nosso dado não saiu ou se a nossa leitura não voltou: o handshake inteiro
 * (versão, SYN, lockdown, pareamento, iAP2) cabe nisso, e depois a linha cala para não
 * encher a telemetria. Só tamanhos e tempos; nenhum byte de conteúdo.
 */
internal class UsbIoTrace(private val pipe: String) {
    private val lines = AtomicInteger()
    private val startNs = System.nanoTime()

    fun write(bytes: Int, transferred: Int, elapsedNs: Long) =
        line("write#", "bytes=$bytes transferred=$transferred ms=${ms(elapsedNs)}")

    fun read(bytes: Int, elapsedNs: Long) = line("read#", "bytes=$bytes ms=${ms(elapsedNs)}")

    fun failure(what: String, error: Throwable) =
        line("fail#", "$what ${error.javaClass.name}: ${error.message}", warn = true)

    private fun line(kind: String, detail: String, warn: Boolean = false) {
        val n = lines.incrementAndGet()
        if (n > MAX_LINES) return
        val text = "usb io [$pipe/${CarPlayUsbCompat.label()}] $kind$n +${ms(System.nanoTime() - startNs)}ms $detail" +
            if (n == MAX_LINES) " (parando o detalhe por operação)" else ""
        if (warn) OalLog.w(TAG, text) else OalLog.i(TAG, text)
    }

    private fun ms(ns: Long) = ns / 1_000_000L

    private companion object {
        const val TAG = "UsbIoTrace"
        const val MAX_LINES = 200
    }
}
