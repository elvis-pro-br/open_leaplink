package com.leaplink.app.transport.bluetooth

import com.leaplink.app.protocol.ProtocolKind

data class BluetoothPhone(
    val address: String,
    val name: String,
    val protocol: ProtocolKind,
    val bonded: Boolean,
    val connected: Boolean,
    val seenInDiscovery: Boolean = false,
)

internal object PhoneDiscoveryPolicy {
    const val IAP2_SERVICE = "00000000-deca-fade-deca-deafdecacafe"
    fun isPhone(majorClass: Int?, name: String, services: Set<String>): Boolean =
        majorClass == 0x200 || services.any { it.equals(IAP2_SERVICE, true) } ||
            Regex("(?i)\\b(iphone|galaxy|pixel|redmi|poco|xiaomi|oneplus|moto|motorola)\\b").containsMatchIn(name)

    fun protocol(name: String, services: Set<String>): ProtocolKind =
        if (name.contains("iphone", true) || services.any { it.equals(IAP2_SERVICE, true) }) ProtocolKind.CARPLAY
        else ProtocolKind.ANDROID_AUTO

    fun autoCandidate(phones: List<BluetoothPhone>): BluetoothPhone? =
        phones.filter { it.bonded && it.connected }.singleOrNull()
}
