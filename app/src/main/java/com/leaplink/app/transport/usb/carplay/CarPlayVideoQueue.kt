package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.transport.usb.carplay.airplay.VideoCodec
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A fila entre a leitura do TCP de tela e o decoder, com a cadeia de referência
 * explícita.
 *
 * ## Por que existe
 *
 * Sem ela, o `MediaCodecDecoder.onFrame` rodava na própria thread que lê o socket
 * de tela: cada espera por buffer de entrada (até 16 ms) e cada reconfiguração
 * (centenas de ms) parava a leitura e empilhava mídia no TCP — atraso que depois
 * sai em rajada. Aqui a leitura só enfileira; quem espera o codec é outra thread.
 *
 * ## O contrato de referência
 *
 * Um quadro que não é ponto de entrada (IDR/CRA) depende dos anteriores. Descartar
 * um quadro — por fila cheia ou por idade — **quebra a cadeia**: os seguintes, até o
 * próximo ponto de entrada, decodificariam blocos que se espalham pela tela. Então
 * toda perda aqui:
 *
 * 1. leva junto os dependentes já na fila (até o último ponto de entrada nela, que
 *    é preservado), e
 * 2. se não sobrou ponto de entrada, fecha a porta: os próximos quadros comuns são
 *    descartados até chegar um, e [awaitingRandomAccess] fica ligado para quem pede
 *    o `forceKeyFrame`.
 *
 * Configuração de codec nunca é descartada por idade ou orçamento: sem ela nada
 * decodifica. Mas é **substituível** (R2-11): uma configuração nova tira da fila a
 * anterior ainda não entregue e os quadros dela, e abre cadeia nova. Ela carrega o
 * codec (R2-07): quem a aplica é o worker, na ordem da fila, nunca a thread de
 * recepção mexendo no decoder por fora.
 *
 * A pausa (fim do fluxo de tela) também é um item: o dono do decoder a executa
 * depois do que já estava em curso, e nunca em paralelo com uma entrega.
 *
 * Com isso a fila inteira é limitada: no máximo uma configuração, uma pausa e os
 * quadros dentro de [maxFrames]/[maxBytes].
 *
 * ## Limites
 *
 * Contagem, bytes **e idade**: quantidade sozinha deixaria quadros velhos na tela
 * depois de uma pausa do codec. A idade é medida do instante em que o corpo chegou
 * ao instante em que o decoder o pegaria. Os valores padrão são de partida; o
 * ajuste fino é medido no C10 (ver `docs/PORTING-CARPLAY.md`).
 *
 * JVM puro e sem threads próprias: a ponte é dona da thread que consome.
 */
