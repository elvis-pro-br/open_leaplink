package com.leaplink.app.transport.usb.carplay.iap2

// Codecs tipados das mensagens iAP2 que o CarPlay com fio usa. Portado do
// xcertplay (`iap2/message/Iap2Messages.kt`, GPL-3.0); a ordem e os ids dos
// parâmetros são os do fio e foram mantidos.

/** Pontos de entrada para montar e ler corpos CSM. */
object Iap2Messages {
    inline fun build(
        endpoint: Iap2Endpoint,
        block: Iap2BodyBuilder.() -> Unit,
    ): Iap2Frame = Iap2BodyBuilder.of(endpoint).apply(block).build()

    inline fun buildRaw(
        messageId: Int,
        block: Iap2BodyBuilder.() -> Unit,
    ): Iap2Frame = Iap2BodyBuilder.opaque(messageId).apply(block).build()

    fun reader(frame: Iap2Frame): Iap2BodyReader = Iap2BodyReader.of(frame)
}

/**
 * Parâmetros do grupo opcional `wireless` do `0x4301`.
 *
 * O LeapLink v1 é só cabo; fica aqui porque o grupo faz parte da mesma
 * mensagem e tem teste, e é o ponto de partida do CarPlay sem fio.
 */
data class Iap2WirelessSessionParameters(
    val ssid: String,
    val passphrase: String,
    val channel: Int,
    val ipAddresses: List<String>,
    val securityType: Int,
) {
    init {
        require(ssid.isNotBlank()) { "SSID sem fio não pode ser vazio" }
        require(securityType == 0 || passphrase.isNotEmpty()) { "rede sem fio protegida exige senha" }
        require(channel in 0..0xff) { "canal sem fio tem de estar em 0..255" }
        require(ipAddresses.isNotEmpty()) { "lista de endereços IP sem fio não pode ser vazia" }
        require(securityType in 0..0xff) { "tipo de segurança sem fio tem de estar em 0..255" }
    }
}

data class Iap2ClusterAsset(
    val assetId: String,
    val assetVersion: Long,
) {
    init {
        require(assetId.isNotBlank()) { "id do recurso do cluster não pode ser vazio" }
        require(assetVersion in 0..0xffff_ffffL) { "versão do recurso do cluster tem de caber em u32" }
    }
}

/** Codec das mensagens de CarPlay propriamente ditas (`0x4300` e `0x4301`). */
object Iap2CarPlayMessages {
    fun startSession(
        airPlayPort: Int,
        publicKey: String,
        sourceVersion: String,
        wiredIpv6Addresses: List<String> = emptyList(),
        wiredReserved: Long? = null,
        wireless: Iap2WirelessSessionParameters? = null,
        deviceIdentifier: String? = null,
        sdkVersion: String? = null,
        clusterAsset: Iap2ClusterAsset? = null,
        mutualAuth: Boolean? = null,
    ): Iap2Frame {
        require(airPlayPort in 1..0xffff) { "airPlayPort tem de estar em 1..65535" }
        require(publicKey.isNotEmpty()) { "publicKey não pode ser vazia" }
        require(sourceVersion.isNotEmpty()) { "sourceVersion não pode ser vazia" }

        return Iap2Messages.build(Iap2Endpoints.CARPLAY_START_SESSION) {
            if (wiredIpv6Addresses.isNotEmpty() || wiredReserved != null) {
                group(0) {
                    wiredIpv6Addresses.forEach { string(0, it) }
                    optionalU32(1, wiredReserved)
                }
            }
            wireless?.let {
                group(1) {
                    string(0, it.ssid)
                    string(1, it.passphrase)
                    u8(2, it.channel)
                    it.ipAddresses.forEach { address -> string(3, address) }
                    u8(4, it.securityType)
                }
            }
            u32(2, airPlayPort)
            optionalString(3, deviceIdentifier)
            string(4, publicKey)
            string(5, sourceVersion)
            optionalString(6, sdkVersion)
            clusterAsset?.let {
                group(7) {
                    string(0, it.assetId)
                    u32(1, it.assetVersion)
                }
            }
            optionalU8(8, mutualAuth?.let { if (it) 1 else 0 })
        }
    }

