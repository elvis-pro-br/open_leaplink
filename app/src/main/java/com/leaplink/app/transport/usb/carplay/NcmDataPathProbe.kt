package com.leaplink.app.transport.usb.carplay

/**
 * Quadro Ethernet descartável para sondar o bulk OUT do NCM antes do `0x4301`.
 *
 * Broadcast com EtherType experimental (0x88B5, IEEE 802 "local experimental"):
 * nenhuma pilha de rede o processa, o iPhone o descarta. Serve só para saber se o
 * USB passou a aceitar envios — o caminho de dados só fica "vivo" com tráfego, e
 * antes do CarPlay pode não haver nenhum.
 */
internal object NcmDataPathProbe {
    const val ETHER_TYPE = 0x88B5
    private const val MIN_FRAME = 60

    fun frame(hostMac: ByteArray?): ByteArray = ByteArray(MIN_FRAME).also { frame ->
        for (i in 0 until 6) frame[i] = 0xFF.toByte()
        val source = hostMac?.takeIf { it.size == 6 } ?: ByteArray(6)
        source.copyInto(frame, destinationOffset = 6)
        frame[12] = (ETHER_TYPE shr 8).toByte()
        frame[13] = ETHER_TYPE.toByte()
    }
}
