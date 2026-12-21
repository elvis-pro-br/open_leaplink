package com.leaplink.app.ui.projection

import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.session.ProjectionArbiter

/**
 * A projeção de agora, para o cartão das configurações: com vários aparelhos
 * na memória, o botão "Encerrar projeção" sozinho não dizia o que encerrava.
 */
data class ActiveProjectionInfo(
    val name: String,
    /** O que ele projeta, para o ícone. */
    val projects: ProtocolKind,
    /** Protocolo e caminho, no texto da lista de conexões recentes. */
    val route: String,
    /** Imagem na tela; antes disso, montando. */
    val streaming: Boolean,
    /** Desde quando há imagem; `null` enquanto monta. */
    val streamingSinceMs: Long? = null,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val fps: Int = 0,
    /** "H.264" ou "H.265" quando o decoder do app decodifica; `null` pelo adaptador. */
    val codec: String? = null,
    /** Taxa do vídeo recebido, em kbit/s; 0 pelo adaptador ou sem medida. */
    val bitrateKbps: Int = 0,
    /** Nome do adaptador, quando a projeção passa por um. */
    val adapterName: String? = null,
    /** A projeção usa o cabo da central: outro celular ali não tem para onde ir. */
    val usesCable: Boolean = false,
)

/** Um celular no cabo da central esperando, enquanto outra projeção está no ar. */
data class CableWaitingPhone(
    /** O id do aparelho no barramento, para o toque conectar. */
    val deviceName: String,
    val name: String,
    val projects: ProtocolKind,
)

internal object ActiveProjection {

    /** O que cada motor sabe agora; o [ProjectionViewModel] junta. */
    data class Sources(
        val holder: ProjectionArbiter.Owner?,
        /** Celular do Android Auto no cabo (modelo informado, senão o nome USB). */
        val cablePhoneName: String? = null,
        /** Nome que o celular do Android Auto deu na descoberta de serviços. */
        val reportedPhoneName: String? = null,
        val androidAutoStreaming: Boolean = false,
        /** Android Auto sem fio no ar; ele não reserva o árbitro, só o cabo reserva. */
        val androidAutoWirelessLive: Boolean = false,
        val carPlayWireless: Boolean = false,
        val carPlayStreaming: Boolean = false,
        /** Pelo adaptador (o motor externo): imagem na tela, celular e o que ele projeta. */
        val adapterStreaming: Boolean = false,
        val adapterPhoneName: String? = null,
        val adapterPhoneProjects: ProtocolKind? = null,
        val adapterName: String? = null,
        val videoWidth: Int = 0,
        val videoHeight: Int = 0,
        val fps: Float = 0f,
        /** O formato do decoder do app ("H.264", "H.265"); vazio ou "none" sem vídeo. */
        val videoCodec: String? = null,
        val bitrateKbps: Float = 0f,
        /** O nome que o dono deu ao celular, desta conexão ([ProjectionPhoneLabel]). */
        val chosenPhone: com.leaplink.app.session.ProjectionPhoneLabel.Chosen? = null,
    )

