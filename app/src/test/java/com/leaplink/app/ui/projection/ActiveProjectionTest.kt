package com.leaplink.app.ui.projection

import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.session.ProjectionArbiter.Owner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActiveProjectionTest {

    private fun build(s: ActiveProjection.Sources) = ActiveProjection.build(s)!!

    @Test fun `nothing projecting means no card info`() {
        assertNull(ActiveProjection.build(ActiveProjection.Sources(holder = null)))
    }

    @Test fun `android auto on the cable names the model and the route`() {
        val info = build(ActiveProjection.Sources(
            holder = Owner.ANDROID_AUTO, cablePhoneName = "Galaxy A54 5G",
            reportedPhoneName = "outro", androidAutoStreaming = true,
            videoWidth = 2560, videoHeight = 1182, fps = 29.7f,
        ))
        assertEquals("Galaxy A54 5G", info.name)
        assertEquals("Android Auto pelo cabo", info.route)
        assertEquals("Imagem 2560×1182 · 29 fps", ActiveProjection.technicalLine(info))
    }

    @Test fun `android auto without a cable is wireless with the reported name`() {
        val info = build(ActiveProjection.Sources(holder = Owner.ANDROID_AUTO, reportedPhoneName = "Pixel 8"))
        assertEquals("Pixel 8", info.name)
        assertEquals("Android Auto sem fio · conectando…", ActiveProjection.statusLine(info, 0))
        assertNull(ActiveProjection.technicalLine(info))
    }

    @Test fun `carlinkit shows the phone, what it projects and the adapter`() {
        val info = build(ActiveProjection.Sources(
            holder = Owner.CARLINKIT,
            adapterStreaming = true, adapterPhoneName = "iPhone de Fernando",
            adapterPhoneProjects = ProtocolKind.CARPLAY,
            adapterName = "AutoKit", videoWidth = 2560, videoHeight = 1182,
        ))
        assertEquals("iPhone de Fernando", info.name)
        assertEquals(ProtocolKind.CARPLAY, info.projects)
        assertEquals("CarPlay pelo AutoKit", info.route)
        assertEquals("Imagem 2560×1182 · adaptador AutoKit", ActiveProjection.technicalLine(info))
    }

    @Test fun `carlinkit still searching says so`() {
        val info = build(ActiveProjection.Sources(holder = Owner.CARLINKIT))
        assertEquals("AutoKit", info.name)
        assertEquals(ProtocolKind.CARLINKIT, info.projects)
        assertEquals("Procurando o celular pelo AutoKit · conectando…", ActiveProjection.statusLine(info, 0))
    }

    @Test fun `elapsed time reads in minutes and hours`() {
        val info = build(ActiveProjection.Sources(holder = Owner.CARPLAY, carPlayStreaming = true))
            .copy(streamingSinceMs = 0)
        assertEquals("CarPlay pelo cabo · projetando há menos de 1 min", ActiveProjection.statusLine(info, 30_000))
        assertEquals("CarPlay pelo cabo · projetando há 12 min", ActiveProjection.statusLine(info, 12 * 60_000L))
        assertEquals("CarPlay pelo cabo · projetando há 1 h 05 min", ActiveProjection.statusLine(info, 65 * 60_000L))
    }

    private fun candidate(name: String, protocol: ProtocolKind = ProtocolKind.ANDROID_AUTO, vid: Int = 0x04E8, pid: Int = 0x6860) =
        com.leaplink.app.transport.usb.UsbDeviceCandidate(
            deviceName = name, vendorId = vid, productId = pid, friendlyName = "SAMSUNG_Android",
            isAccessoryMode = false, isLikelyPhone = true, protocol = protocol,
        )

    private val galaxy = com.leaplink.app.data.KnownUsbPhone(
        phoneId = "R5CW90", friendlyName = "SAMSUNG_Android", lastConnectedMs = 1,
        vendorId = 0x04E8, productId = 0x6860, modelLabel = "Galaxy A54 5G",
    )

    @Test fun `wireless android auto counts as an active projection`() {
        val info = build(ActiveProjection.Sources(holder = null, androidAutoWirelessLive = true, reportedPhoneName = "Pixel 8"))
        assertEquals("Android Auto sem fio", info.route)
        assertEquals("Pixel 8", info.name)
    }

    @Test fun `a phone on the cable waits while the adapter projects`() {
        val active = build(ActiveProjection.Sources(holder = Owner.CARLINKIT, adapterStreaming = true,
            adapterPhoneProjects = ProtocolKind.CARPLAY, adapterPhoneName = "iPhone"))
        val waiting = ActiveProjection.waitingOnCable(active, listOf(candidate("/dev/bus/usb/001/013")), listOf(galaxy))!!
        assertEquals("Galaxy A54 5G", waiting.name)
        assertEquals("/dev/bus/usb/001/013", waiting.deviceName)
    }

    @Test fun `no waiting phone without a projection, on the cable itself, or for the dongle`() {
        val cable = build(ActiveProjection.Sources(holder = Owner.ANDROID_AUTO, cablePhoneName = "Galaxy A54 5G"))
        val adapter = build(ActiveProjection.Sources(holder = Owner.CARLINKIT))
        val phone = listOf(candidate("/dev/bus/usb/001/013"))
        assertNull(ActiveProjection.waitingOnCable(null, phone, emptyList()))
        assertNull(ActiveProjection.waitingOnCable(cable, phone, emptyList()))
        assertNull(ActiveProjection.waitingOnCable(adapter,
            listOf(candidate("/dev/bus/usb/001/010", ProtocolKind.CARLINKIT, 0x1314, 0x1521)), emptyList()))
    }

    @Test fun `the codec shows in the technical line`() {
        val info = build(ActiveProjection.Sources(holder = Owner.CARPLAY, carPlayStreaming = true,
            videoWidth = 2560, videoHeight = 1176, fps = 30f, videoCodec = "H.265"))
        assertEquals("Imagem 2560×1176 · H.265 · 30 fps", ActiveProjection.technicalLine(info))
        val none = build(ActiveProjection.Sources(holder = Owner.CARPLAY, videoCodec = "none"))
        assertNull(none.codec)
    }
}
