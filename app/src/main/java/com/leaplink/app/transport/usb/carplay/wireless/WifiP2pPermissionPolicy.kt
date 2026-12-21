package com.leaplink.app.transport.usb.carplay.wireless

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager

internal fun requireWifiP2pPermission(context: Context, sdk: Int) {
    val required = if (sdk >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
    if (context.checkSelfPermission(required) != PackageManager.PERMISSION_GRANTED)
        throw SecurityException("Wi-Fi Direct permission missing: $required")
}
