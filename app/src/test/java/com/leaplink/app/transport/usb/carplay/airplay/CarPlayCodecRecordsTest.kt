package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.*
import org.junit.Test

/**
 * As três traduções de byte entre o CarPlay e o MediaCodec. Cada caso aqui é uma
 * falha que no carro apareceria como "tela preta" ou "ruído", nunca como exceção.
 */
class CarPlayCodecRecordsTest {
    private val startCode = byteArrayOf(0, 0, 0, 1)
    private val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1f)
    private val pps = byteArrayOf(0x68, 0xee.toByte(), 0x3c, 0x80.toByte())

    /** avcC: version, profile, compat, level, lengthSize, numSPS|0xE0, [len][sps], numPPS, [len][pps] */
    private fun avcC(): ByteArray = byteArrayOf(1, 0x64, 0x00, 0x1f, 0xff.toByte(), 0xe1.toByte()) +
        byteArrayOf(0, sps.size.toByte()) + sps +
        byteArrayOf(1) + byteArrayOf(0, pps.size.toByte()) + pps

    @Test fun avcCBecomesAnnexBParameterSets() {
        val csd = CarPlayCodecRecords.codecSpecificData(VideoCodec.H264, avcC())
        assertArrayEquals(startCode + sps + startCode + pps, csd)
    }

    @Test fun avcCWithoutPpsStillConfiguresWithSps() {
        val onlySps = byteArrayOf(1, 0x64, 0x00, 0x1f, 0xff.toByte(), 0xe1.toByte()) +
            byteArrayOf(0, sps.size.toByte()) + sps + byteArrayOf(0)
        assertArrayEquals(startCode + sps, CarPlayCodecRecords.codecSpecificData(VideoCodec.H264, onlySps))
    }

    /** Registro truncado não pode virar csd meia-boca: o decoder configuraria e nunca renderizaria. */
    @Test fun truncatedRecordsYieldNothingInsteadOfGarbage() {
        assertEquals(0, CarPlayCodecRecords.codecSpecificData(VideoCodec.H264, ByteArray(5)).size)
        assertEquals(0, CarPlayCodecRecords.codecSpecificData(VideoCodec.H264, avcC().copyOf(8)).size)
        assertEquals(0, CarPlayCodecRecords.codecSpecificData(VideoCodec.H265, ByteArray(10)).size)
    }

    @Test fun hvcCBecomesAnnexBVpsSpsPps() {
        val vps = byteArrayOf(0x40, 0x01, 0x0c)
        val record = ByteArray(22).also { it[0] = 1 } + byteArrayOf(1) + // um array
            byteArrayOf(0x20) + byteArrayOf(0, 1) + // nal_unit_type=VPS, 1 NAL
            byteArrayOf(0, vps.size.toByte()) + vps
        assertArrayEquals(startCode + vps, CarPlayCodecRecords.codecSpecificData(VideoCodec.H265, record))
    }

    @Test fun hvcCWithWrongVersionIsRejected() {
        val record = ByteArray(23).also { it[0] = 2 }
        assertEquals(0, CarPlayCodecRecords.hevcCodecSpecificData(record).size)
    }

    /** O caminho que roda no DiPlay: o payload é o quadro AAC cru, e passa inteiro. */
    @Test fun aRawAacFramePassesUntouched() {
        // Quadro AAC-LC estéreo cru: começa com o elemento CPE (0x21...).
        val frame = byteArrayOf(0x21, 0x1b, 0x94.toByte(), 0x05) + ByteArray(60) { (it * 3).toByte() }
        assertArrayEquals(frame, CarPlayCodecRecords.aacAccessUnit(frame))
    }

    /** RFC 3640 com um cabeçalho de AU só sai quando o tamanho fecha exatamente. */
    @Test fun anExactRfc3640PayloadLosesItsAuHeader() {
        val frame = ByteArray(40) { (it + 1).toByte() }
        val payload = byteArrayOf(0, 16) + byteArrayOf((frame.size shl 3 ushr 8).toByte(), (frame.size shl 3).toByte()) + frame
        assertArrayEquals(frame, CarPlayCodecRecords.aacAccessUnit(payload))
    }

    /** F13: um AU que declara mais bytes do que chegaram é truncado — vira nada, não ruído. */
    @Test fun aTruncatedRfc3640UnitIsRejected() {
        val payload = byteArrayOf(0, 16, 0, (5 shl 3).toByte(), 1, 2)
        assertEquals(0, CarPlayCodecRecords.aacAccessUnit(payload).size)
    }

    @Test fun anEmptyPayloadYieldsNothing() {
        assertEquals(0, CarPlayCodecRecords.aacAccessUnit(ByteArray(0)).size)
    }

    /** F10: no H.265 o CRA (21) e o BLA também são pontos de entrada. */
    @Test fun hevcRandomAccessIncludesCraAndBla() {
        fun hevc(type: Int) = byteArrayOf(0, 0, 0, 1, (type shl 1).toByte(), 1, 0x55)
        for (type in 16..21) assertTrue("tipo $type", CarPlayCodecRecords.isRandomAccess(VideoCodec.H265, hevc(type)))
        assertFalse(CarPlayCodecRecords.isRandomAccess(VideoCodec.H265, hevc(1)))  // TRAIL_R
        assertFalse(CarPlayCodecRecords.isRandomAccess(VideoCodec.H265, hevc(32))) // VPS sozinho
        // Parâmetros antes do IRAP, como no primeiro quadro.
        val withParams = hevc(32) + hevc(33) + hevc(34) + hevc(21)
        assertTrue(CarPlayCodecRecords.isRandomAccess(VideoCodec.H265, withParams))
    }

    @Test fun h264RandomAccessIsTheIdrOnly() {
        assertTrue(CarPlayCodecRecords.isRandomAccess(VideoCodec.H264, byteArrayOf(0, 0, 0, 1, 0x65, 0x11)))
        assertFalse(CarPlayCodecRecords.isRandomAccess(VideoCodec.H264, byteArrayOf(0, 0, 0, 1, 0x41, 0x22)))
        // 0x26 é IDR_W_RADL no H.265 (19 << 1); no H.264 é tipo 6 (SEI), não IDR.
        assertFalse(CarPlayCodecRecords.isRandomAccess(VideoCodec.H264, byteArrayOf(0, 0, 1, 0x26, 0x01)))
        // Start code de 3 bytes também vale.
        assertTrue(CarPlayCodecRecords.isRandomAccess(VideoCodec.H264, byteArrayOf(0, 0, 1, 0x67, 0, 0, 1, 0x65)))
    }

    @Test fun nalTypesListsEveryUnitInOrder() {
        // SPS(7), PPS(8), SEI(6), IDR(5) com start codes de 4 e 3 bytes.
        val frame = byteArrayOf(0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 1, 0x06, 3, 0, 0, 0, 1, 0x65, 4)
        assertEquals(listOf(7, 8, 6, 5), CarPlayCodecRecords.nalTypes(VideoCodec.H264, frame))
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 9, 9)
        assertEquals(listOf(1), CarPlayCodecRecords.nalTypes(VideoCodec.H264, pFrame))
    }
}
