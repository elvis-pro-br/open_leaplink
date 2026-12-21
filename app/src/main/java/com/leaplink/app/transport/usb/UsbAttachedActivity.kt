package com.leaplink.app.transport.usb

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import com.leaplink.app.access.VinAccess
import com.leaplink.app.access.VinGateActivity
import com.leaplink.app.diagnostics.OalLog

/**
 * Invisible activity that receives USB_DEVICE_ATTACHED system intents.
 *
 * When a USB device is plugged in and matches our usb_device_filter.xml,
 * Android delivers the intent here. We forward through VIN authorization
 * before the main UI/session starts, then finish immediately.
 */
class UsbAttachedActivity : Activity() {

    companion object {
        private const val TAG = "UsbAttachedActivity"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
        finish()
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return

        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        OalLog.i(TAG, "USB device attached intent: ${device?.deviceName ?: "null"}")

        // Entrega direta ao gerenciador: a permissao implicita que acompanha
        // este intent vale para o processo inteiro, e aproveita-la e o que
        // dispensa o dialogo de acesso ao USB na conexao seguinte.
        if (VinAccess.allowed) device?.let { UsbConnectionManager.onAttachIntent(it) }

        // The gate retains the implicit USB permission and forwards the device.
        val mainIntent = Intent(this, VinGateActivity::class.java).apply {
            action = UsbManager.ACTION_USB_DEVICE_ATTACHED
            putExtra(UsbManager.EXTRA_DEVICE, device)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(mainIntent)
    }
}
