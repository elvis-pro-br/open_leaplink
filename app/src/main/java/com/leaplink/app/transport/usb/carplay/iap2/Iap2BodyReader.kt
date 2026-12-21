package com.leaplink.app.transport.usb.carplay.iap2


/**
 * Leitor tipado de um corpo CSM, em ordem.
 *
 * Não descarta parâmetro desconhecido nem repetido: versões novas do iOS
 * acrescentam campos, e jogá-los fora esconderia o que mudou. Campos conhecidos
 * vão pelos leitores escalares; o resto por [raw] ou [all].
 *
 * Portado do xcertplay (`iap2/body/Iap2BodyReader.kt`, GPL-3.0).
 */
class Iap2BodyReader private constructor(
    private val parameters: Iap2ParameterList,
) {
    val size: Int get() = parameters.size

    fun isEmpty(): Boolean = parameters.isEmpty()

    fun has(id: Int): Boolean = parameters.has(id)

    fun first(id: Int): Iap2Parameter? = parameters.first(id)

    fun require(id: Int, description: String = defaultDescription(id)): Iap2Parameter =
        parameters.require(id, description)

    fun all(id: Int): List<Iap2Parameter> = parameters.all(id)

    fun raw(id: Int): ByteArray = require(id).payload

    fun optionalRaw(id: Int): ByteArray? = first(id)?.payload

    fun void(id: Int): Boolean {
        val parameter = require(id)
        requireEmpty(parameter, id)
        return true
    }

    fun optionalVoid(id: Int): Boolean = first(id)?.let {
        requireEmpty(it, id)
        true
    } ?: false

    fun u8(id: Int): Int = Iap2WireCodec.readU8(scalar(id, 1))

    fun optionalU8(id: Int): Int? = first(id)?.let {
        requireSize(it, id, 1)
        Iap2WireCodec.readU8(it.payload)
    }

    fun i8(id: Int): Int = Iap2WireCodec.readI8(scalar(id, 1))

    fun optionalI8(id: Int): Int? = first(id)?.let {
        requireSize(it, id, 1)
        Iap2WireCodec.readI8(it.payload)
    }

    fun bool(id: Int): Boolean = u8(id) != 0

    fun optionalBool(id: Int): Boolean? = optionalU8(id)?.let { it != 0 }

    fun u16(id: Int): Int = Iap2WireCodec.readU16(scalar(id, 2))

    fun optionalU16(id: Int): Int? = first(id)?.let {
        requireSize(it, id, 2)
        Iap2WireCodec.readU16(it.payload)
    }

    fun i16(id: Int): Int = Iap2WireCodec.readI16(scalar(id, 2))

    fun optionalI16(id: Int): Int? = first(id)?.let {
        requireSize(it, id, 2)
        Iap2WireCodec.readI16(it.payload)
    }

    fun u32(id: Int): Long = Iap2WireCodec.readU32(scalar(id, 4))

    fun optionalU32(id: Int): Long? = first(id)?.let {
        requireSize(it, id, 4)
        Iap2WireCodec.readU32(it.payload)
    }

    fun i32(id: Int): Int = Iap2WireCodec.readI32(scalar(id, 4))

    fun optionalI32(id: Int): Int? = first(id)?.let {
        requireSize(it, id, 4)
        Iap2WireCodec.readI32(it.payload)
    }

    fun u64(id: Int): Long = Iap2WireCodec.readU64(scalar(id, 8))

    fun optionalU64(id: Int): Long? = first(id)?.let {
        requireSize(it, id, 8)
        Iap2WireCodec.readU64(it.payload)
    }

    fun bytes(id: Int): ByteArray = raw(id)

    fun optionalBytes(id: Int): ByteArray? = optionalRaw(id)

    fun string(id: Int): String = try {
        Iap2WireCodec.readString(raw(id))
    } catch (failure: Iap2ProtocolException) {
        throw malformed(id, failure)
    }

    fun optionalString(id: Int): String? = first(id)?.let {
        try {
            Iap2WireCodec.readString(it.payload)
        } catch (failure: Iap2ProtocolException) {
            throw malformed(id, failure)
        }
    }

    fun strings(id: Int): List<String> = try {
        Iap2WireCodec.readStrings(raw(id))
    } catch (failure: Iap2ProtocolException) {
        throw malformed(id, failure)
    }

    fun optionalStrings(id: Int): List<String>? = first(id)?.let {
        try {
            Iap2WireCodec.readStrings(it.payload)
        } catch (failure: Iap2ProtocolException) {
            throw malformed(id, failure)
        }
    }

    fun u16List(id: Int): List<Int> = try {
        Iap2WireCodec.readU16List(raw(id))
    } catch (failure: Iap2ProtocolException) {
        throw malformed(id, failure)
    }

    fun optionalU16List(id: Int): List<Int>? = first(id)?.let {
        try {
            Iap2WireCodec.readU16List(it.payload)
        } catch (failure: Iap2ProtocolException) {
            throw malformed(id, failure)
        }
    }

    fun group(id: Int): Iap2BodyReader =
        Iap2BodyReader(Iap2ParameterList.parse(raw(id)))

    fun optionalGroup(id: Int): Iap2BodyReader? = optionalRaw(id)?.let {
        Iap2BodyReader(Iap2ParameterList.parse(it))
    }

    /** Todos os grupos repetidos de [id], cada um como um leitor. */
    fun groups(id: Int): List<Iap2BodyReader> = all(id).map { Iap2BodyReader(Iap2ParameterList.parse(it.payload)) }

    /**
     * Inteiro sem sinal de 1 a 8 bytes, sem exigir o tamanho: para campos cujo tipo o
     * iPhone pode mandar diferente do esperado. Um tamanho errado num leitor estrito
     * derrubava a mensagem inteira (teste89: as faixas no 0x5201 apagaram a rota).
     */
    fun optionalUnsigned(id: Int): Long? = optionalRaw(id)?.takeIf { it.size in 1..8 }?.let { bytes ->
        bytes.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
    }

    /** Os int16 com sinal de todos os [id] (um ou vários por parâmetro). */
    fun signedShorts(id: Int): List<Int> = all(id).flatMap { p ->
        p.payload.toList().chunked(2).filter { it.size == 2 }.map { (hi, lo) ->
            ((hi.toInt() shl 8) or (lo.toInt() and 0xff)).toShort().toInt()
        }
    }

    fun list(): List<Iap2Parameter> = parameters.asList()

    private fun scalar(id: Int, expectedBytes: Int): ByteArray {
        val parameter = require(id)
        requireSize(parameter, id, expectedBytes)
        return parameter.payload
    }

    private fun requireSize(parameter: Iap2Parameter, id: Int, expectedBytes: Int) {
        if (parameter.payload.size != expectedBytes) {
            throw Iap2ProtocolException(
                "Parâmetro 0x${hex(id)}: esperava $expectedBytes bytes, veio ${parameter.payload.size}",
            )
        }
    }

    private fun requireEmpty(parameter: Iap2Parameter, id: Int) {
        if (parameter.payload.isNotEmpty()) {
            throw Iap2ProtocolException("Parâmetro 0x${hex(id)} tem de ser vazio")
        }
    }

    private fun malformed(id: Int, failure: Iap2ProtocolException): Iap2ProtocolException =
        Iap2ProtocolException("Parâmetro malformado 0x${hex(id)}", failure)

    private fun defaultDescription(id: Int): String = "parâmetro 0x${hex(id)}"

    private fun hex(id: Int): String = id.toString(16).padStart(4, '0')

    companion object {
        fun of(frame: Iap2Frame): Iap2BodyReader =
            Iap2BodyReader(Iap2ParameterList.parse(frame.payload))

        fun of(body: Iap2ParameterList): Iap2BodyReader = Iap2BodyReader(body)

        /** Confere que a mensagem é a esperada, sem o chamador ter de comparar id na mão. */
        fun of(endpoint: Iap2Endpoint, frame: Iap2Frame): Iap2BodyReader {
            require(frame.messageId == endpoint.id) {
                "A mensagem 0x${frame.messageId.toString(16)} não é ${endpoint.name}"
            }
            return of(frame)
        }
    }
}
