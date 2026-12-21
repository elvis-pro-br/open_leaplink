package com.leaplink.app.transport.usb.carplay.network

import android.net.VpnService
import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity
import com.leaplink.app.transport.usb.carplay.NcmUsbBridge
import com.leaplink.app.transport.usb.carplay.airplay.*
import io.mockk.*
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test

/** Executa a transação real de attach; apenas a fronteira Android Builder é simulada. */
class CarPlayVpnServiceTest {
    private lateinit var service: CarPlayVpnService
    private val ncm = mockk<NcmUsbBridge>(relaxed = true)
    private val config = AirPlayConfig("LeapLink", "02:00:00:00:00:01", "02:00:00:00:00:02", "366.0",
        AirPlayDisplayConfig(2560, 1440))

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
        every { anyConstructed<VpnService.Builder>().establish() } returns null
    }

    @After fun reset() { service.detach(); unmockkAll() }

    @Test fun scopesActualApplicationIdBeforeEstablishAndHandlesMissingConsent() {
        assertEquals(CarPlayVpnService.AttachResult.Failed("IOException"), attach())
        verifyOrder {
            anyConstructed<VpnService.Builder>().addAllowedApplication("com.tencent.qqmusiccar")
            anyConstructed<VpnService.Builder>().establish()
        }
        verify(exactly = 1) { ncm.close() }
    }

    @Test fun scopingFailureNeverEstablishesUnrestrictedVpn() {
        every { anyConstructed<VpnService.Builder>().addAllowedApplication(any()) } throws SecurityException("test")
        assertEquals(CarPlayVpnService.AttachResult.Failed("SecurityException"), attach())
        verify(exactly = 0) { anyConstructed<VpnService.Builder>().establish() }
        verify(exactly = 1) { ncm.close() }
    }

    @Test fun invalidAddressAndOversizedDisplayNeverCreateVpn() {
        assertTrue(attach("127.0.0.1") is CarPlayVpnService.AttachResult.Failed)
        assertTrue(attach(receiver = config.copy(main = AirPlayDisplayConfig(3840, 2160))) is CarPlayVpnService.AttachResult.Failed)
        verify(exactly = 0) { anyConstructed<VpnService.Builder>().establish() }
        verify(exactly = 2) { ncm.close() }
    }

    private fun attach(address: String = "fe80::1234", receiver: AirPlayConfig = config) = service.attach(
        ncm, address, ByteArray(6), receiver, AirPlayIdentity.generate(), PairingStore(), CarPlayAuthIdentity.Synthetic.generate(),
    )
}
