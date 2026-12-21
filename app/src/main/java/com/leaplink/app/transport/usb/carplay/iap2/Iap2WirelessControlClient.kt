package com.leaplink.app.transport.usb.carplay.iap2

import com.leaplink.app.transport.usb.carplay.CarPlayUsbException
import kotlin.math.min

/**
 * A sequência de controle do CarPlay sem fio, depois que o canal CSM está pronto:
 * identificação, MFi, as cinco assinaturas, e então as credenciais do Wi-Fi e os
 * avisos de transporte `0x4E0D`/`0x4E0E`. Ao `0x4300` a central responde com o
 * `0x4301` sem fio, que diz ao iPhone em que rede e endereço está o receptor AirPlay.
 *
 * Roda duas vezes por sessão, em links diferentes ([Iap2WirelessLinkRole]): primeiro
 * no RFCOMM do Bluetooth (o "bootstrap", que só autentica e entrega o Wi-Fi), depois
 * no túnel iAP2 dentro do AirPlay (o fluxo 130), que dura a sessão inteira.
 *
 * O chamador continua dono da [session]. Enquanto [run] roda ele é o único leitor e
 * repassa a [onIncoming] toda mensagem que não trata.
 *
 * Portado do xcertplay/DiPlay (`transport/Iap2WirelessControlClient.kt`, GPL-3.0).
 * A ordem das mensagens e os limites de reenvio do `0x5703` são os da referência.
 */
