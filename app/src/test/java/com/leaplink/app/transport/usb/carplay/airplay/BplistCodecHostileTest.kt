package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * O bplist vem do iPhone, e o canal o decodifica antes de qualquer autenticação de
 * sentido. Um plist hostil ou corrompido tem de virar [IllegalArgumentException]
 * pequena — nunca `StackOverflowError`, `OutOfMemoryError` ou índice fora do array,
 * que passam por cima do `catch (Exception)` do canal e derrubam a sessão.
 */
class BplistCodecHostileTest {

    /** Monta um bplist00 à mão: objetos crus, tabela de offsets de 1 byte e trailer. */
    private fun plist(objects: List<ByteArray>, top: Int = 0, refSize: Int = 1, countOverride: Long? = null): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write("bplist00".toByteArray())
        val offsets = objects.map { obj -> out.size().also { out.write(obj) } }
        val tableAt = out.size()
        offsets.forEach { out.write(it) }
        val trailer = ByteArray(32)
        trailer[6] = 1
        trailer[7] = refSize.toByte()
        fun put(at: Int, value: Long) { for (i in 0 until 8) trailer[at + i] = (value ushr (8 * (7 - i))).toByte() }
        put(8, countOverride ?: objects.size.toLong())
        put(16, top.toLong())
        put(24, tableAt.toLong())
        out.write(trailer)
        return out.toByteArray()
    }

    @Test fun anArrayThatContainsItselfIsACycleNotAStackOverflow() {
        // Objeto 0: array de 1 elemento que referencia o objeto 0.
        val bytes = plist(listOf(byteArrayOf(0xa1.toByte(), 0x00)))
        assertThrows(IllegalArgumentException::class.java) { BplistCodec.decode(bytes) }
    }

    @Test fun anObjectCountLargerThanTheFileIsRefusedBeforeAllocating() {
        val bytes = plist(listOf(byteArrayOf(0x09)), countOverride = Int.MAX_VALUE.toLong())
        assertThrows(IllegalArgumentException::class.java) { BplistCodec.decode(bytes) }
    }

    @Test fun aNegativeObjectCountIsRefused() {
        val bytes = plist(listOf(byteArrayOf(0x09)), countOverride = -1L)
        assertThrows(IllegalArgumentException::class.java) { BplistCodec.decode(bytes) }
    }

    @Test fun aReferenceOutsideTheTableIsRefused() {
        val bytes = plist(listOf(byteArrayOf(0xa1.toByte(), 0x07)))
        assertThrows(IllegalArgumentException::class.java) { BplistCodec.decode(bytes) }
    }

    @Test fun aDataLengthPastTheEndIsRefused() {
        // Data declarando 15+ bytes via contagem estendida de 0x7f, sem os bytes.
        val bytes = plist(listOf(byteArrayOf(0x4f, 0x10, 0x7f)))
        assertThrows(IllegalArgumentException::class.java) { BplistCodec.decode(bytes) }
    }

    /**
     * Cada nível é um array que cita o nível de baixo duas vezes: sem orçamento de
     * visitas, 40 níveis seriam 2^40 objetos a construir a partir de ~120 bytes.
     */
    @Test fun repeatedReferencesCannotExpandExponentially() {
        val levels = 40
        val objects = ArrayList<ByteArray>()
        objects.add(byteArrayOf(0x09)) // folha: true
        for (level in 1..levels) {
            val child = (level - 1).toByte()
            objects.add(byteArrayOf(0xa2.toByte(), child, child))
        }
        val bytes = plist(objects, top = levels)
        assertThrows(IllegalArgumentException::class.java) { BplistCodec.decode(bytes) }
    }

    @Test fun aTruncatedTrailerIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { BplistCodec.decode("bplist00".toByteArray()) }
    }

    /** O endurecimento não pode quebrar o que o próprio canal manda e recebe. */
    @Test fun theRealSetupShapeStillRoundTrips() {
        val setup = linkedMapOf<String, Any?>(
            "streams" to listOf(
                linkedMapOf("type" to 110L, "streamConnectionID" to 1234567890123L),
                linkedMapOf("type" to 100L, "audioType" to "media", "audioFormat" to 0x8000L),
            ),
            "timingPort" to 7010L,
            "name" to "ação",
            "blob" to ByteArray(40) { it.toByte() },
        )
        val decoded = BplistCodec.decode(BplistCodec.encode(setup)) as Map<*, *>
        assertEquals(setup.keys, decoded.keys)
        assertEquals(2, (decoded["streams"] as List<*>).size)
        assertEquals("ação", decoded["name"])
    }
}
