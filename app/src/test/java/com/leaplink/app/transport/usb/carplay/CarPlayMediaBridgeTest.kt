package com.leaplink.app.transport.usb.carplay

import android.view.Surface
import com.leaplink.app.audio.AudioFrame
import com.leaplink.app.audio.AudioPlayer
import com.leaplink.app.audio.AudioStats
import com.leaplink.app.audio.CallState
import com.leaplink.app.transport.AudioPurpose
import com.leaplink.app.transport.usb.carplay.airplay.AudioCodecKind
import com.leaplink.app.transport.usb.carplay.airplay.AudioFormat
import com.leaplink.app.transport.usb.carplay.airplay.AudioStreamId
import com.leaplink.app.transport.usb.carplay.airplay.VideoCodec
import com.leaplink.app.video.DecoderState
import com.leaplink.app.video.VideoDecoder
import com.leaplink.app.video.VideoFrame
import com.leaplink.app.video.VideoStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.*
import org.junit.Test

/**
 * A costura entre o CarPlay e o pipeline do LeapLink. O que se prova aqui é
 * tradução e política: avcC vira csd, o quadro AAC e o PCM chegam ao player no
 * formato que o Android toca, o tipo de fluxo vira propósito, um propósito tem um
 * dono só, e a recuperação de vídeo não depende de chegar quadro.
 */
class CarPlayMediaBridgeTest {

    private class FakeDecoder : VideoDecoder {
        val frames = mutableListOf<VideoFrame>()
        var paused = 0
        val needsKeyframeState = MutableStateFlow(false)
        val state = MutableStateFlow(DecoderState.IDLE)
        override val decoderState: StateFlow<DecoderState> get() = state
        override val stats: StateFlow<VideoStats> = MutableStateFlow(VideoStats())
        override val needsKeyframe: StateFlow<Boolean> get() = needsKeyframeState
        override fun attach(surface: Surface, width: Int, height: Int) = Unit
        override fun detach() = Unit
        override fun onFrame(frame: VideoFrame) { frames += frame }
        override fun requestKeyframe(): Boolean = false
        override fun pause() { paused++ }
        override fun resume() = Unit
        override fun release() = Unit
    }

    private class FakePlayer : AudioPlayer {
        val started = mutableListOf<Triple<AudioPurpose, Int, Int>>()
        val stopped = mutableListOf<AudioPurpose>()
        val frames = mutableListOf<AudioFrame>()
        var initialized = 0
        val bufferPolicies = mutableListOf<Boolean>()
        val trackTargets = mutableListOf<Int>()
        override fun setBufferedMedia(buffered: Boolean) { bufferPolicies += buffered }
        val boundedPolicies = mutableListOf<Pair<Int, Int>>()
        override fun setBoundedMedia(targetMs: Int, ceilingMs: Int) { boundedPolicies += targetMs to ceilingMs }
        override fun onWirelessCarPlayTrackChanged(targetMs: Int) { trackTargets += targetMs }
        override val stats: StateFlow<AudioStats> = MutableStateFlow(AudioStats())
        override val callState: StateFlow<CallState> = MutableStateFlow(CallState.IDLE)
        override fun initialize() { initialized++ }
        override fun release() = Unit
        override fun onAudioFrame(frame: AudioFrame) { frames += frame }
        override fun startPurpose(purpose: AudioPurpose, sampleRate: Int, channels: Int) {
            started += Triple(purpose, sampleRate, channels)
        }
        override fun stopPurpose(purpose: AudioPurpose) { stopped += purpose }
        override fun setVolume(purpose: AudioPurpose, volume: Float) = Unit
    }

    private val decoder = FakeDecoder()
    private val player = FakePlayer()
    private val logs = mutableListOf<String>()
    private var keyFrameRequests = 0
    private var now = 0L
    private val bridge = CarPlayMediaBridge(
        decoder = decoder,
        audio = player,
        widthPixels = 2560,
        heightPixels = 1440,
        onDiagnostic = { logs += it },
        requestKeyFrame = { keyFrameRequests++; true },
        nowNanos = { now },
        threaded = false,
    )