    fun build(s: Sources): ActiveProjectionInfo? = when (s.holder) {
        null -> if (s.androidAutoWirelessLive) {
            ActiveProjectionInfo(
                name = s.phoneLabel(ProtocolKind.ANDROID_AUTO, wireless = true) ?: s.reportedPhoneName ?: "Celular Android",
                projects = ProtocolKind.ANDROID_AUTO,
                route = "Android Auto sem fio",
                streaming = s.androidAutoStreaming,
                videoWidth = s.videoWidth,
                videoHeight = s.videoHeight,
                fps = s.fps.toInt(),
                codec = s.codecLabel(),
                bitrateKbps = s.bitrateKbps.toInt(),
            )
        } else {
            null
        }
        ProjectionArbiter.Owner.ANDROID_AUTO -> {
            val cable = !s.androidAutoWirelessLive && s.cablePhoneName != null
            ActiveProjectionInfo(
                name = (if (cable) s.cablePhoneName else s.phoneLabel(ProtocolKind.ANDROID_AUTO, wireless = true))
                    ?: s.cablePhoneName ?: s.reportedPhoneName ?: "Celular Android",
                projects = ProtocolKind.ANDROID_AUTO,
                route = if (cable) "Android Auto pelo cabo" else "Android Auto sem fio",
                streaming = s.androidAutoStreaming,
                usesCable = cable,
                videoWidth = s.videoWidth,
                videoHeight = s.videoHeight,
                fps = s.fps.toInt(),
                codec = s.codecLabel(),
                bitrateKbps = s.bitrateKbps.toInt(),
            )
        }
        ProjectionArbiter.Owner.CARPLAY -> ActiveProjectionInfo(
            name = s.phoneLabel(ProtocolKind.CARPLAY, s.carPlayWireless) ?: "iPhone",
            projects = ProtocolKind.CARPLAY,
            route = if (s.carPlayWireless) "CarPlay sem fio" else "CarPlay pelo cabo",
            streaming = s.carPlayStreaming,
            usesCable = !s.carPlayWireless,
            codec = s.codecLabel(),
            videoWidth = s.videoWidth,
            videoHeight = s.videoHeight,
            fps = s.fps.toInt(),
            bitrateKbps = s.bitrateKbps.toInt(),
        )
        ProjectionArbiter.Owner.CARLINKIT -> {
            val projects = s.adapterPhoneProjects
            ActiveProjectionInfo(
                // Sem celular ainda, o que se encerra é o adaptador procurando um.
                name = s.adapterPhoneName?.takeIf { it.isNotBlank() } ?: if (projects == null) "AutoKit" else "Celular",
                projects = projects ?: ProtocolKind.CARLINKIT,
                route = if (projects == null) "Procurando o celular pelo AutoKit" else "${projects.label} pelo AutoKit",
                streaming = s.adapterStreaming,
                videoWidth = s.videoWidth,
                videoHeight = s.videoHeight,
                fps = s.fps.toInt(),
                adapterName = s.adapterName?.takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * O celular Android no cabo que pode assumir a projeção, ou `null`.
     *
     * Só com outra projeção no ar e fora do cabo (pelo adaptador, sem fio): a
     * de pé continua, e o celular plugado ganha o aviso e o "Alternar" — quem
     * pluga quase sempre só quer carregar. O nome vem do celular memorizado
     * com o mesmo VID:PID ("Galaxy A54 5G"), senão o nome do USB.
     */
    fun waitingOnCable(
        active: ActiveProjectionInfo?,
        candidates: List<com.leaplink.app.transport.usb.UsbDeviceCandidate>,
        known: List<com.leaplink.app.data.KnownUsbPhone>,
    ): CableWaitingPhone? {
        if (active == null || active.usesCable) return null
        val phone = candidates.firstOrNull {
            it.protocol == ProtocolKind.ANDROID_AUTO && (it.isLikelyPhone || it.isPhoneVendor || it.isAccessoryMode)
        } ?: return null
        val model = known.firstOrNull {
            it.vendorId != 0 && it.vendorId == phone.vendorId && it.productId == phone.productId
        }?.let { it.modelLabel.ifBlank { it.friendlyName } }
        return CableWaitingPhone(phone.deviceName, model ?: phone.friendlyName, ProtocolKind.ANDROID_AUTO)
    }

    /** "Android Auto pelo cabo · há 12 min", ou "· conectando…" antes da imagem. */
    fun statusLine(info: ActiveProjectionInfo, nowMs: Long): String {
        val since = info.streamingSinceMs
        val state = when {
            !info.streaming || since == null -> "conectando…"
            else -> elapsed(nowMs - since)
        }
        return "${info.route} · $state"
    }

    private fun Sources.phoneLabel(protocol: ProtocolKind, wireless: Boolean): String? =
        com.leaplink.app.session.ProjectionPhoneLabel.nameFor(chosenPhone, protocol, wireless)

    private fun Sources.codecLabel(): String? = videoCodec?.takeIf { it.startsWith("H.") || it == "VP9" }

    /** "Imagem 2560×1182 · H.265 · 30 fps · adaptador X"; `null` sem nada a dizer. */
    fun technicalLine(info: ActiveProjectionInfo): String? {
        val parts = buildList {
            if (info.videoWidth > 0 && info.videoHeight > 0) add("Imagem ${info.videoWidth}×${info.videoHeight}")
            info.codec?.let { add(it) }
            if (info.fps > 0) add("${info.fps} fps")
            info.adapterName?.let { add("adaptador $it") }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun elapsed(ms: Long): String {
        val minutes = (ms.coerceAtLeast(0) / 60_000).toInt()
        return when {
            minutes < 1 -> "projetando há menos de 1 min"
            minutes < 60 -> "projetando há $minutes min"
            else -> "projetando há ${minutes / 60} h ${"%02d".format(minutes % 60)} min"
        }
    }
}
