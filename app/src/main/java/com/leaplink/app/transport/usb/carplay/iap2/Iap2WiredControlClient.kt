package com.leaplink.app.transport.usb.carplay.iap2

import com.leaplink.app.transport.usb.carplay.CarPlayUsbException

import java.net.Inet6Address
import java.net.InetAddress

/**
 * A sequência de controle do CarPlay com fio, depois que o canal CSM está pronto:
 * identificação, MFi, aviso de energia, as cinco assinaturas e então a
 * disponibilidade do CarPlay — à qual a central responde com o `0x4301`, que
 * diz ao iPhone onde está o servidor AirPlay.
 *
 * É o degrau 7 do fluxo (`docs/PORTING-CARPLAY.md`, seção 3). Com a identidade
 * sintética ele termina no MFi: o iPhone recusa no `0xAA04`, e o registro
 * mostra que identificação, link e CSM estavam certos.
 *
 * O chamador continua dono da [session]. Enquanto [run] roda ele é o único
 * leitor e repassa a [onIncoming] toda mensagem que não trata; não abre o NCM
 * nem implementa o servidor AirPlay — isso é a Fase 3b/3c.
 *
 * Portado do xcertplay (`transport/Iap2WiredControlClient.kt`, GPL-3.0). A
 * ordem das mensagens é a da referência (LIVI) e foi mantida.
 */
