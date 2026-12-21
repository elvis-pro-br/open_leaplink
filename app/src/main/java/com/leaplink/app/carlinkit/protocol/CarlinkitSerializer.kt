package com.leaplink.app.carlinkit.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Parâmetros de uma sessão com o dongle.
 *
 * [width]/[height] são o tamanho da moldura de projeção na central; o CarPlay
 * renderiza nesse tamanho, e o Android Auto no nível mais próximo (ver
 * [CarlinkitSerializer.androidAutoSize]).
 */
data class CarlinkitConfig(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val fps: Int = 30,
    /** Formato de vídeo pedido no `Open`. 5 = o padrão do firmware. */
    val format: Int = 5,
    val packetMax: Int = 49_152,
    val iBoxVersion: Int = 2,
    val phoneWorkMode: Int = 2,
    /** Atraso de mídia em ms, do lado do dongle. */
    val mediaDelay: Int = 1_000,
    /** O dongle procura e conecta sozinho o último celular pareado. */
    val phoneAutoConnect: Boolean = true,
    /** Liga o Android Auto no dongle. O firmware zera isto a cada desconexão. */
    val androidWorkMode: Boolean = true,
    /** Áudio pelo Bluetooth do carro em vez de pelo USB do dongle. */
    val audioViaBluetooth: Boolean = false,
    /** Microfone do celular (pelo dongle) em vez do microfone da central. */
    val phoneMic: Boolean = false,
    /**
     * Banda do Wi-Fi a gravar no dongle, ou `null` para não mexer. O firmware
     * guarda a banda de forma permanente; só vai quando o usuário a muda.
     */
    val wifiBand: Command? = null,
)

/**
 * Monta as mensagens que a central manda ao dongle.
 *
 * Portado de `MessageSerializer` do carlink_native (Unlicense). Fica de fora,
 * de propósito: o envio de binários e scripts para o firmware e a injeção de
 * comandos no campo `wifiName` — o nome vai, mas só com caracteres seguros
 * ([deviceName]).
 */
object CarlinkitSerializer {

    fun heartbeat(): ByteArray = CarlinkitWire.frame(MessageType.HEARTBEAT)

    fun command(command: Command): ByteArray = CarlinkitWire.frame(MessageType.COMMAND, int(command.id))

    /** Encerra a sessão do celular no dongle. */
    fun disconnectPhone(): ByteArray = CarlinkitWire.frame(MessageType.DISCONNECT_PHONE)

    /** Para os processos internos do dongle. Junto do anterior, limpa sessão velha. */
    fun closeDongle(): ByteArray = CarlinkitWire.frame(MessageType.CLOSE_DONGLE)

    /**
     * Reinicia o dongle (o `0xCD` no sentido central → dongle). Ele some do
     * barramento e volta em alguns segundos, sem celular preso nele.
     */
    fun rebootDongle(): ByteArray = CarlinkitWire.frame(MessageType.HEARTBEAT_ECHO)

    fun open(config: CarlinkitConfig): ByteArray {
        val payload = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(config.width)
            .putInt(config.height)
            .putInt(config.fps)
            .putInt(config.format)
            .putInt(config.packetMax)
            .putInt(config.iBoxVersion)
            .putInt(config.phoneWorkMode)
            .array()
        return CarlinkitWire.frame(MessageType.OPEN, payload)
    }

    /**
     * Configuração em JSON, só com o que a sessão precisa.
     *
     * Não manda nome de Wi-Fi, de Bluetooth nem da box, canal de Wi-Fi ou
     * recursos de painel: o firmware grava esses campos na configuração
     * permanente do dongle. Os nomes vão à parte, só quando mudam ([deviceName]).
     */
    fun boxSettings(config: CarlinkitConfig, syncTimeSeconds: Long): ByteArray {
        val (aaWidth, aaHeight) = androidAutoSize(config.width, config.height)
        val json = JsonObject(
            linkedMapOf(
                "mediaDelay" to JsonPrimitive(config.mediaDelay),
                "syncTime" to JsonPrimitive(syncTimeSeconds),
                "androidAutoSizeW" to JsonPrimitive(aaWidth),
                "androidAutoSizeH" to JsonPrimitive(aaHeight),
                // 1 = 48 kHz, o único que a central toca sem reamostrar.
                "mediaSound" to JsonPrimitive(1),
                "autoConn" to JsonPrimitive(config.phoneAutoConnect),
                "autoPlay" to JsonPrimitive(false),
            ),
        )
        return CarlinkitWire.frame(MessageType.BOX_SETTINGS, json.toString().toByteArray(Charsets.US_ASCII))
    }

