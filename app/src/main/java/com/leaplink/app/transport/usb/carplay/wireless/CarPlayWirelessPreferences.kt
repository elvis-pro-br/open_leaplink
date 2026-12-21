package com.leaplink.app.transport.usb.carplay.wireless

import android.content.Context

enum class ManualHotspotBand { AUTO, GHZ_2_4, GHZ_5 }
enum class ManualHotspotSecurity { OPEN, WPA2, WPA3_TRANSITION, WPA3 }

/** Configuration is app private and is never included in connection diagnostics. */
class CarPlayWirelessPreferences(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("carplay_wireless", Context.MODE_PRIVATE)
    /**
     * O "Hotspot da central" saiu das opções: o C10 não deixa ligar o hotspot da central
     * (menu desativado), e o hotspot local do LeapLink resolveu o problema (teste40).
     * Uma escolha salva antes passa ao padrão.
     */
    val manualHotspot get() = false
    val ssid get() = preferences.getString("ssid", "").orEmpty()
    val password get() = preferences.getString("password", "").orEmpty()
    val bluetoothAddress get() = preferences.getString("phone", "").orEmpty()

    /**
     * Áudio pelo Bluetooth do carro no sem fio, como o "Car Bluetooth audio" do
     * DiPlay: o receptor AirPlay não oferece áudio e o iPhone mantém música,
     * navegação e ligações no Bluetooth com o carro. Padrão DESLIGADO (18/10/2026,
     * decisão do dono): o som vem pelo próprio CarPlay (WCP), o caminho em que estão o
     * reenvio, o buffer de 1300 ms, o fade e o hotspot local dos testes 30 a 41. No
     * teste40, por esse caminho e pelo hotspot local, o Wi-Fi perdeu 1 pacote em 40 min.
     * Chave nova (`bt_audio4`) para todos voltarem ao padrão. O iPhone só abre esse fluxo
     * fora do Bluetooth do carro ([com.leaplink.app.transport.usb.carplay.CarPlayCarBluetooth]).
     */
    val bluetoothAudio get() = preferences.getBoolean(KEY_BT_AUDIO, false)

    /** Experimental enhanced music buffering, for wired and wireless CarPlay. Off by default. */
    val mainBufferedAudio get() = preferences.getBoolean(KEY_MAIN_BUFFERED, false)

    /**
     * "Fluxo de vídeo aprimorado, H265 (HEVC)": a central anuncia HEVC e o iPhone manda
     * o vídeo em H.265 em vez de H.264 — mais nitidez com menos dados, o que pesa no sem
     * fio. LIGADO por padrão (decisão do dono, 15/10/2026): o C10 (SA8155P) decodifica
     * HEVC por hardware (`c2.qti.hevc.decoder`), o mesmo do Android Auto em 2560×1440.
     */
    val hevcVideo get() = preferences.getBoolean(KEY_HEVC, true)

    /**
     * "ALAC (Apple Lossless) no cabo", experimental, DESLIGADO por padrão: além do LPCM
     * 44,1 kHz, a música por cabo pode vir em ALAC. O C10 não tem decoder ALAC no
     * sistema; o app usa o da Apple embutido (`libleaplink_alac`).
     */
    val alacMedia get() = preferences.getBoolean(KEY_ALAC, false)

    /**
     * "Navegação em Opus 24/48 kHz", experimental, DESLIGADO por padrão: o fluxo 101
     * deixa de anunciar o Opus 16 kHz, que o iPhone escolhia sozinho (C10, 23/10: Opus
     * mono 16 kHz, uns 4–12 kbps). Sobram Opus 24 e 48 kHz e o LPCM. Desligar volta
     * ao anúncio do DiPlay.
     */
    val navigationOpusHigh get() = preferences.getBoolean(KEY_NAV_OPUS_HIGH, false)

    /**
     * "Modo de compatibilidade do AirPlay com fio": o CarPlay por cabo usa o I/O USB da
     * 0.4.1g ([com.leaplink.app.transport.usb.carplay.CarPlayUsbCompat]). Padrão desligado.
     */
    val usbCompatibilityMode get() = preferences.getBoolean(KEY_USB_COMPAT, false)

    fun saveUsbCompatibilityMode(enabled: Boolean) {
        check(preferences.edit().putBoolean(KEY_USB_COMPAT, enabled).commit()) { "Não foi possível salvar" }
    }

    fun saveNavigationOpusHigh(enabled: Boolean) {
        check(preferences.edit().putBoolean(KEY_NAV_OPUS_HIGH, enabled).commit()) { "Não foi possível salvar" }
    }

    fun saveAlacMedia(enabled: Boolean) {
        check(preferences.edit().putBoolean(KEY_ALAC, enabled).commit()) { "Não foi possível salvar" }
    }

    fun saveHevcVideo(enabled: Boolean) {
        check(preferences.edit().putBoolean(KEY_HEVC, enabled).commit()) { "Não foi possível salvar" }
    }

    fun saveMainBufferedAudio(enabled: Boolean) {
        check(preferences.edit().putBoolean(KEY_MAIN_BUFFERED, enabled).commit()) { "Não foi possível salvar" }
    }

    fun saveBluetoothAudio(enabled: Boolean) {
        check(preferences.edit().putBoolean(KEY_BT_AUDIO, enabled).commit()) { "Não foi possível salvar" }
    }
    fun clearPreferredPhone() { preferences.edit().remove("phone").apply() }

    fun save(manual: Boolean, ssid: String, password: String, phone: String) {
        if (manual) {
            require(ssid.isNotBlank() && '\u0000' !in ssid && ssid.toByteArray(Charsets.UTF_8).size <= 32) { "Nome da rede inválido" }
            require(password.length in 8..63 && '\u0000' !in password) { "A senha precisa ter entre 8 e 63 caracteres" }
        }
        require(phone.isEmpty() || Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").matches(phone)) { "Endereço Bluetooth inválido" }
        check(preferences.edit().putBoolean("manual", manual).putString("ssid", ssid)
            .putString("password", password).putString("phone", phone).commit()) { "Não foi possível salvar" }
    }

    /**
     * Canal do Wi-Fi Direct. No automático a central pede 5 GHz e o C10 escolheu o 36
     * (5180 MHz). Opções: [WifiP2pChannels.settingsChoices].
     */
    val p2pChannel get() = preferences.getInt("p2p_channel", WifiP2pChannels.AUTO)
        .takeIf { it in WifiP2pChannels.settingsChoices } ?: WifiP2pChannels.AUTO

    fun saveP2pChannel(channel: Int) {
        require(channel in WifiP2pChannels.settingsChoices) { "Canal inválido" }
        check(preferences.edit().putInt("p2p_channel", channel).commit()) { "Não foi possível salvar" }
    }

    /**
     * Hotspot local do Android (`startLocalOnlyHotspot`), criado pelo próprio app; é o
     * padrão e funciona com o Wi-Fi da central desligado. No teste40 (carro, 18/10), em
     * 40 min de música, perdeu 1 pacote. Ver o PR #570 do DiPlay.
     *
     * No C10 ele só sobe em 2,4 GHz (`config_wifi_local_only_hotspot_5ghz=false`) e o canal
     * não é legível. Em 30/10 o rádio sumiu 1,5–4 s a cada ~30 s. A segunda opção é o
     * Wi-Fi Direct em 5 GHz, com canal conhecido; ele precisa do Wi-Fi da central ligado,
     * que busca redes a cada 10 s (7 a 9% de perda nos testes 32 a 38).
     */
    val localHotspot get() = preferences.getBoolean(KEY_LOCAL_HOTSPOT, true)

    fun saveLocalHotspot(enabled: Boolean) {
        check(preferences.edit().putBoolean(KEY_LOCAL_HOTSPOT, enabled).commit()) { "Não foi possível salvar" }
    }

    fun manager(context: Context, diagnostics: (String) -> Unit): WirelessHotspotManager =
        if (localHotspot) LocalOnlyHotspotManager(context, diagnostics)
        else WifiP2pGroupManager(context, diagnostics, p2pChannel)

    private companion object {
        const val KEY_BT_AUDIO = "bt_audio4"
        const val KEY_MAIN_BUFFERED = "main_buffered_audio"
        const val KEY_HEVC = "hevc_video"
        const val KEY_USB_COMPAT = "usb_compat_041g"
        const val KEY_ALAC = "alac_media"
        const val KEY_NAV_OPUS_HIGH = "navigation_opus_high"
        const val KEY_LOCAL_HOTSPOT = "local_hotspot2"
    }
}
