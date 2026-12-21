package com.leaplink.app.transport.usb.carplay.iap2

/**
 * Controle remoto de mídia pelo iAP2 (componente HID "Media Playback Remote"), o mesmo
 * caminho do botão de um fone: o iPhone leva o comando ao app que tocou por último.
 *
 * Existe pelo play do volante com o CarPlay recém-conectado e a música pausada (C10,
 * 26/10/2026, teste103 a 105): o áudio principal fica com a central
 * (`modesChanged resourceID=2 entity=2`) e o iPhone ignora o play pelo HID do AirPlay e
 * o pedido de devolução do áudio. Só a Siri, ou um toque na tela, faziam o iPhone
 * assumir. Este play não depende de quem tem o áudio do CarPlay.
 *
 * Mensagens: StartHID `0x6800` (componente, fabricante, produto e descritor),
 * AccessoryHIDReport `0x6802` (componente e relatório) e StopHID `0x6803`. O componente
 * é declarado na identificação (parâmetro 18) só nos links de longa duração: o cabo e o
 * túnel do sem fio. Se o iPhone recusar, a identificação sai de novo sem ele.
 */
object Iap2MediaRemote {
    const val START_HID = 0x6800
    const val ACCESSORY_HID_REPORT = 0x6802
    const val STOP_HID = 0x6803

    const val DEVICE_HID_REPORT = 0x6801

    /** As mensagens a declarar como enviadas pela central na identificação. */
    val MESSAGES_SENT = intArrayOf(START_HID, ACCESSORY_HID_REPORT, STOP_HID)

    /**
     * E a recebida: sem o DeviceHIDReport na lista (parâmetro 7) o iPhone recusa o
     * componente HID inteiro (teste106: `IdentificationRejected params=[7]`).
     */
    val MESSAGES_RECEIVED = intArrayOf(DEVICE_HID_REPORT)

    /** Parâmetro 18 da IdentificationInformation: iAP2HIDComponent. */
    const val IDENTIFICATION_PARAMETER = 18
    const val COMPONENT_ID = 7
    const val COMPONENT_NAME = "LeapLink Media Remote"
    /** HIDComponentFunction: controle remoto de reprodução de mídia. */
    const val FUNCTION_MEDIA_PLAYBACK_REMOTE = 1

    private const val VENDOR_ID = 0x1209
    private const val PRODUCT_ID = 0x0001

    /** Os bits do relatório de 1 byte, na ordem dos usos do [REPORT_DESCRIPTOR]. */
    const val PLAY = 0x01
    const val PAUSE = 0x02
    const val PLAY_PAUSE = 0x04
    const val NEXT = 0x08
    const val PREVIOUS = 0x10

    /** Consumer Control: Play, Pause, Play/Pause, próxima e anterior, um bit cada. */
    val REPORT_DESCRIPTOR: ByteArray = intArrayOf(
        0x05, 0x0c, // Usage Page (Consumer)
        0x09, 0x01, // Usage (Consumer Control)
        0xa1, 0x01, // Collection (Application)
        0x15, 0x00, // Logical Minimum (0)
        0x25, 0x01, // Logical Maximum (1)
        0x75, 0x01, // Report Size (1)
        0x95, 0x05, // Report Count (5)
        0x09, 0xb0, // Usage (Play)
        0x09, 0xb1, // Usage (Pause)
        0x09, 0xcd, // Usage (Play/Pause)
        0x09, 0xb5, // Usage (Scan Next Track)
        0x09, 0xb6, // Usage (Scan Previous Track)
        0x81, 0x02, // Input (Data, Var, Abs)
        0x95, 0x03, // Report Count (3)
        0x81, 0x01, // Input (Const): completa o byte
        0xc0, // End Collection
    ).map { it.toByte() }.toByteArray()

    fun startHid(): Iap2Frame = Iap2Messages.buildRaw(START_HID) {
        u16(0, COMPONENT_ID)
        u16(1, VENDOR_ID)
        u16(2, PRODUCT_ID)
        bytes(4, REPORT_DESCRIPTOR)
    }

    fun report(bits: Int): Iap2Frame = Iap2Messages.buildRaw(ACCESSORY_HID_REPORT) {
        u16(0, COMPONENT_ID)
        bytes(1, byteArrayOf(bits.toByte()))
    }

    fun stopHid(): Iap2Frame = Iap2Messages.buildRaw(STOP_HID) {
        u16(0, COMPONENT_ID)
    }

    @Volatile private var link: Iap2Session? = null
    @Volatile private var linkName: String? = null

    /** Um link iAP2 com o HID aberto, pronto para o [press]. */
    val available: Boolean get() = link?.isClosed == false

    /** Depois do StartHID aceito pelo link [session] ([name] só para o log). */
    fun attach(session: Iap2Session, name: String) {
        link = session
        linkName = name
    }

    /** O link terminou: só solta se ainda for ele (um link novo pode ter assumido). */
    fun detach(session: Iap2Session) {
        if (link === session) {
            link = null
            linkName = null
        }
    }

    /**
     * Aperta e solta [bits] pelo link aberto. Devolve o nome do link usado, ou `null` sem
     * link ou se o envio falhar (aí quem chamou usa o HID do AirPlay).
     */
    fun press(bits: Int): String? {
        val session = link ?: return null
        if (session.isClosed) return null
        return runCatching {
            session.send(report(bits), SEND_TIMEOUT_MS)
            session.send(report(0), SEND_TIMEOUT_MS)
            linkName ?: "iap2"
        }.getOrNull()
    }

    /**
     * Quem tem o áudio principal do CarPlay agora, pelo último `modesChanged`
     * ([com.leaplink.app.transport.usb.carplay.airplay.AirPlayAudioRoute]); `null` antes do primeiro.
     */
    @Volatile var mainAudioEntity: Int? = null

    private const val SEND_TIMEOUT_MS = 500L
}
