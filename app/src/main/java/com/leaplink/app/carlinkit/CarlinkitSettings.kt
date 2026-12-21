package com.leaplink.app.carlinkit

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** As escolhas do usuário para o dongle. */
data class CarlinkitOptions(
    /** O dongle procura e conecta sozinho o último celular pareado. */
    val autoConnect: Boolean = true,
    /** Áudio pelo dongle (USB, o padrão) ou pelo Bluetooth do carro. */
    val audioViaBluetooth: Boolean = false,
    /** Microfone do celular (pelo dongle) em vez do microfone da central. */
    val phoneMic: Boolean = false,
    /** Banda do Wi-Fi do dongle: 5 GHz (padrão) ou 2,4 GHz. */
    val wifi24GHz: Boolean = false,
    /** Quadros por segundo pedidos no `Open`. */
    val fps: Int = 60,
)

/**
 * O que o dongle informou da última vez, guardado para a aba mostrar mesmo com
 * ele desligado.
 */
data class CarlinkitDongleInfo(
    /** MAC Bluetooth do dongle. */
    val address: String? = null,
    /** Nome Bluetooth que ele anuncia agora. */
    val bluetoothName: String? = null,
    /** Nome da rede Wi-Fi que ele anuncia agora. */
    val wifiName: String? = null,
    /** Nome que o LeapLink gravou nele; vale quando ele reinicia. */
    val renamedTo: String? = null,
)

/**
 * Guarda as [CarlinkitOptions] em preferências próprias do pacote — não nas do
 * app, para o pacote seguir isolado.
 *
 * A banda do Wi-Fi é a única que o firmware grava de forma permanente: só é
 * mandada ao dongle quando o usuário a muda ([wifiBandPending]).
 */
class CarlinkitSettings private constructor(private val prefs: SharedPreferences) {

    private val _options = MutableStateFlow(read())
    val options: StateFlow<CarlinkitOptions> = _options.asStateFlow()

    private val _dongle = MutableStateFlow(readDongle())
    val dongle: StateFlow<CarlinkitDongleInfo> = _dongle.asStateFlow()

    fun updateDongle(change: (CarlinkitDongleInfo) -> CarlinkitDongleInfo) {
        val new = change(_dongle.value)
        if (new == _dongle.value) return
        prefs.edit()
            .putString(KEY_DONGLE_ADDRESS, new.address)
            .putString(KEY_DONGLE_BT, new.bluetoothName)
            .putString(KEY_DONGLE_WIFI, new.wifiName)
            .putString(KEY_DONGLE_RENAMED, new.renamedTo)
            .apply()
        _dongle.value = new
    }

    /** A banda mudou e ainda não chegou ao dongle. */
    val wifiBandPending: Boolean get() = prefs.getBoolean(KEY_WIFI_PENDING, false)

    fun update(change: (CarlinkitOptions) -> CarlinkitOptions) {
        val old = _options.value
        val new = change(old)
        if (new == old) return
        prefs.edit()
            .putBoolean(KEY_AUTO, new.autoConnect)
            .putBoolean(KEY_BT_AUDIO, new.audioViaBluetooth)
            .putBoolean(KEY_PHONE_MIC, new.phoneMic)
            .putBoolean(KEY_WIFI_24, new.wifi24GHz)
            .putInt(KEY_FPS, new.fps)
            .apply {
                if (new.wifi24GHz != old.wifi24GHz) putBoolean(KEY_WIFI_PENDING, true)
            }
            .apply()
        _options.value = new
    }

    fun markWifiBandSent() {
        prefs.edit().putBoolean(KEY_WIFI_PENDING, false).apply()
    }

    private fun read() = CarlinkitOptions(
        autoConnect = prefs.getBoolean(KEY_AUTO, true),
        audioViaBluetooth = prefs.getBoolean(KEY_BT_AUDIO, false),
        phoneMic = prefs.getBoolean(KEY_PHONE_MIC, false),
        wifi24GHz = prefs.getBoolean(KEY_WIFI_24, false),
        fps = prefs.getInt(KEY_FPS, 60).takeIf { it == 30 || it == 60 } ?: 60,
    )

    private fun readDongle() = CarlinkitDongleInfo(
        address = prefs.getString(KEY_DONGLE_ADDRESS, null),
        bluetoothName = prefs.getString(KEY_DONGLE_BT, null),
        wifiName = prefs.getString(KEY_DONGLE_WIFI, null),
        renamedTo = prefs.getString(KEY_DONGLE_RENAMED, null),
    )

    companion object {
        private const val FILE = "carlinkit"
        private const val KEY_AUTO = "auto_connect"
        private const val KEY_BT_AUDIO = "audio_via_bluetooth"
        private const val KEY_PHONE_MIC = "phone_mic"
        private const val KEY_WIFI_24 = "wifi_24ghz"
        private const val KEY_WIFI_PENDING = "wifi_band_pending"
        private const val KEY_FPS = "fps"
        private const val KEY_DONGLE_ADDRESS = "dongle_address"
        private const val KEY_DONGLE_BT = "dongle_bt_name"
        private const val KEY_DONGLE_WIFI = "dongle_wifi_name"
        private const val KEY_DONGLE_RENAMED = "dongle_renamed_to"

        @Volatile private var instance: CarlinkitSettings? = null

        fun get(context: Context): CarlinkitSettings = instance ?: synchronized(this) {
            instance ?: CarlinkitSettings(
                context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE),
            ).also { instance = it }
        }
    }
}