    fun availability(frame: Iap2Frame): Iap2CarPlayAvailability {
        require(frame.messageId == Iap2Endpoints.CARPLAY_AVAILABILITY.id) {
            "Esperava CarPlayAvailability, veio 0x${frame.messageId.toString(16)}"
        }
        return availability(frame.payload)
    }

    /** Lê um corpo de `0x4300` já extraído, sem o chamador remontar a mensagem. */
    fun availability(payload: ByteArray): Iap2CarPlayAvailability {
        val body = Iap2BodyReader.of(Iap2ParameterList.parse(payload))
        val wired = body.optionalGroup(0)?.let {
            Iap2AvailabilityState(
                available = decodeAvailability(it.optionalU8(0), "wired"),
                identifier = it.optionalString(1),
            )
        }
        val wireless = body.optionalGroup(1)?.let {
            Iap2AvailabilityState(
                available = decodeAvailability(it.optionalU8(0), "wireless"),
                identifier = it.optionalString(1),
            )
        }
        val themeAssets = body.optionalGroup(2)?.let {
            Iap2AvailabilityState(
                available = decodeAvailability(it.optionalU8(0), "themeAssets"),
                identifier = null,
            )
        }
        return Iap2CarPlayAvailability(wired, wireless, themeAssets)
    }

    private fun decodeAvailability(value: Int?, label: String): Boolean? {
        if (value == null) return null
        if (value !in 0..1) {
            throw Iap2ProtocolException("disponibilidade $label tem de ser 0 ou 1, veio $value")
        }
        return value == 1
    }
}

data class Iap2AvailabilityState(
    val available: Boolean?,
    val identifier: String?,
)

data class Iap2CarPlayAvailability(
    val wired: Iap2AvailabilityState?,
    val wireless: Iap2AvailabilityState?,
    val themeAssets: Iap2AvailabilityState?,
)

/** Codecs do compartilhamento de Wi-Fi e dos avisos do CarPlay sem fio (fora da v1). */
object Iap2WirelessMessages {
    fun accessoryWiFiConfiguration(
        ssid: String,
        passphrase: String,
        channel: Int,
        securityType: Int,
        bssid: ByteArray? = null,
    ): Iap2Frame = Iap2Messages.build(Iap2Endpoints.ACCESSORY_WIFI_CONFIGURATION) {
        optionalBytes(0, bssid)
        string(1, ssid)
        string(2, passphrase)
        u8(3, securityType)
        u8(4, channel)
    }

    fun wifiInformation(frame: Iap2Frame): Iap2WifiInformation {
        require(frame.messageId == Iap2Endpoints.WIFI_INFORMATION.id) {
            "Esperava WiFiInformation, veio 0x${frame.messageId.toString(16)}"
        }
        val body = Iap2Messages.reader(frame)
        val status = body.u8(0)
        if (status != 0) return Iap2WifiInformation(status)
        return Iap2WifiInformation(
            status = status,
            securityType = body.optionalU8(1),
            ssid = body.optionalString(2),
            passphrase = body.optionalString(3),
        )
    }

    fun wirelessCarPlayAvailability(frame: Iap2Frame): Boolean {
        require(frame.messageId == Iap2Endpoints.WIRELESS_CARPLAY_UPDATE.id) {
            "Esperava WirelessCarPlayUpdate, veio 0x${frame.messageId.toString(16)}"
        }
        return when (val value = Iap2Messages.reader(frame).u8(0)) {
            0 -> false
            1 -> true
            else -> throw Iap2ProtocolException("disponibilidade do WirelessCarPlayUpdate tem de ser 0 ou 1, veio $value")
        }
    }

