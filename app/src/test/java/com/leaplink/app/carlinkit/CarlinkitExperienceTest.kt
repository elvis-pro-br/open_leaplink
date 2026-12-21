package com.leaplink.app.carlinkit

import com.leaplink.app.carlinkit.CarlinkitDevices.Companion.toExternal
import com.leaplink.app.carlinkit.protocol.CarlinkitConfig
import com.leaplink.app.carlinkit.protocol.CarlinkitInitSequence
import com.leaplink.app.carlinkit.protocol.CarlinkitWire
import com.leaplink.app.carlinkit.protocol.Command
import com.leaplink.app.carlinkit.protocol.PairedDevice
import com.leaplink.app.carlinkit.protocol.PhoneType
import com.leaplink.app.carlinkit.session.CarlinkitState
import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.ui.projection.UsbHomeText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CarlinkitExperienceTest {

    private var saved: String? = null
    private var now = 1_000L
    private fun store() = CarlinkitDeviceStore(load = { saved }, save = { saved = it }, clock = { now })

    // ── Memória dos pareados ──────────────────────────────────────────────

    @Test fun `the dongle list replaces the remembered one and keeps the last use`() {
        val s = store()
        s.onConnected("EC:0D:51:C9:5D:BA", "iPhone de Fernando", PhoneType.CARPLAY_WIRELESS)
        s.onPairedList(listOf(
            PairedDevice("ec:0d:51:c9:5d:ba", "iPhone de Fernando", "CarPlay"),
            PairedDevice("B0:D5:FB:A3:7E:AA", "Pixel 10", "AndroidAuto"),
        ))
        val phones = s.phones.value
        assertEquals(listOf("iPhone de Fernando", "Pixel 10"), phones.map { it.name })
        assertEquals(1_000L, phones[0].lastConnectedMs)
        assertEquals(true, phones[0].carPlay)
        assertEquals(false, phones[1].carPlay)
        // Saiu da lista do dongle: foi esquecido lá.
        s.onPairedList(listOf(PairedDevice("B0:D5:FB:A3:7E:AA", "Pixel 10", "AndroidAuto")))
        assertEquals(listOf("Pixel 10"), s.phones.value.map { it.name })
    }

    @Test fun `the latest connection comes first and survives a restart`() {
        val s = store()
        s.onConnected("AA:AA:AA:AA:AA:AA", "Um", PhoneType.ANDROID_AUTO)
        now = 2_000L
        s.onConnected("BB:BB:BB:BB:BB:BB", "Dois", PhoneType.CARPLAY)
        assertEquals(listOf("Dois", "Um"), s.phones.value.map { it.name })
        assertEquals(listOf("Dois", "Um"), store().phones.value.map { it.name })
        s.forget("bb:bb:bb:bb:bb:bb")
        assertEquals(listOf("Um"), store().phones.value.map { it.name })
    }

    @Test fun `a corrupt memory starts empty`() {
        saved = "lixo"
        assertTrue(store().phones.value.isEmpty())
    }

    // ── Linha da tela inicial ─────────────────────────────────────────────

    @Test fun `the home row carries the badge and how to reach the phone`() {
        val phone = KnownDonglePhone("EC:0D:51:C9:5D:BA", "iPhone de Fernando", carPlay = true)
        val online = phone.toExternal(donglePresent = true)
        assertEquals(ProtocolKind.CARPLAY, online.projects)
        assertEquals(ProtocolKind.CARLINKIT, online.via)
        assertNull(online.lastConnectedMs)
        assertEquals("Pareado com o AutoKit · CarPlay", UsbHomeText.externalDetail(online))
        val offline = phone.toExternal(donglePresent = false)
        assertEquals(
            "Pareado com o AutoKit · CarPlay · conecte o AutoKit no cabo",
            UsbHomeText.externalDetail(offline),
        )
        assertEquals(ProtocolKind.CARLINKIT, phone.copy(carPlay = null).toExternal(true).projects)
    }

    // ── Escolhas na inicialização ─────────────────────────────────────────

    private fun commands(config: CarlinkitConfig) = CarlinkitInitSequence.messages(config, 0L)
        .filter { CarlinkitWire.decodeHeader(it).type == com.leaplink.app.carlinkit.protocol.MessageType.COMMAND }
        .map { ByteBuffer.wrap(it, CarlinkitWire.HEADER_SIZE, 4).order(ByteOrder.LITTLE_ENDIAN).int }

    @Test fun `the user options reach the init sequence`() {
        val base = CarlinkitConfig(width = 2560, height = 1182, dpi = 240)
        assertEquals(listOf(Command.AUDIO_TRANSFER_OFF.id, Command.MIC.id, Command.WIFI_ENABLE.id), commands(base))
        val custom = base.copy(audioViaBluetooth = true, phoneMic = true, wifiBand = Command.WIFI_24G)
        assertEquals(
            listOf(Command.AUDIO_TRANSFER_ON.id, Command.BOX_MIC.id, Command.WIFI_24G.id, Command.WIFI_ENABLE.id),
            commands(custom),
        )
    }

    // ── Aviso de demora ───────────────────────────────────────────────────

    @Test fun `slow notice only while something should be happening`() {
        assertFalse(CarlinkitStatus.isSlow(CarlinkitState.Starting("x"), 29_999))
        assertTrue(CarlinkitStatus.isSlow(CarlinkitState.Starting("x"), 30_000))
        assertTrue(CarlinkitStatus.isSlow(CarlinkitState.PhoneConnected(PhoneType.CARPLAY, null), 31_000))
        // Esperar o celular pode demorar de verdade: ele pode nem estar no carro.
        assertFalse(CarlinkitStatus.isSlow(CarlinkitState.WaitingPhone, 120_000))
        assertFalse(CarlinkitStatus.isSlow(CarlinkitState.Streaming(PhoneType.CARPLAY, null), 120_000))
    }
}
