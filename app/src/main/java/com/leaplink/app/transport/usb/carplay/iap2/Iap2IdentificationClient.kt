package com.leaplink.app.transport.usb.carplay.iap2

import com.leaplink.app.transport.usb.carplay.CarPlayUsbException
import com.leaplink.app.transport.usb.carplay.iap2.Iap2VehicleStatus.electricVehicleComponents
import java.io.IOException
import kotlin.math.min

/** Identidade do transporte sem fio anunciada na identificação por Bluetooth (fora da v1). */
class Iap2WirelessIdentification(
    val bluetoothMac: String,
    val ssid: String,
) {
    private val macBytes: ByteArray

    init {
        require(MAC_ADDRESS.matches(bluetoothMac)) {
            "bluetoothMac tem de ser seis bytes hexadecimais separados por dois-pontos"
        }
        require(ssid.isNotBlank()) { "SSID sem fio não pode ser vazio" }
        require('\u0000' !in ssid) { "SSID sem fio não pode conter U+0000" }
        macBytes = ByteArray(6) { index ->
            bluetoothMac.substring(index * 3, index * 3 + 2).toInt(16).toByte()
        }
    }

    internal fun bluetoothMacBytes(): ByteArray = macBytes.copyOf()

    private companion object {
        private val MAC_ADDRESS = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
    }
}

/**
 * A identidade que a central declara ao iPhone na identificação iAP2.
 *
 * Cada texto aqui aparece para o iPhone (e alguns, para o usuário, em
 * Ajustes › Geral › CarPlay). Nenhum pode ser vazio: o iPhone recusa a
 * identificação inteira, e a recusa só diz o id do parâmetro.
 */
data class Iap2IdentificationConfig(
    val name: String,
    val modelIdentifier: String,
    val manufacturer: String,
    val serialNumber: String,
    val firmwareVersion: String,
    val hardwareVersion: String,
    /** A interface USB do iPhone que o CarPlay usa, vinda da configuração descoberta no cabo. */
    val carPlayUsbInterfaceNumber: Int,
    val language: String = "en",
    /**
     * O identificador de protocolo EA do próprio app. Não reivindica flag de EA
     * do CarPlay, de propósito. O upstream usa o pacote dele; aqui é o nosso.
     */
    val externalAccessoryProtocol: String = DEFAULT_EA_PROTOCOL,
    /** Não nulo escolhe os componentes de transporte Bluetooth e CarPlay sem fio (fora da v1). */
    val wireless: Iap2WirelessIdentification? = null,
    /** Declara veículo elétrico e atende a assinatura de estado do veículo. */
    val vehicleStatusEnabled: Boolean = false,
    /** As entradas de recarga declaradas junto com [vehicleStatusEnabled]. */
    val chargingConnectors: EvChargingConnectors = EvChargingConnectors.CCS2_TYPE2,
    /** Declara o controle remoto de mídia ([Iap2MediaRemote]); só nos links de longa duração. */
    val hidMediaRemote: Boolean = false,
) {
    constructor(
        name: String,
        modelIdentifier: String,
        manufacturer: String,
        serialNumber: String,
        firmwareVersion: String,
        hardwareVersion: String,
        wireless: Iap2WirelessIdentification,
        language: String = "en",
        externalAccessoryProtocol: String = DEFAULT_EA_PROTOCOL,
    ) : this(
        name = name,
        modelIdentifier = modelIdentifier,
        manufacturer = manufacturer,
        serialNumber = serialNumber,
        firmwareVersion = firmwareVersion,
        hardwareVersion = hardwareVersion,
        carPlayUsbInterfaceNumber = 0,
        language = language,
        externalAccessoryProtocol = externalAccessoryProtocol,
        wireless = wireless,
    )

    init {
        listOf(name, modelIdentifier, manufacturer, serialNumber, firmwareVersion, hardwareVersion).forEach {
            require(it.isNotBlank()) { "os textos de identidade da identificação não podem ser vazios" }
        }
        require(language.isNotBlank()) { "o idioma da identificação não pode ser vazio" }
        require(externalAccessoryProtocol.isNotBlank()) { "o protocolo de acessório externo não pode ser vazio" }
        listOf(
            name,
            modelIdentifier,
            manufacturer,
            serialNumber,
            firmwareVersion,
            hardwareVersion,
            language,
            externalAccessoryProtocol,
        ).forEach {
            require('\u0000' !in it) { "textos da identificação (terminados em NUL) não podem conter U+0000" }
        }
        require(carPlayUsbInterfaceNumber in 0..0xff) {
            "carPlayUsbInterfaceNumber tem de estar em 0..255"
        }
    }

    companion object {
        /** Protocolo EA que o LeapLink declara: o id do próprio app. */
        const val DEFAULT_EA_PROTOCOL = "com.leaplink.app"
    }
}