    fun deviceTransportIdentifier(frame: Iap2Frame): Iap2DeviceTransportIdentifier {
        require(frame.messageId == Iap2Endpoints.DEVICE_TRANSPORT_IDENTIFIER.id) {
            "Esperava DeviceTransportIdentifierNotification, veio 0x${frame.messageId.toString(16)}"
        }
        val body = Iap2Messages.reader(frame)
        return Iap2DeviceTransportIdentifier(
            bluetoothMac = body.optionalString(0),
            usbTransportIdentifier = body.optionalString(1),
        )
    }
}

/**
 * Corpos da autenticação do acessório (`0xAA0x`).
 *
 * O upstream também monta o pacote de certificado BAA, que só o serviço remoto
 * de MFi produz. O LeapLink não tem esse serviço (ver
 * [Iap2MfiAuthenticationClient]), então ficou de fora.
 */
object Iap2AuthenticationMessages {
    fun accessoryCertificate(certificate: ByteArray): Iap2Frame =
        Iap2Messages.build(Iap2Endpoints.AUTHENTICATION_CERTIFICATE) {
            bytes(0, certificate)
        }

    fun response(signature: ByteArray): Iap2Frame =
        Iap2Messages.build(Iap2Endpoints.AUTHENTICATION_RESPONSE) {
            bytes(0, signature)
        }

    fun challenge(frame: Iap2Frame): ByteArray {
        require(frame.messageId == Iap2Endpoints.REQUEST_AUTHENTICATION_CHALLENGE_RESPONSE.id) {
            "Esperava RequestAuthenticationChallengeResponse, veio 0x${frame.messageId.toString(16)}"
        }
        return Iap2Messages.reader(frame).bytes(0)
    }
}

data class Iap2WifiInformation(
    val status: Int,
    val securityType: Int? = null,
    val ssid: String? = null,
    val passphrase: String? = null,
) {
    val successful: Boolean get() = status == 0
}

data class Iap2DeviceTransportIdentifier(
    val bluetoothMac: String?,
    val usbTransportIdentifier: String?,
)

/**
 * Energia e assinaturas que a central manda logo depois de autenticada.
 *
 * As cinco assinaturas são exatamente as que o bring-up de referência (LIVI)
 * manda. Mantidas iguais de propósito: não há evidência de qual delas o iPhone
 * dispensa antes de anunciar o CarPlay, e testar isso exige um iPhone na mão.
 */
object Iap2ControlMessages {
    fun powerSourceUpdate(
        availableCurrentMilliAmps: Int,
        charging: Boolean? = null,
        availableSiphoningCurrentMilliAmps: Int? = null,
        reserveCurrentMilliAmps: Int? = null,
        maxNonSiphoningCurrentExceeded: Boolean = false,
    ): Iap2Frame = Iap2Messages.build(Iap2Endpoints.POWER_SOURCE_UPDATE) {
        u16(0, availableCurrentMilliAmps)
        optionalU8(1, charging?.let { if (it) 1 else 0 })
        optionalU16(3, availableSiphoningCurrentMilliAmps)
        optionalU16(4, reserveCurrentMilliAmps)
        optionalVoid(5, maxNonSiphoningCurrentExceeded)
    }

    fun subscriptions(): List<Iap2Frame> = listOf(
        Iap2Messages.build(Iap2Endpoints.START_NOW_PLAYING_UPDATES) {
            group(0) {
                listOf(1, 4, 6, 12, 26).forEach(::void)
            }
            group(1) {
                listOf(0, 1, 7).forEach(::void)
            }
        },
        Iap2Messages.build(Iap2Endpoints.START_ROUTE_GUIDANCE_UPDATES) {
            u16(0, 42)
            void(1)
            void(2)
        },
        Iap2Messages.build(Iap2Endpoints.START_POWER_UPDATES) {
            void(4)
            void(5)
            void(6)
        },
        Iap2Messages.build(Iap2Endpoints.START_COMMUNICATIONS_UPDATES) {
            void(0)
            void(4)
            void(5)
        },
        Iap2Messages.build(Iap2Endpoints.START_CALL_STATE_UPDATES) {
            void(0)
            void(1)
            void(2)
            void(3)
            void(4)
            void(11)
        },
    )
}
