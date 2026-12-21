// Adapted from DiPlay shared transport/BluetoothLinkCheck.kt (GPL-3.0).
package com.leaplink.app.transport.usb.carplay.wireless

internal object BluetoothLinkCheck {
    fun looksUnreal(connectMillis: Long, bytesReceived: Long): Boolean = connectMillis < 50 && bytesReceived == 0L
    fun controlProvesUnreal(connected: Boolean, connectMillis: Long): Boolean = connected && connectMillis < 50
}