/** Os dois links iAP2 de uma conexão CarPlay sem fio têm papéis diferentes (fora da v1). */
internal enum class Iap2WirelessLinkRole {
    /** Link RFCOMM curto, só para autenticar e passar ao iPhone o endereço do Wi-Fi. */
    BLUETOOTH_BOOTSTRAP,

    /** O DataStream iAP2 de longa duração dentro da sessão AirPlay pelo Wi-Fi. */
    RUNTIME_TUNNEL,
}

/**
 * Identificação para um link sem fio. Dado de longa duração não pode ser
 * anunciado no Bluetooth: o iOS pode prender Location ou Vehicle àquele link e
 * recusar o mesmo dado no Wi-Fi depois que o RFCOMM fecha.
 */
internal fun Iap2IdentificationConfig.forWirelessLink(
    role: Iap2WirelessLinkRole,
    wirelessIdentification: Iap2WirelessIdentification,
): Iap2IdentificationConfig {
    val wirelessConfig = copy(wireless = wirelessIdentification)
    return when (role) {
        Iap2WirelessLinkRole.BLUETOOTH_BOOTSTRAP -> wirelessConfig.copy(
            vehicleStatusEnabled = false,
            hidMediaRemote = false,
        )
        Iap2WirelessLinkRole.RUNTIME_TUNNEL -> wirelessConfig.copy(hidMediaRemote = true)
    }
}

/** Falhas da identificação, separadas das falhas de transporte do iAP2 por baixo. */
sealed class Iap2IdentificationException(message: String) : IOException(message) {
    class Rejected(parameterIds: Set<Int>) : Iap2IdentificationException(
        "O iPhone recusou os parâmetros da identificação iAP2 ${parameterIds.sorted().joinToString(prefix = "[", postfix = "]") { "0x${it.toString(16).padStart(4, '0')}" }}; " +
            "este perfil mínimo não tem componente opcional para tirar",
    ) {
        val parameterIds: Set<Int> = parameterIds.toSet()
    }

    class UnexpectedMessage(messageId: Int) : Iap2IdentificationException(
        "Mensagem inesperada na identificação iAP2: 0x${messageId.toString(16).padStart(4, '0')}",
    )
}

/**
 * Identificação iAP2 do lado da central, síncrona, sobre um canal CSM já aberto.
 *
 * Só identificação, de propósito: não chama o MFi nem inicia CarPlay,
 * assinatura, energia, mídia ou UI. Cada degrau separado é um degrau que o
 * registro consegue apontar como o que falhou.
 *
 * Portado do xcertplay (`transport/Iap2IdentificationClient.kt`, GPL-3.0). A
 * lista de mensagens e os grupos são os do fio e foram mantidos.
 */
class Iap2IdentificationClient(private val session: Iap2Session) {
    /** O iPhone aceitou a identificação com o controle remoto de mídia ([Iap2MediaRemote]). */
    var hidMediaRemoteAccepted = false
        private set

    /** Os parâmetros recusados na tentativa com o controle remoto, se houve recusa. */
    var hidMediaRemoteRejection: Set<Int>? = null
        private set

