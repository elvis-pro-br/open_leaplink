// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: airplay/BplistCodec.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.airplay

/**
 * Minimal Apple binary property list (bplist00) codec for the CarPlay control channel.
 *
 * It covers the subset the stack emits and reads: dictionaries, arrays, ASCII and UTF-16
 * strings, raw data, non-negative integers, 32/64-bit reals, and booleans. Dictionary keys are
 * serialized in insertion order, matching the reference implementation this stack targets.
 */
object BplistCodec {
    private val magic = "bplist00".toByteArray(Charsets.US_ASCII)

    /**
     * Decodifica um bplist00 vindo do iPhone.
     *
     * O formato é um grafo de referências, e o upstream o lia confiando no arquivo:
     * a contagem do trailer virava `LongArray` antes de ser comparada ao tamanho,
     * referência para si mesmo virava `StackOverflowError` (que nenhum `catch
     * (Exception)` pega), e um array que cita o mesmo filho duas vezes, aninhado,
     * expandia em 2^n. Aqui tudo é conferido **antes** de alocar ou descer: trailer,
     * tabela de offsets, cada contagem contra os bytes que restam, profundidade,
     * ciclo e um orçamento total de objetos visitados. Qualquer violação é
     * [IllegalArgumentException] — erro de protocolo, que o canal responde com 400.
     */
    fun decode(bytes: ByteArray): Any? {
        require(bytes.size >= magic.size + TRAILER_BYTES) { "bplist: too short" }
        require(bytes.copyOfRange(0, magic.size).contentEquals(magic)) { "bplist: bad magic" }

        val trailer = bytes.size - TRAILER_BYTES
        val offsetSize = bytes[trailer + 6].toInt() and 0xff
        val refSize = bytes[trailer + 7].toInt() and 0xff
        require(offsetSize in 1..8 && refSize in 1..8) { "bplist: bad trailer sizes" }
        val numObjects = readBigEndianLong(bytes, (trailer + 8).toLong(), 8)
        val topObject = readBigEndianLong(bytes, (trailer + 16).toLong(), 8)
        val offsetTable = readBigEndianLong(bytes, (trailer + 24).toLong(), 8)
        // Cada objeto ocupa ao menos um byte entre o cabeçalho e a tabela: uma contagem
        // maior que isso é mentira, e é barrada antes de qualquer alocação.
        require(offsetTable >= magic.size && offsetTable <= trailer) { "bplist: bad offset table" }
        require(numObjects in 1..(offsetTable - magic.size)) { "bplist: bad object count" }
        require(numObjects * offsetSize <= trailer - offsetTable) { "bplist: offset table overruns trailer" }
        require(topObject in 0 until numObjects) { "bplist: bad top object" }

        val offsets = IntArray(numObjects.toInt())
        for (index in offsets.indices) {
            val offset = readBigEndianLong(bytes, offsetTable + index.toLong() * offsetSize, offsetSize)
            require(offset >= magic.size && offset < offsetTable) { "bplist: object offset out of range" }
            offsets[index] = offset.toInt()
        }
        return Reader(bytes, offsets, refSize, offsetTable.toInt()).read(topObject.toInt(), depth = 0)
    }

