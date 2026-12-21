package com.leaplink.app.diagnostics

import org.junit.Assert.*
import org.junit.Test

class TelemetryNetworkPolicyTest {
    private fun n(id: String, internet: Boolean = true, validated: Boolean = true,
                  vpn: Boolean = false, active: Boolean = false) =
        TelemetryNetworkPolicy.Candidate(id, internet, validated, vpn, active)
    @Test fun `local P2P default does not capture an upload when cellular already has Internet`() {
        assertEquals("cell", TelemetryNetworkPolicy.select(listOf(n("p2p", false, false, active = true), n("cell"))))
    }
    @Test fun `validated default including user VPN is preserved`() {
        assertEquals("vpn", TelemetryNetworkPolicy.select(listOf(n("cell"), n("vpn", vpn = true, active = true))))
    }
    @Test fun `captive and detached VPN paths are not alternatives`() {
        assertNull(TelemetryNetworkPolicy.select(listOf(n("portal", validated = false), n("vpn", vpn = true))))
    }
    @Test fun `selection is fresh for each upload after network disappearance`() {
        assertEquals("wifi", TelemetryNetworkPolicy.select(listOf(n("wifi", active = true), n("cell"))))
        assertEquals("cell", TelemetryNetworkPolicy.select(listOf(n("cell"))))
        assertNull(TelemetryNetworkPolicy.select(emptyList<TelemetryNetworkPolicy.Candidate<String>>()))
    }
}
