package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Pending execution: offer, authenticated TCP framing, controls and session retirement. */
class MainBufferedAudioTest {
    private val config = AirPlayConfig("LeapLink", "02:00:00:00:00:02", "02:00:00:00:00:03",
        "366.0", AirPlayDisplayConfig(1280, 720))
    private val key = ByteArray(32) { (it + 1).toByte() }

    private fun request(method: String, body: Map<String, Any?>? = null) = RtspMessage.Request(
        method, "/stream", "RTSP/1.0", emptyMap(), body?.let(BplistCodec::encode) ?: ByteArray(0))

    private fun session(config: AirPlayConfig = this.config, sink: CarPlayMediaSink = object : CarPlayMediaSink {},
        ownership: CarPlayMediaOwnership = CarPlayMediaOwnership()) = AirPlayMediaSession(
        config, ByteArray(32), InetAddress.getByName("127.0.0.1"), sink, ownership = ownership)

    private fun stream(overrides: Map<String, Any?> = emptyMap()) = mapOf<String, Any?>(
        "type" to 103L, "audioType" to "media", "audioFormat" to 0x800000L,
        "ct" to 4L, "spf" to 1024L, "streamConnectionID" to 7L, "shk" to key,
    ) + overrides

    private fun setup(session: AirPlayMediaSession, offer: Map<String, Any?> = stream()): List<*> {
        val response = session.handle(request("SETUP", mapOf("streams" to listOf(offer))))
        assertNull(response.status)
        return (BplistCodec.decode(response.body) as Map<*, *>)["streams"] as List<*>
    }

    /** Length includes itself; the authenticated RTP timestamp and nonce survive split TCP writes. */
    private fun packet(sample: Int, payload: ByteArray): ByteArray {
        val header = ByteArray(12)
        header[0] = 0x80.toByte()
        header[1] = 96
        header[3] = 1
        for (i in 0..3) header[4 + i] = (sample ushr (24 - i * 8)).toByte()
        val nonce = ByteArray(12).also { it[4] = 1 }
        val body = header + AirPlayCrypto.chachaSeal(key, nonce, payload, header.copyOfRange(4, 12)) +
            nonce.copyOfRange(4, 12)
        val size = body.size + 2
        return byteArrayOf((size ushr 8).toByte(), size.toByte()) + body
    }

    @Test fun disabledByDefaultAndMutedOutputNeverAdvertisesBufferedMusic() {
        assertFalse(config.mainBufferedAudio)
        assertFalse(AirPlayInfoPlist.build(config).containsKey("mainBufferedInfo"))
        val enabled = AirPlayInfoPlist.build(config.copy(mainBufferedAudio = true))
        assertTrue(enabled.containsKey("mainBufferedInfo"))
        assertTrue((enabled["audioFormats"] as List<*>).any { ((it as Map<*, *>)["type"] as Number).toInt() == 103 })
        assertFalse(AirPlayInfoPlist.build(config.copy(mainBufferedAudio = true, disableAudioOutput = true))
            .containsKey("mainBufferedInfo"))
        session().use { assertTrue(setup(it).isEmpty()) }
        session(config.copy(mainBufferedAudio = true, disableAudioOutput = true)).use {
            assertTrue(setup(it).isEmpty())
        }
    }

    @Test fun mainBufferedFeatureIsOnlyAcknowledgedWhenEnabledAndProposed() {
        for (enabled in listOf(false, true)) session(config.copy(mainBufferedAudio = enabled)).use { media ->
            val response = media.handle(request("SETUP", mapOf("features" to listOf("mainBuffered"))))
            val features = (BplistCodec.decode(response.body) as Map<*, *>)["enabledFeatures"] as List<*>
            assertEquals(enabled, "mainBuffered" in features)
        }
    }