class Iap2WiredControlClient(
    private val session: Iap2Session,
    private val mfi: Iap2MfiAuthenticationClient,
) {
    /** Teclas do volante pelo Bluetooth aparecem aqui como efeito no iPhone. */
    private val nowPlayingTrace = Iap2NowPlayingTrace()

    fun run(
        identification: Iap2IdentificationConfig,
        endpoint: Iap2WiredCarPlayEndpoint,
        availableCurrentMilliAmps: Int,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        vehicleStatusProvider: VehicleStatusProvider? = null,
        onIncoming: (Iap2Frame) -> Unit = {},
        onProgress: (String) -> Unit = {},
        /** Degrau vencido, tipado: o chamador não precisa adivinhar pelo texto do onProgress. */
        onStage: (Iap2WiredControlStage) -> Unit = {},
        /**
         * Chamado logo antes de cada `0x4301`; bloqueia até o caminho de dados estar
         * pronto (link NCM conectado). Mandar antes faz o iPhone tentar o AirPlay
         * num link morto e não tentar de novo.
         */
        beforeCarPlayStart: () -> Unit = {},
    ): Iap2WiredControlResult {
        require(availableCurrentMilliAmps in 0..0xffff) {
            "availableCurrentMilliAmps tem de estar em 0..65535"
        }
        require(timeoutMillis == NO_TIMEOUT_MILLIS || timeoutMillis in 1..MAX_TIMEOUT_MILLIS) {
            "timeoutMillis tem de estar em 1..$MAX_TIMEOUT_MILLIS ou ser NO_TIMEOUT_MILLIS"
        }

        val deadlineNanos = Iap2ControlDeadline(timeoutMillis)
        val identified = identification.withVehicleStatusFrom(vehicleStatusProvider)
        if (identified.vehicleStatusEnabled != identification.vehicleStatusEnabled) {
            onProgress("iap2 sem leitura de bateria: não declara veículo elétrico")
        }
        val identification = Iap2IdentificationClient(session)
        identification.identify(identified, requireRemaining(deadlineNanos))
        onProgress("iap2 identification accepted")
        identification.hidMediaRemoteRejection?.let {
            onProgress("iap2 controle remoto de mídia recusado params=$it; identificação refeita sem ele")
        }
        var stage = Iap2WiredControlStage.IDENTIFIED
        onStage(stage)
        mfi.run(session, requireRemaining(deadlineNanos), onProgress)
        stage = Iap2WiredControlStage.AUTHENTICATED
        onStage(stage)
        onProgress("iap2 authentication accepted")
        deadlineNanos.authenticated()

        send(powerSourceUpdate(availableCurrentMilliAmps), deadlineNanos)
        for (subscription in subscriptions()) send(subscription, deadlineNanos)
        if (identification.hidMediaRemoteAccepted) {
            send(Iap2MediaRemote.startHid(), deadlineNanos)
            Iap2MediaRemote.attach(session, "wired")
            onProgress("iap2 controle remoto de mídia aberto (StartHID)")
        }
        stage = Iap2WiredControlStage.SUBSCRIBED
        onStage(stage)
        onProgress("iap2 power/subscriptions sent")

        var forwardedFrames = 0
        var carPlayStartSessions = 0
        val vehicleStatus = Iap2VehicleStatusReporter(vehicleStatusProvider, onProgress)
        try {
            while (true) {
                val remaining = remainingMillis(deadlineNanos)
                if (remaining == 0L) {
                    return Iap2WiredControlResult(Iap2WiredControlTerminal.TIMED_OUT, stage, forwardedFrames, carPlayStartSessions)
                }
                vehicleStatus.tick { send(it, deadlineNanos) }
                val pollTimeout = vehicleStatus.pollTimeout(remaining)
                val incoming = session.recv(pollTimeout)
                if (incoming == null) {
                    if (session.isClosed) {
                        return Iap2WiredControlResult(
                            Iap2WiredControlTerminal.CHANNEL_CLOSED,
                            stage,
                            forwardedFrames,
                            carPlayStartSessions,
                        )
                    }
                    if (remainingMillis(deadlineNanos) == 0L) {
                        return Iap2WiredControlResult(
                            Iap2WiredControlTerminal.TIMED_OUT,
                            stage,
                            forwardedFrames,
                            carPlayStartSessions,
                        )
                    }
                    continue
                }

                when (incoming.messageId) {
                    CARPLAY_AVAILABILITY -> {
                        onProgress("iap2 rx=0x4300 carplay-availability")
                        onProgress(carPlayAvailabilitySummary(incoming.payload))
                        // A referência responde a TODO aviso de disponibilidade com fio; não
                        // condicionar ao booleano de disponibilidade que o iPhone anuncia.
                        beforeCarPlayStart()
                        send(carPlayStartSession(endpoint), deadlineNanos)
                        stage = Iap2WiredControlStage.CARPLAY_START_SENT
                        onStage(stage)
                        carPlayStartSessions++
                        onProgress("iap2 tx=0x4301 carplay-start-session")
                    }

                    Iap2VehicleStatus.START_VEHICLE_STATUS_UPDATES, Iap2VehicleStatus.STOP_VEHICLE_STATUS_UPDATES -> {
                        vehicleStatus.handle(incoming) { send(it, deadlineNanos) }
                    }

                    else -> {
                        onProgress("iap2 rx=0x${incoming.messageId.toString(16).padStart(4, '0')}")
                        nowPlayingTrace.observe(incoming)?.let(onProgress)
                        com.leaplink.app.transport.usb.carplay.CarPlayRouteGuidance.observe(incoming) // REVERSIVEL(cartao-navegacao-painel)
                        com.leaplink.app.cluster.panel.PanelManeuvers.observeRouteTotals(incoming)
                        onIncoming(incoming)
                        forwardedFrames++
                    }
                }
            }
        } finally {
            Iap2MediaRemote.detach(session)
        }
    }

    private fun send(frame: Iap2Frame, deadlineNanos: Iap2ControlDeadline) {
        session.send(frame, requireRemaining(deadlineNanos))
    }

    companion object {
        const val NO_TIMEOUT_MILLIS = Long.MAX_VALUE
        private const val CARPLAY_AVAILABILITY = 0x4300
        private const val CARPLAY_START_SESSION = 0x4301
        private const val DEFAULT_TIMEOUT_MILLIS = 60_000L
        private const val MAX_TIMEOUT_MILLIS = 24 * 60 * 60 * 1_000L
        private const val MAX_RECV_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L

        /** O PowerSourceUpdate com fio exato da referência: corrente e a flag de carregar se alimentado. */
        fun powerSourceUpdate(availableCurrentMilliAmps: Int): Iap2Frame =
            Iap2ControlMessages.powerSourceUpdate(availableCurrentMilliAmps, charging = true)

        /** As cinco assinaturas exatas do bring-up com fio da referência. */
        fun subscriptions(): List<Iap2Frame> = Iap2ControlMessages.subscriptions()

        /** Monta o CarPlayStartSession só com fio; não abre NCM nem socket AirPlay. */
        fun carPlayStartSession(endpoint: Iap2WiredCarPlayEndpoint): Iap2Frame =
            Iap2CarPlayMessages.startSession(
                wiredIpv6Addresses = endpoint.ipv6Addresses,
                airPlayPort = endpoint.airPlayPort,
                deviceIdentifier = endpoint.deviceIdentifier,
                publicKey = endpoint.publicKey,
                sourceVersion = endpoint.sourceVersion,
            )

        fun carPlayAvailabilitySummary(payload: ByteArray): String {
            return try {
                val availability = Iap2CarPlayMessages.availability(payload).wired
                val available = availability?.available
                val transport = availability?.identifier
                "iap2 4300 wiredAvailable=$available usbTransport=${transport ?: "none"}"
            } catch (error: RuntimeException) {
                "iap2 4300 falha ao ler: ${error.message}"
            }
        }

        private fun requireRemaining(deadlineNanos: Iap2ControlDeadline): Long = remainingMillis(deadlineNanos).also {
            if (it == 0L) throw CarPlayUsbException.TimedOut("Tempo esgotado no bring-up do controle iAP2 com fio")
        }

        private fun remainingMillis(deadlineNanos: Iap2ControlDeadline): Long = deadlineNanos.remainingMillis()

    }
}

