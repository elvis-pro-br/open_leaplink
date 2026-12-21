package com.leaplink.app.carlinkit

import com.leaplink.app.carlinkit.protocol.CarlinkitConfig
import com.leaplink.app.carlinkit.protocol.CarlinkitDongleName
import com.leaplink.app.carlinkit.protocol.CarlinkitInitSequence
import com.leaplink.app.carlinkit.protocol.CarlinkitMessage
import com.leaplink.app.carlinkit.protocol.CarlinkitParser
import com.leaplink.app.carlinkit.protocol.CarlinkitSerializer
import com.leaplink.app.carlinkit.protocol.CarlinkitWire
import com.leaplink.app.carlinkit.protocol.Command
import com.leaplink.app.carlinkit.protocol.DongleFile
import com.leaplink.app.carlinkit.protocol.MessageType
import com.leaplink.app.carlinkit.protocol.PhoneType
import com.leaplink.app.carlinkit.protocol.TouchAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CarlinkitProtocolTest {

    private fun le(vararg ints: Int): ByteArray {
        val b = ByteBuffer.allocate(ints.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        ints.forEach { b.putInt(it) }
        return b.array()
    }

    private fun payloadOf(frame: ByteArray) = frame.copyOfRange(CarlinkitWire.HEADER_SIZE, frame.size)

    // ── Enquadramento ─────────────────────────────────────────────────────

    @Test fun `the heartbeat is the bare header the firmware expects`() {
        // 55AA55AA, tamanho 0, tipo 0xAA, complemento de 0xAA — little-endian.
        assertArrayEquals(le(0x55AA55AA, 0, 0xAA, 0xAA.inv()), CarlinkitSerializer.heartbeat())
    }

    @Test fun `the reboot is the bare 0xCD header`() {
        val frame = CarlinkitSerializer.rebootDongle()
        assertEquals(CarlinkitWire.HEADER_SIZE, frame.size)
        assertEquals(0xCD, CarlinkitWire.decodeHeader(frame).rawType)
    }

    @Test fun `a header round-trips`() {
        val header = CarlinkitWire.decodeHeader(CarlinkitWire.encodeHeader(MessageType.PLUGGED, 8))
        assertEquals(8, header.length)
        assertEquals(MessageType.PLUGGED, header.type)
    }

    @Test(expected = CarlinkitWire.HeaderException::class)
    fun `a bad magic is rejected`() {
        CarlinkitWire.decodeHeader(le(0x12345678, 0, 0xAA, 0xAA.inv()))
    }

    @Test(expected = CarlinkitWire.HeaderException::class)
    fun `a known type with a bad check is rejected`() {
        CarlinkitWire.decodeHeader(le(0x55AA55AA, 0, 0x02, 0))
    }

    @Test fun `an unknown type is accepted without the check`() {
        val header = CarlinkitWire.decodeHeader(le(0x55AA55AA, 4, 0x7E, 0))
        assertEquals(MessageType.UNKNOWN, header.type)
        assertEquals(0x7E, header.rawType)
    }

    @Test(expected = CarlinkitWire.HeaderException::class)
    fun `an implausible length is a corrupt stream`() {
        CarlinkitWire.decodeHeader(le(0x55AA55AA, CarlinkitWire.MAX_PAYLOAD + 1, 0x06, 0x06.inv()))
    }

    // ── Parser ────────────────────────────────────────────────────────────

    @Test fun `plugged says which phone and over what`() {
        val m = CarlinkitParser.parse(MessageType.PLUGGED.id, le(8, 1)) as CarlinkitMessage.Plugged
        assertEquals(PhoneType.CARPLAY_WIRELESS, m.phoneType)
        assertTrue(m.phoneType.isCarPlay)
        assertEquals(1, m.wifi)
        val aa = CarlinkitParser.parse(MessageType.PLUGGED.id, le(5)) as CarlinkitMessage.Plugged
        assertEquals(PhoneType.ANDROID_AUTO, aa.phoneType)
        assertEquals(null, aa.wifi)
    }

    @Test fun `a short payload never reads past its end`() {
        val m = CarlinkitParser.parse(MessageType.PLUGGED.id, byteArrayOf(1, 2)) as CarlinkitMessage.Plugged
        assertEquals(PhoneType.UNKNOWN, m.phoneType)
        // Buffer maior que a mensagem: só length conta.
        val phase = CarlinkitParser.parse(MessageType.PHASE.id, le(8, 99), length = 4) as CarlinkitMessage.Phase
        assertEquals("streaming", phase.label)
    }

    @Test fun `commands and the firmware version`() {
        val c = CarlinkitParser.parse(MessageType.COMMAND.id, le(1003)) as CarlinkitMessage.CommandMessage
        assertEquals(Command.SCANNING_DEVICE, c.command)
        val unknown = CarlinkitParser.parse(MessageType.COMMAND.id, le(4242)) as CarlinkitMessage.CommandMessage
        assertEquals(Command.INVALID, unknown.command)
        assertEquals(4242, unknown.rawId)
        val v = CarlinkitParser.parse(MessageType.SOFTWARE_VERSION.id, "2025.10.15.1127CAY\u0000\u0000".toByteArray())
        assertEquals("2025.10.15.1127CAY", (v as CarlinkitMessage.SoftwareVersion).version)
    }

    @Test fun `the adapter settings carry the paired phones`() {
        val json = """{"uuid":"651e","boxType":"YA","DevList":[
            {"id":"64:31:35:8C:29:69","type":"CarPlay","name":"Luis","time":"2026-01-19 11:54:58"},
            {"id":"B0:D5:FB:A3:7E:AA","type":"AndroidAuto","name":""},
            {"id":"lixo","name":"x"}]}""".toByteArray() + byteArrayOf(0)
        val m = CarlinkitParser.parse(MessageType.BOX_SETTINGS.id, json) as CarlinkitMessage.BoxSettings
        assertFalse(m.isPhoneInfo)
        assertEquals(2, m.devices.size)
        assertEquals("Luis", m.devices[0].name)
        assertEquals("CarPlay", m.devices[0].kind)
        assertEquals("2026-01-19 11:54:58", m.devices[0].lastConnected)
        // Sem nome, o MAC é o nome.
        assertEquals("B0:D5:FB:A3:7E:AA", m.devices[1].name)
    }

    @Test fun `the phone form of the settings is told apart`() {
        val m = CarlinkitParser.parse(MessageType.BOX_SETTINGS.id, """{"MDModel":"iPhone18,4"}""".toByteArray())
        assertTrue((m as CarlinkitMessage.BoxSettings).isPhoneInfo)
    }

    @Test fun `the binary paired list splits on each mac with or without separators`() {
        val raw = "AA:BB:CC:DD:EE:FFJane\u000011:22:33:44:55:66Pixel 10".toByteArray()
        val m = CarlinkitParser.parse(MessageType.BLUETOOTH_PAIRED_LIST.id, raw) as CarlinkitMessage.PairedList
        assertEquals(listOf("Jane", "Pixel 10"), m.devices.map { it.name })
        val glued = "AA:BB:CC:DD:EE:FFiPhone".toByteArray()
        val single = CarlinkitParser.parse(MessageType.BLUETOOTH_PAIRED_LIST.id, glued) as CarlinkitMessage.PairedList
        assertEquals("iPhone", single.devices.single().name)
    }

    @Test fun `the peer address and unknown types`() {
        val peer = CarlinkitParser.parse(MessageType.PEER_BLUETOOTH_ADDRESS.id, "64:31:35:8C:29:69\u0000".toByteArray())
        assertEquals("64:31:35:8C:29:69", (peer as CarlinkitMessage.PeerAddress).mac)
        val unknown = CarlinkitParser.parse(0x7E, ByteArray(3))
        assertTrue(unknown is CarlinkitMessage.Unknown)
    }

    // ── Serializador ──────────────────────────────────────────────────────

    private val config = CarlinkitConfig(width = 2560, height = 1440, dpi = 240)

    @Test fun `open carries the screen and the stream parameters`() {
        assertArrayEquals(le(2560, 1440, 30, 5, 49_152, 2, 2), payloadOf(CarlinkitSerializer.open(config)))
    }

    @Test fun `box settings never writes the dongle identity`() {
        val body = String(payloadOf(CarlinkitSerializer.boxSettings(config, 1_700_000_000L)), Charsets.US_ASCII)
        val keys = Json.parseToJsonElement(body).jsonObject.keys
        assertEquals(
            setOf("mediaDelay", "syncTime", "androidAutoSizeW", "androidAutoSizeH", "mediaSound", "autoConn", "autoPlay"),
            keys,
        )
        // Gravados de forma permanente pelo firmware: ficam como estão no dongle.
        for (persisted in listOf("wifiName", "btName", "boxName", "WiFiChannel", "OemName")) {
            assertFalse(persisted in keys)
        }
    }

    @Test fun `the dongle is named after the last four digits of its MAC`() {
        assertEquals("LeapLink 1A2B", CarlinkitDongleName.forAddress("00:11:22:33:1a:2b"))
        assertEquals("LeapLink 1A2B", CarlinkitDongleName.forAddress("001122331A2B"))
        assertEquals(null, CarlinkitDongleName.forAddress("not a mac"))
        assertTrue(CarlinkitDongleName.isSafe("LeapLink 1A2B"))
    }

    @Test fun `a reported name matches with or without the wifi direct prefix`() {
        assertTrue(CarlinkitDongleName.matches("LeapLink 1A2B", "LeapLink 1A2B"))
        assertTrue(CarlinkitDongleName.matches("DIRECT-LeapLink1A2B", "LeapLink 1A2B"))
        assertTrue(CarlinkitDongleName.matches("DIRECT-xy-LeapLink1A2B", "LeapLink 1A2B"))
        assertFalse(CarlinkitDongleName.matches("AutoKit-5C3D", "LeapLink 1A2B"))
    }

    @Test fun `the name message carries only the two names`() {
        val body = String(payloadOf(CarlinkitSerializer.deviceName("LeapLink 1A2B")), Charsets.US_ASCII)
        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals(setOf("wifiName", "btName"), json.keys)
        assertEquals("\"LeapLink 1A2B\"", json["wifiName"].toString())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a name with firmware commands is refused`() {
        CarlinkitSerializer.deviceName("a\";reboot;\"")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a name over 15 characters is refused`() {
        CarlinkitSerializer.deviceName("LeapLink CPC 1A2B")
    }

    @Test fun `android auto renders at a tier with the screen proportion`() {
        assertEquals(1920 to 1080, CarlinkitSerializer.androidAutoSize(2560, 1440))
        // Mais larga que 16:9: largura cheia do nível, altura reduzida (faixas em cima e embaixo).
        assertEquals(1920 to 720, CarlinkitSerializer.androidAutoSize(1920, 720))
        // Mais estreita: altura cheia, largura reduzida.
        assertEquals(1440 to 1080, CarlinkitSerializer.androidAutoSize(1920, 1440))
        assertEquals(1080 to 1920, CarlinkitSerializer.androidAutoSize(1080, 1920))
        assertEquals(800 to 480, CarlinkitSerializer.androidAutoSize(800, 480))
    }

    @Test fun `android auto touch uses its own codes and range`() {
        val payload = payloadOf(CarlinkitSerializer.singleTouch(12_000, -5, TouchAction.DOWN, encoderType = 1))
        assertArrayEquals(le(14, 10_000, 0, 1), payload)
        assertArrayEquals(le(16, 5_000, 5_000, 2), payloadOf(CarlinkitSerializer.singleTouch(5_000, 5_000, TouchAction.UP)))
    }

    @Test fun `carplay touch is float coordinates per point`() {
        val frame = CarlinkitSerializer.multiTouch(listOf(CarlinkitSerializer.TouchPoint(0.5f, 0.25f, TouchAction.MOVE, 3)))
        val b = ByteBuffer.wrap(payloadOf(frame)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0.5f, b.float)
        assertEquals(0.25f, b.float)
        assertEquals(2, b.int)
        assertEquals(3, b.int)
        assertEquals(MessageType.MULTI_TOUCH, CarlinkitWire.decodeHeader(frame).type)
    }

    @Test fun `a file write carries the nul terminated path and the content`() {
        val payload = payloadOf(CarlinkitSerializer.number(DongleFile.DPI, 240))
        val b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val nameLen = b.int
        val name = ByteArray(nameLen).also { b.get(it) }
        assertEquals("/tmp/screen_dpi\u0000", String(name, Charsets.US_ASCII))
        assertEquals(4, b.int)
        assertEquals(240, b.int)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a malformed mac is refused before reaching the dongle`() {
        CarlinkitSerializer.connectTo("64:31:35:8C:29")
    }

    @Test fun `the init sequence ends by enabling the wireless mode`() {
        val types = CarlinkitInitSequence.messages(config, 0L).map { CarlinkitWire.decodeHeader(it).type }
        assertEquals(
            listOf(
                MessageType.SEND_FILE, MessageType.OPEN, MessageType.BOX_SETTINGS, MessageType.SEND_FILE,
                MessageType.COMMAND, MessageType.COMMAND, MessageType.COMMAND,
            ),
            types,
        )
        // Áudio pelo USB e microfone da central: o firmware esquece a cada sessão.
        val commands = CarlinkitInitSequence.messages(config, 0L).takeLast(3).map {
            ByteBuffer.wrap(payloadOf(it)).order(ByteOrder.LITTLE_ENDIAN).int
        }
        assertEquals(listOf(Command.AUDIO_TRANSFER_OFF.id, Command.MIC.id, Command.WIFI_ENABLE.id), commands)
        val last = CarlinkitInitSequence.messages(config, 0L).last()
        assertArrayEquals(le(Command.WIFI_ENABLE.id), payloadOf(last))
    }
}
