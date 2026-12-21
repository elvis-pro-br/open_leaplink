package com.leaplink.app.transport.bluetooth

import com.leaplink.app.data.AppPreferences
import com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotInfo
import com.leaplink.app.transport.usb.carplay.iap2.Iap2WirelessSecurity

/** Temporary live-network configuration; restore only the snapshot this attempt still owns. */
internal class AndroidAutoP2pLease(private val prefs: AppPreferences) {
    private var lease: AppPreferences.WirelessNetworkSnapshot? = null

    suspend fun install(info: WirelessHotspotInfo) {
        require(!info.interfaceName.isNullOrBlank() && !info.bssid.isNullOrBlank()) {
            "A rede sem fio não informou interface e BSSID."
        }
        val channels = supportedChannelsMhz(info)
        require(info.ssid.toByteArray(Charsets.UTF_8).size in 1..32 && info.passphrase.length in 8..63 &&
            info.security == Iap2WirelessSecurity.WPA_WPA2 && channels.isNotEmpty()) {
            "O Android Auto precisa de uma rede WPA2 com nome, senha e canal válidos."
        }
        require(!info.bssid.equals("02:00:00:00:00:00", true)) {
            "A central ocultou o BSSID real da rede sem fio."
        }
        lease = prefs.installWirelessNetwork(info.ssid, info.passphrase, info.bssid!!,
            info.interfaceName!!, info.frequencyMHz ?: 0, channels)
    }

    companion object {
        /** Canais 1 a 11 de 2,4 GHz, sem sobreposição de regulação. */
        val TWO_GHZ_CHANNELS_MHZ = (0..10).map { 2412 + it * 5 }

        /**
         * O `supportedWifiChannels` do Android Auto, que o celular cruza com a lista dele.
         * Com a frequência lida, só ela. Sem leitura, no hotspot local de 2,4 GHz do C10
         * (o Android não deixa o app ler o canal, nl80211 errno 13), toda a faixa de 1 a 11:
         * o canal real, sorteado pelo Android, está nela.
         */
        fun supportedChannelsMhz(info: WirelessHotspotInfo): List<Int> = when {
            (info.frequencyMHz ?: 0) > 0 -> listOf(info.frequencyMHz!!)
            info.backend == com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotBackend.LOCAL_ONLY_HOTSPOT &&
                info.bandLabel.startsWith("2.4") -> TWO_GHZ_CHANNELS_MHZ
            else -> emptyList()
        }
    }

    suspend fun restore() {
        val current = lease ?: return
        lease = null
        prefs.restoreWirelessNetwork(current)
    }
}