    /** Espera a negociação do link e completa a troca `1D00`/`1D01`/`1D02`. */
    @Throws(CarPlayUsbException::class, Iap2IdentificationException::class)
    fun identify(config: Iap2IdentificationConfig, timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS) {
        require(timeoutMillis in 1..MAXIMUM_TIMEOUT_MILLIS) {
            "timeoutMillis tem de estar em 1..$MAXIMUM_TIMEOUT_MILLIS"
        }
        val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        if (!session.awaitReady(remainingMillis(deadlineNanos))) {
            throw CarPlayUsbException.TimedOut("Tempo esgotado esperando a sessão de controle do iAP2 ficar pronta")
        }

        var current = config
        while (true) {
            val frame = session.recv(remainingMillis(deadlineNanos))
                ?: throw CarPlayUsbException.TimedOut("Tempo esgotado esperando a identificação iAP2")
            when (frame.messageId) {
                START_IDENTIFICATION -> session.send(identificationInformation(current), remainingMillis(deadlineNanos))
                IDENTIFICATION_ACCEPTED -> {
                    hidMediaRemoteAccepted = current.hidMediaRemote
                    return
                }
                IDENTIFICATION_REJECTED -> {
                    val rejected = Iap2BodyReader.of(frame).list().mapTo(LinkedHashSet()) { it.id }
                    // O controle remoto é extra: recusado, a identificação sai de novo sem
                    // ele, e o CarPlay segue como antes.
                    if (current.hidMediaRemote) {
                        hidMediaRemoteRejection = rejected
                        current = current.copy(hidMediaRemote = false)
                        session.send(identificationInformation(current), remainingMillis(deadlineNanos))
                        continue
                    }
                    throw Iap2IdentificationException.Rejected(rejected)
                }
                else -> throw Iap2IdentificationException.UnexpectedMessage(frame.messageId)
            }
        }
    }