    @Test fun unsupportedFormatKeyAndPacketizationAreDeclinedBeforeOpeningAStream() {
        session(config.copy(mainBufferedAudio = true)).use { media ->
            for (bad in listOf(mapOf("shk" to ByteArray(31)), mapOf("ct" to 2L),
                mapOf("spf" to 960L), mapOf("audioFormat" to 0x8000L), mapOf("audioType" to "telephony"))) {
                assertTrue(setup(media, stream(bad)).isEmpty())
            }
            assertEquals(1, setup(media).size)
        }
    }

    @Test fun splitEncryptedFramePlaysThroughTheMediaSinkAndPauseStopsIt() {
        val delivered = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val payload = byteArrayOf(0x21, 0x32, 0x43, 0x54)
        var received: ByteArray? = null
        val sink = object : CarPlayMediaSink {
            override fun onAudioPacket(id: AudioStreamId, format: AudioFormat, payload: ByteArray, sample: Int) {
                received = payload
                delivered.countDown()
            }
            override fun onAudioStopped(id: AudioStreamId) { stopped.countDown() }
        }
        session(config.copy(mainBufferedAudio = true), sink).use { media ->
            val reply = setup(media).single() as Map<*, *>
            assertEquals(BufferedAudioStream.AUDIO_BUFFER_BYTES, (reply["audioBufferSize"] as Number).toInt())
            Socket("127.0.0.1", (reply["dataPort"] as Number).toInt()).use { socket ->
                assertNull(media.handle(request("SETRATE", mapOf("rtpTime" to 1234L, "rate" to 1L))).status)
                val frame = packet(1234, payload)
                socket.getOutputStream().write(frame, 0, 1)
                socket.getOutputStream().write(frame, 1, 7)
                socket.getOutputStream().write(frame, 8, frame.size - 8)
                socket.getOutputStream().flush()
                assertTrue(delivered.await(3, TimeUnit.SECONDS))
                assertArrayEquals(payload, received)
                val anchor = media.handle(request("GETANCHOR"))
                assertNotNull((BplistCodec.decode(anchor.body) as Map<*, *>)["networkTimeSecs"])
                assertNull(media.handle(request("SETRATEANCHORTIME", mapOf("rate" to 0L))).status)
                assertTrue(stopped.await(3, TimeUnit.SECONDS))
                assertFalse(media.isClosed)
            }
        }
    }

    @Test fun malformedControlsAndLateRequestsCannotReviveRetiredSessions() {
        val ownership = CarPlayMediaOwnership()
        session(config.copy(mainBufferedAudio = true), ownership = ownership).use { old ->
            setup(old)
            assertEquals(400, old.handle(request("SETRATE", mapOf("rate" to 0.5))).status)
            assertEquals(400, old.handle(request("FLUSHBUFFERED", mapOf("flushUntilTS" to "bad"))).status)
            session(config.copy(mainBufferedAudio = true), ownership = ownership).use { newer ->
                setup(newer)
                assertTrue(old.isClosed)
                assertEquals(503, old.handle(request("SETRATE", mapOf("rate" to 1L))).status)
                assertTrue(newer.isOwner)
            }
        }
    }

    @Test fun authenticatedPayloadRejectsBadTagAndRtpExtensionsAndPreservesTimestampWrap() {
        val framed = packet(-16, byteArrayOf(1, 2, 3))
        val body = framed.copyOfRange(2, framed.size)
        val opened = requireNotNull(BufferedAudioStream.open(key, body))
        assertEquals(0xfffffff0L, opened.timestamp)
        assertArrayEquals(byteArrayOf(1, 2, 3), opened.payload)
        val badTag = body.copyOf().also { it[13] = (it[13].toInt() xor 1).toByte() }
        assertNull(BufferedAudioStream.open(key, badTag))
        assertNull(BufferedAudioStream.open(key, body.copyOf().also { it[0] = 0x90.toByte() }))
        assertTrue(BufferedAudioStream.before(0xfffffff0L, 16L))
        assertFalse(BufferedAudioStream.before(16L, 0xfffffff0L))
    }
}
