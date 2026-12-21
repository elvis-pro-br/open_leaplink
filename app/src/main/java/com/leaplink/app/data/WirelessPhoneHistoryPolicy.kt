package com.leaplink.app.data

import com.leaplink.app.protocol.ProtocolKind
import java.util.Locale

/** Only completed wireless projections occupy a slot; an address has one slot across protocols. */
internal object WirelessPhoneHistoryPolicy {
    const val MAX_PHONES = 5
    fun normalize(phones: List<WirelessPhone>): List<WirelessPhone> = phones
        .filter { WirelessPhonesStore.validAddress(it.address) && it.protocol in setOf(ProtocolKind.CARPLAY, ProtocolKind.ANDROID_AUTO) }
        .sortedByDescending { it.lastConnectedMs }
        .distinctBy { it.address.uppercase(Locale.ROOT) }
        .take(MAX_PHONES)
        .map { it.copy(address = it.address.uppercase(Locale.ROOT)) }

    fun record(phones: List<WirelessPhone>, address: String, name: String,
               protocol: ProtocolKind, nowMs: Long): List<WirelessPhone> {
        require(WirelessPhonesStore.validAddress(address))
        val previous = phones.firstOrNull { it.address.equals(address, true) }
        val recency = maxOf(nowMs, (phones.maxOfOrNull { it.lastConnectedMs } ?: -1L)
            .coerceAtMost(Long.MAX_VALUE - 1) + 1)
        val latest = WirelessPhone(address.uppercase(Locale.ROOT),
            name.ifBlank { previous?.name ?: "Telefone" }, protocol, recency)
        // A confirmed connection becomes first even if the vehicle clock moved backwards.
        return (listOf(latest) + normalize(phones).filterNot { it.address.equals(address, true) })
            .take(MAX_PHONES)
    }
}