    companion object {
        const val START_IDENTIFICATION = 0x1d00
        const val IDENTIFICATION_INFORMATION = 0x1d01
        const val IDENTIFICATION_ACCEPTED = 0x1d02
        const val IDENTIFICATION_REJECTED = 0x1d03

        private const val DEFAULT_TIMEOUT_MILLIS = 10_000L
        private const val MAXIMUM_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L

        /**
         * O menor IdentificationInformation honesto, compatível com o da
         * referência (LIVI): declara só as mensagens que este código de fato
         * manda e trata, para o iPhone não esperar resposta a algo que a
         * central nunca responde.
         */
        fun identificationInformation(config: Iap2IdentificationConfig): Iap2Frame {
            val wireless = config.wireless
            var sentMessages = MESSAGES_SENT_BY_ACCESSORY
            var receivedMessages = MESSAGES_RECEIVED_FROM_PHONE
            if (config.hidMediaRemote) {
                sentMessages += Iap2MediaRemote.MESSAGES_SENT
                receivedMessages += Iap2MediaRemote.MESSAGES_RECEIVED
            }
            if (config.vehicleStatusEnabled) {
                sentMessages += Iap2VehicleStatus.VEHICLE_STATUS_UPDATE
                receivedMessages += intArrayOf(
                    Iap2VehicleStatus.START_VEHICLE_STATUS_UPDATES,
                    Iap2VehicleStatus.STOP_VEHICLE_STATUS_UPDATES,
                )
            }
            return Iap2Messages.build(Iap2Endpoints.IDENTIFICATION_INFORMATION) {
                string(0, config.name)
                string(1, config.modelIdentifier)
                string(2, config.manufacturer)
                string(3, config.serialNumber)
                string(4, config.firmwareVersion)
                string(5, config.hardwareVersion)
                u16List(
                    6,
                    if (wireless == null) {
                        sentMessages.asIterable()
                    } else {
                        sentMessages.filterNot { it == POWER_SOURCE_UPDATE }.toIntArray().asIterable() +
                            ACCESSORY_WIFI_CONFIGURATION_INFORMATION
                    },
                )
                u16List(
                    7,
                    if (wireless == null) {
                        receivedMessages.asIterable()
                    } else {
                        receivedMessages.asIterable() + WIRELESS_PHONE_MESSAGES.asIterable()
                    },
                )
                u8(8, if (wireless == null) 2 else 0)
                u16(9, 20)
                group(10) {
                    u8(0, 1)
                    string(1, config.externalAccessoryProtocol)
                    u8(2, 0)
                }
                string(12, config.language)
                strings(13, listOf(config.language))
                if (wireless == null) {
                    group(16) {
                        u16(0, 0)
                        string(1, "USBHostTransport")
                        void(2)
                        u8(3, config.carPlayUsbInterfaceNumber)
                        void(4)
                    }
                } else {
                    group(17) {
                        u16(0, 0)
                        string(1, "blue")
                        void(2)
                        bytes(3, wireless.bluetoothMacBytes())
                        string(4, "blue")
                        void(5)
                    }
                    group(24) {
                        u16(0, 1)
                        string(1, wireless.ssid)
                        void(2)
                        u16(3, 1)
                        void(4)
                        void(5)
                    }
                }
                if (config.hidMediaRemote) {
                    group(Iap2MediaRemote.IDENTIFICATION_PARAMETER) {
                        u16(0, Iap2MediaRemote.COMPONENT_ID)
                        string(1, Iap2MediaRemote.COMPONENT_NAME)
                        u8(2, Iap2MediaRemote.FUNCTION_MEDIA_PLAYBACK_REMOTE)
                    }
                }
                if (config.vehicleStatusEnabled) electricVehicleComponents(config.manufacturer, config.chargingConnectors)
                group(30) {
                    u16(0, 42)
                    string(1, "RouteGuidance")
                    // Sem estes limites o iPhone pode omitir nomes de rua no 0x5201/0x5202.
                    u16(2, 64) // MaxCurrentRoadNameLength
                    u16(4, 64) // MaxAfterManeuverRoadNameLength
                    u16(6, 8)
                    // Faixas (0x5204) para a tela "Navegação" do painel do motorista.
                    u16(7, 32) // MaxLaneGuidanceDescriptionLength
                    u16(8, 8) // MaxLaneGuidanceStorageCapacity
                }
            }
        }

        private fun remainingMillis(deadlineNanos: Long): Long {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) throw CarPlayUsbException.TimedOut("Tempo esgotado na identificação iAP2")
            return min(MAXIMUM_TIMEOUT_MILLIS, (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
        }

        /* Inclui as mensagens de autenticação que o Iap2MfiAuthenticationClient implementa. */
        private val MESSAGES_SENT_BY_ACCESSORY = intArrayOf(
            0xaa01, // AuthenticationCertificate
            0xaa03, // AuthenticationResponse
            0x5000, // StartNowPlayingUpdates
            0x5002, // StopNowPlayingUpdates
            0x5200, // StartRouteGuidanceUpdates
            0x5203, // StopRouteGuidanceUpdates
            0xae00, // StartPowerUpdates
            0xae02, // StopPowerUpdates
            0x4157, // StartCommunicationsUpdates
            0x4159, // StopCommunicationsUpdates
            0x4154, // StartCallStateUpdates
            0x4156, // StopCallStateUpdates
            0xae03, // PowerSourceUpdate
            0x4301, // CarPlayStartSession
        )
        private val MESSAGES_RECEIVED_FROM_PHONE = intArrayOf(
            0xaa00, // RequestAuthenticationCertificate
            0xaa02, // RequestAuthenticationChallengeResponse
            0xaa04, // AuthenticationFailed
            0xaa05, // AuthenticationSucceeded
            0xea00, // StartExternalAccessoryProtocolSession
            0xea01, // StopExternalAccessoryProtocolSession
            0x5001, // NowPlayingUpdate
            0x5201, // RouteGuidanceUpdate
            0x5202, // RouteGuidanceManeuverUpdate
            0x5204, // LaneGuidanceInformation
            0xae01, // PowerUpdate
            0x4158, // CommunicationsUpdate
            0x4155, // CallStateUpdate
            0x4300, // CarPlayAvailability
        )
        private const val POWER_SOURCE_UPDATE = 0xae03
        private const val CARPLAY_AVAILABILITY = 0x4300
        private const val CARPLAY_START_SESSION = 0x4301
        private const val ACCESSORY_WIFI_CONFIGURATION_INFORMATION = 0x5703
        private val WIRELESS_PHONE_MESSAGES = intArrayOf(0x4e0d, 0x4e0e, 0x5702)
    }
}
