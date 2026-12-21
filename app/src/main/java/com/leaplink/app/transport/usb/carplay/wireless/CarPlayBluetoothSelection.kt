package com.leaplink.app.transport.usb.carplay.wireless

/** Device names are user editable; cached service UUIDs are stronger evidence. */
internal data class CarPlayBluetoothCandidate(
    val address: String, val name: String, val connected: Boolean, val hasIapService: Boolean,
)

internal fun selectCarPlayBluetoothDevice(candidates: List<CarPlayBluetoothCandidate>): String? {
    val known = candidates.filter { it.hasIapService || it.name.contains("iPhone", ignoreCase = true) }
    val eligible = known.ifEmpty { candidates }
    val connected = eligible.filter { it.connected }
    return when {
        connected.size == 1 -> connected.single().address
        eligible.size == 1 -> eligible.single().address
        else -> null
    }
}