    private class Reader(
        private val bytes: ByteArray,
        private val offsets: IntArray,
        private val refSize: Int,
        /** Fim da área de objetos: nada de objeto pode ser lido daqui em diante. */
        private val objectsEnd: Int,
    ) {
        private val inProgress = BooleanArray(offsets.size)
        private var visits = 0
        private var decodedBytes = 0L

        /**
         * Cada referência a um `data`/string vira uma cópia própria: sem um total, um
         * array com milhares de referências ao mesmo blob grande multiplicava a
         * memória sem passar de nenhum limite de profundidade ou de visitas (R2-12).
         */
        private fun spend(bytes: Long) {
            decodedBytes += bytes
            require(decodedBytes <= MAX_DECODED_BYTES) { "bplist: decoded data too large" }
        }

        fun read(index: Int, depth: Int): Any? {
            require(index in offsets.indices) { "bplist: reference out of range" }
            require(depth <= MAX_DEPTH) { "bplist: nesting too deep" }
            require(++visits <= MAX_VISITS) { "bplist: object graph too large" }
            require(!inProgress[index]) { "bplist: reference cycle" }
            inProgress[index] = true
            try {
                return readAt(offsets[index], depth)
            } finally {
                inProgress[index] = false
            }
        }

        private fun need(position: Int, length: Long) {
            require(length >= 0 && position + length <= objectsEnd) { "bplist: object overruns its area" }
        }

        private fun readAt(start: Int, depth: Int): Any? {
            var position = start
            need(position, 1)
            val markerByte = bytes[position].toInt() and 0xff
            val type = markerByte ushr 4
            val nibble = markerByte and 0x0f
            position++

            fun readCount(): Int {
                if (nibble != 0x0f) return nibble
                need(position, 1)
                val sizeMarker = bytes[position].toInt() and 0xff
                position++
                require(sizeMarker ushr 4 == 0x1 && (sizeMarker and 0x0f) <= 3) { "bplist: bad count marker" }
                val intBytes = 1 shl (sizeMarker and 0x0f)
                need(position, intBytes.toLong())
                val count = readBigEndianLong(bytes, position.toLong(), intBytes)
                position += intBytes
                // Nenhuma contagem pode passar dos bytes que existem: isto também barra
                // o negativo de 8 bytes e o estouro do Int.
                require(count in 0..objectsEnd.toLong()) { "bplist: bad count" }
                return count.toInt()
            }

            fun readRef(slot: Long): Int {
                need(position, (slot + 1) * refSize)
                val reference = readBigEndianLong(bytes, position + slot * refSize, refSize)
                require(reference >= 0 && reference < offsets.size) { "bplist: reference out of range" }
                return reference.toInt()
            }

            return when (type) {
                0x0 -> when (nibble) {
                    0x00 -> null
                    0x08 -> false
                    0x09 -> true
                    else -> throw IllegalArgumentException("bplist: unsupported primitive 0x0$nibble")
                }
                0x1 -> {
                    require(nibble <= 3) { "bplist: unsupported integer size" }
                    val size = 1 shl nibble
                    need(position, size.toLong())
                    readBigEndianLong(bytes, position.toLong(), size)
                }
                0x2 -> {
                    require(nibble == 2 || nibble == 3) { "bplist: unsupported real size" }
                    val size = 1 shl nibble
                    need(position, size.toLong())
                    if (size == 4) Float.fromBits(readBigEndianLong(bytes, position.toLong(), size).toInt())
                    else Double.fromBits(readBigEndianLong(bytes, position.toLong(), size))
                }
                // Date: 8-byte real, seconds since 2001-01-01 UTC.
                0x3 -> {
                    need(position, 8)
                    java.util.Date(
                        Math.round((Double.fromBits(readBigEndianLong(bytes, position.toLong(), 8)) + APPLE_EPOCH_SECONDS) * 1000),
                    )
                }
                0x4 -> {
                    val count = readCount()
                    need(position, count.toLong())
                    spend(count.toLong())
                    bytes.copyOfRange(position, position + count)
                }
                // UID (keyed archives): its integer value.
                0x8 -> {
                    need(position, nibble + 1L)
                    readBigEndianLong(bytes, position.toLong(), minOf(nibble + 1, 8))
                }
                0x5 -> {
                    val count = readCount()
                    need(position, count.toLong())
                    spend(count.toLong())
                    String(bytes, position, count, Charsets.US_ASCII)
                }
                0x6 -> {
                    val count = readCount()
                    need(position, count * 2L)
                    spend(count * 2L)
                    String(bytes, position, count * 2, Charsets.UTF_16BE)
                }
                0xa, 0xc -> {
                    val count = readCount()
                    need(position, count.toLong() * refSize)
                    val array = ArrayList<Any?>(count)
                    for (i in 0 until count) array.add(read(readRef(i.toLong()), depth + 1))
                    array
                }
                0xd -> {
                    val count = readCount()
                    need(position, count.toLong() * 2 * refSize)
                    val dict = LinkedHashMap<String, Any?>(count)
                    for (i in 0 until count) {
                        val key = read(readRef(i.toLong()), depth + 1).toString()
                        dict[key] = read(readRef(count.toLong() + i), depth + 1)
                    }
                    dict
                }
                else -> throw IllegalArgumentException("bplist: unsupported object type 0x${type.toString(16)}")
            }
        }
    }

    fun encode(root: Any?): ByteArray {
        val nodes = ArrayList<Node>()

        fun add(value: Any?): Int {
            val index = nodes.size
            nodes.add(Leaf(ByteArray(0)))
            when (value) {
                is Boolean -> nodes[index] = Leaf(byteArrayOf(if (value) 0x09 else 0x08))
                is java.math.BigInteger -> {
                    require(value.signum() >= 0) { "bplist: negative integers are not supported" }
                    require(value.bitLength() <= 64) { "bplist: integer exceeds 64 bits" }
                    nodes[index] = Leaf(encodeUnsignedInt(value))
                }
                is Byte, is Short, is Int, is Long -> {
                    val number = (value as Number).toLong()
                    nodes[index] = if (number >= 0) {
                        Leaf(encodeInt(number))
                    } else {
                        Leaf(byteArrayOf(0x23) + bigEndian(number.toDouble().toRawBits(), 8))
                    }
                }
                is Float, is Double -> {
                    val number = (value as Number).toDouble()
                    nodes[index] = Leaf(byteArrayOf(0x23) + bigEndian(number.toRawBits(), 8))
                }
                is String -> nodes[index] = Leaf(encodeString(value))
                is ByteArray -> nodes[index] = Leaf(marker(0x4, value.size) + value)
                is List<*> -> {
                    val refs = value.map { add(it) }.toIntArray()
                    nodes[index] = Container(marker(0xa, value.size), refs)
                }
                is Map<*, *> -> {
                    val entries = value.entries.toList()
                    val keyRefs = entries.map { add(it.key.toString()) }.toIntArray()
                    val valueRefs = entries.map { add(it.value) }.toIntArray()
                    nodes[index] = Container(marker(0xd, entries.size), keyRefs + valueRefs)
                }
                else -> throw IllegalArgumentException("bplist: unsupported value $value")
            }
            return index
        }

        val topIndex = add(root)
        val refSize = when {
            nodes.size > 0xffff -> 4
            nodes.size > 0xff -> 2
            else -> 1
        }

        val parts = ArrayList<ByteArray>(nodes.size + 2)
        parts.add(magic)
        var cursor = magic.size
        val offsets = ArrayList<Int>(nodes.size)
        for (node in nodes) {
            offsets.add(cursor)
            val serialized = when (node) {
                is Leaf -> node.body
                is Container -> node.head + refBytes(node.refs, refSize)
            }
            parts.add(serialized)
            cursor += serialized.size
        }

        val offsetTableOffset = cursor
        val offsetSize = when {
            cursor > 0xffff -> 4
            cursor > 0xff -> 2
            else -> 1
        }
        for (offset in offsets) parts.add(bigEndian(offset.toLong(), offsetSize))

        val trailer = ByteArray(32)
        trailer[6] = offsetSize.toByte()
        trailer[7] = refSize.toByte()
        writeBigEndian(trailer, 8, nodes.size.toLong(), 8)
        writeBigEndian(trailer, 16, topIndex.toLong(), 8)
        writeBigEndian(trailer, 24, offsetTableOffset.toLong(), 8)
        parts.add(trailer)
        return concatBytes(*parts.toTypedArray())
    }

