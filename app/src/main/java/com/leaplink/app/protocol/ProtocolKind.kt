package com.leaplink.app.protocol

import com.leaplink.app.FeatureFlags

/**
 * Os três protocolos de projeção que o LeapLink reconhece.
 *
 * A ordem do enum é a ordem das abas na tela inicial.
 *
 * O [ANDROID_AUTO] e o [CARPLAY] (iPhone direto no cabo) projetam. O
 * [CARLINKIT] usa o motor isolado do adaptador AutoKit.
 */
enum class ProtocolKind(
    /** Rótulo da aba. Nome do produto, não traduzido. */
    val label: String,
    /** Quem executa a sessão do outro lado do cabo. */
    val peer: ProtocolPeer,
) {
    /**
     * Android Auto por cabo, AOA v2. O telefone é o acessório; a central é o
     * host e o motor AA roda **aqui dentro** (aasdk/JNI).
     */
    ANDROID_AUTO("Android Auto", ProtocolPeer.PHONE),

    /**
     * CarPlay com o iPhone direto no cabo da central: iAP2 pelo multiplexador e
     * AirPlay pelo link IP, com a identidade MFi do LeapLink.
     */
    CARPLAY("CarPlay", ProtocolPeer.PHONE),

    /**
     * Dongle AutoKit no cabo. O dongle executa o CarPlay ou o Android Auto
     * do celular — sem fio, ou com o celular no cabo dele — e entrega à central
     * vídeo e áudio prontos; a central só mostra e devolve toque. CarPlay e
     * Android Auto pelo dongle são esta aba, não as outras duas: o motor, o
     * transporte e a lista de aparelhos são do dongle.
     */
    CARLINKIT("AutoKit", ProtocolPeer.ADAPTER),
    ;

    /** Ligado em `FeatureFlags`? Desligado, a aba aparece mas não conecta. */
    val enabled: Boolean
        get() = when (this) {
            ANDROID_AUTO -> FeatureFlags.PROTOCOL_ANDROID_AUTO
            CARPLAY -> FeatureFlags.PROTOCOL_CARPLAY
            CARLINKIT -> FeatureFlags.PROTOCOL_CARLINKIT
        }

    /**
     * Por que a aba não conecta, em uma linha, para a própria aba mostrar.
     *
     * Vazio quando o protocolo está ligado. O texto diz o que falta — não
     * "em breve" — porque o que falta é diferente em cada um e é isso que
     * decide o que testar primeiro.
     */
    val pendingReason: String
        get() = when {
            enabled -> ""
            this == CARPLAY ->
                "Falta a autenticação do iPhone."
            this == CARLINKIT ->
                "Falta o motor do dongle; só a identificação USB está pronta."
            else -> "Desligado em FeatureFlags."
        }

    companion object {
        /** O protocolo que de fato projeta hoje. */
        val DEFAULT = ANDROID_AUTO

        /** As abas, na ordem do enum. */
        val TABS: List<ProtocolKind> = entries

        /** Só os que conectam. */
        fun enabledKinds(): List<ProtocolKind> = entries.filter { it.enabled }

        /**
         * Resolve um valor guardado em preferências.
         *
         * Um protocolo que foi escolhido e depois desligado volta para o
         * [DEFAULT]: senão o app abriria numa aba que não conecta e pareceria
         * travado.
         */
        fun fromPreference(stored: String?): ProtocolKind {
            val match = fromStoredName(stored)
            return if (match.enabled) match else DEFAULT
        }

        /**
         * Resolve um nome gravado em disco — memórias de aparelhos.
         *
         * Diferente de [fromPreference] num ponto que importa: **não** força
         * o [DEFAULT] quando o protocolo está desligado. A memória de um
         * iPhone continua sendo CarPlay com o CarPlay desligado; reetiquetá-la
         * como Android Auto faria a lista mentir e, na próxima plugada,
         * mandaria o iPhone para a sondagem AOA.
         */
        fun fromStoredName(stored: String?): ProtocolKind {
            // Nome antigo do CARLINKIT, até a 0.3.8.
            if (stored.equals("AUTOKIT", ignoreCase = true)) return CARLINKIT
            return entries.firstOrNull { it.name.equals(stored, ignoreCase = true) } ?: DEFAULT
        }
    }
}

/** Quem fala o protocolo do outro lado do cabo USB. */
enum class ProtocolPeer {
    /** O celular, direto no cabo. */
    PHONE,

    /** Um adaptador que faz a sessão e entrega vídeo pronto. */
    ADAPTER,
}
