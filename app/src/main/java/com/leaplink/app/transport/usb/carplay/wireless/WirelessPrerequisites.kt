package com.leaplink.app.transport.usb.carplay.wireless

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build

/**
 * Verificação, só de leitura, antes de ligar o hotspot local. A partir do Android 13 o
 * hotspot pede "dispositivos próximos"; antes disso, localização precisa (o app não lê
 * posição: é exigência do sistema para o hotspot).
 */
internal object WirelessPrerequisites {
    enum class Issue { PRECISE_LOCATION, NEARBY_DEVICES, WIFI_DISABLED }
    /** O Wi-Fi Direct ([localHotspot] falso) precisa do cliente Wi-Fi da central ligado; o hotspot local, não. */
    fun issue(sdk: Int, permissionGranted: Boolean, manual: Boolean,
              wifiEnabled: Boolean? = null, localHotspot: Boolean = true): Issue? {
        if (manual) return null
        if (!permissionGranted) return if (sdk >= 33) Issue.NEARBY_DEVICES else Issue.PRECISE_LOCATION
        return if (wifiEnabled == false && !localHotspot) Issue.WIFI_DISABLED else null
    }
    fun message(context: Context, manual: Boolean, localHotspot: Boolean = true): String? {
        val required = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        val granted = context.checkSelfPermission(required) == PackageManager.PERMISSION_GRANTED
        val wifi = runCatching { context.getSystemService(WifiManager::class.java)?.isWifiEnabled }.getOrNull()
        return when (issue(Build.VERSION.SDK_INT, granted, manual, wifi, localHotspot)) {
            Issue.PRECISE_LOCATION -> "CarPlay sem fio: permita localização precisa para o LeapLink (só para o hotspot) e tente novamente."
            Issue.NEARBY_DEVICES -> "CarPlay sem fio: permita dispositivos próximos para o LeapLink e tente novamente."
            Issue.WIFI_DISABLED -> "CarPlay sem fio pelo Wi-Fi Direct: ative o Wi-Fi nas configurações do carro e tente novamente."
            null -> null
        }
    }
}
