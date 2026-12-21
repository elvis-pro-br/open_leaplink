package com.leaplink.app.transport.usb.carplay

/** Um quadro USBMUX já desenquadrado. */
internal data class UsbMuxFrame(
    val protocol: Int,
    val length: Int,
    val word8: Int,
    val sequence: Int,
    val payload: ByteArray,
)

/**
 * Desenquadrador incremental do USBMUX v2.
 *
 * Um `bulkTransfer` não devolve um quadro: devolve **bytes**. Um quadro pode vir
 * partido em duas leituras, e duas leituras podem trazer três quadros. Esta
 * classe acumula e entrega um quadro completo por chamada de [takeFrame], ou
 * `null` enquanto faltar byte. O chamador serializa o acesso com o próprio
 * lock de estado do USBMUX — não há sincronização aqui dentro.
 *
 * ## A quirk que justifica metade deste arquivo
 *
 * Algumas respostas do iOS vêm com **quatro bytes de padding na frente** do
 * quadro seguinte. Isso foi capturado no iOS 27 depois de um `VERSION` e depois
 * de respostas TCP válidas (inclusive com payload). Um desenquadrador ingênuo lê
 * o comprimento, acha um número absurdo e aborta a sessão.
 *
 * O conserto **não** é varrer o buffer procurando um header plausível — isso
 * transformaria um quadro partido legítimo em corrupção silenciosa. O que é
 * feito aqui é estreito de propósito:
 *
 * - só o **único** limite de 4 bytes é elegível, e só imediatamente depois de um
 *   quadro que sabidamente pode carregar esse padding ([canHaveOptionalReplyPadding]);
 * - o alvo depois do padding tem de **validar como quadro de verdade**: ou TCP
 *   com header coerente e portas não-zero, ou o quadro de diagnóstico capturado,
 *   com payload inteiro conferido;
 * - faltando byte para decidir, devolve `null` e **deixa os bytes no lugar**. Um
 *   timeout aqui é preferível a descartar um quadro partido legítimo.
 *
 * Fora dessa janela, comprimento inválido é [CarPlayUsbException.Protocol] — e
 * é o certo: repetir daria o mesmo, e o valor está no registro.
 *
 * Portado do xcertplay (`transport/UsbMuxFrameBuffer.kt`, GPL-3.0). A lógica de
 * protocolo foi mantida byte a byte; só os nomes e o registro foram
 * reenquadrados. Ver `docs/PORTING-CARPLAY.md` seção 3.
 */
internal class UsbMuxFrameBuffer(private val diagnostic: (String) -> Unit = {}) {

    private var bytes = ByteArray(0)
    private var optionalReplyPadding: UsbMuxFrame? = null
    private var paddingReports = 0
    private var lastUsbReadBytes = 0

    /** Quantos bytes ainda não formaram quadro. */
    val bufferedBytes: Int get() = bytes.size

    /** Acumula o resultado de uma leitura USB. */
    fun append(transfer: ByteArray) {
        lastUsbReadBytes = transfer.size
        bytes += transfer
    }

