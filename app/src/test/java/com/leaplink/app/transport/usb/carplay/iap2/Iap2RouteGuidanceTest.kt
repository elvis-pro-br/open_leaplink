package com.leaplink.app.transport.usb.carplay.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// REVERSIVEL(cartao-navegacao-painel): arquivo novo, apagar para reverter.
class Iap2RouteGuidanceTest {

    private fun route(block: Iap2BodyBuilder.() -> Unit) = Iap2Messages.buildRaw(0x5201, block)
    private fun maneuver(block: Iap2BodyBuilder.() -> Unit) = Iap2Messages.buildRaw(0x5202, block)

    @Test fun `the maneuver described once is the current one while the route points to it`() {
        val guidance = Iap2RouteGuidance()
        guidance.observe(maneuver { u16(1, 3); u8(3, 2); string(4, "Av. Paulista") })
        val result = guidance.observe(route { u8(1, 1); string(3, "Rua Augusta"); u32(0x0a, 350); u16List(0x0d, listOf(3, 4)) })!!
        val snapshot = result.snapshot!!
        assertEquals(2, snapshot.appleType)
        assertEquals(350, snapshot.distanceMeters)
        assertEquals("Av. Paulista", snapshot.road)
    }

    @Test fun `only the distance changes on later route updates`() {
        val guidance = Iap2RouteGuidance()
        guidance.observe(maneuver { u16(1, 0); u8(3, 1) })
        guidance.observe(route { u8(1, 1); string(3, "Rua Augusta"); u32(0x0a, 500); u16List(0x0d, listOf(0)) })
        val snapshot = guidance.observe(route { u32(0x0a, 120) })!!.snapshot!!
        assertEquals(120, snapshot.distanceMeters)
        // Sem rua seguinte, vale a atual.
        assertEquals("Rua Augusta", snapshot.road)
    }

    @Test fun `an empty list while rerouting keeps the last maneuver`() {
        val guidance = Iap2RouteGuidance()
        guidance.observe(maneuver { u16(1, 0); u8(3, 1) })
        guidance.observe(route { u8(1, 1); u32(0x0a, 500); u16List(0x0d, listOf(0)) })
        assertEquals(1, guidance.observe(route { u16List(0x0d, emptyList()) })!!.snapshot!!.appleType)
    }

    @Test fun `arrival ends the route`() {
        val guidance = Iap2RouteGuidance()
        guidance.observe(maneuver { u16(1, 0); u8(3, 1) })
        guidance.observe(route { u8(1, 1); u16List(0x0d, listOf(0)) })
        val result = guidance.observe(route { u8(1, 2) })!!
        assertTrue(result.cleared)
        assertNull(result.snapshot)
        assertNull(guidance.current())
    }

    @Test fun `other messages are not route`() {
        assertNull(Iap2RouteGuidance().observe(Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "Faixa") } }))
    }
}
