package com.leaplink.app.carlinkit.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * O enquadramento do protocolo USB do dongle (CPC200-CCPA).
 *
 * Toda mensagem, nos dois sentidos, começa por um cabeçalho de 16 bytes
 * little-endian: magia `0x55AA55AA`, tamanho da carga, tipo, e o complemento do
 * tipo como verificação. Portado de `MessageParser.parseHeader` e
 * `MessageSerializer.createHeader` do carlink_native (Unlicense).
 */
object CarlinkitWire {

    const val MAGIC: Int = 0x55AA55AA
    const val HEADER_SIZE: Int = 16

    /**
     * Teto de carga aceito. Um cabeçalho que anuncia mais que isso é fluxo
     * corrompido, não um quadro grande: o maior quadro real (H.264 1080p) fica
     * bem abaixo.
     */
    const val MAX_PAYLOAD: Int = 2 * 1024 * 1024

    /** Um cabeçalho lido do fio. [rawType] fica mesmo quando o tipo é desconhecido. */
    data class Header(val length: Int, val rawType: Int) {
        val type: MessageType get() = MessageType.fromId(rawType)
    }

    class HeaderException(message: String) : Exception(message)

    fun encodeHeader(type: MessageType, payloadLength: Int): ByteArray =
        encodeHeader(type.id, payloadLength)

    fun encodeHeader(rawType: Int, payloadLength: Int): ByteArray =
        ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(MAGIC)
            .putInt(payloadLength)
            .putInt(rawType)
            .putInt(rawType.inv())
            .array()

    /**
     * Lê um cabeçalho.
     *
     * A verificação do complemento só vale para tipos conhecidos — o firmware
     * manda alguns tipos de diagnóstico sem ela, e recusá-los derrubaria a
     * leitura por uma mensagem que só seria registrada.
     */
    fun decodeHeader(bytes: ByteArray, offset: Int = 0): Header {
        if (bytes.size - offset < HEADER_SIZE) {
            throw HeaderException("header needs $HEADER_SIZE bytes, got ${bytes.size - offset}")
        }
        val buf = ByteBuffer.wrap(bytes, offset, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.int
        if (magic != MAGIC) throw HeaderException("bad magic 0x${magic.toUInt().toString(16)}")
        val length = buf.int
        val type = buf.int
        val check = buf.int
        if (MessageType.fromId(type) != MessageType.UNKNOWN && check != type.inv()) {
            throw HeaderException("bad type check for 0x${type.toString(16)}")
        }
        if (length < 0 || length > MAX_PAYLOAD) {
            throw HeaderException("implausible payload length $length")
        }
        return Header(length, type)
    }

    /** Mensagem completa: cabeçalho + carga. */
    fun frame(type: MessageType, payload: ByteArray = ByteArray(0)): ByteArray =
        encodeHeader(type, payload.size) + payload
}

/** Tipos de mensagem. Os nomes seguem o sentido dongle → central. */
enum class MessageType(val id: Int) {
    OPEN(0x01),
    PLUGGED(0x02),
    PHASE(0x03),
    UNPLUGGED(0x04),
    TOUCH(0x05),
    VIDEO_DATA(0x06),
    AUDIO_DATA(0x07),
    COMMAND(0x08),
    LOGO_TYPE(0x09),
    BLUETOOTH_ADDRESS(0x0A),
    CARPLAY_CONTROL(0x0B),
    BLUETOOTH_PIN(0x0C),
    BLUETOOTH_DEVICE_NAME(0x0D),
    WIFI_DEVICE_NAME(0x0E),
    DISCONNECT_PHONE(0x0F),
    DASHBOARD_DATA(0x10),

    /** Dongle → central: estado do Wi-Fi. Central → dongle: conectar por MAC Bluetooth. */
    WIFI_STATUS_DATA(0x11),
    BLUETOOTH_PAIRED_LIST(0x12),
    DISK_INFO(0x13),

    /** Dongle → central: dados do fabricante. Central → dongle: PNG do logo. */
    MANUFACTURER_INFO(0x14),
    CLOSE_DONGLE(0x15),
    MULTI_TOUCH(0x17),
    HI_CAR_LINK(0x18),
    BOX_SETTINGS(0x19),
    DEVICE_EXTENDED_INFO(0x1B),
    REMOTE_CX_CY(0x1E),
    FORGET_BLUETOOTH_ADDR(0x22),
    PEER_BLUETOOTH_ADDRESS(0x23),
    PEER_BLUETOOTH_ADDRESS_ALT(0x24),
    UI_HIDE_PEER_INFO(0x25),
    UI_BRING_TO_FOREGROUND(0x26),
    GNSS_DATA(0x29),
    MEDIA_DATA(0x2A),
    NAVI_VIDEO_DATA(0x2C),
    NAVI_FOCUS_REQUEST(0x6E),
    NAVI_FOCUS_RELEASE(0x6F),
    FACTORY_SETTING(0x77),
    ADAPTER_IDLE(0x88),
    SEND_FILE(0x99),
    EXTENDED_MFG_INFO(0xA1),
    SESSION_TOKEN(0xA3),
    HEARTBEAT(0xAA),
    STATUS_VALUE(0xBB),
    SOFTWARE_VERSION(0xCC),