    /**
     * O próximo quadro completo, ou `null` enquanto faltar byte.
     *
     * @throws CarPlayUsbException.Protocol se o comprimento declarado for
     *   inválido e não couber na janela de padding descrita na classe.
     */
    fun takeFrame(): UsbMuxFrame? {
        if (bytes.size < HEADER_BYTES) return null
        var length = readU32(bytes, 4)
        if (length !in HEADER_BYTES..MAX_FRAME_BYTES) {
            val previous = optionalReplyPadding
            // Janela estreita de recuperação: ver o KDoc da classe. Um header
            // normal (ou partido) no offset zero é sempre preservado.
            if (previous != null && readU32(bytes, 0) != PROTOCOL_TCP &&
                bytes.size < PADDING_BYTES + HEADER_BYTES
            ) {
                return null
            }
            val followingProtocol = readU32(bytes, PADDING_BYTES)
            val followingLength = readU32(bytes, PADDING_BYTES + 4)
            val candidateHeader = previous != null && readU32(bytes, 0) != PROTOCOL_TCP &&
                readU32(bytes, PADDING_BYTES + 8) == CAPTURED_REPLY_MAGIC
            val validTarget = when {
                candidateHeader && followingProtocol == PROTOCOL_TCP &&
                    followingLength in (HEADER_BYTES + TCP_HEADER_BYTES)..MAX_FRAME_BYTES -> {
                    if (bytes.size < PADDING_BYTES + HEADER_BYTES + TCP_HEADER_BYTES) return null
                    val tcpHeaderBytes =
                        ((bytes[PADDING_BYTES + HEADER_BYTES + 12].toInt() ushr 4) and 0x0F) * 4
                    tcpHeaderBytes in TCP_HEADER_BYTES..(followingLength - HEADER_BYTES) &&
                        readU16(bytes, PADDING_BYTES + HEADER_BYTES) != 0 &&
                        readU16(bytes, PADDING_BYTES + HEADER_BYTES + 2) != 0
                }
                candidateHeader && followingProtocol == PROTOCOL_DIAGNOSTIC &&
                    followingLength in (HEADER_BYTES + 2)..(HEADER_BYTES + MAX_DIAGNOSTIC_PAYLOAD_BYTES) -> {
                    // O padding também foi capturado antes/depois do protocolo 1.
                    // Confere o payload inteiro antes de recuperar; incompleto,
                    // devolve null e não toca nos bytes.
                    if (bytes.size < PADDING_BYTES + followingLength) return null
                    isCapturedDiagnosticPayload(
                        bytes, PADDING_BYTES + HEADER_BYTES, followingLength - HEADER_BYTES,
                    )
                }
                else -> false
            }
            if (previous != null && validTarget) {
                bytes = bytes.copyOfRange(PADDING_BYTES, bytes.size)
                optionalReplyPadding = null
                if (paddingReports++ < MAX_PADDING_REPORTS) {
                    report(
                        "USBMUX optional reply padding skipped bytes=$PADDING_BYTES " +
                            "previousProtocol=${previous.protocol} previousLength=${previous.length} " +
                            "nextProtocol=$followingProtocol nextLength=$followingLength " +
                            "lastUsbReadBytes=$lastUsbReadBytes bufferedBytes=${bytes.size}",
                    )
                }
                if (bytes.size < HEADER_BYTES) return null
                length = readU32(bytes, 4)
            } else {
                report(
                    "USBMUX framing rejected declaredLength=$length bufferedBytes=${bytes.size} " +
                        "lastUsbReadBytes=$lastUsbReadBytes optionalReplyPadding=${previous != null}",
                )
                throw CarPlayUsbException.Protocol("Invalid USBMUX frame length $length")
            }
        }
        if (bytes.size < length) return null
        val frame = UsbMuxFrame(
            protocol = readU32(bytes, 0),
            length = length,
            word8 = readU32(bytes, 8),
            sequence = ((bytes[12].toInt() and 0xFF) shl 8) or (bytes[13].toInt() and 0xFF),
            payload = bytes.copyOfRange(HEADER_BYTES, length),
        )
        bytes = bytes.copyOfRange(length, bytes.size)
        optionalReplyPadding = frame.takeIf(::canHaveOptionalReplyPadding)
        return frame
    }

    /**
     * Este quadro é de um tipo depois do qual o padding de 4 bytes já foi visto?
     *
     * Só três formas qualificam, todas capturadas: o `VERSION` de 20 bytes com
     * `word8 == 2`, o quadro de diagnóstico com o magic de resposta, e o TCP com
     * o magic e header coerente. Qualquer outra coisa **não** abre a janela.
     */
    private fun canHaveOptionalReplyPadding(frame: UsbMuxFrame): Boolean {
        if (frame.protocol == PROTOCOL_VERSION && frame.length == VERSION_BYTES && frame.word8 == 2) {
            return true
        }
        if (frame.protocol == PROTOCOL_DIAGNOSTIC && frame.word8 == CAPTURED_REPLY_MAGIC) {
            return isCapturedDiagnosticPayload(frame.payload, 0, frame.payload.size)
        }
        if (frame.protocol != PROTOCOL_TCP || frame.word8 != CAPTURED_REPLY_MAGIC ||
            frame.payload.size < TCP_HEADER_BYTES
        ) {
            return false
        }
        val tcpHeaderBytes = ((frame.payload[12].toInt() ushr 4) and 0x0F) * 4
        return tcpHeaderBytes in TCP_HEADER_BYTES..frame.payload.size &&
            readU16(frame.payload, 0) != 0 && readU16(frame.payload, 2) != 0
    }

    /** Só o subtipo de diagnóstico capturado seguido de ASCII imprimível limitado. */
    private fun isCapturedDiagnosticPayload(source: ByteArray, offset: Int, length: Int): Boolean =
        length in 2..MAX_DIAGNOSTIC_PAYLOAD_BYTES &&
            source[offset].toInt() == DIAGNOSTIC_TEXT_SUBTYPE &&
            (offset + 1 until offset + length).all { source[it].toInt() in 0x20..0x7E }

    private fun report(line: String) {
        runCatching { diagnostic(line) }
    }

    private fun readU16(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xFF) shl 8) or (source[offset + 1].toInt() and 0xFF)

    private fun readU32(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xFF) shl 24) or
            ((source[offset + 1].toInt() and 0xFF) shl 16) or
            ((source[offset + 2].toInt() and 0xFF) shl 8) or
            (source[offset + 3].toInt() and 0xFF)

    internal companion object {
        const val HEADER_BYTES = 16
        const val TCP_HEADER_BYTES = 20
        const val MAX_FRAME_BYTES = 65_536
        const val VERSION_BYTES = 20
        const val PADDING_BYTES = 4
        const val MAX_PADDING_REPORTS = 4
        const val PROTOCOL_VERSION = 0
        const val PROTOCOL_DIAGNOSTIC = 1
        const val PROTOCOL_TCP = 6
        const val DIAGNOSTIC_TEXT_SUBTYPE = 4
        const val MAX_DIAGNOSTIC_PAYLOAD_BYTES = 1_024
        val CAPTURED_REPLY_MAGIC = 0xFACEFACE.toInt()
    }
}
