package com.leaplink.app.transport.usb.carplay

import android.media.MediaRecorder
import com.leaplink.app.audio.MicSourcePolicy
import org.junit.Assert.*
import org.junit.Test

class CarPlayMicrophonePolicyTest {
    @Test fun everyCarPlayStreamUsesVoiceCommunicationLikeAndroidAuto() {
        // teste67: VOICE_RECOGNITION na Siri derrubou o serviço de áudio da central.
        for (type in listOf("speechrecognition", "speechRecognition", "telephony", "other")) {
            assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, CarPlayMicrophonePolicy.source(type))
        }
    }

    @Test fun aFailedOpenIsNeverRetriedWithAnotherSource() {
        assertNull(CarPlayMicrophonePolicy.fallback(MediaRecorder.AudioSource.VOICE_RECOGNITION))
        assertNull(CarPlayMicrophonePolicy.fallback(MediaRecorder.AudioSource.VOICE_COMMUNICATION))
    }

    @Test fun voiceRecognitionIsNeverTried() {
        assertFalse(MediaRecorder.AudioSource.VOICE_RECOGNITION in MicSourcePolicy.ORDER)
        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MicSourcePolicy.ORDER.first())
    }

    @Test fun siriIsCapturedAt16kHzAndCallsAreNot() {
        assertEquals(3, CarPlayMicrophonePolicy.captureFactor(telephony = false, sampleRate = 48_000, frameBytes = 1_920))
        assertEquals(1, CarPlayMicrophonePolicy.captureFactor(telephony = true, sampleRate = 48_000, frameBytes = 1_920))
        assertEquals(1, CarPlayMicrophonePolicy.captureFactor(telephony = false, sampleRate = 16_000, frameBytes = 640))
        assertEquals(1, CarPlayMicrophonePolicy.captureFactor(telephony = false, sampleRate = 44_100, frameBytes = 1_764))
    }

    @Test fun upsamplingInterpolatesBetweenSamples() {
        fun pcm(vararg v: Int) = ByteArray(v.size * 2).also { b -> v.forEachIndexed { i, x -> b[2*i] = x.toByte(); b[2*i+1] = (x shr 8).toByte() } }
        val out = ByteArray(12)
        CarPlayMicrophonePolicy.upsample(pcm(0, 300), out, 3)
        assertArrayEquals(pcm(0, 100, 200, 300, 300, 300), out)
        val negative = ByteArray(6)
        CarPlayMicrophonePolicy.upsample(pcm(-300), negative, 3)
        assertArrayEquals(pcm(-300, -300, -300), negative)
    }
}
