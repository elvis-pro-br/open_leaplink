// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: network/LocalOnlyHotspotInterfacePolicy.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.wireless

/** onStarted can precede AP address assignment. Never fill that gap with another network. */
internal object LocalOnlyHotspotInterfacePolicy {
    data class Candidate(val name: String, val ipv4: Set<String>, val bssid: String?)

    fun select(
        candidates: List<Candidate>,
        previousAddresses: Set<String>,
        upstreamInterfaces: Set<String>,
        configuredBssid: String?,
    ): Candidate? {
        val possible = candidates.filter {
            it.name !in upstreamInterfaces && it.ipv4.isNotEmpty() &&
                it.name.matches(Regex("(?:ap|wlan|swlan|softap)[0-9]+"))
        }
        if (configuredBssid != null) {
            return possible.singleOrNull { it.bssid.equals(configuredBssid, ignoreCase = true) }
        }
        return possible.filter { candidate ->
            candidate.ipv4.any { it !in previousAddresses }
        }.singleOrNull()
    }
}
