package com.leaplink.app.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL

/** Choose an existing Internet path per upload; never bind the process or change radios. */
internal object TelemetryNetworkConnection {
    fun open(context: Context, url: URL): HttpURLConnection {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val chosen = runCatching {
            val active = manager?.activeNetwork
            @Suppress("DEPRECATION")
            val networks = manager?.allNetworks.orEmpty().toList()
            val candidates = networks.map { network ->
                val caps = manager?.getNetworkCapabilities(network)
                TelemetryNetworkPolicy.Candidate(
                    network,
                    caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
                    caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
                    network == active,
                )
            }
            TelemetryNetworkPolicy.select(candidates)
        }.getOrNull()
        // OEM frameworks can omit capability information; retain the previous fallback.
        return ((chosen?.openConnection(url) ?: url.openConnection()) as HttpURLConnection).apply {
            if (url.protocol.equals("https", true)) {
                com.leaplink.app.access.VinAccess.vehicleIdentifier?.let { setRequestProperty("X-Vehicle-ID", it) }
                val prefs = context.getSharedPreferences("telemetry_identity", Context.MODE_PRIVATE)
                val installation = synchronized(TelemetryNetworkConnection) {
                    prefs.getString("installation", null) ?: java.util.UUID.randomUUID().toString().replace("-", "").also {
                        check(prefs.edit().putString("installation", it).commit())
                    }
                }
                setRequestProperty("X-LeapLink-Installation", installation)
            }
        }
    }
}

internal object TelemetryNetworkPolicy {
    data class Candidate<T>(val value: T, val internet: Boolean, val validated: Boolean,
                            val vpn: Boolean, val active: Boolean)
    fun <T> select(networks: List<Candidate<T>>): T? =
        networks.firstOrNull { it.active && it.internet && it.validated }?.value
            ?: networks.firstOrNull { it.internet && it.validated && !it.vpn }?.value
}
