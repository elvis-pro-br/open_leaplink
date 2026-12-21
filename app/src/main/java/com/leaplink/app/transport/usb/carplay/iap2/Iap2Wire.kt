package com.leaplink.app.transport.usb.carplay.iap2

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Um parâmetro do corpo de uma mensagem CSM do iAP2: `u16 comprimento | u16 id | payload`.
 *
 * Portado do xcertplay (`iap2/wire/Iap2Wire.kt`, GPL-3.0), sem mudança de formato.
 */
class Iap2Parameter(id: Int, payload: ByteArray) {
    val id: Int
    private val bytes: ByteArray

    init {
        require(id in 0..0xffff) { "id de parâmetro CSM tem de caber em u16" }
        require(payload.size <= Iap2CsmFramer.MAX_PARAM_BYTES - HEADER_BYTES) {
            "payload de parâmetro CSM passa de ${Iap2CsmFramer.MAX_PARAM_BYTES - HEADER_BYTES} bytes"
        }
        this.id = id
        bytes = payload.copyOf()
    }

    /** Cópia defensiva do payload, sem o cabeçalho do parâmetro. */
    val payload: ByteArray get() = bytes.copyOf()

    internal fun payloadView(): ByteArray = bytes

    override fun equals(other: Any?): Boolean =
        other is Iap2Parameter && id == other.id && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * id + bytes.contentHashCode()

    override fun toString(): String =
        "Iap2Parameter(id=0x${id.toString(16).padStart(4, '0')}, payload=${bytes.size} bytes)"

    companion object {
        const val HEADER_BYTES = 4
    }
}

/**
 * Os parâmetros de um corpo CSM, **em ordem**.
 *
 * É lista e não mapa de propósito: o CSM permite o mesmo id repetido e a ordem
 * no fio importa (grupos repetidos, como um componente por transporte). Use
 * [first] ou [all]; converter para mapa perde dado em silêncio.
 */
class Iap2ParameterList private constructor(
    private val parameters: List<Iap2Parameter>,
) {
    val size: Int get() = parameters.size

    fun isEmpty(): Boolean = parameters.isEmpty()

    fun asList(): List<Iap2Parameter> = parameters.toList()

    operator fun get(index: Int): Iap2Parameter = parameters[index]

    fun has(id: Int): Boolean = parameters.any { it.id == id }

    fun first(id: Int): Iap2Parameter? = parameters.firstOrNull { it.id == id }

    fun require(id: Int, description: String = "parâmetro 0x${id.toString(16).padStart(4, '0')}"): Iap2Parameter =
        first(id) ?: throw Iap2ProtocolException("Falta o $description obrigatório")

    fun all(id: Int): List<Iap2Parameter> = parameters.filter { it.id == id }

    fun encode(): ByteArray {
        val encoded = ByteArrayOutputStream()
        for (parameter in parameters) {
            val next = Iap2CsmFramer.encodeParam(parameter.id, parameter.payloadView())
            require(next.size <= MAX_BODY_BYTES - encoded.size()) {
                "Os parâmetros CSM codificados passam do limite de $MAX_BODY_BYTES bytes do corpo"
            }
            encoded.write(next)
        }
        return encoded.toByteArray()
    }

    override fun equals(other: Any?): Boolean =
        other is Iap2ParameterList && parameters == other.parameters

    override fun hashCode(): Int = parameters.hashCode()

    companion object {
        private const val MAX_BODY_BYTES =
            Iap2CsmFramer.MAX_FRAME_BYTES - Iap2CsmFramer.HEADER_BYTES

        val EMPTY: Iap2ParameterList = Iap2ParameterList(emptyList())

        fun of(parameters: Iterable<Iap2Parameter>): Iap2ParameterList =
            Iap2ParameterList(parameters.toList())

        fun of(vararg parameters: Iap2Parameter): Iap2ParameterList =
            of(parameters.asList())

        /**
         * Lê um corpo completo. Recusa cabeçalho truncado, comprimento inválido e
         * byte sobrando no fim — um corpo que não fecha exato é corrupção, não
         * extensão do protocolo.
         */
        fun parse(encoded: ByteArray): Iap2ParameterList {
            val parameters = ArrayList<Iap2Parameter>()
            var offset = 0
            while (offset < encoded.size) {
                if (encoded.size - offset < Iap2Parameter.HEADER_BYTES) {
                    throw Iap2ProtocolException("Cabeçalho de parâmetro CSM truncado")
                }
                val length = Iap2WireCodec.readU16(encoded, offset)
                if (length < Iap2Parameter.HEADER_BYTES || length > encoded.size - offset) {
                    throw Iap2ProtocolException("Comprimento de parâmetro CSM inválido: $length")
                }
                parameters += Iap2Parameter(
                    id = Iap2WireCodec.readU16(encoded, offset + 2),
                    payload = encoded.copyOfRange(
                        offset + Iap2Parameter.HEADER_BYTES,
                        offset + length,
                    ),
                )
                offset += length
            }
            return Iap2ParameterList(parameters)
        }
    }
}

/** Uma mensagem CSM (Control Session Message) do iAP2, já desenquadrada. */
class Iap2Frame(messageId: Int, payload: ByteArray) {
    val messageId: Int
    private val body: ByteArray

    init {
        require(messageId in 0..0xffff) { "id de mensagem CSM tem de caber em u16" }
        require(payload.size <= Iap2CsmFramer.MAX_BODY_BYTES) {
            "payload CSM passa de ${Iap2CsmFramer.MAX_BODY_BYTES} bytes"
        }
        this.messageId = messageId
        body = payload.copyOf()
    }

    /** Cópia defensiva do corpo, sem o cabeçalho CSM. */
    val payload: ByteArray get() = body.copyOf()

    fun body(): Iap2ParameterList = Iap2ParameterList.parse(body)

    /** Cópia defensiva da mensagem inteira, com o cabeçalho CSM de seis bytes. */
    fun encodedFrame(): ByteArray = Iap2CsmFramer.encodeFrame(messageId, body)

    override fun equals(other: Any?): Boolean =
        other is Iap2Frame && messageId == other.messageId && body.contentEquals(other.body)

    override fun hashCode(): Int = 31 * messageId + body.contentHashCode()

    override fun toString(): String =
        "Iap2Frame(messageId=0x${messageId.toString(16).padStart(4, '0')}, payload=${body.size} bytes)"
}

/** Valor CSM malformado, incompleto ou inválido. */
open class Iap2ProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)
