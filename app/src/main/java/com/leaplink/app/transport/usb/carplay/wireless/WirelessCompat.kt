// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: compat/PlatformCompat.kt (só as duas funções que o Wi-Fi Direct usa).
package com.leaplink.app.transport.usb.carplay.wireless

import android.location.LocationManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build

/** [WifiP2pManager.Channel.close] existe desde a API 27. */
internal fun WifiP2pManager.Channel.closeCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) close()
}

/** [LocationManager.isLocationEnabled] exige API 28; antes, basta um provedor ligado. */
internal fun LocationManager.isLocationEnabledCompat(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        isLocationEnabled
    } else {
        isProviderEnabled(LocationManager.GPS_PROVIDER) || isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }
