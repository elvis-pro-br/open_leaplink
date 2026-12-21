package com.leaplink.app.carlinkit.transport

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.leaplink.app.diagnostics.OalLog

/**
 * Permissão USB para o dongle: a implícita do attach primeiro, o diálogo só se
 * ela não vier. Mesma regra e mesma carência do Android Auto e do CarPlay.
 */
class CarlinkitUsbAccess(
    context: Context,
    private val usbManager: UsbManager,
    private val implicitGraceMs: Long = IMPLICIT_PERMISSION_GRACE_MS,
) {
    private val appContext = context.applicationContext

    /** Bloqueia até ter a permissão, ela ser recusada ou [isCancelled]. */
    fun ensurePermission(device: UsbDevice, isCancelled: () -> Boolean): Boolean {
        if (usbManager.hasPermission(device)) return true
        if (wait(device, implicitGraceMs, isCancelled)) return true
        if (isCancelled()) return false
        OalLog.i(TAG, "sem permissão implícita em ${implicitGraceMs}ms; pedindo")
        val intent = Intent(PERMISSION_ACTION).setPackage(appContext.packageName)
        // Mutável: o UsbManager põe o aparelho e o resultado no Intent ao responder.
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pending = PendingIntent.getBroadcast(
            appContext, 0, intent, mutable or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        usbManager.requestPermission(device, pending)
        // Algumas centrais concedem sem entregar o broadcast: a consulta direta
        // cobre esse caso e o normal.
        return wait(device, PERMISSION_DIALOG_MS, isCancelled)
    }

    private fun wait(device: UsbDevice, timeoutMs: Long, isCancelled: () -> Boolean): Boolean {
        var waited = 0L
        while (waited < timeoutMs && !isCancelled()) {
            Thread.sleep(POLL_MS)
            waited += POLL_MS
            if (usbManager.hasPermission(device)) return true
        }
        return false
    }

    private companion object {
        const val TAG = "CarlinkitUsb"
        const val PERMISSION_ACTION = "com.leaplink.app.carlinkit.USB_PERMISSION"
        const val IMPLICIT_PERMISSION_GRACE_MS = 1_500L
        const val PERMISSION_DIALOG_MS = 60_000L
        const val POLL_MS = 100L
    }
}