/** O endereço AirPlay com fio configurado; configurar não afirma que o serviço está no ar. */
class Iap2WiredCarPlayEndpoint(
    ipv6Addresses: List<String>,
    val airPlayPort: Int,
    val publicKey: String,
    val sourceVersion: String,
    val deviceIdentifier: String? = null,
) {
    /** Cópia estável, para o chamador não mudar o endereço já validado antes de codificar. */
    val ipv6Addresses: List<String> = ipv6Addresses.toList()

    init {
        require(ipv6Addresses.isNotEmpty()) { "é preciso pelo menos um endereço IPv6 com fio" }
        require(ipv6Addresses.all(::isIpv6Literal)) { "todo endereço com fio tem de ser um IPv6 literal" }
        require(airPlayPort in 1..65535) { "airPlayPort tem de estar em 1..65535" }
        require(publicKey.isNotEmpty()) { "publicKey é obrigatória e não pode ser vazia" }
        require(sourceVersion.isNotEmpty()) { "sourceVersion é obrigatória e não pode ser vazia" }
        require('\u0000' !in publicKey) { "publicKey não pode conter U+0000" }
        require('\u0000' !in sourceVersion) { "sourceVersion não pode conter U+0000" }
        deviceIdentifier?.let {
            require(it.isNotEmpty()) { "deviceIdentifier é opcional, mas não pode ser vazio quando vier" }
            require('\u0000' !in it) { "deviceIdentifier não pode conter U+0000" }
        }
    }

    private companion object {
        fun isIpv6Literal(value: String): Boolean {
            if (value.contains('%') || '\u0000' in value || !value.contains(':')) return false
            return try {
                InetAddress.getByName(value) is Inet6Address
            } catch (_: Exception) {
                false
            }
        }
    }
}

enum class Iap2WiredControlStage {
    IDENTIFIED,
    AUTHENTICATED,
    SUBSCRIBED,
    CARPLAY_START_SENT,
}

enum class Iap2WiredControlTerminal { CHANNEL_CLOSED, TIMED_OUT }

/** Só o estado final do laço de controle; não é prova de NCM nem de AirPlay disponível. */
data class Iap2WiredControlResult(
    val terminal: Iap2WiredControlTerminal,
    val stage: Iap2WiredControlStage,
    val forwardedFrames: Int,
    val carPlayStartSessionsSent: Int,
)
