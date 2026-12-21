package com.leaplink.app.transport.usb.carplay

/**
 * Remonta os blocos NTB16 que chegam do bulk IN do NCM e entrega os quadros.
 *
 * Port do `drainFrames` do DiPlay 0.2.20 (#575, #478), separado do [NcmUsbBridge]
 * para ser testável sem Android. Duas diferenças para a versão antiga, que o
 * LeapLink herdou do DiPlay 0.2.15:
 *
 * 1. **O pad de pacote curto é opcional.** Um bloco de tamanho múltiplo do pacote
 *    USB pode terminar com um ZLP (nenhum byte) ou com um byte zero. A versão
 *    antiga esperava sempre o byte e, com ZLP, comia o primeiro byte do cabeçalho
 *    seguinte — o próximo bloco não começava mais com "NCMH" e a sessão caía. Foi
 *    o que o C10 mostrou em 15/10 com o iPhone16,2 no iOS 27.0.1, em toda tentativa.
 * 2. **Um bloco danificado não derruba a sessão.** O Android entrega uma
 *    transferência que falhou no meio como se tivesse terminado, e o fluxo pode
 *    desalinhar. Como o `cdc_ncm` do Linux, os bytes ruins são descartados até o
 *    próximo cabeçalho NTB16 plausível; o TCP reenvia o que se perdeu. Só dano
 *    repetido ([MAX_RESYNCS_PER_WINDOW] em [RESYNC_WINDOW_NANOS]) ainda falha.
 *
 * O tamanho do pacote vem do endpoint: um link full-speed usa 64 bytes, não 512.
 */
