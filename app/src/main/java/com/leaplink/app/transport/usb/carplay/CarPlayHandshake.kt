package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.diagnostics.OalLog

/**
 * O modelo de etapas do handshake CarPlay e o registrador que as manda para a
 * telemetria — a resposta à pergunta "o iPhone faz o handshake?".
 *
 * A dúvida não é "deu certo" (não dá: a identidade é sintética, o iPhone
 * rejeita no fim — ver [CarPlayAuthIdentity]). A dúvida é **até onde o iPhone
 * vai**, e cada falha mora numa etapa diferente:
 *
 * - não reenumerou depois do pedido de fornecedor → o iPhone ignorou o 0x52;
 * - reenumerou mas o USBMUX não apareceu → problema de configuração/descritor;
 * - o iAP2 não identificou → transporte ou enquadramento;
 * - **o desafio chegou** mas a assinatura foi recusada → o iPhone está
 *   falando CarPlay e só faltou a identidade autorizada. É o melhor resultado
 *   possível sem a licença, e é o que este registrador existe para flagrar.
 *
 * ## Privacidade por construção
 *
 * O registrador **não tem** por onde receber bytes de chave, certificado,
 * desafio ou assinatura: os métodos aceitam etapa, resultado e, no máximo, um
 * tamanho (`Int`). Material criptográfico não passa por aqui, então a
 * telemetria (que pode ser enviada quando o usuário liga em Configurações)
 * nunca o carrega — é uma garantia mais forte que filtrar texto depois.
 */
object CarPlayHandshake {

    /** As etapas, na ordem em que o handshake deve passar por elas. */
    enum class Stage {
        /** iPhone enumerou como dispositivo Apple comum. */
        ENUMERATED,

        /** Pedido de fornecedor 0x52 enviado, pedindo a configuração CarPlay. */
        VENDOR_REQUEST_SENT,

        /** iPhone reenumerou na configuração CarPlay. */
        REENUMERATED,

        /**
         * Interface do multiplexador reivindicada (descoberta por descritor,
         * não por número de config fixo), par bulk aberto.
         */
        USBMUX_CLAIMED,

        /** Emparelhamento lockdown fechado e canal TLS de pé sobre o USBMUX. */
        LOCKDOWN_PAIRED,

        /** Função NCM descoberta: link IP sobre o cabo estabelecido. */
        NCM_LINK_UP,

        /** Identificação iAP2 concluída (nome, modelo, série do acessório). */
        IAP2_IDENTIFIED,

        /**
         * Prova MFi do iAP2 enviada: o iPhone pediu certificado e desafio, e a
         * central respondeu. **É aqui que a identidade sintética para** — o
         * iPhone responde `0xAA04`, antes de existir AirPlay. É o teto possível
         * sem identidade autorizada.
         */
        IAP2_AUTH_SENT,

        /** iPhone aceitou a prova MFi do iAP2 (`0xAA05`). Exige identidade autorizada. */
        IAP2_AUTH_ACCEPTED,

        /**
         * O iPhone anunciou o CarPlay (`0x4300`) e a central respondeu com o
         * `0x4301`, dizendo onde está o servidor AirPlay.
         */
        CARPLAY_START_SENT,

        /** AirPlay pareado (pair-setup/pair-verify SRP) sobre o link IP. */
        AIRPLAY_PAIRED,

        /**
         * `/auth-setup` (MFiSAP) respondido: certificado e assinatura enviados.
         * Com a identidade sintética para aqui; com o VMFI.LeapLink segue.
         */
        AUTH_SETUP_SENT,

        /** iPhone aceitou a identidade. Inalcançável com a identidade sintética. */
        AUTH_ACCEPTED,

        /** Primeiro quadro de vídeo CarPlay decodificado. Paridade com o AA. */
        VIDEO_FIRST_FRAME,
    }

