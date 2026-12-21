package com.leaplink.app.carlinkit

import com.leaplink.app.audio.AudioFrame
import com.leaplink.app.audio.AudioPlayer
import com.leaplink.app.audio.AudioStats
import com.leaplink.app.audio.CallState
import com.leaplink.app.carlinkit.media.AudioCommand
import com.leaplink.app.carlinkit.media.CarlinkitAudio
import com.leaplink.app.carlinkit.media.CarlinkitAudioBridge
import com.leaplink.app.carlinkit.media.CarlinkitMic
import com.leaplink.app.carlinkit.protocol.CarlinkitWire
import com.leaplink.app.carlinkit.protocol.MessageType
import com.leaplink.app.transport.AudioPurpose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CarlinkitAudioTest {

    private class FakePlayer : AudioPlayer {
        val events = mutableListOf<String>()
        val frames = mutableListOf<AudioFrame>()
        override val stats: StateFlow<AudioStats> = MutableStateFlow(AudioStats())
        override val callState: StateFlow<CallState> = MutableStateFlow(CallState.IDLE)
        override fun initialize() = Unit
        override fun release() = Unit
        override fun onAudioFrame(frame: AudioFrame) { frames += frame }
        override fun startPurpose(purpose: AudioPurpose, sampleRate: Int, channels: Int) {
            events += "start $purpose $sampleRate/$channels"
        }
        override fun stopPurpose(purpose: AudioPurpose) { events += "stop $purpose" }
        override fun setVolume(purpose: AudioPurpose, volume: Float) { events += "volume $purpose $volume" }
    }

    private class FakeMic : CarlinkitMic {
        val events = mutableListOf<String>()
        override fun start(sampleRate: Int) { events += "start $sampleRate" }
        override fun stop() { events += "stop" }
    }

    private val player = FakePlayer()
    private val mic = FakeMic()
    private val sent = mutableListOf<ByteArray>()
    private val bridge = CarlinkitAudioBridge(player, mic) { sent += it }

    private fun head(decodeType: Int, audioType: Int, volume: Float = 0f) =
        ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(decodeType).putFloat(volume).putInt(audioType).array()

    private fun command(cmd: AudioCommand, decodeType: Int = 4, audioType: Int = 1) =
        CarlinkitAudio.parse(head(decodeType, audioType) + byteArrayOf(cmd.id.toByte()), 13)!!

    private fun pcm(decodeType: Int, audioType: Int = 1, bytes: Int = 64) =
        CarlinkitAudio.parse(head(decodeType, audioType) + ByteArray(bytes) { 1 }, 12 + bytes)!!

    @Test fun `the three payload shapes`() {
        assertTrue(command(AudioCommand.SIRI_START) is CarlinkitAudio.Command)
        val duck = CarlinkitAudio.parse(head(4, 1, 0.2f) + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).array(), 16)
        assertEquals(0.2f, (duck as CarlinkitAudio.Duck).volume)
        val p = pcm(4) as CarlinkitAudio.Pcm
        assertEquals(12, p.offset)
        assertEquals(64, p.length)
        assertNull(CarlinkitAudio.parse(ByteArray(8), 8))
    }

    @Test fun `music goes to media at 48 kHz stereo`() {
        bridge.onAudio(pcm(4))
        assertEquals(listOf("start MEDIA 48000/2"), player.events)
        assertEquals(AudioPurpose.MEDIA, player.frames.single().purpose)
        assertEquals(64, player.frames.single().data.size)
    }

    @Test fun `navigation has its own stream and drops the tail after stop`() {
        bridge.onAudio(pcm(4, audioType = 2))
        assertEquals(AudioPurpose.NAVIGATION, player.frames.last().purpose)
        bridge.onAudio(command(AudioCommand.NAVI_STOP))
        bridge.onAudio(pcm(4, audioType = 2))
        assertEquals(1, player.frames.size)
        bridge.onAudio(command(AudioCommand.NAVI_COMPLETE))
        assertTrue("stop NAVIGATION" in player.events)
    }

    @Test fun `siri needs both the command and the voice format`() {
        bridge.onAudio(command(AudioCommand.SIRI_START, decodeType = 5))
        assertEquals(listOf("start 16000"), mic.events)
        // Mídia ainda chegando logo depois do SIRI_START: 48 kHz, fica na mídia.
        bridge.onAudio(pcm(4))
        assertEquals(AudioPurpose.MEDIA, player.frames.last().purpose)
        bridge.onAudio(pcm(5))
        assertEquals(AudioPurpose.ASSISTANT, player.frames.last().purpose)
        bridge.onAudio(command(AudioCommand.SIRI_STOP, decodeType = 5))
        assertEquals(listOf("start 16000", "stop"), mic.events)
    }

    @Test fun `a call started by siri keeps the microphone`() {
        bridge.onAudio(command(AudioCommand.SIRI_START, decodeType = 5))
        bridge.onAudio(pcm(5))
        // O PHONECALL_START chega antes do SIRI_STOP.
        bridge.onAudio(command(AudioCommand.PHONECALL_START, decodeType = 5))
        bridge.onAudio(command(AudioCommand.SIRI_STOP, decodeType = 5))
        assertEquals(listOf("start 16000"), mic.events)
        bridge.onAudio(pcm(5))
        assertEquals(AudioPurpose.PHONE_CALL, player.frames.last().purpose)
        bridge.onAudio(command(AudioCommand.PHONECALL_STOP, decodeType = 5))
        assertEquals(listOf("start 16000", "stop"), mic.events)
    }

    @Test fun `an android auto call opens the microphone at 8 kHz`() {
        bridge.onAudio(pcm(3))
        bridge.onAudio(command(AudioCommand.PHONECALL_START, decodeType = 3))
        assertEquals(listOf("start 8000"), mic.events)
        bridge.onAudio(pcm(3))
        assertEquals(AudioPurpose.PHONE_CALL, player.frames.last().purpose)
    }

    @Test fun `a new format on the same purpose reopens it`() {
        bridge.onAudio(command(AudioCommand.ALERT_START))
        bridge.onAudio(pcm(4))
        bridge.onAudio(pcm(6))
        assertEquals(listOf("start ALERT 48000/2", "stop ALERT", "start ALERT 24000/1"), player.events)
    }

    @Test fun `silence outside navigation is dropped`() {
        bridge.onAudio(CarlinkitAudio.parse(head(4, 1) + ByteArray(64), 76)!!)
        assertTrue(player.frames.isEmpty())
    }

    @Test fun `the dongle ducks and restores media`() {
        val duck = CarlinkitAudio.parse(head(4, 1, 0.3f) + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(1f).array(), 16)!!
        bridge.onAudio(duck)
        bridge.onAudio(command(AudioCommand.MEDIA_START))
        assertEquals(listOf("volume MEDIA 0.3", "volume MEDIA 1.0"), player.events)
    }

    @Test fun `the microphone leaves in 20 ms chunks`() {
        bridge.onAudio(command(AudioCommand.SIRI_START, decodeType = 5))
        bridge.onMicPcm(ByteArray(1024))
        // 1024 B a 16 kHz: um bloco de 640 B sai, 384 B esperam o próximo.
        assertEquals(1, sent.size)
        assertEquals(MessageType.AUDIO_DATA, CarlinkitWire.decodeHeader(sent[0]).type)
        assertEquals(12 + 640, sent[0].size - CarlinkitWire.HEADER_SIZE)
        bridge.onMicPcm(ByteArray(1024))
        assertEquals(3, sent.size)
        assertEquals(640, CarlinkitAudioBridge.chunkBytes(5))
        assertEquals(320, CarlinkitAudioBridge.chunkBytes(3))
    }

    @Test fun `nothing is sent while the microphone is off`() {
        bridge.onMicPcm(ByteArray(2048))
        assertTrue(sent.isEmpty())
    }
}
