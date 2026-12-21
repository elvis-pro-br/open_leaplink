package com.leaplink.app.transport.usb.carplay.wireless

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Test

class WifiP2pPermissionPolicyTest {
    @Test fun deniedThenGrantedPermissionIsRecheckedWithoutAStaleCache() {
        val context = mockk<Context>()
        for ((sdk, permission) in listOf(30 to Manifest.permission.ACCESS_FINE_LOCATION,
            32 to Manifest.permission.ACCESS_FINE_LOCATION, 33 to Manifest.permission.NEARBY_WIFI_DEVICES)) {
            every { context.checkSelfPermission(permission) } returns PackageManager.PERMISSION_DENIED
            val error = assertThrows(SecurityException::class.java) { requireWifiP2pPermission(context, sdk) }
            assertTrue(error.message!!.contains(permission))
            every { context.checkSelfPermission(permission) } returns PackageManager.PERMISSION_GRANTED
            requireWifiP2pPermission(context, sdk)
        }
    }
}
