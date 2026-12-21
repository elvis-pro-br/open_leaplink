package com.leaplink.app.carlinkit.transport

import com.leaplink.app.carlinkit.protocol.CarlinkitWire

/**
 * Lê quadros inteiros (cabeçalho + carga) do cano do dongle.
 *
 * Portado do laço de leitura de `UsbDeviceWrapper` do carlink_native, com duas
 * correções:
 *
 * - **Cada leitura pede só o que falta da mensagem atual.** O original lia a
 *   carga em blocos de 16 KiB num buffer intermediário; se uma transferência
 *   trouxesse o começo da mensagem seguinte, esse começo se perdia e a leitura
 *   desalinhava. Aqui a carga vai direto para o seu buffer, no deslocamento
 *   certo, e nunca se pede além do fim dela.
 * - **Um cabeçalho ruim não para tudo na primeira vez**, mas também não é
 *   ignorado para sempre: [MAX_BAD_HEADERS] seguidos e o fluxo é dado como
 *   perdido.
 */
class CarlinkitFrameReader(
    private val pipe: CarlinkitBytePipe,
    private val readTimeoutMs: Int = 500,
) {
    /** Um quadro. [payload] pode ser maior que [length]; só [length] bytes valem. */
    class Frame(val header: CarlinkitWire.Header, val payload: ByteArray) {
        val length: Int get() = header.length
    }

    sealed class Result {
        data class Received(val frame: Frame) : Result()

        /** Nada chegou no prazo de uma leitura. */
        data object Idle : Result()

        /** O fluxo está perdido; quem lê deve encerrar. */
        data class Broken(val reason: String) : Result()
    }

    private val header = ByteArray(CarlinkitWire.HEADER_SIZE)
    private var badHeaders = 0

    /**
     * Lê o próximo quadro. Volta [Result.Idle] se o cabeçalho não chegou no
     * prazo — o chamador decide quanto silêncio aceita.
     *
     * @param isActive conferido entre os pedaços de uma carga grande, para uma
     *        parada não esperar o quadro inteiro.
     */
    fun next(isActive: () -> Boolean = { true }): Result {
        val got = pipe.read(header, 0, header.size, readTimeoutMs)
        if (got <= 0) return Result.Idle
        if (got != header.size) return badHeader("cabeçalho incompleto: $got bytes")
        val parsed = try {
            CarlinkitWire.decodeHeader(header)
        } catch (e: CarlinkitWire.HeaderException) {
            return badHeader(e.message ?: "cabeçalho inválido")
        }
        badHeaders = 0
        if (parsed.length == 0) return Result.Received(Frame(parsed, EMPTY))
        val payload = ByteArray(parsed.length)
        var filled = 0
        var idleReads = 0
        while (filled < parsed.length && isActive()) {
            val read = pipe.read(payload, filled, parsed.length - filled, readTimeoutMs)
            if (read > 0) {
                filled += read
                idleReads = 0
            } else if (++idleReads >= MAX_IDLE_PAYLOAD_READS) {
                return Result.Broken(
                    "carga incompleta do tipo 0x%02X: %d de %d bytes".format(parsed.rawType, filled, parsed.length),
                )
            }
        }
        if (filled < parsed.length) return Result.Broken("leitura interrompida")
        return Result.Received(Frame(parsed, payload))
    }

    private fun badHeader(reason: String): Result {
        badHeaders++
        return if (badHeaders >= MAX_BAD_HEADERS) {
            Result.Broken("$badHeaders cabeçalhos inválidos seguidos ($reason)")
        } else {
            Result.Idle
        }
    }

    companion object {
        /** Cabeçalhos ruins seguidos antes de dar o fluxo por perdido. */
        const val MAX_BAD_HEADERS = 8

        /** Leituras vazias seguidas no meio de uma carga antes de desistir dela. */
        const val MAX_IDLE_PAYLOAD_READS = 4

        private val EMPTY = ByteArray(0)
    }
}