    private val record = byteArrayOf(1, 0x64, 0, 0x1f, 0xff.toByte(), 0xe1.toByte(), 0, 4, 0x67, 0x64, 0, 0x1f, 0)
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x11)
    private val slice = byteArrayOf(0, 0, 0, 1, 0x41, 0x22)

    private val media = AudioStreamId(100, "media")
    private val mainHigh = AudioStreamId(102, "media")
    private val aac = AudioFormat(AudioCodecKind.AAC_LC, 48_000, 2, 102, "media")
    private val pcm48 = AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 100, "media")

    @Test fun wiredMusicUsesTheWiredReserveWhileWirelessMusicRetainsItsAccumulator() {
        bridge.onAudioStarted(mainHigh, aac, firstSample = 0)
        // 25/10/2026: o cabo também tem reserva limitada, com alvo e acumulador próprios.
        assertEquals(listOf(com.leaplink.app.audio.WiredMusicBufferSettings.DEFAULT_TARGET_MS to
            com.leaplink.app.audio.WiredMusicBufferSettings.MAX_PENDING_MS), player.boundedPolicies)
        assertEquals(emptyList<Boolean>(), player.bufferPolicies)
        bridge.close()
        val wirelessPlayer = FakePlayer()
        val wirelessBridge = CarPlayMediaBridge(decoder, wirelessPlayer, 1920, 1080,
            threaded = false, wireless = true)
        wirelessBridge.onAudioStarted(mainHigh, aac, firstSample = 0)
        wirelessBridge.onAudioStarted(AudioStreamId(100, "telephony"),
            AudioFormat(AudioCodecKind.LPCM, 16000, 1, 100, "telephony"), firstSample = 0)
        assertEquals(listOf(true), wirelessPlayer.bufferPolicies)
        wirelessBridge.close()
    }

    @Test fun onlyAnOpenWirelessMusicOwnerReceivesTrackBoundaryAdjustments() {
        bridge.onAudioStarted(mainHigh, aac, firstSample = 0)
        bridge.onMediaTrackChanged()
        assertTrue(player.trackTargets.isEmpty())
        bridge.close()

        val wirelessPlayer = FakePlayer()
        val wirelessBridge = CarPlayMediaBridge(decoder, wirelessPlayer, 1920, 1080,
            threaded = false, wireless = true)
        wirelessBridge.onMediaTrackChanged()
        assertTrue(wirelessPlayer.trackTargets.isEmpty())
        wirelessBridge.onAudioStarted(mainHigh, aac, firstSample = 0)
        wirelessBridge.onMediaTrackChanged()
        assertEquals(listOf(com.leaplink.app.audio.CarPlayWirelessAudioSettings.targetMs), wirelessPlayer.trackTargets)
        assertEquals(1, wirelessPlayer.started.size)
        assertTrue(wirelessPlayer.stopped.isEmpty())
        wirelessBridge.close()
        wirelessBridge.onMediaTrackChanged()
        assertEquals(1, wirelessPlayer.trackTargets.size)
    }

    private fun configure() {
        bridge.onVideoCodec(VideoCodec.H264)
        bridge.onVideoConfig(record)
    }

    @Test fun avcCBecomesACodecConfigFrameWithTheDisplaySize() {
        configure()
        bridge.pumpVideo()

        val frame = decoder.frames.single()
        assertTrue(frame.isCodecConfig)
        assertFalse(frame.isKeyframe)
        assertEquals(2560, frame.width)
        assertEquals(1440, frame.height)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0, 0x1f), frame.data)
    }

    @Test fun anInvalidRecordIsLoggedInsteadOfConfiguringTheDecoder() {
        bridge.onVideoConfig(ByteArray(4))
        bridge.pumpVideo()
        assertTrue(decoder.frames.isEmpty())
        assertTrue(logs.any { it.contains("config inválido") })
    }

    @Test fun randomAccessFramesAreFlaggedAndCarryTheSenderTime() {
        configure()
        bridge.onVideoFrame(idr, senderNanos = 2_000_000L, arrivalNanos = 0L)
        bridge.onVideoFrame(slice, senderNanos = 0L, arrivalNanos = 0L)
        bridge.pumpVideo()

        val frames = decoder.frames.drop(1)
        assertTrue(frames[0].isKeyframe)
        assertEquals(2L, frames[0].ptsMs)
        assertEquals(2_000_000L, frames[0].senderNanos)
        assertEquals(0L, frames[0].arrivalNanos!!)
        assertFalse(frames[1].isKeyframe)
        assertEquals(0L, frames[1].senderNanos)
        assertEquals(0L, frames[1].arrivalNanos!!)
    }

    /** DecoderState.ERROR is a failed configuration even when onFrame did not throw. */
    @Test fun reportedDecoderConfigurationErrorsUseTheExistingBoundedRecovery() {
        val failedDecoder = FakeDecoder().apply { state.value = DecoderState.ERROR }
        var fatal = 0
        val failedBridge = CarPlayMediaBridge(failedDecoder, player, 1920, 1080,
            threaded = false, onFatalVideoError = { fatal++ })
        failedBridge.onVideoConfig(record)
        failedBridge.pumpVideo()
        assertEquals(1, fatal)
        assertEquals(CarPlayMediaBridge.MAX_CONSECUTIVE_VIDEO_FAILURES, failedDecoder.frames.size)
        failedBridge.close()
    }

    /** F10: um CRA do H.265 abre a cadeia; com a detecção antiga (só IDR) ele era comum. */
    @Test fun anHevcCraOpensTheReferenceChain() {
        bridge.onVideoCodec(VideoCodec.H265)
        val hvcc = ByteArray(23).also { it[0] = 1 } // registro mínimo sem arrays
        bridge.onVideoConfig(hvcc)
        val cra = byteArrayOf(0, 0, 0, 1, (21 shl 1).toByte(), 1, 0x33)
        bridge.onVideoFrame(cra, 0, 0)
        bridge.pumpVideo()
        assertTrue(decoder.frames.any { it.isKeyframe })
    }

    /** Antes do primeiro ponto de entrada, quadro comum não chega ao decoder: não há referência. */
    @Test fun dependentFramesBeforeTheFirstKeyFrameAreHeldBackAndAKeyFrameIsRequested() {
        configure()
        bridge.onVideoFrame(slice, 0, 0)
        bridge.pumpVideo()

        assertTrue(decoder.frames.none { !it.isCodecConfig })
        assertEquals(1, keyFrameRequests)
    }

    /**
     * F07: o pedido de IDR sai do relógio da ponte, sem precisar chegar outro quadro —
     * uma tela parada esperando o quadro que pediria a recuperação nunca se recuperava.
     */
    @Test fun recoveryIsRequestedWithoutAnyNewFrameAndAtMostOncePerSecond() {
        configure()
        bridge.onVideoFrame(idr, 0, 0)
        bridge.pumpVideo()
        val before = keyFrameRequests

        decoder.needsKeyframeState.value = true
        bridge.pumpVideo() // nenhum quadro novo: só o relógio
        assertEquals(before + 1, keyFrameRequests)
        bridge.pumpVideo()
        assertEquals("dentro de um segundo não repete", before + 1, keyFrameRequests)

        now = 1_000_000_000L
        bridge.pumpVideo()
        assertEquals(before + 2, keyFrameRequests)

        decoder.needsKeyframeState.value = false
        now = 3_000_000_000L
        bridge.pumpVideo()
        assertEquals("sem necessidade, sem pedido", before + 2, keyFrameRequests)
    }

    /** A pausa sai pela fila, executada pelo dono do decoder — não pela thread que avisou. */
    @Test fun videoStopPausesTheDecoderAndStopsTheClock() {
        configure()
        bridge.onVideoStopped()
        assertEquals("a pausa não acontece fora do dono do decoder", 0, decoder.paused)
        bridge.pumpVideo()
        assertEquals(1, decoder.paused)

        decoder.needsKeyframeState.value = true
        val before = keyFrameRequests
        bridge.pumpVideo()
        assertEquals("sem tela, sem pedido de IDR", before, keyFrameRequests)
    }

    /** O caminho que roda no DiPlay: o payload RTP é o quadro AAC cru e passa inteiro. */
    @Test fun aRawAacFrameReachesThePlayerUntouched() {
        val frame = byteArrayOf(0x21, 0x1b, 0x94.toByte(), 0x05) + ByteArray(40) { it.toByte() }
        bridge.onAudioStarted(mainHigh, aac, firstSample = 0)
        bridge.onAudioPacket(mainHigh, aac, frame.copyOf(), sample = 1234)

        assertEquals(1, player.initialized)
        assertEquals(Triple(AudioPurpose.MEDIA, 48_000, 2), player.started.single())
        val delivered = player.frames.single()
        assertTrue(delivered.isAac)
        assertEquals(AudioPurpose.MEDIA, delivered.purpose)
        assertArrayEquals(frame, delivered.data)
    }

    /** O LPCM do CarPlay é big-endian; o AudioTrack quer little-endian. Sem a troca, ruído. */
    @Test fun pcmIsSwappedToLittleEndian() {
        bridge.onAudioStarted(media, pcm48, firstSample = 0)
        // Duas amostras big-endian: 0x0102 e 0x7ffe.
        bridge.onAudioPacket(media, pcm48, byteArrayOf(0x01, 0x02, 0x7f, 0xfe.toByte()), sample = 1)

        val delivered = player.frames.single()
        assertFalse(delivered.isAac)
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0xfe.toByte(), 0x7f), delivered.data)
    }

    @Test fun anOddTrailingPcmByteIsHalfASampleAndIsDropped() {
        assertArrayEquals(
            byteArrayOf(0x02, 0x01),
            CarPlayMediaBridge.swapToLittleEndian16(byteArrayOf(0x01, 0x02, 0x03)),
        )
    }

    private class FakeOpus : CarPlayOpusDecoder {
        val packets = mutableListOf<ByteArray>()
        var closed = false
        override fun decode(packet: ByteArray): ByteArray {
            packets += packet
            return byteArrayOf(0x10, 0x20, 0x30, 0x40)
        }
        override fun close() { closed = true }
    }

    /** Voz em Opus (como o DiPlay oferece): decodificada para PCM e tocada como LPCM. */
    @Test fun opusIsDecodedToPcmAndPlayedThroughThePurpose() {
        val fake = FakeOpus()
        val opusBridge = CarPlayMediaBridge(decoder, player, 2560, 1440, onDiagnostic = { logs += it },
            threaded = false, opusDecoderFactory = { fake })
        val opus = AudioFormat(AudioCodecKind.OPUS, 48_000, 1, 100, "telephony")
        val id = AudioStreamId(100, "telephony")
        opusBridge.onAudioStarted(id, opus, firstSample = 0)
        opusBridge.onAudioPacket(id, opus, ByteArray(32) { it.toByte() }, sample = 1)

        assertEquals(Triple(AudioPurpose.PHONE_CALL, 48_000, 1), player.started.single())
        val frame = player.frames.single()
        assertFalse(frame.isAac)
        assertArrayEquals(byteArrayOf(0x10, 0x20, 0x30, 0x40), frame.data)
        assertEquals(32, fake.packets.single().size)

        opusBridge.onAudioStopped(id)
        assertTrue("o decodificador do fluxo é liberado no fim", fake.closed)
        opusBridge.close()
    }

    @Test fun opusWithoutADecoderIsIgnoredNotFatal() {
        val opusBridge = CarPlayMediaBridge(decoder, player, 2560, 1440, onDiagnostic = { logs += it },
            threaded = false, opusDecoderFactory = { throw IllegalStateException("sem codec") })
        val opus = AudioFormat(AudioCodecKind.OPUS, 48_000, 1, 100, "telephony")
        val id = AudioStreamId(100, "telephony")
        opusBridge.onAudioStarted(id, opus, firstSample = 0)
        opusBridge.onAudioPacket(id, opus, ByteArray(32), sample = 1)

        assertTrue(player.started.isEmpty())
        assertTrue(player.frames.isEmpty())
        assertTrue(logs.any { it.contains("Opus sem decodificador") })
        opusBridge.close()
    }

    @Test fun opusHeadMatchesDiPlayForMono48k() {
        val head = MediaCodecOpusDecoder.opusHead(48_000, 1)
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))
        assertEquals(19, head.size)
        assertEquals(1, head[8].toInt())
        assertEquals(1, head[9].toInt())
        assertEquals(312, (head[10].toInt() and 0xff) or ((head[11].toInt() and 0xff) shl 8))
        assertEquals(48_000, java.nio.ByteBuffer.wrap(head, 12, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
    }

    /** O mapa de rota segue o upstream: `default` é onde a voz do Mapas chega. */
    @Test fun audioTypeDecidesTheRouteLikeTheUpstream() {
        fun purpose(type: Int, audioType: String) = CarPlayMediaBridge.purposeFor(AudioStreamId(type, audioType))
        assertEquals(AudioPurpose.MEDIA, purpose(100, "media"))
        assertEquals(AudioPurpose.MEDIA, purpose(102, "media"))
        assertEquals(AudioPurpose.MEDIA, purpose(100, "compatibility"))
        assertEquals(AudioPurpose.PHONE_CALL, purpose(100, "telephony"))
        assertEquals(AudioPurpose.ASSISTANT, purpose(100, "speechrecognition"))
        assertEquals(AudioPurpose.ALERT, purpose(100, "alert"))
        assertEquals(AudioPurpose.NAVIGATION, purpose(100, "default"))
        assertEquals(AudioPurpose.NAVIGATION, purpose(101, "default"))
        // audioType desconhecido: o 102 é música, o resto é navegação.
        assertEquals(AudioPurpose.MEDIA, purpose(102, "whatever"))
        assertEquals(AudioPurpose.NAVIGATION, purpose(101, "whatever"))
    }

    /** F09: dois fluxos no mesmo propósito. O mais novo é o dono; o outro não toca. */
    @Test fun theNewestStreamOwnsThePurposeAndTheOtherIsNotMixedIn() {
        bridge.onAudioStarted(mainHigh, aac, firstSample = 0)
        bridge.onAudioStarted(media, pcm48, firstSample = 0)

        bridge.onAudioPacket(mainHigh, aac, ByteArray(8) { 0x21 }, sample = 1)
        bridge.onAudioPacket(media, pcm48, ByteArray(4), sample = 1)

        assertEquals(1, player.frames.size)
        assertFalse("só o PCM do dono chega", player.frames.single().isAac)
    }

    /** F09: parar quem não é dono não solta o propósito de ninguém. */
    @Test fun stoppingANonOwnerKeepsThePurposePlaying() {
        bridge.onAudioStarted(mainHigh, aac, firstSample = 0)
        bridge.onAudioStarted(media, pcm48, firstSample = 0)
        val stopsBefore = player.stopped.size
        bridge.onAudioStopped(mainHigh)

        assertEquals(stopsBefore, player.stopped.size)
        bridge.onAudioPacket(media, pcm48, ByteArray(4), sample = 1)
        assertEquals(1, player.frames.size)
    }

    /** F09: o dono sai e o anterior reassume, com o formato **dele** — o slot é reaberto. */
    @Test fun whenTheOwnerStopsThePreviousStreamTakesOverWithItsOwnFormat() {
        val aac44 = aac.copy(sampleRate = 44_100)
        bridge.onAudioStarted(mainHigh, aac44, firstSample = 0)
        bridge.onAudioStarted(media, pcm48, firstSample = 0)
        bridge.onAudioStopped(media)

        assertEquals(
            listOf(
                Triple(AudioPurpose.MEDIA, 44_100, 2),
                Triple(AudioPurpose.MEDIA, 48_000, 2),
                Triple(AudioPurpose.MEDIA, 44_100, 2),
            ),
            player.started,
        )
        bridge.onAudioPacket(mainHigh, aac44, ByteArray(8) { 0x21 }, sample = 1)
        assertTrue(player.frames.single().isAac)
    }

    @Test fun stoppingTheLastStreamReleasesThePurposeOnce() {
        val phone = AudioStreamId(100, "telephony")
        val voice = AudioFormat(AudioCodecKind.LPCM, 16_000, 1, 100, "telephony")
        bridge.onAudioStarted(phone, voice, firstSample = 0)
        bridge.onAudioStopped(phone)
        bridge.onAudioStopped(phone)
        assertEquals(listOf(AudioPurpose.PHONE_CALL), player.stopped)
    }

    /**
     * R2-05: outro fluxo no mesmo propósito reabre o slot mesmo com o formato igual —
     * o stop esvazia o buffer do dono anterior. O slot fica aberto uma vez só: stop e
     * start se compensam no ducking.
     */
    @Test fun aSecondStreamWithTheSameFormatFlushesTheSlot() {
        bridge.onAudioStarted(AudioStreamId(100, "compatibility"), pcm48, firstSample = 0)
        bridge.onAudioStarted(media, pcm48, firstSample = 0)
        assertEquals(2, player.started.size)
        assertEquals(listOf(AudioPurpose.MEDIA), player.stopped)
    }

    /** O mesmo fluxo começando de novo não é troca de dono: nada é reaberto. */
    @Test fun theSameStreamDoesNotReopenItsOwnSlot() {
        bridge.onAudioStarted(media, pcm48, firstSample = 0)
        bridge.onAudioPacket(media, pcm48, ByteArray(4), sample = 1)
        assertEquals(1, player.started.size)
        assertTrue(player.stopped.isEmpty())
    }

    @Test fun closeReleasesEveryPurposeItOpened() {
        bridge.onAudioStarted(mainHigh, aac, firstSample = 0)
        bridge.onAudioStarted(AudioStreamId(100, "default"), pcm48, firstSample = 0)
        bridge.close()
        assertEquals(setOf(AudioPurpose.MEDIA, AudioPurpose.NAVIGATION), player.stopped.toSet())
        // Fechada, a ponte não abre mais nada.
        bridge.onAudioStarted(media, pcm48, firstSample = 0)
        assertEquals(2, player.started.size)
    }
}
