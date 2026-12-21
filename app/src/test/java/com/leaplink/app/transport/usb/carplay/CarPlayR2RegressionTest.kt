package com.leaplink.app.transport.usb.carplay

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.leaplink.app.audio.AudioPlayer
import com.leaplink.app.session.ProjectionArbiter
import com.leaplink.app.transport.AudioPurpose
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayConfig
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayContact
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayCrypto
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayDisplayConfig
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayMediaSession
import com.leaplink.app.transport.usb.carplay.airplay.AudioCodecKind
import com.leaplink.app.transport.usb.carplay.airplay.AudioFormat
import com.leaplink.app.transport.usb.carplay.airplay.AudioStreamId
import com.leaplink.app.transport.usb.carplay.airplay.BplistCodec
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayMediaOwnership
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayMediaSink
import com.leaplink.app.transport.usb.carplay.airplay.ControlCipher
import com.leaplink.app.transport.usb.carplay.airplay.RtspMessage
import com.leaplink.app.transport.usb.carplay.airplay.VideoCodec
import com.leaplink.app.video.VideoDecoder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * As 14 reproduções da revisão R2 do Codex, **invertidas**: cada teste dele provava
 * a presença de um defeito; cada teste aqui prova que ele foi corrigido. Os nomes
 * citam o achado (`r2xx`).
 */
class CarPlayR2RegressionTest {

    @After fun resetArbiter() = ProjectionArbiter.reset()

    private fun config() = AirPlayConfig(
        "Review", "02:00:00:00:00:02", "02:00:00:00:00:03", "366.0", AirPlayDisplayConfig(800, 480),
    )

    private fun request(method: String, body: Map<String, Any?>) =
        RtspMessage.Request(method, "/stream", "RTSP/1.0", emptyMap(), BplistCodec.encode(body))

    private fun setup(media: AirPlayMediaSession, body: Map<String, Any?>) =
        BplistCodec.decode(media.handle(request("SETUP", body)).body) as Map<*, *>

    private fun controller(): CarPlayController {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every { context.getSystemService(Context.USB_SERVICE) } returns mockk<UsbManager>(relaxed = true)
        return CarPlayController(context, { null }, { null }, { false }, { Triple(800, 480, 160) }, onDiagnostic = {})
    }