    /** Como uma etapa terminou. */
    enum class Outcome {
        /** Passou; o handshake segue para a próxima etapa. */
        OK,

        /** Parou aqui. O ponto de parada é o diagnóstico. */
        FAILED,

        /**
         * Chegou até aqui e parou **como esperado** com a identidade
         * sintética — o iPhone recusou a assinatura. Não é defeito: é a prova
         * de que ele falou CarPlay até o fim.
         */
        REJECTED_AS_EXPECTED,
    }

    const val TAG = "carplay-handshake"

    /** Para onde uma linha de telemetria vai: aviso? e o texto. */
    fun interface Sink {
        fun emit(warn: Boolean, line: String)
    }

    /**
     * O destino real: o pipeline de diagnóstico/telemetria do app, e também o
     * logcat (o `OalLog` escreve nos dois) — na bancada, com o emulador, é
     * pelo logcat que se acompanha a sondagem.
     */
    val DIAGNOSTIC_LOG = Sink { warn, line ->
        if (warn) OalLog.w(TAG, line) else OalLog.i(TAG, line)
    }

    /**
     * Um registrador por tentativa de handshake.
     *
     * Guarda o instante de início para medir quanto cada etapa demora — na
     * bancada é esse delta que distingue "o iPhone está pensando" de "o iPhone
     * desistiu". [clock] e [sink] são injetáveis para o teste não depender do
     * relógio nem do pipeline Android de log.
     */
    class Recorder(
        private val clock: () -> Long = System::currentTimeMillis,
        private val sink: Sink = DIAGNOSTIC_LOG,
    ) {
        private val startedAt = clock()
        private var lastAt = startedAt
        private var terminal = false

        /**
         * Registra uma etapa e seu resultado.
         *
         * @param detail texto curto e livre de segredo (ex.: "config=6",
         *        "ep=0x85", "sig=64B"). Só tamanhos e identificadores de
         *        protocolo — nunca o conteúdo. Opcional.
         */
        fun record(stage: Stage, outcome: Outcome, detail: String? = null) {
            val now = clock()
            val sinceStart = now - startedAt
            val sinceLast = now - lastAt
            lastAt = now
            val suffix = detail?.let { " · $it" }.orEmpty()
            val line = "${stage.name} ${outcome.name} " +
                "(+${sinceLast}ms, t=${sinceStart}ms)$suffix"
            when (outcome) {
                Outcome.OK -> sink.emit(warn = false, line = line)
                Outcome.REJECTED_AS_EXPECTED -> {
                    sink.emit(warn = false, line = line)
                    terminal = true
                }
                Outcome.FAILED -> {
                    sink.emit(warn = true, line = line)
                    terminal = true
                }
            }
        }

        /**
         * Fecha a tentativa com uma linha de resumo.
         *
         * [reached] é a etapa mais avançada que o iPhone alcançou — o campo
         * que, lido depois, responde a pergunta de uma vez. Chamar isto sem um
         * [record] terminal antes significa que o handshake parou sem
         * veredito (cabo saiu, processo morreu); é registrado como tal.
         */
        fun finish(reached: Stage) {
            val total = clock() - startedAt
            val verdict = when {
                reached == Stage.VIDEO_FIRST_FRAME -> "vídeo CarPlay na tela (paridade com o AA)"
                reached == Stage.AUTH_ACCEPTED -> "iPhone aceitou (VMFI.LeapLink autorizado)"
                reached == Stage.AUTH_SETUP_SENT ->
                    "iPhone fez o handshake e chegou à autenticação — parou na identidade"
                reached == Stage.IAP2_AUTH_SENT ->
                    "iPhone identificou a central e pediu a prova MFi — parou na identidade"
                !terminal -> "handshake interrompido em ${reached.name} sem veredito"
                else -> "handshake parou em ${reached.name}"
            }
            sink.emit(warn = false, line = "resumo: $verdict (t=${total}ms)")
        }
    }
}
