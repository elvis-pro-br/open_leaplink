package com.leaplink.app.transport.usb.carplay.wireless

internal object WirelessBootstrapPolicy {
    const val HANDOFF_TIMEOUT_MS = 45_000L // DiPlay CarPlayController.
    fun handoffInProgress(requested: Boolean, tunnelActive: Boolean, sessionActive: Boolean): Boolean =
        requested || tunnelActive || sessionActive
    fun permitsRenderedFallback(sessionActive: Boolean, rendered: Boolean): Boolean = sessionActive && rendered
    fun networkName(token: String): String {
        require(token.length == 6 && token.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' })
        return "DIRECT-${token.take(2)}-LeapLink Direct Wi-Fi${token.last()}" // Android requires DIRECT-xx; 32 UTF-8 bytes.
    }
}