    /**
     * Nome do Wi-Fi e do Bluetooth do dongle. O firmware grava os dois de forma
     * permanente e passa a anunciá-los quando reinicia.
     */
    fun deviceName(name: String): ByteArray {
        require(CarlinkitDongleName.isSafe(name)) { "unsafe dongle name: \"$name\"" }
        val json = JsonObject(
            linkedMapOf(
                "wifiName" to JsonPrimitive(name),
                "btName" to JsonPrimitive(name),
            ),
        )
        return CarlinkitWire.frame(MessageType.BOX_SETTINGS, json.toString().toByteArray(Charsets.US_ASCII))
    }

    /**
     * Tamanho do Android Auto pelo dongle.
     *
     * O AA só renderiza em três níveis (800×480, 1280×720, 1920×1080, ou os
     * mesmos em retrato). O nível sai da largura da tela; a borda que não cabe
     * na proporção da tela é reduzida, e o celular desenha faixas pretas nesse
     * eixo — que a central recorta na projeção. Assim o conteúdo tem sempre a
     * proporção da tela, sem distorção.
     */
    fun androidAutoSize(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0) { "screen size must be positive: ${width}x$height" }
        val (tierW, tierH) = if (height > width) {
            when {
                width >= 1080 -> 1080 to 1920
                width >= 720 -> 720 to 1280
                else -> 480 to 800
            }
        } else {
            when {
                width >= 1920 -> 1920 to 1080
                width >= 1280 -> 1280 to 720
                else -> 800 to 480
            }
        }
        val screenAr = width.toFloat() / height
        val tierAr = tierW.toFloat() / tierH
        return if (screenAr >= tierAr) {
            tierW to ((tierW / screenAr).toInt() and 0xFFFE).coerceAtMost(tierH)
        } else {
            ((tierH * screenAr).toInt() and 0xFFFE).coerceAtMost(tierW) to tierH
        }
    }

    /** Grava [content] em [path] no dongle. */
    fun file(path: String, content: ByteArray): ByteArray {
        val name = (path + "\u0000").toByteArray(Charsets.US_ASCII)
        val payload = ByteBuffer.allocate(4 + name.size + 4 + content.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(name.size)
            .put(name)
            .putInt(content.size)
            .put(content)
            .array()
        return CarlinkitWire.frame(MessageType.SEND_FILE, payload)
    }

    fun number(file: DongleFile, value: Int): ByteArray = file(file.path, int(value))

    fun flag(file: DongleFile, value: Boolean): ByteArray = number(file, if (value) 1 else 0)

    /** Toque do CarPlay (0x17): coordenadas 0..1. */
    data class TouchPoint(val x: Float, val y: Float, val action: TouchAction, val id: Int)

    fun multiTouch(points: List<TouchPoint>): ByteArray {
        val payload = ByteBuffer.allocate(points.size * 16).order(ByteOrder.LITTLE_ENDIAN)
        for (p in points) {
            payload.putFloat(p.x).putFloat(p.y).putInt(p.action.id).putInt(p.id)
        }
        return CarlinkitWire.frame(MessageType.MULTI_TOUCH, payload.array())
    }

    /**
     * Toque do Android Auto (0x05): coordenadas inteiras 0..10000, ações
     * 14/15/16, e uma palavra com o codificador de vídeo atual e o estado
     * fora-da-tela, que o firmware espera junto.
     */
    fun singleTouch(x: Int, y: Int, action: TouchAction, encoderType: Int = 2, offScreen: Int = 0): ByteArray {
        val code = when (action) {
            TouchAction.DOWN -> 14
            TouchAction.MOVE -> 15
            TouchAction.UP -> 16
        }
        val payload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(code)
            .putInt(x.coerceIn(0, 10_000))
            .putInt(y.coerceIn(0, 10_000))
            .putInt(encoderType or (offScreen shl 16))
            .array()
        return CarlinkitWire.frame(MessageType.TOUCH, payload)
    }

    /** Microfone: PCM com o formato ([decodeType]) e o fluxo ([audioType]) do dongle. */
    fun audio(pcm: ByteArray, decodeType: Int = 5, audioType: Int = 3): ByteArray {
        val payload = ByteBuffer.allocate(12 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(decodeType)
            .putFloat(0f)
            .putInt(audioType)
            .put(pcm)
            .array()
        return CarlinkitWire.frame(MessageType.AUDIO_DATA, payload)
    }

    /** Conectar um celular pareado específico, pelo MAC Bluetooth. */
    fun connectTo(mac: String): ByteArray =
        CarlinkitWire.frame(MessageType.WIFI_STATUS_DATA, validMac(mac).toByteArray(Charsets.US_ASCII))

    /** Esquecer um celular pareado. */
    fun forget(mac: String): ByteArray =
        CarlinkitWire.frame(MessageType.FORGET_BLUETOOTH_ADDR, validMac(mac).toByteArray(Charsets.US_ASCII))

    private val macRegex = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")

    private fun validMac(mac: String): String {
        require(macRegex.matches(mac)) { "invalid Bluetooth MAC: \"$mac\"" }
        return mac
    }

    private fun int(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
}

/**
 * A sequência de inicialização de cada sessão.
 *
 * É a "mínima" do carlink_native: só o que o firmware esquece entre sessões
 * (DPI em `/tmp`, modo Android Auto, origem do áudio e do microfone) e o que
 * depende da tela (`Open`, BoxSettings). Nome, ícones, `airplay.conf` e banda
 * de Wi-Fi, que o AutoPlay grava na inicialização completa, ficam como estão
 * no dongle.
 *
 * Áudio pelo dongle (`AUDIO_TRANSFER_OFF`, o PCM vem pelo USB) e microfone da
 * central (`MIC`): o firmware volta ao padrão a cada desconexão, então vão em
 * toda sessão.
 *
 * O `WIFI_ENABLE` é **sempre o último**: ativa o modo sem fio depois que toda a
 * configuração chegou.
 */
object CarlinkitInitSequence {

    /** Intervalo entre mensagens: o firmware processa uma por vez. */
    const val MESSAGE_SPACING_MS = 120L

    /** Espera entre o fim da inicialização e o pedido de conexão ao celular. */
    const val AUTO_CONNECT_DELAY_MS = 600L

    fun messages(config: CarlinkitConfig, syncTimeSeconds: Long): List<ByteArray> = listOf(
        CarlinkitSerializer.number(DongleFile.DPI, config.dpi),
        CarlinkitSerializer.open(config),
        CarlinkitSerializer.boxSettings(config, syncTimeSeconds),
        CarlinkitSerializer.flag(DongleFile.ANDROID_WORK_MODE, config.androidWorkMode),
        CarlinkitSerializer.command(audioCommand(config.audioViaBluetooth)),
        CarlinkitSerializer.command(micCommand(config.phoneMic)),
    ) + listOfNotNull(config.wifiBand?.let(CarlinkitSerializer::command)) +
        CarlinkitSerializer.command(Command.WIFI_ENABLE)

    fun audioCommand(viaBluetooth: Boolean): Command =
        if (viaBluetooth) Command.AUDIO_TRANSFER_ON else Command.AUDIO_TRANSFER_OFF

    /** "Microfone do celular" é o `BOX_MIC` do firmware, como no carlink_native. */
    fun micCommand(phoneMic: Boolean): Command = if (phoneMic) Command.BOX_MIC else Command.MIC
}
