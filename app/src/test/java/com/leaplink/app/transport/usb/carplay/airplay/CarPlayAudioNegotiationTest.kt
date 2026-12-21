package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.*
import org.junit.Test

class CarPlayAudioNegotiationTest {
    private val base = AirPlayConfig("LeapLink", "02:03:04:05:06:07", "02:03:04:05:06:08", "950.7.1",
        AirPlayDisplayConfig(1920, 882))

    @Test fun missingOpusEncoderKeepsFullDuplexVoiceOnPcmAndMusicOnAac() {
        val config = base.copy(microphone = true, microphoneOpus = false)
        for (route in listOf("telephony", "speechRecognition", "default")) {
            val bits = AirPlayInfoPlist.advertisedOutputFormats(config, 100, route)
            assertEquals(0L, bits and 0x70000000L)
            assertTrue(bits and 0x4000L != 0L)
        }
        assertEquals(0x800000L, AirPlayInfoPlist.advertisedOutputFormats(config, 102, "media"))
        assertTrue(AirPlayInfoPlist.advertisedOutputFormats(config, 101, "default") and 0x70000000L != 0L)
    }

    @Test fun noOpusDecoderNeverOffersAnOpusOutput() {
        val config = base.copy(opusOutputSupported = false)
        for (type in listOf(100, 101, 102)) for (route in listOf("media", "default", "telephony", "alert")) {
            assertEquals(0L, AirPlayInfoPlist.advertisedOutputFormats(config, type, route) and 0x70000000L)
        }
    }

    @Test fun wiredMusicIsLpcm44kStereoOnly() {
        val config = base.copy(wiredMediaLpcm44k = true)
        assertEquals(0x800L, AirPlayInfoPlist.advertisedOutputFormats(config, 100, "media"))
        assertEquals(0x800L, AirPlayInfoPlist.advertisedOutputFormats(config, 102, "media"))
        // As rotas de voz não mudam.
        assertTrue(AirPlayInfoPlist.advertisedOutputFormats(config, 100, "telephony") and 0x4000L != 0L)
    }

    @Test fun wiredAlacIsOfferedOnlyWhenEnabled() {
        val config = base.copy(wiredMediaLpcm44k = true, alacMedia = true)
        assertEquals(0x800L or 0x40000L, AirPlayInfoPlist.advertisedOutputFormats(config, 102, "media"))
        assertEquals(0x800L or 0x40000L, AirPlayInfoPlist.advertisedOutputFormats(config, 100, "media"))
        val alac = AudioStreamCodec.fromFormatBits(0x40000L, 102)!!
        assertEquals(AudioCodecKind.ALAC, alac.codec)
        assertEquals(44_100, alac.sampleRate)
        assertEquals(2, alac.channels)
    }

    @Test fun navigationOpusHighDropsOnly16kOnNavigation() {
        assertEquals(0x70000000L, AirPlayInfoPlist.advertisedOutputFormats(base, 101, "default") and 0x70000000L)
        val config = base.copy(navigationOpusHigh = true)
        val navigation = AirPlayInfoPlist.advertisedOutputFormats(config, 101, "default")
        assertEquals(0x60000000L, navigation and 0x70000000L)
        assertTrue(navigation and 0x4000L != 0L)
        // As outras rotas continuam com os três Opus.
        assertEquals(0x70000000L, AirPlayInfoPlist.advertisedOutputFormats(config, 100, "alert") and 0x70000000L)
        assertEquals(24_000, AudioStreamCodec.fromFormatBits(0x20000000L, 101, "default")!!.rtpClockRate)
        assertEquals(48_000, AudioStreamCodec.fromFormatBits(0x40000000L, 101, "default")!!.rtpClockRate)
    }

    @Test fun wirelessMusicStaysAacLc() {
        assertEquals(0x800000L, AirPlayInfoPlist.advertisedOutputFormats(base, 102, "media"))
        assertEquals(AudioCodecKind.LPCM, AudioStreamCodec.fromFormatBits(0x800L, 100)!!.codec)
    }

    @Test fun siriClockAndDecodedRateRemainSeparate() {
        val siri = AudioStreamCodec.fromFormatBits(0x20000000L, 100, "speechrecognition")!!
        assertEquals(48_000, siri.sampleRate)
        assertEquals(24_000, siri.rtpClockRate)
        assertEquals(48_000, AudioStreamCodec.fromFormatBits(0x40000000L, 100)!!.rtpClockRate)
    }
}
