package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A metade de mídia, exercitada pelo fio de verdade em loopback: a `SETUP` de
 * sessão, a `SETUP` de fluxos, e um quadro de vídeo cifrado entrando pela porta que
 * a própria sessão escolheu. É o caminho até o primeiro quadro, sem iPhone.
 */
class AirPlayMediaSessionTest {
    private val config = AirPlayConfig(
        "LeapLink", "02:00:00:00:00:02", "02:00:00:00:00:03", "366.0",
        AirPlayDisplayConfig(2560, 1440),
    )
    private val shared = ByteArray(32) { (it * 7 + 1).toByte() }
    private val connectionId = 0xfedcba9876543210uL.toLong() // negativo como Long: id sem sinal

    private class RecordingSink : CarPlayMediaSink {
        val frames = Collections.synchronizedList(mutableListOf<ByteArray>())
        val configs = Collections.synchronizedList(mutableListOf<ByteArray>())
        val audio = Collections.synchronizedList(mutableListOf<Triple<Int, String, Int>>())
        val stops = Collections.synchronizedList(mutableListOf<String>())
        var codec: VideoCodec? = null
        val frameLatch = CountDownLatch(1)
        val configLatch = CountDownLatch(1)

        override fun onVideoCodec(codec: VideoCodec) { this.codec = codec }
        override fun onVideoConfig(codecData: ByteArray) {
            configs += codecData
            configLatch.countDown()
        }
        override fun onVideoFrame(annexB: ByteArray, senderNanos: Long, arrivalNanos: Long) {
            frames += annexB
            frameLatch.countDown()
        }
        val audioLatch = CountDownLatch(1)
        val packetLatch = CountDownLatch(1)
        val microphoneLatch = CountDownLatch(1)
        val microphones = Collections.synchronizedList(mutableListOf<MicrophoneConfig>())
        val packets = Collections.synchronizedList(mutableListOf<ByteArray>())

