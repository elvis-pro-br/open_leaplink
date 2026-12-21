package com.leaplink.app.transport.usb

/**
 * Identidade e transporte USB do dongle Carlinkit — o adaptador que executa
 * CarPlay e Android Auto e entrega vídeo pronto para a central.
 *
 * ## Como o adaptador se apresenta
 *
 * O firmware do adaptador monta o próprio gadget USB em tempo de boot:
 * escreve `idVendor`, `idProduct`, `iManufacturer`, `iProduct` e `iSerial`,
 * depois liga a função de acessório. Os valores saem da configuração
 * persistida do aparelho e, quando ela está vazia, caem nos padrões
 * [VENDOR_ID]/[PRODUCT_ID_PRIMARY].
 *
 * Quer dizer que **VID, PID e as strings do descritor são configuráveis**.
 * Duas consequências para a identificação:
 *
 * - não dá para depender só do par VID/PID — um aparelho reconfigurado
 *   aparece com outra identidade;
 * - as strings padrão ([DEFAULT_MANUFACTURER]/[DEFAULT_PRODUCT]) servem de
 *   confirmação, não de identificação única, pelo mesmo motivo.
 *
 * Também não dá para separar um adaptador de fábrica de uma box que o emula
 * pela identidade USB: a box sai com os mesmos padrões. A desambiguação é do
 * handshake, não do descritor.
 *
 * O mesmo firmware tem um segundo perfil, CDC-NCM
 * ([NCM_DEVICE_CLASS]/[NCM_DEVICE_SUBCLASS]/[NCM_DEVICE_PROTOCOL]), usado por
 * centrais que esperam rede em vez de acessório. Não é o caminho do
 * LeapLink; está registrado para que um adaptador que apareça como classe
 * 239 seja reconhecido como tal, e não como dispositivo desconhecido.
 *
 * ## Transporte
 *
 * Interface de fornecedor, par bulk [BULK_ENDPOINT_OUT]/[BULK_ENDPOINT_IN],
 * pacote de [MAX_PACKET_SIZE] bytes, e um enquadramento próprio com cabeçalho
 * de [HEADER_SIZE] bytes começando por [FRAME_MAGIC]. Nada disso é AOA: um
 * adaptador sondado como se fosse telefone responde fora do protocolo.
 *
 * Aqui só a ficha. Quem troca bytes com o dongle é o pacote `carlinkit/`,
 * atrás de `FeatureFlags.PROTOCOL_CARLINKIT`.
 */
object CarlinkitUsbGadget {

    // ── Identidade ────────────────────────────────────────────────────────

    /** Fabricante dos adaptadores conhecidos. */
    const val VENDOR_ID = 0x1314

    /** PID padrão do firmware quando a configuração está vazia. */
    const val PRODUCT_ID_PRIMARY = 0x1520

    /** Variante medida em bancada. */
    const val PRODUCT_ID_VARIANT = 0x1521

    /** Identidade de um SKU alternativo visto em captura USB. */
    const val VENDOR_ID_ALT_SKU = 0x08E4
    const val PRODUCT_ID_ALT_SKU = 0x01C0

    /** `bcdDevice` do adaptador de fábrica medido. */
    const val BCD_DEVICE = 0x0409

    /** `iManufacturer` padrão do firmware. */
    const val DEFAULT_MANUFACTURER = "Magic Communication Tec."

    /** `iProduct` padrão do firmware. */
    const val DEFAULT_PRODUCT = "Auto Box"

    // ── Interface e endpoints ─────────────────────────────────────────────

    /** Classe de interface: específica do fornecedor. */
    const val INTERFACE_CLASS = 0xFF

    /** Subclasse observada no adaptador. */
    const val INTERFACE_SUBCLASS = 0xF0

    /** Protocolo de interface observado no adaptador. */
    const val INTERFACE_PROTOCOL = 0x00

    const val BULK_ENDPOINT_OUT = 0x01
    const val BULK_ENDPOINT_IN = 0x81
    const val MAX_PACKET_SIZE = 512

    // ── Perfil CDC-NCM do mesmo firmware (não usado) ──────────────────────

    /** 239 = Miscellaneous Device. */
    const val NCM_DEVICE_CLASS = 239
    const val NCM_DEVICE_SUBCLASS = 2
    const val NCM_DEVICE_PROTOCOL = 1

    // ── Enquadramento ─────────────────────────────────────────────────────

    /** Magia no início de todo cabeçalho. */
    const val FRAME_MAGIC = 0x55AA55AAu

    /** Cabeçalho de 16 bytes: magia, tamanho, tipo e verificação. */
    const val HEADER_SIZE = 16

    /** Teto de carga aceito antes de descartar o fluxo. */
    const val MAX_PAYLOAD = 1 shl 20

    // ── Reconhecimento ────────────────────────────────────────────────────

    fun isAdapter(vendorId: Int, productId: Int): Boolean =
        (vendorId == VENDOR_ID &&
            (productId == PRODUCT_ID_PRIMARY || productId == PRODUCT_ID_VARIANT)) ||
            (vendorId == VENDOR_ID_ALT_SKU && productId == PRODUCT_ID_ALT_SKU)

    /**
     * Confirmação por strings do descritor, para o caso de VID/PID trocados
     * na configuração do aparelho.
     *
     * Vale como "é um adaptador mesmo com outra identidade", não como
     * identificação única: as strings também são configuráveis.
     */
    fun looksLikeAdapterDescriptor(manufacturer: String?, product: String?): Boolean {
        val mfg = manufacturer?.trim().orEmpty()
        val prod = product?.trim().orEmpty()
        return mfg.equals(DEFAULT_MANUFACTURER, ignoreCase = true) ||
            prod.equals(DEFAULT_PRODUCT, ignoreCase = true)
    }

    /** O que falta para as abas por adaptador conectarem. */
    const val BLOCKER =
        "Falta o motor do protocolo do adaptador: handshake, negociação de " +
            "vídeo e as mensagens de toque. Só a identificação USB está pronta."
}
