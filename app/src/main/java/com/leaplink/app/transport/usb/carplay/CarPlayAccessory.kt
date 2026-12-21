package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.BuildConfig
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayConfig
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayDisplayConfig
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayIdentity
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayViewArea
import com.leaplink.app.transport.usb.carplay.iap2.Iap2IdentificationConfig
import android.bluetooth.BluetoothManager
import android.content.Context
import android.provider.Settings
import java.security.MessageDigest
import java.util.Locale

/**
 * Quem a central diz que é, para o iPhone — num só lugar.
 *
 * Esta identidade aparece em **três** canais diferentes, e eles têm de concordar:
 * o `Name` do iAP2 (que é o nome na lista de Ajustes → Geral → CarPlay do iPhone),
 * o `/info` do AirPlay (fabricante, modelo e o rótulo do ícone OEM), e o `label` do
 * lockdown. Duas definições do mesmo nome acabariam divergindo, e o sintoma seria o
 * carro aparecer com dois nomes diferentes dependendo da tela.
 *
 * O que **não** mora aqui: a identidade MFi (ver [CarPlayAuthIdentity] e
 * `vmfi/VmfiIdentity`) e a identidade AirPlay Ed25519 (`AirPlayIdentity`), que são
 * material criptográfico, não rótulo.
 */
internal object CarPlayAccessory {

    /** O nome que o iPhone mostra para esta central. */
    const val LABEL = "LeapLink"

    /**
     * A identificação iAP2. [serialNumber] vem do armazenamento privado
     * ([LockdownPairRecordStore.accessorySerial]) e é estável por instalação: o iPhone
     * usa o par (série, nome) para reconhecer o mesmo carro.
     */
    fun identification(serialNumber: String, hidMediaRemote: Boolean = false): Iap2IdentificationConfig = Iap2IdentificationConfig(
        name = LABEL,
        modelIdentifier = LABEL,
        manufacturer = LABEL,
        serialNumber = serialNumber,
        firmwareVersion = BuildConfig.VERSION_NAME,
        hardwareVersion = "1",
        // O upstream declara 3; sem evidência de outro valor, fica o mesmo.
        carPlayUsbInterfaceNumber = 3,
        language = Locale.getDefault().language.ifBlank { "pt" },
        hidMediaRemote = hidMediaRemote,
    )

