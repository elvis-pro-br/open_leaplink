package com.leaplink.app.transport.usb.carplay.airplay

/**
 * Restore short UDP reordering; do not replay duplicates.
 *
 * O que falta é avisado duas vezes: ao chegar um pacote à frente ([onMissing],
 * para pedir de novo ao iPhone) e ao desistir de esperar ([onSkipped], para quem
 * toca preencher o tempo). Sem preencher, cada perda de 18 pacotes (~384 ms, carro
 * 15/10) esvaziava o buffer da música e virava uma pausa para reencher, mais
 * longa que a perda.
 *
 * Com [retryNanos] ligado, o que continua faltando é pedido de novo, até
 * [maxRetries] vezes, antes de desistir. No teste32 (carro, 16/10) a central
 * buscava redes a cada 10 s e o pedido ou a resposta se perdia junto: os pacotes
 * sem resposta foram quase exatamente os que ficaram faltando.
 */
internal class RtpAudioReorderBuffer(
    private val deliver: (Packet) -> Unit,
    private val nowNanos: () -> Long = System::nanoTime,
    waitNanos: Long = 30_000_000L,
    maxPackets: Int = 16,
    /** Faltam [count] pacotes a partir de [first]: dá para pedir de novo. */
    private val onMissing: (first: Int, count: Int) -> Unit = { _, _ -> },
    /** Desistiu de [count] pacotes antes de [next]. */
    private val onSkipped: (count: Int, next: Packet) -> Unit = { _, _ -> },
) {
    data class Packet(val sequence: Int, val payload: ByteArray, val sample: Int, val arrivalNanos: Long = 0L)
    private val pending = HashMap<Int, Packet>()
    private var expected: Int? = null
    private var highest: Int? = null
    private var gapSince: Long? = null

    /** Um pedido de reenvio: [count] pacotes a partir de [first]. */
    private class Request(val first: Int, val count: Int, var askedAt: Long, var attempts: Int = 0)
    private val requests = ArrayDeque<Request>()

    /** Quanto esperar um pacote que falta; maior quando o iPhone reenvia. */
    @Volatile var waitNanos: Long = waitNanos
    @Volatile var maxPackets: Int = maxPackets
    /** Pedir de novo o que falta depois deste tempo; 0 desliga. */
    @Volatile var retryNanos: Long = 0L
    @Volatile var maxRetries: Int = 0
    var retriedPackets = 0L
        private set
    var missingPackets = 0L
        private set
    var lateOrDuplicate = 0L
        private set
    /** Chegou depois de dado como perdido: uma espera maior o teria aproveitado. */
    var latePackets = 0L
        private set
    /** Chegou de novo, já entregue ou já guardado: resposta em dobro a um pedido repetido. */
    var duplicatePackets = 0L
        private set
    /** Os últimos pacotes dados como perdidos, para separar atrasado de repetido. */
    private val recentlySkipped = LinkedHashSet<Int>()
    var heldAheadPackets = 0L
        private set
    val pendingPackets: Int get() = pending.size
    init { require(waitNanos > 0 && maxPackets > 0) }

    fun offer(packet: Packet) {
        val sequence = packet.sequence and 0xffff
        if (expected == null) expected = sequence
        val delta = (sequence - requireNotNull(expected)) and 0xffff
        if (delta >= 0x8000 || pending.containsKey(sequence)) {
            lateOrDuplicate++
            if (recentlySkipped.remove(sequence)) latePackets++ else duplicatePackets++
            return
        }
        val top = highest
        val ahead = if (top == null) 1 else (sequence - top) and 0xffff
        if (top == null || ahead in 1 until 0x8000) {
            if (top != null && ahead > 1) {
                val first = (top + 1) and 0xffff
                onMissing(first, ahead - 1)
                if (retryNanos > 0 && maxRetries > 0) requests.addLast(Request(first, ahead - 1, nowNanos()))
            }
            highest = sequence
        }
        if (delta > 0) heldAheadPackets++
        pending[sequence] = packet
        drainContiguous()
        if (pending.isNotEmpty() && gapSince == null) gapSince = nowNanos()
        if (pending.size > maxPackets) skipGap()
        poll()
    }

    fun poll() {
        retryMissing()
        val since = gapSince ?: return
        if (nowNanos() - since >= waitNanos) skipGap()
    }

    /** Pede de novo, em trechos contíguos, o que de cada pedido ainda falta. */
    private fun retryMissing() {
        if (requests.isEmpty()) return
        val next = expected ?: return
        val now = nowNanos()
        val iterator = requests.iterator()
        while (iterator.hasNext()) {
            val request = iterator.next()
            // Já entregue ou dado como perdido: atrás do próximo esperado.
            val still = (0 until request.count).map { (request.first + it) and 0xffff }
                .filter { ((it - next) and 0xffff) < 0x8000 && !pending.containsKey(it) }
            if (still.isEmpty() || retryNanos <= 0) { iterator.remove(); continue }
            if (now - request.askedAt < retryNanos) continue
            var runStart = still[0]
            var runLength = 1
            for (i in 1..still.size) {
                if (i < still.size && still[i] == ((runStart + runLength) and 0xffff)) { runLength++; continue }
                onMissing(runStart, runLength)
                if (i < still.size) { runStart = still[i]; runLength = 1 }
            }
            retriedPackets += still.size
            request.askedAt = now
            if (++request.attempts >= maxRetries) iterator.remove()
        }
    }

    private fun skipGap() {
        val next = requireNotNull(expected)
        val nearest = pending.keys.minByOrNull { (it - next) and 0xffff } ?: return
        val skipped = ((nearest - next) and 0xffff)
        missingPackets += skipped.toLong()
        for (i in maxOf(0, skipped - MAX_REMEMBERED_SKIPS) until skipped) recentlySkipped.add((next + i) and 0xffff)
        while (recentlySkipped.size > MAX_REMEMBERED_SKIPS) recentlySkipped.remove(recentlySkipped.first())
        expected = nearest
        onSkipped(skipped, requireNotNull(pending[nearest]))
        drainContiguous()
        gapSince = if (pending.isEmpty()) null else nowNanos()
    }

    private fun drainContiguous() {
        while (true) {
            val next = expected ?: break
            val packet = pending.remove(next) ?: break
            expected = (next + 1) and 0xffff
            deliver(packet)
        }
        if (pending.isEmpty()) gapSince = null
    }

    private companion object {
        /** ~11 s de música: mais que qualquer reenvio tardio. */
        const val MAX_REMEMBERED_SKIPS = 512
    }
}