internal class CarPlayVideoQueue(
    private val maxFrames: Int = DEFAULT_MAX_FRAMES,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxAgeNanos: Long = DEFAULT_MAX_AGE_NANOS,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    sealed interface Item {
        class Config(val data: ByteArray, val codec: VideoCodec) : Item

        /** Fim do fluxo de tela: o dono do decoder pausa, em ordem. */
        data object Pause : Item
        /**
         * Os primeiros [length] bytes de [data]. Com [payload] (array do pool, item 7 de
         * docs/CABO-GC-USB-20261028.md), quem tira o quadro da fila o devolve com [release]
         * depois do decoder; a fila devolve os que ela mesma descarta.
         */
        class Frame(
            val data: ByteArray,
            val randomAccess: Boolean,
            val ptsMs: Long,
            val arrivalNanos: Long,
            val senderNanos: Long = 0L,
            val length: Int = data.size,
            private val payload: com.leaplink.app.transport.usb.carplay.airplay.VideoPayload? = null,
        ) : Item {
            fun release() { payload?.release() }
        }
    }

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val items = ArrayDeque<Item>()
    private var queuedBytes = 0L
    private var closed = false

    /** Contadores para o log; lidos sem trava, aproximados de propósito. */
    @Volatile var droppedFrames = 0L
        private set
    @Volatile var chainBreaks = 0L
        private set
    @Volatile var maxObservedAgeMs = 0L
        private set
    @Volatile var capacityBreaks = 0L
        private set
    @Volatile var ageBreaks = 0L
        private set
    @Volatile var decoderBreaks = 0L
        private set
    @Volatile var waitingForKeyFrameDrops = 0L
        private set
    @Volatile var resetDrops = 0L
        private set

    /** A cadeia está quebrada e só um ponto de entrada a reabre. */
    @Volatile var awaitingRandomAccess = true
        private set

    fun offerConfig(data: ByteArray, codec: VideoCodec) = lock.withLock {
        if (closed) return
        // Codec novo, cadeia nova: o que estava pendente pertence à configuração velha
        // — inclusive uma configuração anterior ainda não entregue.
        dropFramesWhere { true }
        items.removeAll { it is Item.Config }
        items.addLast(Item.Config(data, codec))
        awaitingRandomAccess = true
        notEmpty.signal()
    }

    /**
     * O fluxo de tela acabou: nada pendente dele vale mais. Esvazia a fila e põe
     * uma pausa, para o worker executá-la depois do que já estiver entregando.
     */
    fun offerPause() = lock.withLock {
        if (closed) return
        dropFramesWhere { true }
        items.removeAll { it is Item.Config || it is Item.Pause }
        items.addLast(Item.Pause)
        awaitingRandomAccess = true
        notEmpty.signal()
    }

    /**
     * O decoder falhou numa entrega: a cadeia que ele tinha acabou. Os pendentes
     * dependentes saem, e só um ponto de entrada reabre (R2-06).
     */
    fun invalidateChain() = lock.withLock {
        if (closed) return
        // A mesma regra da perda por fila: fica o último ponto de entrada pendente e o
        // que vem depois dele; sem ele, a porta fecha até o próximo.
        decoderBreaks++
        breakChain()
    }

    /** Itens pendentes de qualquer tipo, para o log e os testes. */
    val pendingItems: Int get() = lock.withLock { items.size }

    /** `false` se o quadro foi descartado por esperar ponto de entrada. */
    fun offerFrame(data: ByteArray, randomAccess: Boolean, ptsMs: Long, arrivalNanos: Long, senderNanos: Long = 0L): Boolean =
        offerFrame(Item.Frame(data, randomAccess, ptsMs, arrivalNanos, senderNanos))

    /** Como o de cima; a fila fica com [frame] e o devolve ao pool se o descartar (inclusive aqui). */
    fun offerFrame(frame: Item.Frame): Boolean = lock.withLock {
        if (closed) {
            frame.release()
            return false
        }
        if (!frame.randomAccess && awaitingRandomAccess) {
            droppedFrames++
            waitingForKeyFrameDrops++
            frame.release()
            return false
        }
        if (frame.randomAccess) awaitingRandomAccess = false
        items.addLast(frame)
        queuedBytes += frame.length
        if (frameCount() > maxFrames || queuedBytes > maxBytes) {
            capacityBreaks++
            breakChain()
        }
        notEmpty.signal()
        true
    }

    /**
     * O próximo item para o decoder, ou `null` se nada chegou em [timeoutNanos] (ou a
     * fila fechou). Um quadro velho demais quebra a cadeia aqui, na saída.
     */
    fun take(timeoutNanos: Long): Item? {
        lock.lock()
        try {
            var remaining = timeoutNanos
            while (!closed) {
                val head = items.firstOrNull()
                if (head == null) {
                    if (remaining <= 0L) return null
                    remaining = notEmpty.awaitNanos(remaining)
                    continue
                }
                if (head is Item.Frame) {
                    val ageNanos = nowNanos() - head.arrivalNanos
                    val ageMs = TimeUnit.NANOSECONDS.toMillis(ageNanos)
                    if (ageMs > maxObservedAgeMs) maxObservedAgeMs = ageMs
                    if (ageNanos > maxAgeNanos) {
                        ageBreaks++
                        breakChain()
                        continue
                    }
                    queuedBytes -= head.length
                }
                items.removeFirst()
                return head
            }
            return null
        } finally {
            lock.unlock()
        }
    }

    fun close() = lock.withLock {
        closed = true
        items.forEach { if (it is Item.Frame) it.release() }
        items.clear()
        queuedBytes = 0
        notEmpty.signalAll()
    }

    /**
     * A perda: tudo o que depende do que sai vai junto. Se há um ponto de entrada
     * na fila, ele e o que vem depois dele ficam (a cadeia recomeça ali); senão a
     * fila de quadros esvazia e a porta fecha até o próximo.
     */
    private fun breakChain() {
        chainBreaks++
        val lastRandomAccess = items.indexOfLast { it is Item.Frame && it.randomAccess }
        // O ponto de entrada mais novo só é preservado se ele mesmo não estourar o
        // orçamento — senão a fila continuaria cheia e velha.
        var keepFrom = if (lastRandomAccess >= 0 && !headIsTooOld(lastRandomAccess)) lastRandomAccess else items.size
        // E só se o que fica cabe: um ponto de entrada seguido de quadros demais
        // deixaria a fila acima do teto para sempre.
        val kept = items.subList(keepFrom, items.size).filterIsInstance<Item.Frame>()
        if (kept.size > maxFrames || kept.sumOf { it.length.toLong() } > maxBytes) keepFrom = items.size
        var index = 0
        val iterator = items.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (index < keepFrom && item is Item.Frame) {
                iterator.remove()
                queuedBytes -= item.length
                droppedFrames++
                item.release()
            }
            index++
        }
        // Sobrou um ponto de entrada na fila: a cadeia recomeça nele. Não sobrou: porta fechada.
        awaitingRandomAccess = items.none { it is Item.Frame && it.randomAccess }
    }

    private fun headIsTooOld(index: Int): Boolean {
        val frame = items[index] as Item.Frame
        return nowNanos() - frame.arrivalNanos > maxAgeNanos
    }

    private fun dropFramesWhere(predicate: (Item.Frame) -> Boolean) {
        val iterator = items.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item is Item.Frame && predicate(item)) {
                iterator.remove()
                queuedBytes -= item.length
                droppedFrames++
                resetDrops++
                item.release()
            }
        }
    }

    private fun frameCount(): Int = items.count { it is Item.Frame }

    companion object {
        /** ~100 ms a 60 FPS: mais que isso na fila já é atraso visível. */
        const val DEFAULT_MAX_FRAMES = 6
        /** Burst capacity only; the same 150 ms age bound still applies to wireless video. */
        const val WIRELESS_MAX_FRAMES = 12
        const val DEFAULT_MAX_BYTES = 8L * 1024 * 1024
        /** Um quadro que esperou mais que isto já não é "agora". */
        val DEFAULT_MAX_AGE_NANOS: Long = com.leaplink.app.video.VideoInputPump.MAX_FRAME_AGE_NANOS
    }
}