    /**
     * A declaração do receptor AirPlay para uma tela de [widthPixels] × [heightPixels].
     *
     * Cluster e vídeo no carro ficam desligados. Microfone depende da plataforma;
     * Main Buffered Audio é experimental e só é anunciado quando solicitado.
     * O `deviceId`/`btMac` são rótulos de acessório, não endereços reais do carro.
     */
    fun airPlayConfig(
        widthPixels: Int,
        heightPixels: Int,
        /**
         * Densidade real do painel. Com ela a largura física vai no `/info` e o iOS
         * desenha os controles no tamanho físico certo; sem ela vale o padrão do
         * upstream. Escala da interface no CarPlay **é** largura física declarada.
         */
        panelDpi: Int = 0,
        /** O `deviceID` do `/info`; ver [deviceIdFor]. */
        deviceId: String = FALLBACK_DEVICE_ID,
        /**
         * O `bluetoothIDs` do `/info`: o Bluetooth **real** da central quando legível
         * ([localBluetoothAddress]), senão o [deviceId] — como o DiPlay.
         */
        bluetoothAddress: String? = null,
        audioCapabilities: CarPlayAudioCapabilities = CarPlayAudioCapabilities.OUTPUT_ONLY,
        /** Não oferecer áudio: o iPhone mantém o som no Bluetooth com o carro. */
        disableAudioOutput: Boolean = false,
        mainBufferedAudio: Boolean = false,
        /** Anunciar HEVC (`hevcInfo` no `/info`, `hevc` nas features): o iPhone manda H.265. */
        hevc: Boolean = false,
        /** Cabo: música em LPCM 44,1 kHz estéreo; ver [AirPlayConfig.wiredMediaLpcm44k]. */
        wiredMediaLpcm44k: Boolean = false,
        /** Cabo, experimental: ALAC também; ver [AirPlayConfig.alacMedia]. */
        alacMedia: Boolean = false,
        /** Experimental: navegação sem o Opus 16 kHz; ver [AirPlayConfig.navigationOpusHigh]. */
        navigationOpusHigh: Boolean = false,
        /** "Receber mapa e manobras do celular": declara a segunda tela no tamanho da área do mapa. */
        clusterMap: Boolean = false,
        /** O ícone "voltar para a central" na tela do CarPlay; ver [CarPlayOemIcon]. */
        icons: List<com.leaplink.app.transport.usb.carplay.airplay.AirPlayIcon> = emptyList(),
    ): AirPlayConfig {
        // As áreas de visualização valem só para o vídeo para o qual foram calculadas.
        val plan = viewAreaPlan?.takeIf { it.videoWidth == widthPixels && it.videoHeight == heightPixels }
        val widthMm = physicalMm(widthPixels, panelDpi)
        val heightMm = physicalMm(heightPixels, panelDpi)
        return AirPlayConfig(
            deviceName = LABEL,
            deviceId = deviceId,
            btMac = bluetoothAddress ?: deviceId,
            sourceVersion = SOURCE_VERSION,
            microphone = audioCapabilities.microphone,
            opusOutputSupported = audioCapabilities.opusOutput,
            microphoneOpus = audioCapabilities.opusInput,
            disableAudioOutput = disableAudioOutput,
            mainBufferedAudio = mainBufferedAudio,
            hevc = hevc,
            wiredMediaLpcm44k = wiredMediaLpcm44k,
            alacMedia = wiredMediaLpcm44k && alacMedia,
            navigationOpusHigh = navigationOpusHigh,
            cluster = if (clusterMap) com.leaplink.app.transport.usb.carplay.airplay.CarPlayClusterProbe.mapConfig() else null,
            clusterRender = clusterMap,
            icons = icons,
            main = AirPlayDisplayConfig(
                widthPixels = widthPixels,
                heightPixels = heightPixels,
                widthPhysicalMm = widthMm,
                heightPhysicalMm = heightMm,
                // maxFPS do /info: o iPhone não manda mais que isto.
                fps = com.leaplink.app.video.CarPlayVideoSettings.fps.value,
                viewAreas = plan?.areas?.map { AirPlayViewArea(it.width, it.height, it.originX, it.originY) },
                initialViewArea = plan?.initialArea ?: 0,
            ),
        )
    }

    /**
     * O codec que a sessão pede: H.265 se o usuário ligou o vídeo H.265 e a central
     * decodifica H.265 por hardware; senão H.264 (como no DiPlay, #727).
     */
    fun sessionHevc(context: Context, onDiagnostic: (String) -> Unit = {}): Boolean {
        val requested = com.leaplink.app.transport.usb.carplay.wireless.CarPlayWirelessPreferences(context).hevcVideo
        if (!requested) return false
        val decoders = HevcSupport.decoders()
        val usable = HevcSupport.usable(requested, decoders)
        onDiagnostic(
            "carplay video H.265 pedido=$requested usado=$usable decoders=" +
                decoders.joinToString { "${it.name}${if (it.hardware) "(hw)" else "(sw)"}" },
        )
        return usable
    }

    /**
     * As áreas de visualização da próxima sessão, montadas pelo [CarPlayController] ao
     * pedir o vídeo do painel inteiro; null mantém uma área só (o vídeo inteiro).
     */
    @Volatile
    var viewAreaPlan: com.leaplink.app.video.CarPlayViewAreas.Plan? = null

    /** Pixels → milímetros pela densidade; `null` sem densidade conhecida. */
    internal fun physicalMm(pixels: Int, dpi: Int): Int? =
        if (pixels <= 0 || dpi <= 0) null else Math.round(pixels * 25.4 / dpi).toInt()

    /**
     * O tamanho de vídeo pedido ao iPhone para um quadro de [widthPx] × [heightPx].
     *
     * O AirPlay aceita qualquer tamanho, então pede-se o próprio quadro (sem barra).
     * Limites: o túnel recusa acima de 2560×1440 (no sem fio, acima de 1920×1080), o
     * H.264 quer dimensões pares, e um quadro ainda não medido cai no 1280×720 que toda
     * central decodifica. Uma [resolution] escolhida pelo usuário troca o teto (no cabo e
     * no sem fio), sempre sem passar do quadro da tela.
     */
    fun videoSizeFor(
        widthPx: Int,
        heightPx: Int,
        wireless: Boolean = false,
        resolution: com.leaplink.app.video.CarPlayResolution = com.leaplink.app.video.CarPlayResolution.AUTO,
    ): Pair<Int, Int> {
        if (widthPx <= 0 || heightPx <= 0) return 1280 to 720
        val chosen = resolution.takeIf { it != com.leaplink.app.video.CarPlayResolution.AUTO }
        val maxWidth = chosen?.maxWidth ?: if (wireless) WIRELESS_MAX_WIDTH else MAX_WIDTH
        val maxHeight = chosen?.maxHeight ?: if (wireless) WIRELESS_MAX_HEIGHT else MAX_HEIGHT
        val scale = minOf(1.0, maxWidth.toDouble() / widthPx, maxHeight.toDouble() / heightPx)
        val w = (widthPx * scale).toInt() and 1.inv()
        val h = (heightPx * scale).toInt() and 1.inv()
        return w.coerceAtLeast(MIN_SIDE) to h.coerceAtLeast(MIN_SIDE)
    }

