package com.leaplink.app.data

import android.content.Context
import com.leaplink.app.protocol.ProtocolKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class WirelessPhone(
    val address: String,
    val name: String,
    val protocol: ProtocolKind,
    val lastConnectedMs: Long,
)

/** This history contains completed wireless projections, never USB or discovery results. */
class WirelessPhonesStore private constructor(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("wireless_phones", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val mutable = MutableStateFlow(read())
    val phones = mutable.asStateFlow()

    init {
        // Trim legacy twenty-entry histories on disk; only a previously proven iPhone is migrated.
        if (!prefs.contains("completed") && mutable.value.isEmpty()) {
            val legacy = context.applicationContext.getSharedPreferences("auto_connect", Context.MODE_PRIVATE)
                .getString("last_iphone", "").orEmpty()
            if (validAddress(legacy)) mutable.value = listOf(WirelessPhone(legacy.uppercase(), "Telefone",
                ProtocolKind.CARPLAY, 0))
        }
        prefs.edit().putString("completed", json.encodeToString(mutable.value)).apply()
    }

    private fun read(): List<WirelessPhone> = runCatching {
        WirelessPhoneHistoryPolicy.normalize(
            json.decodeFromString<List<WirelessPhone>>(prefs.getString("completed", "[]").orEmpty()))
    }.getOrDefault(emptyList())

    @Synchronized fun record(address: String, name: String, protocol: ProtocolKind) {
        require(validAddress(address))
        save(WirelessPhoneHistoryPolicy.record(mutable.value, address, name, protocol, System.currentTimeMillis()))
    }

    @Synchronized fun clear() = save(emptyList())

    /** Tira um aparelho da lista de conexões recentes. */
    @Synchronized fun forget(address: String) =
        save(mutable.value.filterNot { it.address.equals(address, true) })

    private fun save(next: List<WirelessPhone>) {
        check(prefs.edit().putString("completed", json.encodeToString(next)).commit())
        mutable.value = next
    }

    companion object {
        @Volatile private var instance: WirelessPhonesStore? = null
        fun get(context: Context): WirelessPhonesStore = instance ?: synchronized(this) {
            instance ?: WirelessPhonesStore(context).also { instance = it }
        }
        fun validAddress(value: String) = Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").matches(value)
    }
}
