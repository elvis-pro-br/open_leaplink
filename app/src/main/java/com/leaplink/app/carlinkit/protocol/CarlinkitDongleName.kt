package com.leaplink.app.carlinkit.protocol

/**
 * O nome que o LeapLink dá ao Wi-Fi e ao Bluetooth do dongle: "LeapLink" e os
 * 4 últimos dígitos do MAC Bluetooth dele ("LeapLink 1A2B").
 *
 * O firmware aceita até [MAX_LENGTH] caracteres e interpreta comandos escondidos
 * nesses campos; por isso o nome só tem letras, números, espaço e hífen.
 */
object CarlinkitDongleName {

    const val MAX_LENGTH = 15

    /** A senha de fábrica do Wi-Fi do dongle. Fica fora do protocolo; o app não a muda. */
    const val DEFAULT_WIFI_PASSWORD = "12345678"

    private val macRegex = Regex("^[0-9A-Fa-f]{2}([:-]?[0-9A-Fa-f]{2}){5}$")
    private val safeRegex = Regex("^[A-Za-z0-9 -]{1,$MAX_LENGTH}$")

    /** "LeapLink 1A2B" para o MAC [mac], ou `null` se ele não for um MAC. */
    fun forAddress(mac: String): String? {
        val trimmed = mac.trim()
        if (!macRegex.matches(trimmed)) return null
        val hex = trimmed.filter { it.isLetterOrDigit() }.uppercase()
        return "LeapLink ${hex.takeLast(4)}"
    }

    /** O nome pode ir ao firmware. */
    fun isSafe(name: String): Boolean = safeRegex.matches(name)

    /**
     * O nome que o dongle informou já é [wanted]. No Wi-Fi Direct o firmware
     * tira os espaços e põe "DIRECT-" (às vezes "DIRECT-xy-") na frente.
     */
    fun matches(reported: String, wanted: String): Boolean {
        val bare = reported.trim().replace(Regex("^DIRECT-([A-Za-z0-9]{2}-)?"), "")
        return bare.replace(" ", "").equals(wanted.replace(" ", ""), ignoreCase = true)
    }
}