    /** Dongle → central: eco do batimento. Central → dongle: **reinicia o dongle**. */
    HEARTBEAT_ECHO(0xCD),

    /** Dongle → central: relatório de erro. Central → dongle: reinicia o USB. */
    ERROR_REPORT(0xCE),
    REMOTE_DISPLAY(0xF0),
    UPDATE_PROGRESS(0xFD),
    DEBUG_TRACE(0xFF),
    UNKNOWN(-1),
    ;

    companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: Int): MessageType = byId[id] ?: UNKNOWN
    }
}

/** Comandos de 4 bytes da mensagem [MessageType.COMMAND]. */
enum class Command(val id: Int) {
    INVALID(0),
    START_RECORD_AUDIO(1),
    STOP_RECORD_AUDIO(2),
    REQUEST_HOST_UI(3),
    DISABLE_BLUETOOTH(4),
    SIRI(5),
    SIRI_BUTTON_UP(6),
    MIC(7),
    USE_BOX_MIC(8),
    FRAME(12),
    HIDE(14),
    BOX_MIC(15),
    ENABLE_NIGHT_MODE(16),
    DISABLE_NIGHT_MODE(17),
    START_GNSS_REPORT(18),
    STOP_GNSS_REPORT(19),
    USE_PHONE_MIC(21),
    AUDIO_TRANSFER_ON(22),
    AUDIO_TRANSFER_OFF(23),
    WIFI_24G(24),
    WIFI_5G(25),
    REFRESH_FRAME(26),
    START_STANDBY_MODE(28),
    STOP_STANDBY_MODE(29),
    START_BLE_ADV(30),
    STOP_BLE_ADV(31),
    LEFT(100),
    RIGHT(101),
    UP(102),
    DOWN_BUTTON(103),
    SELECT_DOWN(104),
    SELECT_UP(105),
    BACK(106),
    KNOB_LEFT(111),
    KNOB_RIGHT(112),
    KNOB_UP(113),
    KNOB_DOWN(114),
    HOME(200),
    PLAY(201),
    PAUSE(202),
    PLAY_PAUSE(203),
    NEXT(204),
    PREV(205),
    PHONE_ANSWER(300),
    PHONE_HANG_UP(301),
    REQUEST_VIDEO_FOCUS(500),
    RELEASE_VIDEO_FOCUS(501),
    REQUEST_AUDIO_FOCUS(502),
    REQUEST_AUDIO_FOCUS_TRANSIENT(503),
    REQUEST_AUDIO_FOCUS_DUCK(504),
    RELEASE_AUDIO_FOCUS(505),
    REQUEST_NAVI_FOCUS(506),
    RELEASE_NAVI_FOCUS(507),
    REQUEST_NAVI_SCREEN_FOCUS(508),
    RELEASE_NAVI_SCREEN_FOCUS(509),

    /** Ativa o modo sem fio depois da configuração. Último da inicialização. */
    WIFI_ENABLE(1000),
    AUTO_CONNECT_ENABLE(1001),

    /** Procura e conecta o último celular pareado. */
    WIFI_CONNECT(1002),
    SCANNING_DEVICE(1003),
    DEVICE_FOUND(1004),
    DEVICE_NOT_FOUND(1005),
    CONNECT_DEVICE_FAILED(1006),
    BT_CONNECTED(1007),
    BT_DISCONNECTED(1008),
    WIFI_CONNECTED(1009),

    /** Nenhum celular no hotspot do dongle. **Não** é fim de sessão. */
    WIFI_DISCONNECTED(1010),
    BT_PAIR_START(1011),
    WIFI_PAIR(1012),
    GET_BT_ONLINE_LIST(1013),
    ;

    companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: Int): Command = byId[id] ?: INVALID
    }
}

/** O que o dongle informa ter conectado, na mensagem [MessageType.PLUGGED]. */
enum class PhoneType(val id: Int) {
    ANDROID_MIRROR(1),
    CARLIFE(2),
    CARPLAY(3),
    IPHONE_MIRROR(4),
    ANDROID_AUTO(5),
    HI_CAR(6),
    ICCOA(7),
    CARPLAY_WIRELESS(8),
    UNKNOWN(-1),
    ;

    val isCarPlay: Boolean get() = this == CARPLAY || this == CARPLAY_WIRELESS

    companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: Int): PhoneType = byId[id] ?: UNKNOWN
    }
}

/** Ações de toque. Os ids são os do multitoque do CarPlay (0x17). */
enum class TouchAction(val id: Int) {
    DOWN(1),
    MOVE(2),
    UP(0),
}

/** Arquivos que a central grava no dongle por [MessageType.SEND_FILE]. */
enum class DongleFile(val path: String) {
    /** Em `/tmp`: some quando o dongle desliga, por isso vai a cada sessão. */
    DPI("/tmp/screen_dpi"),
    NIGHT_MODE("/tmp/night_mode"),
    HAND_DRIVE_MODE("/tmp/hand_drive_mode"),

    /** Em `/etc`: persiste no dongle. Reescrito a cada sessão pelo próprio firmware. */
    ANDROID_WORK_MODE("/etc/android_work_mode"),
}
