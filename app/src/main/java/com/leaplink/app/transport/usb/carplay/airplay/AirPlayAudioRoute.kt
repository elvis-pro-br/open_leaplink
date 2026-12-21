package com.leaplink.app.transport.usb.carplay.airplay

/**
 * Main-audio resource only: never changes display, Siri, call or navigation state.
 * changeModes requests a transfer; modesChanged and actual media are the result.
 * See Apple, Developing CarPlay Systems, Part 2 (WWDC16/723), resource management.
 */
internal object AirPlayAudioRoute {
    private const val MAIN_AUDIO = 2
    private const val TAKE = 1
    private const val UNTAKE = 2

    /** Donos dos recursos no `modesChanged`: o iPhone (controlador) ou a central (acessório). */
    const val ENTITY_CONTROLLER = 1
    const val ENTITY_ACCESSORY = 2

    /** O dono do áudio principal em [params] de um `modesChanged`; `null` se não vier. */
    fun mainAudioEntity(params: Map<String, Any?>): Int? =
        (params["resources"] as? List<*>)?.asSequence()
            ?.mapNotNull { it as? Map<*, *> }
            ?.firstOrNull { (it["resourceID"] as? Number)?.toInt() == MAIN_AUDIO }
            ?.let { (it["entity"] as? Number)?.toInt() }

    fun command(nativeBluetooth: Boolean): Map<String, Any?> = linkedMapOf(
        "type" to "changeModes",
        "params" to linkedMapOf("resources" to listOf(linkedMapOf<String, Any?>(
            "resourceID" to MAIN_AUDIO,
            // Native BT is an accessory source. Returning that resource allows
            // the iPhone's CarPlay player to request it; do not TAKE it for WCP.
            "transferType" to if (nativeBluetooth) TAKE else UNTAKE,
        ).apply {
            if (nativeBluetooth) {
                put("transferPriority", 100) // nice-to-have, as in the existing /info.
                put("takeConstraint", 100)
                put("borrowConstraint", 100)
                put("unborrowConstraint", 100)
            }
        })),
    )
}