internal class NcmBlockAssembler(
    private val usbPacketSize: Int,
    private val onDiagnostic: (String) -> Unit,
    /** Monta (e registra) a falha da sessão; o assembler a lança. */
    private val failSession: (String) -> Exception,
    private val nowNanos: () -> Long = System::nanoTime,
    /** O iPhone mandou NTB32 (ou trocou de dialeto); quem envia passa a responder nele. */
    private val onNtb32: (Ntb32Codec.Format) -> Unit = {},
) {
    private var ntb32: Ntb32Codec.Format? = null
    private var buffered = ByteArray(0)
    private var bufferedSize = 0
    private var optionalShortPacketPad = false
    private val resyncTimes = ArrayDeque<Long>()
    private var resyncCount = 0
    private var resyncReason: String? = null
    private var resyncSkipped = 0

    fun append(source: ByteArray, length: Int) {
        val required = bufferedSize + length
        if (required > buffered.size) {
            val capacity = maxOf(required, maxOf(MIN_CAPACITY, buffered.size * 2))
            val grown = ByteArray(capacity)
            buffered.copyInto(grown, 0, 0, bufferedSize)
            buffered = grown
        }
        source.copyInto(buffered, bufferedSize, 0, length)
        bufferedSize += length
    }

    /** Entrega a [onFrame] os quadros de todo bloco completo já recebido, cada um num array próprio. */
    fun drain(onFrame: (ByteArray) -> Unit) = drainInPlace { block, start, length ->
        onFrame(block.copyOfRange(start, start + length))
    }

    /**
     * Como [drain], **sem copiar**: ([buffer], início, tamanho) apontam para o buffer interno e
     * só valem durante a chamada (28/10/2026: a entrada do NCM escreve direto no túnel).
     */
    fun drainInPlace(onFrame: (ByteArray, Int, Int) -> Unit) {
        while (true) {
            // wBlockLength descreve o NTB inteiro. Uma transferência alinhada ao pacote
            // pode terminar num ZLP (nenhum byte) ou num byte zero que força o pacote
            // curto: não esperar esse byte nem comer o cabeçalho seguinte como pad. O
            // estado sobrevive quando o pad ou o cabeçalho chegam noutra leitura.
            if (optionalShortPacketPad && bufferedSize > 0) {
                optionalShortPacketPad = false
                when (buffered[0].toInt() and 0xff) {
                    0 -> discard(1)
                    Ntb16Codec.NTH16_SIG and 0xff, Ntb32Codec.NTH32_SIG and 0xff -> Unit // validado abaixo
                    else -> if (!resynchronize("pad de pacote curto NTB16 inválido")) return
                }
            }
            if (bufferedSize < NTH16_LENGTH) return
            val signature = readU32(0)
            if (Ntb32Codec.isNth32Signature(signature)) {
                if (bufferedSize < Ntb32Codec.NTH_LENGTH) return
                val blockLength32 = readU32(8)
                if (readU16(4) != Ntb32Codec.NTH_LENGTH || blockLength32 < MIN_BLOCK32_LENGTH || blockLength32 > MAX_BLOCK32_LENGTH) {
                    if (!resynchronize("cabeçalho NTB32 inválido")) return
                    continue
                }
                if (bufferedSize < blockLength32) return
                Ntb32Codec.formatOf(buffered, 0, blockLength32)?.let { format ->
                    if (format != ntb32) {
                        ntb32 = format
                        runCatching {
                            onDiagnostic("ncm blocos NTB32 do iPhone: nth=${sigText(format.nthSignature)} " +
                                "ndp=${sigText(format.ndpSignature)}; respondendo no mesmo formato")
                        }
                        onNtb32(format)
                    }
                }
                Ntb32Codec.forEachDatagram(buffered, 0, blockLength32, onFrame)
                discard(blockLength32)
                optionalShortPacketPad = blockLength32 % usbPacketSize == 0
                finishResync()
                continue
            }
            if (signature != Ntb16Codec.NTH16_SIG) {
                if (!resynchronize("o buffer de leitura NCM não começa com cabeçalho NTB16")) return
                continue
            }
            val blockLength = readU16(8)
            if (blockLength < MIN_BLOCK_LENGTH) {
                if (!resynchronize("comprimento de bloco NTB16 inválido $blockLength")) return
                continue
            }
            if (bufferedSize < blockLength) return
            Ntb16Codec.forEachDatagram(buffered, 0, blockLength, onFrame)
            discard(blockLength)
            optionalShortPacketPad = blockLength % usbPacketSize == 0
            finishResync()
        }
    }

    /**
     * Descarta até o próximo cabeçalho plausível. `false` enquanto nenhum chegou;
     * dano que se repete falha a sessão, como antes.
     */
    private fun resynchronize(reason: String): Boolean {
        if (resyncReason == null) {
            val now = nowNanos()
            while (resyncTimes.isNotEmpty() && now - resyncTimes.first() > RESYNC_WINDOW_NANOS) resyncTimes.removeFirst()
            if (resyncTimes.size >= MAX_RESYNCS_PER_WINDOW) throw failSession("$reason (repetido)")
            resyncTimes.addLast(now)
            resyncCount++
            resyncReason = reason
            resyncSkipped = 0
            // Os bytes que vieram no lugar do cabeçalho: sem eles, um formato inteiro
            // diferente (NTB32, por exemplo) seria descartado em silêncio.
            if (resyncCount <= LOGGED_RESYNCS) {
                val looksNtb32 = bufferedSize >= 4 && Ntb32Codec.isNth32Signature(readU32(0))
                runCatching {
                    onDiagnostic("ncm bloco inválido: $reason; bytes=$bufferedSize início=${hex(0, 16)}" +
                        if (looksNtb32) " (assinatura NTB32)" else "")
                }
            }
        }
        val next = (1..bufferedSize - NTH16_LENGTH).firstOrNull(::plausibleHeaderAt)
        // Sem cabeçalho, guarda os bytes que ainda podem ser o começo de um.
        val skipped = next ?: (bufferedSize - (NTH16_LENGTH - 1)).coerceAtLeast(0)
        discard(skipped)
        resyncSkipped += skipped
        return next != null
    }

    private fun finishResync() {
        val reason = resyncReason ?: return
        resyncReason = null
        if (resyncCount <= LOGGED_RESYNCS || resyncCount % 50 == 0) {
            runCatching { onDiagnostic("ncm ressincronizado depois de: $reason; descartados=$resyncSkipped ressincronizações=$resyncCount") }
        }
    }

    /** Mais estrito que o caminho normal, para bytes de dados não passarem por cabeçalho. */
    private fun plausibleHeaderAt(offset: Int): Boolean {
        val signature = readU32(offset)
        if (Ntb32Codec.isNth32Signature(signature)) {
            if (offset + Ntb32Codec.NTH_LENGTH > bufferedSize) return false
            val blockLength = readU32(offset + 8)
            val ndpIndex = readU32(offset + 12)
            return readU16(offset + 4) == Ntb32Codec.NTH_LENGTH &&
                blockLength in MIN_BLOCK32_LENGTH..MAX_BLOCK32_LENGTH &&
                ndpIndex >= Ntb32Codec.NTH_LENGTH && ndpIndex % 4 == 0 && ndpIndex + 16 <= blockLength
        }
        if (signature != Ntb16Codec.NTH16_SIG) return false
        val headerLength = readU16(offset + 4)
        val blockLength = readU16(offset + 8)
        val ndpIndex = readU16(offset + 10)
        return headerLength == NTH16_LENGTH && blockLength >= MIN_BLOCK_LENGTH &&
            ndpIndex >= NTH16_LENGTH && ndpIndex % 4 == 0 && ndpIndex + 8 <= blockLength
    }

    private fun sigText(value: Int): String =
        (0 until 4).map { ((value ushr (8 * it)) and 0xff).toChar() }
            .joinToString("") { if (it in ' '..'~') it.toString() else "?" }

    private fun hex(offset: Int, limit: Int): String =
        (offset until minOf(bufferedSize, offset + limit)).joinToString("") { "%02x".format(buffered[it].toInt() and 0xff) }

    private fun discard(count: Int) {
        if (count <= 0) return
        buffered.copyInto(buffered, 0, count, bufferedSize)
        bufferedSize -= count
    }

    private fun readU16(offset: Int): Int =
        (buffered[offset].toInt() and 0xff) or ((buffered[offset + 1].toInt() and 0xff) shl 8)

    private fun readU32(offset: Int): Int =
        readU16(offset) or (readU16(offset + 2) shl 16)

    companion object {
        const val NTH16_LENGTH = 12
        private const val MIN_BLOCK32_LENGTH = 32
        /** Teto de sanidade: um NTB nunca passa de 64 KiB neste link. */
        private const val MAX_BLOCK32_LENGTH = 65_536
        private const val MIN_BLOCK_LENGTH = 28
        private const val MIN_CAPACITY = 32 * 1024
        const val MAX_RESYNCS_PER_WINDOW = 16
        const val RESYNC_WINDOW_NANOS = 10_000_000_000L
        private const val LOGGED_RESYNCS = 5
    }
}