    private const val MAX_WIDTH = 2560
    private const val MAX_HEIGHT = 1440

    /**
     * Teto do sem fio: Full HD (decisão do dono, 11/10), para o Wi-Fi Direct não
     * carregar o 2560×1440 da tela do C10. Mantém a proporção do quadro: 2560×1176
     * vira 1920×882.
     */
    private const val WIRELESS_MAX_WIDTH = 1920
    private const val WIRELESS_MAX_HEIGHT = 1080
    private const val MIN_SIDE = 320

    /**
     * A versão de AirPlay que a central declara. O mesmo valor vai no `/info` e no
     * `0x4301`: o iPhone compara os dois, e divergir aqui é recusa silenciosa.
     * É o valor do DiPlay 0.2.15, que projeta no iOS 27 (o `366.0` era o dos testes
     * do upstream, não o do app).
     */
    const val SOURCE_VERSION = "950.7.1"

    /**
     * O `deviceID` desta instalação, derivado da identidade AirPlay como no DiPlay
     * (`DiPlayBootstrap.deviceId`): SHA-256 da chave pública, seis bytes, com o bit de
     * endereço local administrado. Estável enquanto a identidade existir, e diferente
     * de uma instalação para outra — o iPhone guarda o pareamento AirPlay por ele.
     */
    fun deviceIdFor(identity: AirPlayIdentity): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(identity.publicKey).copyOf(6)
        bytes[0] = ((bytes[0].toInt() and 0xfc) or 0x02).toByte()
        return bytes.joinToString(":") { "%02X".format(it.toInt() and 0xff) }
    }

    /**
     * O endereço Bluetooth real da central, como o `DiPlayBluetooth.localAddress`: o do
     * adaptador, ou o de `Settings.Secure` (o Android devolve 02:00:00:00:00:00 do
     * adaptador a apps comuns). Descarta os valores de mentira.
     *
     * É o que o iPhone casa com o aparelho Bluetooth pareado para tratar a central
     * como "o carro" e mandar o áudio para ela. Na bancada (11/10) o DiPlay declarava
     * o Bluetooth real do M9 e recebia áudio; o LeapLink declarava um MAC derivado, e
     * o iPhone tomava o áudio mas tocava no próprio alto-falante.
     */
    // LOCAL_MAC_ADDRESS is signature-only. This optional OEM read rejects placeholders and
    // handles denial; the secure-settings fallback remains available without claiming a grant.
    @android.annotation.SuppressLint("MissingPermission")
    fun localBluetoothAddress(context: Context): String? {
        val adapter = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 31 &&
                context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                return@runCatching null
            context.getSystemService(BluetoothManager::class.java)?.adapter?.address
        }.getOrNull()
        val setting = runCatching {
            Settings.Secure.getString(context.contentResolver, "bluetooth_address")
        }.getOrNull()
        return listOfNotNull(adapter, setting).firstOrNull(::isRealMac)
    }

    internal fun isRealMac(value: String): Boolean =
        Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").matches(value) &&
            !value.startsWith("02:00:00:00:00:") && value != "00:00:00:00:00:00"

    /** MAC em texto, minúsculo e com dois-pontos, como o DiPlay manda no `0x4301`. */
    fun macString(mac: ByteArray): String = mac.joinToString(":") { "%02x".format(it.toInt() and 0xff) }

    /**
     * Só para quem ainda não tem identidade (testes de layout). Na sessão real vale
     * [deviceIdFor]; um valor fixo seria o mesmo "carro" em toda instalação.
     */
    private const val FALLBACK_DEVICE_ID = "02:00:5E:10:00:01"
}