class Iap2WirelessControlClient(
    private val session: Iap2Session,
    private val mfi: Iap2MfiAuthenticationClient,
) {
    /** Teclas do volante pelo Bluetooth aparecem aqui como efeito no iPhone. */
    private val nowPlayingTrace = Iap2NowPlayingTrace()

    fun run(
        identification: Iap2IdentificationConfig,
        endpoint: Iap2WirelessCarPlayEndpoint,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        vehicleStatusProvider: VehicleStatusProvider? = null,
        onReady: () -> Unit = {},
        beforeStartSession: () -> Unit = {},
        onStartSessionSent: (Iap2StartSessionSent) -> Unit = {},
        onIncoming: (Iap2Frame) -> Unit = {},
        /**
         * Só consultado no laço autenticado, quando o prazo original vence. O chamador
         * tem de provar que a sessão de CarPlay atual está em uso antes de mantê-la.
         */
        keepAliveAfterDeadline: () -> Boolean = { false },
        onProgress: (String) -> Unit = {},
        onMediaTrackChanged: () -> Unit = {},
        /**
         * Canal anunciado por tentativas quando o canal real do hotspot não é legível
         * ([Iap2WifiChannelPlan]). `null` = o canal do [endpoint], como sempre foi.
         */
        channelPlan: Iap2WifiChannelPlan? = null,
        /** O iPhone já está na rede do hotspot (Bonjour, sondagem ou TCP do AirPlay). */
        iphoneOnNetwork: () -> Boolean = { false },
        /** O plano parou num canal (o iPhone entrou com ele). */
        onChannelSettled: (Int) -> Unit = {},
    ): Iap2WirelessControlResult {
        require(identification.wireless != null) {
            "o controle sem fio exige uma identificação com transporte sem fio"
        }
        require(timeoutMillis == NO_TIMEOUT_MILLIS || timeoutMillis in 1..MAX_TIMEOUT_MILLIS) {
            "timeoutMillis tem de estar em 1..$MAX_TIMEOUT_MILLIS ou ser NO_TIMEOUT_MILLIS"
        }

        val deadline = WirelessControlDeadline(timeoutMillis)
        val identified = identification.withVehicleStatusFrom(vehicleStatusProvider)
        if (identified.vehicleStatusEnabled != identification.vehicleStatusEnabled) {
            onProgress("iap2 sem leitura de bateria: não declara veículo elétrico")
        }
        val identificationClient = Iap2IdentificationClient(session)
        identificationClient.identify(identified, deadline.requireRemaining())
        onProgress("iap2 identification accepted")
        identificationClient.hidMediaRemoteRejection?.let {
            onProgress("iap2 controle remoto de mídia recusado params=$it; identificação refeita sem ele")
        }
        var stage = Iap2WirelessControlStage.IDENTIFIED

        mfi.run(session, deadline.requireRemaining(), onProgress)
        stage = Iap2WirelessControlStage.AUTHENTICATED
        onProgress("iap2 authentication accepted")

        for (subscription in Iap2WiredControlClient.subscriptions()) {
            session.send(subscription, deadline.requireRemaining())
        }
        if (identificationClient.hidMediaRemoteAccepted) {
            session.send(Iap2MediaRemote.startHid(), deadline.requireRemaining())
            Iap2MediaRemote.attach(session, "wireless")
            onProgress("iap2 controle remoto de mídia aberto (StartHID)")
        }
        stage = Iap2WirelessControlStage.SUBSCRIBED
        onProgress("iap2 subscriptions sent")
        onReady()

        fun sendControl(frame: Iap2Frame) {
            session.send(frame, deadline.requireRemaining(keepAliveAfterDeadline))
        }

        var forwardedFrames = 0
        var wifiConfigurationsSent = 0
        var carPlayStartSessionsSent = 0
        var preTransportWiFiConfigurationsSent = 0
        var postTransportWiFiConfigurationsSent = 0
        var transportNotificationSeen = false
        var wirelessCarPlayAvailableSeen = false
        val vehicleStatus = Iap2VehicleStatusReporter(vehicleStatusProvider, onProgress)

        // O endpoint com o canal da tentativa atual: vale para o 0x5703 e para o 0x4301.
        var current = channelPlan?.let { endpoint.withChannel(it.channel) } ?: endpoint
        fun nowMs() = System.nanoTime() / 1_000_000L
        fun channelLabel(channel: Int) = if (channel == 0) "0 (automático)" else "$channel"

        /** O iPhone apareceu: o plano para no canal atual, com o registro da tentativa. */
        fun settleChannel(reason: String) {
            val plan = channelPlan ?: return
            if (!plan.active) return
            plan.settle()
            onProgress("wifi canal: iPhone na rede na tentativa ${plan.attempt} canal ${channelLabel(plan.channel)} " +
                "após ${plan.elapsedMillis(nowMs()) / 1000} s ($reason)")
            onChannelSettled(plan.channel)
        }

        /** Venceu o prazo da tentativa sem o iPhone na rede: próximo canal, 0x5703 de novo. */
        fun maybeAdvanceChannel() {
            val plan = channelPlan ?: return
            if (!plan.active) return
            if (iphoneOnNetwork()) {
                settleChannel("visto na rede")
                return
            }
            val waited = plan.elapsedMillis(nowMs())
            if (!plan.advanceIfDue(nowMs())) return
            current = endpoint.withChannel(plan.channel)
            sendControl(accessoryWiFiConfiguration(current))
            wifiConfigurationsSent++
            val last = plan.millisUntilNext(nowMs()) == null
            onProgress("wifi canal: tentativa ${plan.attempt} canal ${channelLabel(plan.channel)} " +
                "(iPhone fora da rede há ${waited / 1000} s; 0x5703 reenviado${if (last) "; última" else ""})")
        }
        fun result(terminal: Iap2WirelessControlTerminal) = Iap2WirelessControlResult(
            terminal,
            stage,
            forwardedFrames,
            wifiConfigurationsSent,
            carPlayStartSessionsSent,
            transportNotificationSeen,
            postTransportWiFiConfigurationsSent,
            wirelessCarPlayAvailableSeen,
        )
        try {
            while (true) {
                val remaining = deadline.remainingMillis(keepAliveAfterDeadline)
                if (remaining == 0L) return result(Iap2WirelessControlTerminal.TIMED_OUT)
                vehicleStatus.tick(::sendControl)
                maybeAdvanceChannel()
                // Acorda a tempo da próxima troca de canal, mesmo sem mensagem do iPhone.
                val pollTimeout = channelPlan?.millisUntilNext(nowMs())
                    ?.let { minOf(vehicleStatus.pollTimeout(remaining), it.coerceAtLeast(1)) }
                    ?: vehicleStatus.pollTimeout(remaining)
                val incoming = session.recv(pollTimeout)
                if (incoming == null) {
                    if (session.isClosed) return result(Iap2WirelessControlTerminal.CHANNEL_CLOSED)
                    if (deadline.remainingMillis(keepAliveAfterDeadline) == 0L) {
                        return result(Iap2WirelessControlTerminal.TIMED_OUT)
                    }
                    continue
                }

                when (incoming.messageId) {
                    REQUEST_ACCESSORY_WIFI_CONFIGURATION -> {
                        onProgress("iap2 rx=0x5702 request-wifi-configuration")
                        val postTransport = transportNotificationSeen
                        val sentCount = if (postTransport) postTransportWiFiConfigurationsSent else preTransportWiFiConfigurationsSent
                        val limit = if (postTransport) MAX_POST_TRANSPORT_WIFI_CONFIGURATION_SENDS else MAX_PRE_TRANSPORT_WIFI_CONFIGURATION_SENDS
                        if (sentCount >= limit) {
                            onProgress("iap2 0x5703 ignorado: limite de envios da configuração de Wi-Fi")
                        } else {
                            sendControl(accessoryWiFiConfiguration(current))
                            channelPlan?.takeIf { !it.started }?.let { plan ->
                                plan.start(nowMs())
                                onProgress("wifi canal: tentativa 0 canal ${channelLabel(plan.channel)} " +
                                    "(canal real do hotspot ilegível; próximos ${plan.steps.drop(1)} a cada " +
                                    "${plan.nextWaitMillis / 1000} s depois de ${plan.firstWaitMillis / 1000} s)")
                            }
                            stage = later(
                                stage,
                                if (postTransport) {
                                    Iap2WirelessControlStage.POST_TRANSPORT_WIFI_CONFIG_SENT
                                } else {
                                    Iap2WirelessControlStage.WIFI_CONFIG_SENT
                                },
                            )
                            wifiConfigurationsSent++
                            if (postTransport) postTransportWiFiConfigurationsSent++ else preTransportWiFiConfigurationsSent++
                            onProgress("iap2 tx=0x5703 accessory-wifi-configuration")
                        }
                    }

                    CARPLAY_AVAILABILITY -> {
                        onProgress("iap2 rx=0x4300 carplay-availability")
                        settleChannel("0x4300")
                        onProgress(carPlayAvailabilityDiagnostic(incoming))
                        beforeStartSession()
                        sendStartSession(current, ::sendControl, onStartSessionSent)
                        stage = later(stage, Iap2WirelessControlStage.CARPLAY_START_SENT)
                        carPlayStartSessionsSent++
                        onProgress("iap2 tx=0x4301 carplay-start-session")
                    }

                    WIRELESS_CARPLAY_UPDATE -> {
                        val available = Iap2WirelessMessages.wirelessCarPlayAvailability(incoming)
                        if (available) wirelessCarPlayAvailableSeen = true
                        onProgress("iap2 rx=0x4e0d wireless-carplay-update available=$available")
                    }

                    DEVICE_TRANSPORT_IDENTIFIER_NOTIFICATION -> {
                        transportNotificationSeen = true
                        val identifiers = Iap2WirelessMessages.deviceTransportIdentifier(incoming)
                        stage = later(stage, Iap2WirelessControlStage.TRANSPORT_NOTIFIED)
                        onProgress(
                            "iap2 rx=0x4e0e device-transport-identifier " +
                                "bluetooth=${identifiers.bluetoothMac ?: "none"} " +
                                "usb=${identifiers.usbTransportIdentifier ?: "none"}; reenviando 0x5703",
                        )
                        if (postTransportWiFiConfigurationsSent >= MAX_POST_TRANSPORT_WIFI_CONFIGURATION_SENDS) {
                            onProgress("iap2 0x5703 pós-transporte ignorado: limite de envios")
                        } else {
                            sendControl(accessoryWiFiConfiguration(current))
                            stage = later(stage, Iap2WirelessControlStage.POST_TRANSPORT_WIFI_CONFIG_SENT)
                            wifiConfigurationsSent++
                            postTransportWiFiConfigurationsSent++
                            onProgress("iap2 tx=0x5703 post-transport accessory-wifi-configuration")
                        }
                    }

                    Iap2VehicleStatus.START_VEHICLE_STATUS_UPDATES, Iap2VehicleStatus.STOP_VEHICLE_STATUS_UPDATES -> {
                        vehicleStatus.handle(incoming, ::sendControl)
                    }

                    else -> {
                        onProgress("iap2 rx=0x${incoming.messageId.toString(16).padStart(4, '0')}")
                        nowPlayingTrace.observe(incoming, onItemChanged = onMediaTrackChanged)?.let(onProgress)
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

    companion object {
        private const val REQUEST_ACCESSORY_WIFI_CONFIGURATION = 0x5702
        private const val CARPLAY_AVAILABILITY = 0x4300
        private const val WIRELESS_CARPLAY_UPDATE = 0x4e0d
        private const val DEVICE_TRANSPORT_IDENTIFIER_NOTIFICATION = 0x4e0e
        const val NO_TIMEOUT_MILLIS = Long.MAX_VALUE
        private const val DEFAULT_TIMEOUT_MILLIS = 60_000L
        private const val MAX_TIMEOUT_MILLIS = 24 * 60 * 60 * 1_000L
        private const val MAX_PRE_TRANSPORT_WIFI_CONFIGURATION_SENDS = 5
        private const val MAX_POST_TRANSPORT_WIFI_CONFIGURATION_SENDS = 2

        /** Metadado de disponibilidade malformado não muda o comportamento do controle. */
        internal fun carPlayAvailabilityDiagnostic(frame: Iap2Frame): String = try {
            val value = Iap2CarPlayMessages.availability(frame)
            "iap2 availability wired=${value.wired?.available ?: "unknown"} " +
                "wireless=${value.wireless?.available ?: "unknown"} " +
                "themeAssets=${value.themeAssets?.available ?: "unknown"}"
        } catch (error: Exception) {
            "iap2 availability decode=failed failureClass=${error.javaClass.simpleName}"
        }

        /** A dica opcional do AP (BSSID) é independente da identidade do receptor AirPlay. */
        fun accessoryWiFiConfiguration(endpoint: Iap2WirelessCarPlayEndpoint): Iap2Frame =
            Iap2WirelessMessages.accessoryWiFiConfiguration(
                ssid = endpoint.ssid,
                passphrase = endpoint.passphrase,
                channel = endpoint.channel,
                securityType = endpoint.security.wireValue,
                bssid = endpoint.accessPointBssid,
            )

        /** O `0x4301` sem fio: rede, endereço e porta do receptor, e a identidade de pareamento. */
        fun carPlayStartSession(endpoint: Iap2WirelessCarPlayEndpoint): Iap2Frame =
            Iap2CarPlayMessages.startSession(
                wireless = Iap2WirelessSessionParameters(
                    ssid = endpoint.ssid,
                    passphrase = endpoint.passphrase,
                    channel = endpoint.channel,
                    ipAddresses = endpoint.ipAddresses,
                    securityType = endpoint.security.wireValue,
                ),
                airPlayPort = endpoint.airPlayPort,
                deviceIdentifier = endpoint.deviceIdentifier,
                publicKey = endpoint.publicKey,
                sourceVersion = endpoint.sourceVersion,
            )

        private fun later(current: Iap2WirelessControlStage, next: Iap2WirelessControlStage): Iap2WirelessControlStage =
            if (current.ordinal >= next.ordinal) current else next
    }
}

/** Valores de segurança do Wi-Fi no `0x5703` e no `0x4301`. */
enum class Iap2WirelessSecurity(val wireValue: Int) {
    NONE(0),
    WEP(1),
    WPA_WPA2(2),
    WPA3_TRANSITION(3),
    WPA3_ONLY(4),
}

/** A rede e o receptor AirPlay que vão no `0x5703` e no `0x4301` sem fio. */
class Iap2WirelessCarPlayEndpoint(
    val ssid: String,
    val passphrase: String,
    val channel: Int,
    val security: Iap2WirelessSecurity,
    ipAddresses: List<String>,
    val airPlayPort: Int,
    val deviceIdentifier: String,
    val publicKey: String,
    val sourceVersion: String,
    accessPointBssid: ByteArray? = null,
) {
    val ipAddresses: List<String> = ipAddresses.toList()
    val accessPointBssid: ByteArray? = accessPointBssid?.copyOf()

    /** O mesmo receptor com outro canal anunciado ([Iap2WifiChannelPlan]). */
    fun withChannel(channel: Int): Iap2WirelessCarPlayEndpoint =
        if (channel == this.channel) this
        else Iap2WirelessCarPlayEndpoint(ssid, passphrase, channel, security, ipAddresses, airPlayPort,
            deviceIdentifier, publicKey, sourceVersion, accessPointBssid)

    init {
        require(accessPointBssid == null || accessPointBssid.size == 6) { "o endereço do AP tem seis bytes" }
        require(ssid.isNotBlank()) { "ssid é obrigatório" }
        require('\u0000' !in ssid) { "ssid não pode conter U+0000" }
        require('\u0000' !in passphrase) { "senha não pode conter U+0000" }
        if (security != Iap2WirelessSecurity.NONE) {
            require(passphrase.isNotEmpty()) { "Wi-Fi protegido exige senha" }
        }
        require(channel in 0..0xff) { "canal tem de estar em 0..255" }
        require(ipAddresses.isNotEmpty()) { "é preciso pelo menos um endereço IP sem fio" }
        require(ipAddresses.all { it.isNotBlank() && '\u0000' !in it }) {
            "todo endereço IP sem fio tem de ser não vazio e sem U+0000"
        }
        require(airPlayPort in 1..65535) { "airPlayPort tem de estar em 1..65535" }
        require(deviceIdentifier.isNotBlank()) { "deviceIdentifier é obrigatório" }
        require('\u0000' !in deviceIdentifier) { "deviceIdentifier não pode conter U+0000" }
        require(publicKey.isNotEmpty()) { "publicKey é obrigatória" }
        require('\u0000' !in publicKey) { "publicKey não pode conter U+0000" }
        require(sourceVersion.isNotEmpty()) { "sourceVersion é obrigatória" }
        require('\u0000' !in sourceVersion) { "sourceVersion não pode conter U+0000" }
    }
}

enum class Iap2WirelessControlStage {
    IDENTIFIED,
    AUTHENTICATED,
    SUBSCRIBED,
    WIFI_CONFIG_SENT,
    CARPLAY_START_SENT,
    TRANSPORT_NOTIFIED,
    POST_TRANSPORT_WIFI_CONFIG_SENT,
}

enum class Iap2WirelessControlTerminal { CHANNEL_CLOSED, TIMED_OUT }

/** Só o estado final do laço; não prova Wi-Fi nem sessão AirPlay no ar. */
data class Iap2WirelessControlResult(
    val terminal: Iap2WirelessControlTerminal,
    val stage: Iap2WirelessControlStage,
    val forwardedFrames: Int,
    val wifiConfigurationsSent: Int,
    val carPlayStartSessionsSent: Int,
    val transportNotificationSeen: Boolean,
    val postTransportWiFiConfigurationsSent: Int,
    val wirelessCarPlayAvailableSeen: Boolean,
)

/** Só nasce depois que o `0x4301` saiu de fato; o vigia do primeiro TCP conta daí. */
data class Iap2StartSessionSent(val sentAtNanos: Long)

internal fun sendStartSession(
    endpoint: Iap2WirelessCarPlayEndpoint,
    send: (Iap2Frame) -> Unit,
    onSent: (Iap2StartSessionSent) -> Unit,
) {
    send(Iap2WirelessControlClient.carPlayStartSession(endpoint))
    onSent(Iap2StartSessionSent(System.nanoTime()))
}

/** Prazo do bring-up sem fio, que uma sessão comprovadamente viva pode estender. */
internal class WirelessControlDeadline(timeoutMillis: Long, private val nowNanos: () -> Long = System::nanoTime) {
    private var extendedForLiveSession = false
    private val deadlineNanos = if (timeoutMillis == Iap2WirelessControlClient.NO_TIMEOUT_MILLIS) {
        Long.MAX_VALUE
    } else {
        val now = nowNanos()
        val delta = timeoutMillis * NANOS_PER_MILLISECOND
        if (now > Long.MAX_VALUE - delta) Long.MAX_VALUE else now + delta
    }

    fun remainingMillis(keepAlive: () -> Boolean = { false }): Long {
        if (extendedForLiveSession) return if (keepAlive()) MAX_POLL_MILLIS else 0L
        if (deadlineNanos == Long.MAX_VALUE) return MAX_POLL_MILLIS
        val remaining = deadlineNanos - nowNanos()
        if (remaining <= 0) {
            if (!keepAlive()) return 0L
            extendedForLiveSession = true
            return MAX_POLL_MILLIS
        }
        return min(MAX_POLL_MILLIS, (remaining + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
    }

    fun requireRemaining(keepAlive: () -> Boolean = { false }): Long = remainingMillis(keepAlive).also {
        if (it == 0L) throw CarPlayUsbException.TimedOut("Tempo esgotado no bring-up do controle iAP2 sem fio")
    }

    private companion object {
        const val NANOS_PER_MILLISECOND = 1_000_000L
        const val MAX_POLL_MILLIS = 5 * 60 * 1_000L
    }
}
