package com.leaplink.app.transport.usb.carplay.network

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * A sondagem de túnel: mesma transação do attach, só a fronteira Android simulada.
 * O que precisa ficar provado é que ela usa a mesma descrição de túnel da sessão,
 * e que nenhum descritor sobrevive à chamada — nem em sucesso, nem em falha.
 */
class CarPlayVpnServiceProbeTest {
    private lateinit var service: CarPlayVpnService
    private val tun = mockk<ParcelFileDescriptor>(relaxed = true)

    @Before fun boundary() {
        mockkConstructor(VpnService.Builder::class)
        service = spyk(CarPlayVpnService())
        every { service.packageName } returns "com.tencent.qqmusiccar"
        every { anyConstructed<VpnService.Builder>().addAddress(any<String>(), any()) } answers { self as VpnService.Builder }
        every { anyConstructed<VpnService.Builder>().addRoute(any<String>(), any()) } answers { self as VpnService.Builder }
        every { anyConstructed<VpnService.Builder>().setSession(any()) } answers { self as VpnService.Builder }
        every { anyConstructed<VpnService.Builder>().setMtu(any()) } answers { self as VpnService.Builder }
        every { anyConstructed<VpnService.Builder>().setBlocking(any()) } answers { self as VpnService.Builder }
        every { anyConstructed<VpnService.Builder>().addAllowedApplication(any()) } answers { self as VpnService.Builder }
        every { anyConstructed<VpnService.Builder>().establish() } returns tun
    }

    @After fun reset() { service.detach(); unmockkAll() }

    @Test fun establishedProbeUsesTheSessionShapeAndClosesTheTunnel() {
        assertEquals(
            CarPlayVpnService.ProbeResult.Established,
            service.probeTunnel(CarPlayVpnService.ProbeShape.CARPLAY_IPV6),
        )
        verifyOrder {
            anyConstructed<VpnService.Builder>().addAddress("fe80::1", 64)
            anyConstructed<VpnService.Builder>().addRoute("fe80::", 64)
            anyConstructed<VpnService.Builder>().setMtu(1500)
            anyConstructed<VpnService.Builder>().addAllowedApplication("com.tencent.qqmusiccar")
            anyConstructed<VpnService.Builder>().establish()
        }
        verify(exactly = 1) { tun.close() }
    }

    @Test fun ipv4FallbackProbesAPrivateAddressNoSessionEverUses() {
        assertEquals(
            CarPlayVpnService.ProbeResult.Established,
            service.probeTunnel(CarPlayVpnService.ProbeShape.IPV4_FALLBACK),
        )
        verify { anyConstructed<VpnService.Builder>().addAddress("10.255.254.2", 32) }
        verify { anyConstructed<VpnService.Builder>().addRoute("10.255.254.0", 30) }
        verify(exactly = 0) { anyConstructed<VpnService.Builder>().addAddress("fe80::1", 64) }
        verify(exactly = 1) { tun.close() }
    }

    @Test fun missingConsentIsReportedAsCodeNotAsException() {
        every { anyConstructed<VpnService.Builder>().establish() } returns null
        assertEquals(
            CarPlayVpnService.ProbeResult.Refused("NO_CONSENT"),
            service.probeTunnel(CarPlayVpnService.ProbeShape.CARPLAY_IPV6),
        )
        verify(exactly = 0) { tun.close() }
    }

    @Test fun refusedShapeCarriesOnlyTheFailureClass() {
        every { anyConstructed<VpnService.Builder>().addAddress(any<String>(), any()) } throws
            IllegalArgumentException("fe80::1 rejeitado pelo kernel")
        val result = service.probeTunnel(CarPlayVpnService.ProbeShape.CARPLAY_IPV6)
        assertEquals(CarPlayVpnService.ProbeResult.Refused("IllegalArgumentException"), result)
        verify(exactly = 0) { anyConstructed<VpnService.Builder>().establish() }
    }

    /** Duas sondagens seguidas: a primeira não pode deixar estado atrás de si. */
    @Test fun probingTwiceWorksBecauseNothingIsRetained() {
        assertEquals(
            CarPlayVpnService.ProbeResult.Established,
            service.probeTunnel(CarPlayVpnService.ProbeShape.CARPLAY_IPV6),
        )
        assertEquals(
            CarPlayVpnService.ProbeResult.Established,
            service.probeTunnel(CarPlayVpnService.ProbeShape.IPV4_FALLBACK),
        )
        verify(exactly = 2) { tun.close() }
    }
}
