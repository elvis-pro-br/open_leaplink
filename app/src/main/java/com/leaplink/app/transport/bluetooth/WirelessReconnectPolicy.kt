package com.leaplink.app.transport.bluetooth

import com.leaplink.app.data.WirelessPhone
import java.util.Locale

/** Per-phone failure cooldown lets the next blue phone try immediately without a retry storm. */
internal class WirelessReconnectPolicy(private val retryMs: Long = 10_000L) {
    private val retryAfter = mutableMapOf<String, Long>()
    private var connected = emptySet<String>()
    private fun key(address: String) = address.uppercase(Locale.ROOT)

    fun observe(phones: List<BluetoothPhone>) {
        val next = phones.filter { it.bonded && it.connected }.map { key(it.address) }.toSet()
        (next - connected).forEach { retryAfter.remove(it) }
        connected = next
        retryAfter.keys.retainAll(phones.map { key(it.address) }.toSet())
    }

    fun failed(address: String, nowMs: Long) { retryAfter[key(address)] = nowMs + retryMs }
    fun succeeded(address: String) { retryAfter.remove(key(address)) }

    fun select(history: List<WirelessPhone>, phones: List<BluetoothPhone>, nowMs: Long): BluetoothPhone? {
        val blue = phones.filter { it.bonded && it.connected }
            .associateBy { key(it.address) }
        // Persisted order is authoritative, including across a backwards vehicle-clock correction.
        val ranked = history.mapNotNull { saved -> blue[key(saved.address)]?.copy(protocol = saved.protocol) }
        val choices = if (history.isEmpty()) blue.values.toList().takeIf { it.size == 1 }.orEmpty() else ranked
        return choices.firstOrNull { nowMs >= (retryAfter[key(it.address)] ?: Long.MIN_VALUE) }
    }
}
