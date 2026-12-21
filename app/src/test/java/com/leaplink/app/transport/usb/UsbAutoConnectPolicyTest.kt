package com.leaplink.app.transport.usb

import com.leaplink.app.transport.usb.UsbAutoConnectPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class UsbAutoConnectPolicyTest {

    private fun candidate(
        name: String,
        vid: Int = 0x04E8,
        pid: Int = 0x6860,
        accessory: Boolean = false,
        phoneLike: Boolean = true,
        aoa: Boolean = false,
        phoneVendor: Boolean = false,
    ) = UsbDeviceCandidate(
        deviceName = name,
        vendorId = vid,
        productId = pid,
        friendlyName = name,
        isAccessoryMode = accessory,
        isLikelyPhone = phoneLike,
        respondsAoa = aoa || accessory,
        isPhoneVendor = phoneVendor,
    )

    private fun decide(candidates: List<UsbDeviceCandidate>, auto: Boolean = true) =
        UsbAutoConnectPolicy.decide(candidates, auto)

    @Test fun `an empty bus waits`() {
        assertEquals(Decision.Wait, decide(emptyList()))
    }

    @Test fun `a lone device connects even when it does not look like a phone`() {
        // Celular em "somente carga" não expõe interface de dados, mas o
        // handshake AOA é endpoint 0 — exigir a heurística aqui deixaria o
        // celular do usuário inalcançável.
        val only = candidate("/dev/bus/usb/001/004", phoneLike = false)
        assertEquals(
            Decision.Connect(only.deviceName, "sondando AOA"),
            decide(listOf(only)),
        )
    }

    @Test fun `a new phone vendor wins over head unit internals without history`() {
        val hub = candidate("hub", vid = 0x2996, pid = 0x0105)
        val phone = candidate("new-phone", phoneVendor = true)
        assertEquals(Decision.Connect(phone.deviceName, "sondando AOA"), decide(listOf(hub, phone)))
    }

    @Test fun `accessory mode connects regardless of the auto connect setting`() {
        // É a perna de volta da troca AOA que o próprio usuário disparou.
        val accessory = candidate("/dev/bus/usb/001/005", vid = 0x18D1, pid = 0x2D01, accessory = true)
        assertEquals(
            Decision.Connect(accessory.deviceName, "modo acessório"),
            decide(listOf(accessory), auto = false),
        )
    }

    @Test fun `auto connect off only probes a newly attached phone`() {
        val phone = candidate("/dev/bus/usb/001/004")
        assertEquals(Decision.Probe(phone.deviceName), decide(listOf(phone), auto = false))
    }

    @Test fun `unprobed devices are probed phone-like first instead of asking`() {
        // Pedido de 08/10/2026: a lista nunca mostra quem nao respondeu AOA.
        val storage = candidate("/dev/bus/usb/001/002", vid = 0x1234, pid = 0x5678, phoneLike = false)
        val phone = candidate("/dev/bus/usb/001/004")
        assertEquals(
            Decision.Connect(phone.deviceName, "sondando AOA"),
            decide(listOf(storage, phone)),
        )
    }

    @Test fun `the one device that answered AOA is taken over unprobed internals`() {
        val bridge = candidate("/dev/bus/usb/001/002", vid = 0x1234, pid = 0x5678)
        val phone = candidate("/dev/bus/usb/001/004", aoa = true)
        assertEquals(
            Decision.Connect(phone.deviceName, "único que responde AOA"),
            decide(listOf(bridge, phone)),
        )
    }

    @Test fun `two phones that both answered AOA ask the user`() {
        val a = candidate("/dev/bus/usb/001/003", vid = 0x18D1, pid = 0x4EE1, aoa = true)
        val b = candidate("/dev/bus/usb/001/004", aoa = true)
        assertEquals(Decision.AskUser, decide(listOf(a, b)))
    }

    @Test fun `known phone vendors are probed before head unit internals`() {
        val qualcommInternal = candidate("/dev/bus/usb/001/002", vid = 0x2996, pid = 0x0105)
        val galaxy = candidate("/dev/bus/usb/001/004", phoneLike = false, phoneVendor = true)
        assertEquals(
            Decision.Connect(galaxy.deviceName, "sondando AOA"),
            decide(listOf(qualcommInternal, galaxy)),
        )
    }

    @Test fun `probing stops once a device answered AOA`() {
        // Com um celular provado, os outros nao sondados nao sao tocados.
        val unknown = candidate("/dev/bus/usb/001/002", vid = 0x1234, pid = 0x5678, phoneVendor = true)
        val phone = candidate("/dev/bus/usb/001/004", aoa = true)
        assertEquals(Decision.Connect(phone.deviceName, "único que responde AOA"), decide(listOf(unknown, phone)))
        assertEquals(Decision.Wait, decide(listOf(unknown, phone), auto = false))
    }

    @Test fun `auto connect off only probes, never switches`() {
        val phone = candidate("/dev/bus/usb/001/004", phoneVendor = true)
        assertEquals(Decision.Probe(phone.deviceName), decide(listOf(phone), auto = false))
    }
}
