package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.*
import org.junit.Test

class AirPlayFramingTest {
    @Test fun fragmentedCipherRetainsIncompleteFrameAndDecryptsAllChunks() {
        val keyA = ByteArray(32) { 1 }; val keyB = ByteArray(32) { 2 }
        val sender = ControlCipher(keyB, keyA); val receiver = ControlCipher(keyA, keyB)
        val plain = ByteArray(50_000) { it.toByte() }
        val wire = sender.encrypt(plain)
        var pending = ByteArray(0); var actual = ByteArray(0)
        for (fragment in wire.asList().chunked(137)) {
            val decoded = receiver.decrypt(pending + fragment.toByteArray())
            pending = decoded.rest; actual += decoded.data
        }
        assertArrayEquals(plain, actual)
        assertTrue(pending.isEmpty())
    }

    @Test fun tamperingAndReplayCannotBeDecrypted() {
        val key = ByteArray(32) { 7 }
        val sender = ControlCipher(key, key); val receiver = ControlCipher(key, key)
        val wire = sender.encrypt(byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), receiver.decrypt(wire).data)
        assertThrows(Exception::class.java) { receiver.decrypt(wire) }
        val tampered = wire.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        assertThrows(Exception::class.java) { ControlCipher(key, key).decrypt(tampered) }
    }

    @Test fun rtspWaitsForBodyAndParsesPipelinedRequests() {
        val request = "POST /pair-setup RTSP/1.0\r\nCSeq: 9\r\nContent-Length: 3\r\n\r\n".toByteArray() + byteArrayOf(1, 2, 3)
        assertTrue(RtspMessage.parseMessages(request.copyOf(request.size - 1)).messages.isEmpty())
        val parsed = RtspMessage.parseMessages(request + "OPTIONS * RTSP/1.0\r\n\r\n".toByteArray())
        assertEquals(2, parsed.messages.size)
        assertTrue(parsed.rest.isEmpty())
        assertArrayEquals(byteArrayOf(1, 2, 3), parsed.messages.first().body)
        val response = RtspMessage.buildResponse(parsed.messages.first(), RtspMessage.Response(body = byteArrayOf(5)))
        assertTrue(response.toString(Charsets.US_ASCII).contains("CSeq: 9\r\nContent-Length: 1\r\n"))
    }

    @Test fun invalidContentLengthsCannotOverflowOrBecomeEmptyRequests() {
        for (length in listOf("-1", "2147483647", "999999999999", "nonsense")) {
            assertThrows(IllegalArgumentException::class.java) {
                RtspMessage.parseMessages("POST /info RTSP/1.0\r\nContent-Length: $length\r\n\r\n".toByteArray())
            }
        }
    }

    @Test fun tlvFragmentsLargeValuesAndSeparatesRepeatedTypes() {
        val bytes = ByteArray(384) { it.toByte() }
        assertArrayEquals(bytes, decode(tlv(3 to bytes)).getValue(3))
        val repeated = Tlv8Codec.encode(listOf(Tlv8Item(1, byteArrayOf(1)), Tlv8Item(1, byteArrayOf(2))))
        assertArrayEquals(byteArrayOf(1, 1, 1, -1, 0, 1, 1, 2), repeated)
    }

    @Test fun binaryPlistCarriesInfoWithOneDisplayAndNoCluster() {
        val config = AirPlayConfig("LeapLink", "02:00:00:00:00:02", "02:00:00:00:00:03", "366.0",
            AirPlayDisplayConfig(2560, 1440))
        val info = BplistCodec.decode(BplistCodec.encode(AirPlayInfoPlist.build(config))) as Map<*, *>
        assertEquals("LeapLink", info["name"])
        val displays = info["displays"] as List<*>
        assertEquals(1, displays.size)
        assertEquals(2560L, (displays.single() as Map<*, *>)["widthPixels"])
        assertFalse(info.containsKey("videoPlaybackInfo"))
        assertEquals(4, (info["hidDevices"] as List<*>).size)
    }

    /**
     * O anúncio padrão é o do DiPlay, no cabo e no sem fio (11/10): Opus nas rotas de
     * voz e alerta, música (102) só em AAC-LC.
     */
    @Test fun theDefaultOfferIsDiPlays() {
        val config = AirPlayConfig("LeapLink", "02:00:00:00:00:02", "02:00:00:00:00:03", "950.7.1",
            AirPlayDisplayConfig(2560, 1440))
        val formats = formatsOf(config)
        val telephony = formats.single { it["audioType"] == "telephony" }
        assertEquals(0x70000000L, outputBits(telephony) and 0x70000000L)
        val media = formats.single { (it["type"] as Number).toInt() == 100 && it["audioType"] == "media" }
        assertEquals("mídia no 100 sem Opus, como o upstream", 0L, outputBits(media) and 0x70000000L)
        val music = formats.single { (it["type"] as Number).toInt() == 102 }
        assertEquals(0x800000L, outputBits(music))
    }

    /** O perfil opcional sem perda: sem Opus, e LPCM também no 102. */
    @Test fun theOptionalLosslessOfferHasNoOpus() {
        val config = AirPlayConfig("LeapLink", "02:00:00:00:00:02", "02:00:00:00:00:03", "950.7.1",
            AirPlayDisplayConfig(2560, 1440), audioProfile = AirPlayAudioProfile.WIRED_LOSSLESS)
        val formats = formatsOf(config)
        formats.forEach { assertEquals("Opus em ${it["type"]}/${it["audioType"]}", 0L, outputBits(it) and 0x70000000L) }
        val music = formats.single { (it["type"] as Number).toInt() == 102 }
        assertEquals(0x8000L, outputBits(music) and 0x8000L)
        assertEquals(0x800000L, outputBits(music) and 0x800000L)
    }

    /**
     * Sem microfone (C10, 16/10, sem a permissão) as entradas de voz continuam no `/info`:
     * sem elas o iPhone não abriu áudio nenhum, nem a música.
     */
    @Test fun voiceInputsAreAdvertisedWithoutMicrophone() {
        val config = AirPlayConfig("LeapLink", "02:00:00:00:00:02", "02:00:00:00:00:03", "950.7.1",
            AirPlayDisplayConfig(2560, 1440), microphone = false)
        val formats = formatsOf(config)
        for (route in listOf("default", "telephony", "speechRecognition")) {
            val entry = formats.single { (it["type"] as Number).toInt() == 100 && it["audioType"] == route }
            assertTrue("entrada em 100/$route", ((entry["audioInputFormats"] as? Number)?.toLong() ?: 0L) != 0L)
        }
    }

    private fun formatsOf(config: AirPlayConfig): List<Map<*, *>> {
        val info = BplistCodec.decode(BplistCodec.encode(AirPlayInfoPlist.build(config))) as Map<*, *>
        return (info["audioFormats"] as List<*>).map { it as Map<*, *> }
    }

    private fun outputBits(format: Map<*, *>): Long = (format["audioOutputFormats"] as Number).toLong()
}