        override fun onVideoStopped() { stops += "video" }
        override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
            audio += Triple(id.type, id.audioType, format.sampleRate)
            audioLatch.countDown()
        }
        override fun onAudioPacket(id: AudioStreamId, format: AudioFormat, payload: ByteArray, sample: Int) {
            packets += payload
            packetLatch.countDown()
        }
        override fun onAudioStopped(id: AudioStreamId) { stops += "audio/${id.type}/${id.audioType}" }
        override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
            microphones += config; microphoneLatch.countDown()
        }
    }

    private class RecordingEvents : CarPlayMediaEvents {
        val owners = java.util.concurrent.atomic.AtomicInteger()
        val audioOpened = java.util.concurrent.atomic.AtomicInteger()
        val audioFirst = java.util.concurrent.atomic.AtomicInteger()
        override fun onMediaOwnershipAcquired(session: AirPlayMediaSession) { owners.incrementAndGet() }
        override fun onAudioStreamOpened(session: AirPlayMediaSession, id: AudioStreamId) { audioOpened.incrementAndGet() }
        override fun onAudioFirstPacket(session: AirPlayMediaSession, id: AudioStreamId) { audioFirst.incrementAndGet() }
        val closed = Collections.synchronizedList(mutableListOf<Pair<Throwable?, Boolean>>())
        val closedLatch = CountDownLatch(1)
        var records = 0
        override fun onRecord(session: AirPlayMediaSession) { records++ }
        override fun onClosed(session: AirPlayMediaSession, cause: Throwable?, wasOwner: Boolean) {
            closed += cause to wasOwner
            closedLatch.countDown()
        }
    }

    private fun session(
        sink: CarPlayMediaSink,
        diagnostics: MutableList<String> = Collections.synchronizedList(mutableListOf()),
        events: CarPlayMediaEvents = object : CarPlayMediaEvents {},
        ownership: CarPlayMediaOwnership = CarPlayMediaOwnership(),
        config: AirPlayConfig = this.config,
    ) = AirPlayMediaSession(config, shared, InetAddress.getByName("127.0.0.1"), sink, diagnostics::add, events, ownership)

    private fun setup(session: AirPlayMediaSession, body: Map<String, Any?>): Map<*, *> {
        val response = session.handle(
            RtspMessage.Request("SETUP", "rtsp://leaplink/stream", "RTSP/1.0", emptyMap(), BplistCodec.encode(body)),
        )
        assertNull("SETUP deveria responder 200", response.status)
        return BplistCodec.decode(response.body) as Map<*, *>
    }

    @Test fun failedAudioConsumerRetiresOnlyItsStreamAndPreservesControl() {
        val events = RecordingEvents()
        val audioStopped = CountDownLatch(1)
        val sink = object : CarPlayMediaSink {
            override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
                error("AudioTrack refused")
            }
            override fun onAudioStopped(id: AudioStreamId) { audioStopped.countDown() }
        }
        session(sink, events = events).use { media ->
            val reply = setup(media, mapOf("streams" to listOf(mapOf("type" to 100L,
                "audioType" to "media", "audioFormat" to 0x8000L, "streamConnectionID" to connectionId))))
            val port = ((reply["streams"] as List<*>).single() as Map<*, *>)["dataPort"] as Number
            val key = AirPlayCrypto.hkdfSha512(shared,
                "DataStream-Salt${connectionId.toULong()}".toByteArray(), "DataStream-Output-Encryption-Key".toByteArray(), 32)
            val packet = MicrophonePacketizer.sealPacket(key, 100, MicrophoneCounters(), byteArrayOf(1, 2, 3, 4), 1)
            java.net.DatagramSocket().use { udp ->
                udp.send(java.net.DatagramPacket(packet, packet.size, InetAddress.getByName("127.0.0.1"), port.toInt()))
            }
            assertTrue(audioStopped.await(3, TimeUnit.SECONDS))
            assertFalse(media.isClosed)
            assertTrue(media.isOwner)
            assertTrue(events.closed.isEmpty())
            assertNull(media.handle(request("POST", "/feedback")).status)
        }
    }

    @Test fun firstSetupNegotiatesTimingEventAndFeatures() {
        val sink = RecordingSink()
        val logs = mutableListOf<String>()
        session(sink, logs).use { media ->
            val answer = setup(media, linkedMapOf("timingPort" to 0L, "features" to listOf("iAPChannel", "altScreen")))
            assertTrue((answer["timingPort"] as Number).toInt() > 0)
            assertTrue((answer["eventPort"] as Number).toInt() > 0)
            assertNull(answer["keepAlivePort"])
            // Como o setupEnabledFeatures do DiPlay: iAPChannel sempre, inclusive no cabo.
            assertEquals(listOf("iAPChannel", "viewAreas"), answer["enabledFeatures"])
            assertTrue(logs.any { it.contains("features ignored=[altScreen]") })
        }
    }

    /**
     * O fluxo 130 do iAP, como o DiPlay o aceita no cabo: chave pelo `seed`, `streamID`
     * 1, e um pacote `comm` cifrado chegando pela porta que a sessão abriu.
     */
    @Test fun iapDataStreamIsAcceptedAndConsumedLikeDiPlay() {
        val logs = Collections.synchronizedList(mutableListOf<String>())
        session(RecordingSink(), logs).use { media ->
            setup(media, linkedMapOf("timingPort" to 0L))
            // 64 bits sem sinal, acima do Long: o plist o leva como inteiro de 16 bytes.
            val seed = java.math.BigInteger("9223372036854775809")
            val answer = setup(media, linkedMapOf("streams" to listOf(linkedMapOf(
                "type" to 130L,
                "clientTypeUUID" to "e9459fd0-bcad-4c45-820f-1e72447ef2f2",
                "seed" to seed,
                "streamConnectionID" to 77L,
            ))))
            val stream = (answer["streams"] as List<*>).single() as Map<*, *>
            assertEquals(130L, (stream["type"] as Number).toLong())
            assertEquals(1L, (stream["streamID"] as Number).toLong())
            assertEquals(77L, (stream["streamConnectionID"] as Number).toLong())
            val port = (stream["dataPort"] as Number).toInt()
            assertTrue(port > 0)

            val key = AirPlayCrypto.hkdfSha512(
                shared,
                "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII),
                "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII),
                32,
            )
            val body = byteArrayOf(0x40, 0x40, 0x00, 0x06, 0x1d, 0x00)
            val pkg = java.nio.ByteBuffer.allocate(32 + body.size)
                .putInt(32 + body.size).put(ByteArray(12)).putInt(0x636f6d6d).put(ByteArray(12)).put(body).array()
            val header = byteArrayOf((pkg.size and 0xff).toByte(), (pkg.size ushr 8).toByte())
            val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(0), pkg, header)
            Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
                socket.getOutputStream().apply { write(header + sealed); flush() }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (synchronized(logs) { logs.none { it.contains("iAP tunnel packages=1") } } && System.nanoTime() < deadline) Thread.sleep(20)
            }
            val snapshot = synchronized(logs) { logs.toList() }
            assertTrue(snapshot.toString(), snapshot.any { it.contains("airplay iAP tunnel packages=1 last=6B") })
        }
    }

    @Test fun dataStreamOfAnotherClientTypeIsDeclined() {
        val logs = Collections.synchronizedList(mutableListOf<String>())
        session(RecordingSink(), logs).use { media ->
            setup(media, linkedMapOf("timingPort" to 0L))
            val answer = setup(media, linkedMapOf("streams" to listOf(linkedMapOf(
                "type" to 130L, "clientTypeUUID" to "00000000-0000-0000-0000-000000000000", "seed" to 1L,
            ))))
            assertTrue((answer["streams"] as List<*>).isEmpty())
            assertTrue(logs.any { it.contains("data stream declined") })
        }
    }

    @Test fun keepAliveIsOnlyOpenedWhenThePhoneAsks() {
        session(RecordingSink()).use { media ->
            val answer = setup(media, linkedMapOf("timingPort" to 0L, "keepAliveLowPower" to true))
            assertTrue((answer["keepAlivePort"] as Number).toInt() > 0)
        }
    }

    @Test fun screenAndAudioStreamsGetPortsAndTheRestIsDeclined() {
        session(RecordingSink()).use { media ->
            val answer = setup(
                media,
                linkedMapOf(
                    "streams" to listOf(
                        linkedMapOf("type" to 110L, "streamConnectionID" to connectionId),
                        linkedMapOf(
                            "type" to 100L, "streamConnectionID" to connectionId,
                            "audioType" to "media", "audioFormat" to 0x8000L,
                        ),
                        linkedMapOf("type" to 111L, "streamConnectionID" to connectionId),
                        linkedMapOf("type" to 130L, "streamConnectionID" to connectionId),
                    ),
                ),
            )
            val streams = answer["streams"] as List<*>
            assertEquals(2, streams.size)
            val screen = streams[0] as Map<*, *>
            assertEquals(110L, (screen["type"] as Number).toLong())
            assertTrue((screen["dataPort"] as Number).toInt() > 0)
            val audio = streams[1] as Map<*, *>
            assertTrue((audio["dataPort"] as Number).toInt() > 0)
            assertTrue((audio["controlPort"] as Number).toInt() > 0)
            // O id volta sem sinal: um negativo viraria outro número no plist.
            assertEquals("18364758544493064720", unsignedPlistDecimal(audio["streamConnectionID"]))
        }
    }

    @Test fun aStreamWithoutConnectionIdIsDeclinedInsteadOfOpenedWithoutAKey() {
        val logs = mutableListOf<String>()
        session(RecordingSink(), logs).use { media ->
            val answer = setup(media, linkedMapOf("streams" to listOf(linkedMapOf("type" to 110L))))
            assertEquals(0, (answer["streams"] as List<*>).size)
            assertTrue(logs.any { it.contains("screen declined") })
        }
    }

    /** O caminho inteiro do vídeo: porta negociada, quadro cifrado, Annex B no sink. */
    @Test fun anEncryptedScreenFrameReachesTheSinkAsAnnexB() {
        val sink = RecordingSink()
        session(sink).use { media ->
            val answer = setup(
                media,
                linkedMapOf("streams" to listOf(linkedMapOf("type" to 110L, "streamConnectionID" to 7L))),
            )
            val port = ((answer["streams"] as List<*>)[0] as Map<*, *>)["dataPort"] as Number
            val key = AirPlayCrypto.hkdfSha512(
                shared,
                "DataStream-Salt7".toByteArray(Charsets.US_ASCII),
                "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII),
                32,
            )
            Socket(InetAddress.getByName("127.0.0.1"), port.toInt()).use { socket ->
                val output = socket.getOutputStream()

                // VideoConfig em texto claro, com o fourcc avcC que o detector procura.
                val record = byteArrayOf(1, 0x64, 0, 0x1f, 0xff.toByte(), 0xe1.toByte(), 0, 4, 0x67, 0x64, 0, 0x1f, 0)
                val configBody = ByteArray(8) + "avcC".toByteArray(Charsets.US_ASCII) + record
                output.write(header(configBody.size, opcode = 1) + configBody)
                output.flush()
                assertTrue("config não chegou", sink.configLatch.await(3, TimeUnit.SECONDS))
                assertEquals(VideoCodec.H264, sink.codec)
                assertArrayEquals(record, sink.configs.single())

                // Um quadro: NAL com prefixo de tamanho, selado com a chave do fluxo.
                val nal = byteArrayOf(0x65, 0x11, 0x22, 0x33)
                val plain = byteArrayOf(0, 0, 0, nal.size.toByte()) + nal
                // O cabeçalho é o AAD: ele tem de estar completo — tamanho incluído —
                // antes de selar, senão a tag não fecha do outro lado.
                val frameHeader = header(plain.size + POLY1305_TAG_BYTES, opcode = 0)
                val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(0), plain, frameHeader)
                assertEquals(plain.size + POLY1305_TAG_BYTES, sealed.size)
                output.write(frameHeader + sealed)
                output.flush()
                assertTrue("quadro não chegou", sink.frameLatch.await(3, TimeUnit.SECONDS))
                assertArrayEquals(byteArrayOf(0, 0, 0, 1) + nal, sink.frames.single())
            }
        }
    }

    @Test fun teardownClosesOnlyWhatItNamesAndEverythingWhenItNamesNothing() {
        val sink = RecordingSink()
        session(sink).use { media ->
            setup(
                media,
                linkedMapOf(
                    "streams" to listOf(
                        linkedMapOf("type" to 110L, "streamConnectionID" to 7L),
                        linkedMapOf(
                            "type" to 100L, "streamConnectionID" to 8L,
                            "audioType" to "media", "audioFormat" to 0x8000L,
                        ),
                    ),
                ),
            )
            val named = media.handle(teardown(linkedMapOf("streams" to listOf(linkedMapOf("type" to 110L)))))
            assertNull(named.status)
            assertEquals(listOf("video"), sink.stops.toList())

            val all = media.handle(teardown(emptyMap()))
            assertNull(all.status)
            assertTrue(sink.stops.any { it.startsWith("audio/100/media") })
        }
    }

    @Test fun aClosedSessionStopsAnsweringMediaRequests() {
        val media = session(RecordingSink())
        media.close()
        assertEquals(503, media.handle(teardown(emptyMap())).status)
    }

    @Test fun commandAndFeedbackAnswer200WithoutMedia() {
        session(RecordingSink()).use { media ->
            assertNull(media.handle(request("POST", "/feedback")).status)
            assertNull(media.handle(request("POST", "/command")).status)
            assertNull(media.handle(request("GET_PARAMETER", "/stream")).status)
        }
    }

    @Test fun sendCommandWithoutAnEventChannelFailsInsteadOfThrowing() {
        session(RecordingSink()).use { media ->
            assertFalse(media.requestKeyFrame())
        }
    }

    /** Só o perfil opcional sem perda deixa o Opus de fora — e então não ganha porta. */
    @Test fun opusIsDeclinedByTheLosslessProfile() {
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val lossless = config.copy(audioProfile = AirPlayAudioProfile.WIRED_LOSSLESS)
        session(RecordingSink(), logs, config = lossless).use { media ->
            val answer = setup(media, streamsSetup(audioStream(9L, "telephony", 0x40000000L)))
            assertEquals(0, (answer["streams"] as List<*>).size)
            assertTrue(logs.any { it.contains("Opus não anunciado") })
        }
    }

    /** O padrão (o anúncio do DiPlay) aceita Opus na voz, no cabo também. */
    @Test fun theDefaultProfileAcceptsOpusForVoice() {
        session(RecordingSink()).use { media ->
            val answer = setup(media, streamsSetup(audioStream(9L, "telephony", 0x40000000L)))
            assertEquals(1, (answer["streams"] as List<*>).size)
        }
    }

    /** Formato desconhecido não vira "PCM 44,1 kHz" de mentira: é recusado. */
    @Test fun anUnknownAudioFormatIsDeclinedInsteadOfGuessed() {
        val logs = Collections.synchronizedList(mutableListOf<String>())
        session(RecordingSink(), logs).use { media ->
            val answer = setup(media, streamsSetup(audioStream(9L, "media", 0x1000000L)))
            assertEquals(0, (answer["streams"] as List<*>).size)
            assertTrue(logs.any { it.contains("formato desconhecido") })
        }
    }

    /** O cabo anuncia LPCM 48 kHz estéreo no 102, além do AAC — e o aceita quando escolhido. */
    @Test fun losslessPcmIsAcceptedOnTheMainHighStreamByTheLosslessProfile() {
        session(RecordingSink(), config = config.copy(audioProfile = AirPlayAudioProfile.WIRED_LOSSLESS)).use { media ->
            val answer = setup(media, streamsSetup(audioStream(9L, "media", 0x8000L, type = 102L)))
            assertEquals(1, (answer["streams"] as List<*>).size)
        }
    }

    /**
     * F06: com áudio tocando, o `/feedback` devolve por fluxo a taxa, o id, o tempo NTP
     * e o `sampleTime` — não 200 vazio. Prova pelo fio: um pacote RTP cifrado de
     * verdade entra pela porta negociada.
     */
    @Test fun voiceSetupDerivesTheInputKeyAndStartsMicOnlyWhenDownlinkBegins() {
        val sink = RecordingSink()
        session(sink, config = config.copy(microphone = true, microphoneOpus = false)).use { media ->
            val stream = audioStream(42L, "telephony", 0x10L).toMutableMap()
            stream["dataPort"] = 59000L
            stream["framesPerPacket"] = 320L
            val answer = setup(media, streamsSetup(stream))
            val port = (((answer["streams"] as List<*>).single() as Map<*, *>)["dataPort"] as Number).toInt()
            assertTrue(sink.microphones.isEmpty())
            fun key(label: String) = AirPlayCrypto.hkdfSha512(shared, "DataStream-Salt42".toByteArray(Charsets.US_ASCII),
                label.toByteArray(Charsets.US_ASCII), 32)
            val wire = MicrophonePacketizer.sealPacket(key("DataStream-Output-Encryption-Key"), 100,
                MicrophoneCounters(), byteArrayOf(1, 2, 3, 4), 320)
            java.net.DatagramSocket().use { socket ->
                socket.send(java.net.DatagramPacket(wire, wire.size, InetAddress.getByName("127.0.0.1"), port))
            }
            assertTrue(sink.microphoneLatch.await(3, TimeUnit.SECONDS))
            val microphone = sink.microphones.single()
            assertArrayEquals(key("DataStream-Input-Encryption-Key"), microphone.key)
            assertEquals(59000, microphone.port)
            assertEquals(16000, microphone.sampleRate)
            assertEquals(20, microphone.frameMillis)
            assertEquals(AudioCodecKind.LPCM, microphone.codec)
        }
    }

    @Test fun feedbackReportsThePlayingAudioStream() {
        val sink = RecordingSink()
        val events = RecordingEvents()
        session(sink, events = events).use { media ->
            val answer = setup(media, streamsSetup(audioStream(42L, "media", 0x8000L, latencyMs = 5_000L)))
            assertEquals(1, events.owners.get())
            assertEquals(1, events.audioOpened.get())
            assertEquals(0, events.audioFirst.get())
            assertFalse("SETUP alone does not prove audio reception", media.hasReceivedAudio)
            val port = ((answer["streams"] as List<*>)[0] as Map<*, *>)["dataPort"] as Number
            val key = AirPlayCrypto.hkdfSha512(
                shared,
                "DataStream-Salt42".toByteArray(Charsets.US_ASCII),
                "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII),
                32,
            )
            val header = ByteArray(12).also {
                it[0] = 0x80.toByte()
                // timestamp RTP = 0x01020304
                it[4] = 1; it[5] = 2; it[6] = 3; it[7] = 4
            }
            val nonce = AirPlayCrypto.nonce64(3)
            val pcm = byteArrayOf(0x01, 0x02, 0x03, 0x04)
            val sealed = AirPlayCrypto.chachaSeal(key, nonce, pcm, header.copyOfRange(4, 12))
            val wire = header + sealed + nonce.copyOfRange(4, 12)
            java.net.DatagramSocket().use { udp ->
                udp.send(java.net.DatagramPacket(wire, wire.size, InetAddress.getByName("127.0.0.1"), port.toInt()))
            }
            assertTrue("áudio não começou", sink.audioLatch.await(3, TimeUnit.SECONDS))
            // O início é avisado antes da entrega do payload do mesmo pacote: espera o payload.
            assertTrue("payload não chegou", sink.packetLatch.await(3, TimeUnit.SECONDS))
            assertArrayEquals(pcm, sink.packets.single())
            assertTrue(media.hasReceivedAudio)
            assertEquals(1, events.audioFirst.get())

            val response = media.handle(request("POST", "/feedback"))
            assertNull(response.status)
            val streams = (BplistCodec.decode(response.body) as Map<*, *>)["streams"] as List<*>
            val entry = streams.single() as Map<*, *>
            assertEquals(100L, (entry["type"] as Number).toLong())
            assertEquals(48_000L, (entry["sampleRate"] as Number).toLong())
            assertEquals(42L, (entry["streamConnectionID"] as Number).toLong())
            assertNotNull(entry["timestamp"])
            assertNotNull(entry["timestampRawNs"])
            // Logo depois do primeiro pacote, ainda dentro da latência declarada: o
            // sampleTime é o próprio primeiro timestamp.
            assertEquals(0x01020304L, (entry["sampleTime"] as Number).toLong())
        }
    }

    @Test fun bluetoothOnlySessionDeclinesAudioAndNeverClaimsPacketsArrived() {
        val events = RecordingEvents()
        session(RecordingSink(), events = events, config = config.copy(disableAudioOutput = true)).use { media ->
            val reply = setup(media, streamsSetup(audioStream(42L, "media", 0x8000L)))
            assertTrue((reply["streams"] as List<*>).isEmpty())
            assertEquals(1, events.owners.get())
            assertEquals(0, events.audioOpened.get())
            assertEquals(0, events.audioFirst.get())
            assertFalse(media.hasReceivedAudio)
            assertFalse(media.requestWirelessAudioRoute()) // no authenticated event channel yet
        }
    }

    @Test fun feedbackSampleTimeSubtractsTheLatencyAndWrapsAt32Bits() {
        assertEquals(1000L + 48_000L, feedbackSampleTime(1000, 1_100_000_000L, 100, 48_000))
        assertEquals(1000L, feedbackSampleTime(1000, 50_000_000L, 100, 48_000))
        // 0xffffff00 + 48000 amostras dá a volta.
        assertEquals((0xffffff00L + 48_000L) and 0xffffffffL, feedbackSampleTime(0xffffff00.toInt(), 1_000_000_000L, 0, 48_000))
    }

    /** F08: a segunda sessão que faz SETUP toma o sink, e a primeira para de vez. */
    @Test fun theSessionThatSetsUpTakesTheSinkAndRetiresThePreviousOwner() {
        val ownership = CarPlayMediaOwnership()
        val sink = RecordingSink()
        val firstEvents = RecordingEvents()
        val first = session(sink, events = firstEvents, ownership = ownership)
        val second = session(sink, ownership = ownership)
        try {
            setup(first, streamsSetup(linkedMapOf("type" to 110L, "streamConnectionID" to 7L)))
            assertTrue(first.isOwner)

            setup(second, linkedMapOf("timingPort" to 0L))
            assertTrue(second.isOwner)
            assertFalse(first.isOwner)
            assertTrue(first.isClosed)
            assertEquals(503, first.handle(request("POST", "/feedback")).status)
            // R2-04: a aposentada avisa o sink do fim do que ela tinha aberto — a tela —
            // antes de a nova abrir qualquer fluxo; e não se diz dona ao fechar.
            assertEquals(listOf("video"), sink.stops.toList())
            assertEquals(listOf<Pair<Throwable?, Boolean>>(null to false), firstEvents.closed.toList())
        } finally {
            first.close()
            second.close()
        }
    }

    /** F03: a tela cair sem TEARDOWN encerra a sessão como perda, e a pilha fica sabendo. */
    @Test fun aScreenThatDropsWithoutTeardownClosesTheSessionAsALoss() {
        val sink = RecordingSink()
        val events = RecordingEvents()
        val media = session(sink, events = events)
        try {
            val answer = setup(media, streamsSetup(linkedMapOf("type" to 110L, "streamConnectionID" to 7L)))
            val port = ((answer["streams"] as List<*>)[0] as Map<*, *>)["dataPort"] as Number
            Socket(InetAddress.getByName("127.0.0.1"), port.toInt()).close()

            assertTrue("a sessão não fechou", events.closedLatch.await(3, TimeUnit.SECONDS))
            val (cause, wasOwner) = events.closed.single()
            assertTrue(cause is ScreenStreamLostException)
            assertTrue(wasOwner)
            assertEquals(listOf("video"), sink.stops.toList())
            assertTrue(media.isClosed)
        } finally {
            media.close()
        }
    }

    /** Fechamento ordenado (o controle fechou) não é perda. */
    @Test fun anOrderlyCloseReportsNoCause() {
        val events = RecordingEvents()
        val media = session(RecordingSink(), events = events)
        setup(media, linkedMapOf("timingPort" to 0L))
        media.close()
        assertEquals(listOf<Pair<Throwable?, Boolean>>(null to true), events.closed.toList())
    }

    /** Quem escuta o fim (o canal de controle) é avisado uma vez, e mesmo se chegar tarde. */
    @Test fun closeListenersRunOnceAndLateListenersRunImmediately() {
        val media = session(RecordingSink())
        var early = 0
        media.addCloseListener { early++ }
        media.close()
        media.close()
        assertEquals(1, early)
        var late = 0
        media.addCloseListener { late++ }
        assertEquals(1, late)
    }

    @Test fun recordIsReportedOnce() {
        val events = RecordingEvents()
        session(RecordingSink(), events = events).use { media ->
            media.handle(request("RECORD", "rtsp://leaplink/stream"))
            media.handle(request("RECORD", "rtsp://leaplink/stream"))
            assertEquals(1, events.records)
        }
    }

    private fun streamsSetup(vararg streams: Map<String, Any?>) = linkedMapOf<String, Any?>("streams" to streams.toList())

    private fun audioStream(
        connectionId: Long,
        audioType: String,
        formatBits: Long,
        type: Long = 100L,
        latencyMs: Long? = null,
    ) = linkedMapOf<String, Any?>(
        "type" to type,
        "streamConnectionID" to connectionId,
        "audioType" to audioType,
        "audioFormat" to formatBits,
    ).apply { latencyMs?.let { this["audioLatencyMs"] = it } }

    private fun request(method: String, path: String, body: ByteArray = ByteArray(0)) =
        RtspMessage.Request(method, path, "RTSP/1.0", emptyMap(), body)

    private fun teardown(body: Map<String, Any?>) =
        request("TEARDOWN", "rtsp://leaplink/stream", BplistCodec.encode(body))

    private fun header(bodySize: Int, opcode: Int): ByteArray =
        ByteArray(128).also {
            writeLength(it, bodySize)
            it[4] = opcode.toByte()
        }

    private companion object {
        const val POLY1305_TAG_BYTES = 16
    }

    private fun writeLength(header: ByteArray, size: Int) {
        header[0] = size.toByte()
        header[1] = (size ushr 8).toByte()
        header[2] = (size ushr 16).toByte()
        header[3] = (size ushr 24).toByte()
    }
}
