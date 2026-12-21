package com.leaplink.app.carlinkit

import android.content.Context
import android.content.SharedPreferences
import com.leaplink.app.carlinkit.protocol.PairedDevice
import com.leaplink.app.carlinkit.protocol.PhoneType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/** Um celular pareado com o dongle, como a tela inicial mostra. */
@Serializable
data class KnownDonglePhone(
    val mac: String,
    val name: String,
    /** `true` = CarPlay, `false` = Android Auto, `null` = o dongle não disse. */
    val carPlay: Boolean? = null,
    /** Última conexão por este app, em epoch ms; 0 = nunca por aqui. */
    val lastConnectedMs: Long = 0L,
)

/**
 * Memória dos celulares pareados com o dongle.
 *
 * O dongle só conta quem está pareado com a sessão aberta; guardar aqui deixa a
 * tela inicial mostrar a lista com o dongle fora do cabo. A fonte da verdade
 * continua sendo o dongle: cada lista que ele manda substitui a guardada.
 */
class CarlinkitDeviceStore internal constructor(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val _phones = MutableStateFlow(decode(load()))
    val phones: StateFlow<List<KnownDonglePhone>> = _phones.asStateFlow()

    /** A lista que o dongle mandou: quem saiu dela foi esquecido no dongle. */
    @Synchronized
    fun onPairedList(devices: List<PairedDevice>) {
        val old = _phones.value.associateBy { it.mac.uppercase() }
        val merged = devices.map { device ->
            val known = old[device.mac.uppercase()]
            KnownDonglePhone(
                mac = device.mac,
                name = device.name.ifBlank { known?.name ?: device.mac },
                carPlay = kindOf(device.kind) ?: known?.carPlay,
                lastConnectedMs = known?.lastConnectedMs ?: 0L,
            )
        }
        publish(merged)
    }

    /** Um celular conectou pelo dongle agora. */
    @Synchronized
    fun onConnected(mac: String, name: String?, phone: PhoneType) {
        val now = clock()
        val existing = _phones.value.firstOrNull { it.mac.equals(mac, ignoreCase = true) }
        val updated = KnownDonglePhone(
            mac = mac,
            name = name?.takeIf { it.isNotBlank() } ?: existing?.name ?: mac,
            carPlay = phone.isCarPlay,
            lastConnectedMs = now,
        )
        publish(listOf(updated) + _phones.value.filterNot { it.mac.equals(mac, ignoreCase = true) })
    }

    @Synchronized
    fun forget(mac: String) {
        publish(_phones.value.filterNot { it.mac.equals(mac, ignoreCase = true) })
    }

    private fun publish(list: List<KnownDonglePhone>) {
        val sorted = list.sortedByDescending { it.lastConnectedMs }
        _phones.value = sorted
        save(json.encodeToString(sorted))
    }

    private fun decode(raw: String?): List<KnownDonglePhone> =
        raw?.let { runCatching { json.decodeFromString<List<KnownDonglePhone>>(it) }.getOrNull() } ?: emptyList()

    private fun kindOf(kind: String?): Boolean? = when {
        kind == null -> null
        kind.contains("carplay", ignoreCase = true) -> true
        kind.contains("android", ignoreCase = true) -> false
        else -> null
    }

    companion object {
        private const val KEY = "paired_phones"

        @Volatile private var instance: CarlinkitDeviceStore? = null

        fun get(context: Context): CarlinkitDeviceStore = instance ?: synchronized(this) {
            instance ?: run {
                val prefs: SharedPreferences =
                    context.applicationContext.getSharedPreferences("carlinkit", Context.MODE_PRIVATE)
                CarlinkitDeviceStore(
                    load = { prefs.getString(KEY, null) },
                    save = { prefs.edit().putString(KEY, it).apply() },
                ).also { instance = it }
            }
        }
    }
}
