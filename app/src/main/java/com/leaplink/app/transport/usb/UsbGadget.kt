package com.leaplink.app.transport.usb

import com.leaplink.app.protocol.ProtocolKind

/**
 * Catálogo das identidades USB que podem aparecer no cabo da central, e a
 * qual protocolo de projeção cada uma pertence.
 *
 * "Gadget" aqui é o lado-dispositivo do cabo: o que o celular ou o adaptador
 * **apresenta** à central quando enumera. Para a central (que é host) é a
 * ficha de identidade pela qual o dispositivo é reconhecido antes de
 * qualquer handshake.
 *
 * Por que um catálogo, e agora: a identificação é a parte do CarPlay e do
 * Carlinkit que dá para escrever e conferir sem motor nenhum, e é a que evita
 * o pior sintoma de campo — um iPhone ou um adaptador no cabo cair na
 * sondagem AOA, responder `GET_PROTOCOL -1` e comer 15 s de recuo por
 * tentativa (o mesmo que a ponte interna do C10 fazia; ver
 * [UsbDevicePolicy]). Reconhecido, o dispositivo é nomeado na tela com o
 * motivo de ainda não projetar, em vez de ser sondado como se fosse um
 * Android.
 *
 * Nenhuma entrada daqui abre sessão. Ligar um motor é mexer em
 * `FeatureFlags.PROTOCOL_*`.
 */
data class UsbGadget(
    /** Chave estável, para log e teste. */
    val id: String,
    /** Nome mostrado na tela quando o descritor não traz nada melhor. */
    val label: String,
    val vendorId: Int,
    /** `null` = qualquer produto deste fabricante. */
    val productId: Int?,
    /** A qual aba este dispositivo pertence. */
    val protocol: ProtocolKind,
) {
    fun matches(vid: Int, pid: Int): Boolean =
        vid == vendorId && (productId == null || pid == productId)

    /** "1314:1520", ou "05AC:*" para entrada por fabricante. */
    val key: String
        get() = "%04X:%s".format(vendorId, productId?.let { "%04X".format(it) } ?: "*")
}

object UsbGadgetCatalog {

    // ── Android Auto ──────────────────────────────────────────────────────
    //
    // O celular em modo acessório. As identidades por fabricante (antes da
    // troca AOA) continuam em [UsbDevicePolicy.isKnownPhoneVendor] e no
    // filtro `res/xml/usb_device_filter.xml`: lá são uma fila de prováveis,
    // não uma ficha de identidade, e por isso não entram aqui.

    private val androidAccessory = listOf(
        UsbGadget(
            id = "aoa",
            label = "Android Auto (modo acessório)",
            vendorId = UsbConstants.GOOGLE_VID,
            productId = UsbConstants.ACC_PID,
            protocol = ProtocolKind.ANDROID_AUTO,
        ),
        UsbGadget(
            id = "aoa-adb",
            label = "Android Auto (modo acessório, com ADB)",
            vendorId = UsbConstants.GOOGLE_VID,
            productId = UsbConstants.ACC_ADB_PID,
            protocol = ProtocolKind.ANDROID_AUTO,
        ),
    )

    // ── CarPlay, iPhone direto ────────────────────────────────────────────

    private val iPhone = listOf(
        UsbGadget(
            id = "iphone",
            label = "iPhone",
            vendorId = CarPlayUsbGadget.APPLE_VENDOR_ID,
            // Qualquer produto Apple: a Apple troca de PID por modelo e por
            // estado (bloqueado, confiado, já reenumerado em CarPlay), e a
            // lista de PIDs envelhece a cada iPhone novo. O fabricante
            // basta para identificar; o que decide se dá para projetar é a
            // configuração CarPlay, não o PID.
            productId = null,
            protocol = ProtocolKind.CARPLAY,
        ),
    )

    // ── Dongle Carlinkit ──────────────────────────────────────────────────
    //
    // CarPlay e Android Auto pelo dongle são a aba Carlinkit: o motor, o
    // transporte e a lista de aparelhos são do dongle, seja qual for o
    // celular do outro lado.

    private val adapters = listOf(
        UsbGadget(
            id = "adapter",
            label = "Carlinkit",
            vendorId = CarlinkitUsbGadget.VENDOR_ID,
            productId = CarlinkitUsbGadget.PRODUCT_ID_PRIMARY,
            protocol = ProtocolKind.CARLINKIT,
        ),
        UsbGadget(
            id = "adapter-variant",
            label = "Carlinkit (variante)",
            vendorId = CarlinkitUsbGadget.VENDOR_ID,
            productId = CarlinkitUsbGadget.PRODUCT_ID_VARIANT,
            protocol = ProtocolKind.CARLINKIT,
        ),
        UsbGadget(
            id = "adapter-alt-sku",
            label = "Carlinkit (SKU alternativo)",
            vendorId = CarlinkitUsbGadget.VENDOR_ID_ALT_SKU,
            productId = CarlinkitUsbGadget.PRODUCT_ID_ALT_SKU,
            protocol = ProtocolKind.CARLINKIT,
        ),
    )

    /** Tudo, na ordem em que a identificação deve ser tentada. */
    val ALL: List<UsbGadget> = androidAccessory + adapters + iPhone

    /**
     * O gadget que casa com este par, ou `null`.
     *
     * [ALL] põe as entradas com `productId` antes das entradas por
     * fabricante, então um futuro PID Apple específico ganharia da entrada
     * curinga sem reordenar nada.
     */
    fun find(vendorId: Int, productId: Int): UsbGadget? =
        ALL.firstOrNull { it.matches(vendorId, productId) }

    /** Os gadgets que podem servir a [protocol]. */
    fun forProtocol(protocol: ProtocolKind): List<UsbGadget> = when (protocol) {
        ProtocolKind.ANDROID_AUTO -> androidAccessory
        ProtocolKind.CARPLAY -> iPhone
        ProtocolKind.CARLINKIT -> adapters
    }

    /**
     * True quando o dispositivo pertence a um protocolo que **não** é o
     * Android Auto.
     *
     * É o gancho para a sondagem AOA pular o dispositivo em vez de gastar
     * tentativa e recuo com ele. Um iPhone não responde AOA; um adaptador
     * responde coisa que não é AOA. Nos dois casos insistir é só atraso.
     */
    fun isForeignToAndroidAuto(vendorId: Int, productId: Int): Boolean {
        val gadget = find(vendorId, productId) ?: return false
        return gadget.protocol != ProtocolKind.ANDROID_AUTO
    }
}
