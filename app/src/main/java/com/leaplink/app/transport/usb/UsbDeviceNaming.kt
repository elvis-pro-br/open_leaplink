package com.leaplink.app.transport.usb

/** Rótulo legível para um dispositivo USB, a partir dos descritores. */
internal object UsbDeviceNaming {

    /**
     * Junta fabricante e produto sem repetir o fabricante.
     *
     * Os descritores de um Galaxy trazem manufacturer="SAMSUNG" e
     * product="SAMSUNG_Android": concatenar os dois dava
     * "SAMSUNG SAMSUNG_Android" na lista de dispositivos (visto em campo em
     * 07/10/2026). Quando o produto já começa pelo fabricante, o produto
     * sozinho é o nome.
     */
    fun friendlyName(manufacturer: String?, product: String?, vendorId: Int, productId: Int): String {
        val mfg = manufacturer?.trim().orEmpty()
        val prod = product?.trim().orEmpty()
        val composed = when {
            mfg.isEmpty() -> prod
            prod.isEmpty() -> mfg
            startsWithWord(prod, mfg) -> prod
            else -> "$mfg $prod"
        }
        if (composed.isNotEmpty()) return composed
        return "Dispositivo USB %04X:%04X".format(vendorId, productId)
    }

    /**
     * True quando [text] começa por [prefix] seguido de um separador — para
     * "SAMSUNG_Android" casar com "SAMSUNG" sem que "Pixelbook" case com
     * "Pixel".
     */
    private fun startsWithWord(text: String, prefix: String): Boolean {
        if (!text.startsWith(prefix, ignoreCase = true)) return false
        val next = text.getOrNull(prefix.length) ?: return true
        return !next.isLetterOrDigit()
    }
}