    private fun setField(target: Any, name: String, value: Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun videoRecord() = byteArrayOf(1, 0x64, 0, 0x1f, 0xff.toByte(), 0xe1.toByte(), 0, 4, 0x67, 0x64, 0, 0x1f, 0)

    /** R2-01: o coordenador publica fora do monitor; o ciclo com o do controlador não existe mais. */
    @Test fun r201ControllerAndCoordinatorNoLongerDeadlock() {
        val controller = controller()
        val controllerLock = controller.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(controller)
        val held = CountDownLatch(1)
        val callbackEntered = CountDownLatch(1)
        val onState = controller.javaClass
            .getDeclaredMethod("onState", CarPlaySessionState::class.java).apply { isAccessible = true }
        val stack = object : CarPlayWiredStack {
            override fun hasVpnConsent() = true
            override fun isAndroidAutoActive() = false
            override fun bringUp(
                isCancelled: () -> Boolean,
                onStage: (CarPlayHandshake.Stage, String?) -> Unit,
            ): CarPlayWiredStack.Session = error("worker must not execute")
        }
        val coordinator = CarPlaySessionCoordinator(
            stack,
            onState = { next -> callbackEntered.countDown(); onState.invoke(controller, next) },
            executor = Executor {},
            onDiagnostic = {},
        )
        setField(controller, "coordinator", coordinator)
        val poll = thread(isDaemon = true, name = "r2-controller-poll") {
            synchronized(controllerLock!!) {
                held.countDown()
                callbackEntered.await(2, TimeUnit.SECONDS)
                controller.isRunning
            }
        }
        assertTrue(held.await(2, TimeUnit.SECONDS))
        val publish = thread(isDaemon = true, name = "r2-coordinator-publish") { coordinator.start() }
        poll.join(3_000)
        publish.join(3_000)
        assertFalse("a varredura ficou presa", poll.isAlive)
        assertFalse("a publicação ficou presa", publish.isAlive)
    }

    /** R2-02: a parada tem conclusão observável. */
    @Test fun r202StopHasAnObservableCompletion() {
        val closed = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val stack = object : CarPlayWiredStack {
            override fun hasVpnConsent() = true
            override fun isAndroidAutoActive() = false
            override fun bringUp(
                isCancelled: () -> Boolean,
                onStage: (CarPlayHandshake.Stage, String?) -> Unit,
            ): CarPlayWiredStack.Session = object : CarPlayWiredStack.Session {
                override fun attachAirPlay(linkLocal: String) = 7000
                override fun runControl(
                    linkLocal: String,
                    airPlayPort: Int,
                    onStage: (CarPlayHandshake.Stage, String?) -> Unit,
                    onMedia: (CarPlayMediaProgress) -> Unit,
                ) {
                    onStage(CarPlayHandshake.Stage.CARPLAY_START_SENT, null)
                    gate.await(3, TimeUnit.SECONDS)
                }
                override fun close() {
                    gate.countDown()
                    Thread.sleep(200) // desmonte que leva tempo
                    closed.countDown()
                }
            }
        }
        val finished = CountDownLatch(1)
        val coordinator = CarPlaySessionCoordinator(
            stack,
            onDiagnostic = {},
            onFinished = { finished.countDown() },
        )
        assertTrue(coordinator.start())
        Thread.sleep(100)
        coordinator.stop()
        assertTrue("awaitStopped tem de esperar o desmonte", coordinator.awaitStopped(3_000))
        assertEquals(0, closed.count)
        assertTrue(finished.await(1, TimeUnit.SECONDS))
        assertFalse(coordinator.isRunning)
    }

    /** R2-03: o modo noturno não escreve no socket na thread que o pediu. */
    @Test fun r203NightModeNeverWritesOnTheCallingThread() {
        val media = AirPlayMediaSession(config(), ByteArray(32), null, object : CarPlayMediaSink {})
        val writer = java.util.concurrent.atomic.AtomicReference<Thread?>()
        val written = CountDownLatch(1)
        val output = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                writer.set(Thread.currentThread())
                super.write(b, off, len)
                written.countDown()
            }
        }
        val socket = object : Socket() { override fun getOutputStream() = output }
        setField(media, "eventSocket", socket)
        setField(media, "eventCipher", ControlCipher(ByteArray(32), ByteArray(32)))
        val stack = mockk<CarPlayUsbWiredStack>()
        every { stack.liveSession() } returns object : CarPlayWiredStack.Session {
            override fun attachAirPlay(linkLocal: String) = 7000
            override fun runControl(
                linkLocal: String,
                airPlayPort: Int,
                onStage: (CarPlayHandshake.Stage, String?) -> Unit,
                onMedia: (CarPlayMediaProgress) -> Unit,
            ) {}
            override fun setNightMode(night: Boolean) { media.setNightMode(night) }
            override fun close() {}
        }
        val controller = controller()
        setField(controller, "stack", stack)
        controller.setNightMode(true)
        assertTrue(written.await(2, TimeUnit.SECONDS))
        assertNotSame(Thread.currentThread(), writer.get())
        media.close()
    }

    /** R2-04: a troca de dona avisa o sink do fim do áudio da antiga. */
    @Test fun r204OwnershipHandoffStopsThePreviousAudioInTheSink() {
        val shared = ByteArray(32) { it.toByte() }
        val owner = CarPlayMediaOwnership()
        val started = CountDownLatch(1)
        val stopped = Collections.synchronizedList(mutableListOf<AudioStreamId>())
        val sink = object : CarPlayMediaSink {
            override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) { started.countDown() }
            override fun onAudioStopped(id: AudioStreamId) { stopped.add(id) }
        }
        val old = AirPlayMediaSession(config(), shared, null, sink, ownership = owner)
        val replacement = AirPlayMediaSession(config(), shared, null, sink, ownership = owner)
        try {
            val result = setup(old, mapOf("streams" to listOf(
                // Música em LPCM no 100, como o iPhone escolhe no cabo com o anúncio do DiPlay.
                mapOf("type" to 100L, "audioType" to "media", "audioFormat" to 0x8000L, "streamConnectionID" to 7L),
            )))
            val port = (((result["streams"] as List<*>).single() as Map<*, *>)["dataPort"] as Number).toInt()
            val key = AirPlayCrypto.hkdfSha512(shared, "DataStream-Salt7".toByteArray(),
                "DataStream-Output-Encryption-Key".toByteArray(), 32)
            val header = ByteArray(12).also { it[0] = 0x80.toByte() }
            val nonce = AirPlayCrypto.nonce64(3)
            val sealed = AirPlayCrypto.chachaSeal(key, nonce, byteArrayOf(1, 2, 3, 4), header.copyOfRange(4, 12))
            val wire = header + sealed + nonce.copyOfRange(4, 12)
            DatagramSocket().use { it.send(DatagramPacket(wire, wire.size, InetAddress.getByName("127.0.0.1"), port)) }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            setup(replacement, mapOf("timingPort" to 0L))
            assertTrue(old.isClosed)
            assertTrue(replacement.isOwner)
            assertEquals(listOf(AudioStreamId(100, "media")), stopped.toList())
        } finally {
            old.close()
            replacement.close()
        }
    }

    /** R2-05: outro fluxo no mesmo propósito, mesmo com taxa e canais iguais, esvazia o anterior. */
    @Test fun r205SameRateCodecSwitchFlushesTheOldAudio() {
        val audio = mockk<AudioPlayer>(relaxed = true)
        CarPlayMediaBridge(mockk(relaxed = true), audio, 800, 480, threaded = false).use { bridge ->
            bridge.onAudioStarted(AudioStreamId(102, "media"), AudioFormat(AudioCodecKind.AAC_LC, 48000, 2, 102), 0)
            bridge.onAudioStarted(AudioStreamId(100, "media"), AudioFormat(AudioCodecKind.LPCM, 48000, 2, 100), 0)
            verify(exactly = 1) { audio.stopPurpose(AudioPurpose.MEDIA) }
            verify(exactly = 2) { audio.startPurpose(AudioPurpose.MEDIA, 48000, 2) }
        }
    }

    /** R2-06: falha persistente do decoder vira falha terminal avisada; o worker não morre calado. */
    @Test fun r206PersistentDecoderFailureIsReportedAndStopsVideo() {
        val decoder = mockk<VideoDecoder>(relaxed = true)
        every { decoder.needsKeyframe } returns MutableStateFlow(false)
        every { decoder.onFrame(any()) } throws IllegalStateException("decoder failure")
        val fatal = CountDownLatch(1)
        CarPlayMediaBridge(decoder, mockk(relaxed = true), 800, 480, onFatalVideoError = { fatal.countDown() }).use { bridge ->
            bridge.onVideoConfig(videoRecord())
            assertTrue("a falha terminal não foi avisada", fatal.await(3, TimeUnit.SECONDS))
            assertFalse(bridge.javaClass.getDeclaredField("videoActive").apply { isAccessible = true }.getBoolean(bridge))
            assertTrue("o dono do decoder segue vivo até o close", bridge.videoWorkerAlive)
        }
    }

    /** R2-06: uma falha isolada recupera — a configuração é reaplicada e a vida segue. */
    @Test fun r206ASingleDecoderFailureRecovers() {
        val decoder = mockk<VideoDecoder>(relaxed = true)
        every { decoder.needsKeyframe } returns MutableStateFlow(false)
        var calls = 0
        every { decoder.onFrame(any()) } answers { if (calls++ == 0) throw IllegalStateException("once") }
        var fatal = false
        CarPlayMediaBridge(decoder, mockk(relaxed = true), 800, 480, threaded = false, onFatalVideoError = { fatal = true })
            .use { bridge ->
                bridge.onVideoConfig(videoRecord())
                bridge.pumpVideo()
                assertFalse(fatal)
                verify(exactly = 2) { decoder.onFrame(any()) } // a configuração, de novo
            }
    }

    /** R2-07: a pausa espera a entrega em curso — um só dono do decoder. */
    @Test fun r207PauseWaitsForTheSlowInputInFlight() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val paused = CountDownLatch(1)
        val decoder = mockk<VideoDecoder>(relaxed = true)
        every { decoder.needsKeyframe } returns MutableStateFlow(false)
        every { decoder.onFrame(any()) } answers {
            entered.countDown()
            while (true) {
                try { release.await(); break } catch (_: InterruptedException) {}
            }
            finished.countDown()
        }
        val pausedWhileBusy = java.util.concurrent.atomic.AtomicBoolean(false)
        every { decoder.pause() } answers { pausedWhileBusy.set(finished.count > 0); paused.countDown() }
        val bridge = CarPlayMediaBridge(decoder, mockk(relaxed = true), 800, 480)
        try {
            bridge.onVideoConfig(videoRecord())
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            bridge.onVideoStopped()
            release.countDown()
            assertTrue(paused.await(2, TimeUnit.SECONDS))
            assertFalse("pausou com uma entrega ainda em curso", pausedWhileBusy.get())
        } finally {
            release.countDown()
            bridge.close()
        }
    }

    /** R2-08: cancelada durante a carência, a montagem não abre o diálogo de permissão. */
    @Test fun r208CanceledPermissionGraceNeverRequestsTheUsbDialog() {
        val manager = mockk<UsbManager>()
        val device = mockk<UsbDevice>()
        val host = mockk<IphoneUsbHost>(relaxed = true)
        every { manager.hasPermission(device) } returns false
        var checks = 0
        val bringUp = IphoneCarPlayBringUp(manager, host, 1500, { ++checks > 1 }, {})
        assertFalse(bringUp.ensurePermission(device))
        verify(exactly = 0) { host.requestPermission(device) }
    }

    /** R2-09: o SETUP recusa um formato conhecido que o /info não anunciou naquela rota. */
    @Test fun r209SetupRejectsAKnownFormatTheRouteDidNotAdvertise() {
        AirPlayMediaSession(config(), ByteArray(32), null, object : CarPlayMediaSink {}).use { media ->
            val result = setup(media, mapOf("streams" to listOf(
                mapOf("type" to 102L, "audioType" to "media", "audioFormat" to 0x4L, "streamConnectionID" to 7L),
            )))
            assertEquals(0, (result["streams"] as List<*>).size)
        }
    }

    /** R2-10: o fechamento espera o DOWN em curso e manda a soltura por último. */
    @Test fun r210CloseSendsTheReleaseAfterTheInFlightDown() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sent = Collections.synchronizedList(mutableListOf<List<AirPlayContact>>())
        val forwarder = CarPlayTouchForwarder(sendTouch = { contacts ->
            if (contacts.any { it.down }) {
                entered.countDown()
                while (true) {
                    try { release.await(); break } catch (_: InterruptedException) {}
                }
            }
            sent.add(contacts)
            true
        })
        forwarder.enqueue(listOf(AirPlayContact(0, 0.5, 0.5, true)), false)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val closer = thread { forwarder.close() }
        Thread.sleep(50)
        release.countDown()
        closer.join(2_000)
        assertEquals(2, sent.size)
        assertTrue(sent[0].single().down)
        assertFalse("o último relatório tem de ser a soltura", sent.last().single().down)
    }

    /** R2-11: a fila de toque tem teto rígido e, saturada, preserva a soltura. */
    @Test fun r211TouchQueueHasAHardCapAndKeepsReleases() {
        val sent = mutableListOf<List<AirPlayContact>>()
        CarPlayTouchForwarder({ sent += it; true }, threaded = false).use { forwarder ->
            forwarder.enqueue(listOf(AirPlayContact(1, 0.1, 0.1, true)), false) // dedo 1 desce
            forwarder.flush() // ... e o iPhone o vê pressionado
            repeat(100) { forwarder.enqueue(listOf(AirPlayContact(0, 0.5, 0.5, it % 2 == 0)), false) }
            assertTrue(forwarder.pendingCount <= CarPlayTouchForwarder.MAX_PENDING)
            forwarder.flush()
            // O dedo 1 sumiu no colapso: o iPhone recebe a soltura dele.
            assertTrue(sent.flatten().any { it.id == 1 && !it.down })
        }
    }

    /** R2-11: configurações de vídeo são substituíveis — só a mais nova fica. */
    @Test fun r211VideoConfigurationsDoNotAccumulate() {
        val queue = CarPlayVideoQueue(maxFrames = 2, maxBytes = 8)
        repeat(100) { queue.offerConfig(ByteArray(16), VideoCodec.H264) }
        var configs = 0
        while (queue.take(0) != null) configs++
        assertEquals(1, configs)
        queue.close()
    }

    /** R2-12: referências repetidas ao mesmo blob não multiplicam a memória sem teto. */
    @Test fun r212RepeatedPlistReferencesHitTheDecodedBytesBudget() {
        val count = 128
        val size = 64 * 1024 // 128 × 64 KiB = 8 MiB decodificados de um arquivo de ~64 KiB
        val objects = ByteArrayOutputStream()
        objects.write("bplist00".toByteArray())
        objects.write(byteArrayOf(0xaf.toByte(), 0x10, count.toByte()))
        repeat(count) { objects.write(1) }
        val dataOffset = objects.size()
        objects.write(byteArrayOf(0x4f, 0x12))
        objects.write(java.nio.ByteBuffer.allocate(4).putInt(size).array())
        objects.write(ByteArray(size))
        val tableOffset = objects.size()
        objects.write(java.nio.ByteBuffer.allocate(8).putInt(8).putInt(dataOffset).array())
        val trailer = ByteArray(32)
        trailer[6] = 4; trailer[7] = 1; trailer[15] = 2
        java.nio.ByteBuffer.wrap(trailer).putLong(24, tableOffset.toLong())
        objects.write(trailer)
        assertThrows(IllegalArgumentException::class.java) { BplistCodec.decode(objects.toByteArray()) }
    }

    /** R2-14: a reserva de protocolo é atômica e exclusiva. */
    @Test fun r214ProjectionReservationIsExclusive() {
        val carPlay = ProjectionArbiter.tryAcquire(ProjectionArbiter.Owner.CARPLAY)
        assertNotNull(carPlay)
        assertNull("o AA não abre com o CarPlay montando", ProjectionArbiter.tryAcquire(ProjectionArbiter.Owner.ANDROID_AUTO))
        ProjectionArbiter.release(carPlay!!)
        val aa = ProjectionArbiter.tryAcquire(ProjectionArbiter.Owner.ANDROID_AUTO)
        assertNotNull(aa)
        assertNull(ProjectionArbiter.tryAcquire(ProjectionArbiter.Owner.CARPLAY))
        // Soltar com um token velho não solta a reserva de outro.
        ProjectionArbiter.release(carPlay)
        assertTrue(ProjectionArbiter.isHeldBy(ProjectionArbiter.Owner.ANDROID_AUTO))
        ProjectionArbiter.release(aa!!)
        // O AA sem fio (fora do árbitro) também bloqueia o CarPlay.
        assertNull(ProjectionArbiter.tryAcquire(ProjectionArbiter.Owner.CARPLAY, othersActive = { true }))
    }
}
