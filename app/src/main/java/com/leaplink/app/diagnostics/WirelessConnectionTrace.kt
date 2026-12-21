package com.leaplink.app.diagnostics

import java.util.UUID

/** No addresses, VINs, pairing codes or network credentials in connection-stage records. */
class WirelessConnectionTrace(private val source: String) {
    private val id = UUID.randomUUID().toString().take(8)
    private val started = System.nanoTime()
    fun stage(step: String, outcome: String, detail: String = "") {
        DiagnosticLog.i("connection", "Wireless attempt=$id source=$source step=$step outcome=$outcome " +
            "elapsedMs=${(System.nanoTime() - started) / 1_000_000} $detail")
        DiagnosticLog.fileLogWriter?.flush()
    }

    companion object {
        private val MAC = Regex("(?i)\\b([0-9a-f]{2}[:-]){5}[0-9a-f]{2}\\b")

        /**
         * O tipo e a mensagem de uma falha, numa linha. No teste38 (carro, 17/10) o log
         * só tinha o tipo, e a causa das falhas do hotspot local teve de ser deduzida.
         * Endereços MAC saem; a mensagem é cortada em [MAX_MESSAGE].
         */
        fun failure(error: Throwable): String {
            val message = (error.message ?: error.cause?.message).orEmpty()
                .replace(MAC, "<mac>").replace(Regex("\\s+"), " ").trim().take(MAX_MESSAGE)
            return "failureClass=${error.javaClass.simpleName}" + if (message.isEmpty()) "" else " message=\"$message\""
        }

        private const val MAX_MESSAGE = 200
    }
}