    private fun encodeString(value: String): ByteArray {
        val ascii = value.all { it.code <= 0x7f }
        return if (ascii) {
            marker(0x5, value.length) + value.toByteArray(Charsets.US_ASCII)
        } else {
            marker(0x6, value.length) + value.toByteArray(Charsets.UTF_16BE)
        }
    }

    private fun encodeInt(number: Long): ByteArray {
        val size = when {
            number > 0xffffffffL -> 8
            number > 0xffffL -> 4
            number > 0xffL -> 2
            else -> 1
        }
        val log = when (size) {
            8 -> 3
            4 -> 2
            2 -> 1
            else -> 0
        }
        return byteArrayOf((0x10 or log).toByte()) + bigEndian(number, size)
    }

    private fun encodeUnsignedInt(number: java.math.BigInteger): ByteArray {
        val size = when {
            number.bitLength() > 32 -> 8
            number.bitLength() > 16 -> 4
            number.bitLength() > 8 -> 2
            else -> 1
        }
        val log = when (size) {
            8 -> 3
            4 -> 2
            2 -> 1
            else -> 0
        }
        val raw = number.toByteArray()
        return byteArrayOf((0x10 or log).toByte()) + raw.copyOfRange(raw.size - size, raw.size)
    }

    private fun marker(type: Int, count: Int): ByteArray {
        if (count < 0x0f) return byteArrayOf(((type shl 4) or count).toByte())
        val size = when {
            count > 0xffff -> 4
            count > 0xff -> 2
            else -> 1
        }
        val log = when (size) {
            4 -> 2
            2 -> 1
            else -> 0
        }
        return byteArrayOf(((type shl 4) or 0x0f).toByte(), (0x10 or log).toByte()) +
            bigEndian(count.toLong(), size)
    }

    private fun refBytes(refs: IntArray, refSize: Int): ByteArray {
        val output = ByteArray(refs.size * refSize)
        for (index in refs.indices) writeBigEndian(output, index * refSize, refs[index].toLong(), refSize)
        return output
    }

    private fun bigEndian(value: Long, size: Int): ByteArray {
        val output = ByteArray(size)
        writeBigEndian(output, 0, value, size)
        return output
    }

    private fun writeBigEndian(target: ByteArray, offset: Int, value: Long, size: Int) {
        var current = value
        for (index in size - 1 downTo 0) {
            target[offset + index] = (current and 0xff).toByte()
            current = current ushr 8
        }
    }

    private fun readBigEndianLong(bytes: ByteArray, offset: Long, size: Int): Long {
        var value = 0L
        val base = offset.toInt()
        for (index in 0 until size) {
            value = (value shl 8) or (bytes[base + index].toLong() and 0xffL)
        }
        return value
    }

    private sealed class Node
    private class Leaf(val body: ByteArray) : Node()
    private class Container(val head: ByteArray, val refs: IntArray) : Node()

    private const val APPLE_EPOCH_SECONDS = 978_307_200.0
    private const val TRAILER_BYTES = 32

    /** O plist mais fundo do CarPlay (SETUP com streams) não passa de 4 níveis. */
    private const val MAX_DEPTH = 32

    /** Teto de objetos visitados: barra a expansão exponencial de referências repetidas. */
    private const val MAX_VISITS = 65_536

    /**
     * Teto de bytes de `data`/string decodificados, somando cópias. O maior plist do
     * CarPlay (o `/info` que nós mesmos mandamos, com ícones) fica bem abaixo; o
     * corpo RTSP já é limitado a 1 MB, e isto impede a expansão passar disso em ordem
     * de grandeza.
     */
    private const val MAX_DECODED_BYTES = 4L * 1024 * 1024
}
