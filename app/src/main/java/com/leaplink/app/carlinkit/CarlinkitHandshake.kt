package com.leaplink.app.carlinkit

import com.leaplink.app.diagnostics.OalLog

/**
 * As etapas de uma conexão pelo dongle e o registrador que as manda para a
 * telemetria — para o log de campo dizer **até onde** o dongle foi.
 *
 * Cada parada aponta um culpado diferente:
 *
 * - não abriu → permissão USB ou cabo;
 * - abriu, mas o batimento não pegou → o firmware não aceitou o host (o
 *   watchdog dele derruba o endpoint se o primeiro batimento demora);
 * - inicializou, mas nenhum celular aparece → pareamento, Wi-Fi ou Bluetooth
 *   do lado do dongle;
 * - celular conectado, mas sem imagem → negociação de vídeo ou decoder.
 *
 * Mesmo desenho do `CarPlayHandshake`: os métodos recebem etapa, resultado e um
 * detalhe curto, nunca bytes do protocolo.
 */
object CarlinkitHandshake {

    /** As etapas, na ordem em que a conexão passa por elas. */
    enum class Stage {
        /** Interface do dongle reivindicada, par bulk aberto. */
        USB_OPENED,

        /** Primeiro batimento aceito: o firmware reconhece o host. */
        HEARTBEAT_OK,

        /** Sequência de inicialização enviada (resolução, FPS, áudio, Wi-Fi). */
        INIT_SENT,

        /** O dongle respondeu com versão de firmware e lista de aparelhos. */
        ADAPTER_INFO,

        /** Um celular conectou ao dongle; o detalhe diz se é CarPlay ou Android Auto. */
        PHONE_PLUGGED,

        /** Primeiro quadro de vídeo desenhado. */
        FIRST_FRAME,
    }

    /** Como uma etapa terminou. */
    enum class Outcome { OK, FAILED }

    const val TAG = "carlinkit-handshake"

    /** Para onde uma linha vai: aviso? e o texto. */
    fun interface Sink {
        fun emit(warn: Boolean, line: String)
    }

    /** Logcat e telemetria do app (o `OalLog` escreve nos dois). */
    val DIAGNOSTIC_LOG = Sink { warn, line ->
        if (warn) OalLog.w(TAG, line) else OalLog.i(TAG, line)
    }

    /** Um registrador por tentativa de conexão. */
    class Recorder(
        private val clock: () -> Long = System::currentTimeMillis,
        private val sink: Sink = DIAGNOSTIC_LOG,
    ) {
        private val startedAt = clock()
        private var lastAt = startedAt
        private var failed = false

        /**
         * @param detail texto curto: identificadores e tamanhos ("fw=2025.10",
         *        "phone=CarPlay"), nunca conteúdo do protocolo.
         */
        fun record(stage: Stage, outcome: Outcome, detail: String? = null) {
            val now = clock()
            val line = "${stage.name} ${outcome.name} " +
                "(+${now - lastAt}ms, t=${now - startedAt}ms)" +
                detail?.let { " · $it" }.orEmpty()
            lastAt = now
            if (outcome == Outcome.FAILED) failed = true
            sink.emit(warn = outcome == Outcome.FAILED, line = line)
        }

        /**
         * Fecha a tentativa com a etapa mais avançada alcançada.
         *
         * @param conclusion veredito de quem encerrou de propósito (a sondagem para
         *        depois do celular conectar); vale quando nenhuma etapa falhou.
         */
        fun finish(reached: Stage, conclusion: String? = null) {
            val total = clock() - startedAt
            val verdict = when {
                reached == Stage.FIRST_FRAME -> "imagem do dongle na tela"
                !failed && conclusion != null -> conclusion
                failed -> "conexão parou em ${reached.name}"
                else -> "conexão interrompida em ${reached.name} sem veredito"
            }
            sink.emit(warn = false, line = "resumo: $verdict (t=${total}ms)")
        }
    }
}
