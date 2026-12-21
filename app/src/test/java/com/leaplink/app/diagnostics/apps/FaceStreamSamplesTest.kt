package com.leaplink.app.diagnostics.apps

import java.nio.ByteBuffer
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class FaceStreamSamplesTest {
    @Test fun nativeBufferIsCopiedBeforeReuseWithoutChangingItsPosition() {
        val samples = FaceStreamSamples()
        val memory = ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 0x67, 9))
        memory.position(3)
        samples.frame(FaceStreamSamples.FACE_H264, 1280, 720, 0, 0, 6, memory)
        assertEquals(3, memory.position())
        memory.put(5, 99)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67, 9), samples.finish().first)
    }

    @Test fun videoLimitKeepsWholeFramesAndReportsMissingDecoderParameterSets() {
        val samples = FaceStreamSamples(maxVideoBytes = 10)
        val frame = byteArrayOf(0, 0, 1, 0x65, 7, 9)
        repeat(3) { samples.frame(FaceStreamSamples.FACE_H264, 1, 1, 0, 0, frame.size, ByteBuffer.wrap(frame)) }
        assertArrayEquals(frame, samples.finish().first)
        assertEquals(true, samples.metadata()["limited"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, samples.metadata()["hasSpsPpsIdr"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test fun mixedThreeAndFourByteStartCodesExposeSpsPpsAndIdr() {
        assertEquals(setOf(7, 8, 5), FaceStreamSamples.annexBNalTypes(
            byteArrayOf(0, 0, 0, 1, 0x67, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 4)))
    }

    @Test fun malformedNativeLengthsAndLargeRgbFramesAreRejectedAndClosedSamplesIgnoreLateCallbacks() {
        val samples = FaceStreamSamples(maxRgbBytes = 12)
        val bytes = ByteBuffer.wrap(ByteArray(12) { it.toByte() })
        samples.frame(FaceStreamSamples.FACE_H264, 1, 1, 0, 0, 13, bytes)
        samples.frame(FaceStreamSamples.FACE_RGB, 3, 3, 0, 0, 12, bytes)
        samples.frame(FaceStreamSamples.FACE_RGB, 2, 2, 2, 3, 12, bytes)
        val rgb = samples.finish().second!!
        bytes.put(0, 99)
        assertEquals(0.toByte(), rgb.bytes[0])
        samples.frame(FaceStreamSamples.FACE_H264, 1, 1, 0, 0, 12, bytes)
        assertEquals(0, samples.finish().first.size)
        assertEquals(2, samples.metadata()["rejectedFrames"]?.jsonPrimitive?.intOrNull)
    }
}
