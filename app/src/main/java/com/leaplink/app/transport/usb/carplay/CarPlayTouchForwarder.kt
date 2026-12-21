package com.leaplink.app.transport.usb.carplay

import android.view.MotionEvent
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.input.TouchForwarder
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayContact
import java.io.Closeable
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Onde o vídeo é **desenhado** dentro da Surface, em pixels da Surface. Quem
 * desenha (a tela de projeção) é quem sabe: barras da LeapOS, SmartDock, recorte.
 */
data class TouchContentRect(val left: Float, val top: Float, val width: Float, val height: Float)

/**
 * O dedo do usuário virando relatório HID do CarPlay.
 *
 * Implementa o mesmo [TouchForwarder] do Android Auto de propósito: a tela de
 * projeção já entrega `(evento, tamanho da Surface, tamanho do vídeo)` por essa
 * interface, então o CarPlay entra sem que a UI saiba qual protocolo está ativo.
 *
 * ## Nunca na thread da UI
 *
 * Mandar o relatório é escrever num socket cifrado, sob a trava do canal de
 * eventos. Na thread de UI isso é gesto travado por socket lento e, conforme a
 * política da thread, `NetworkOnMainThreadException` — que a sessão leria como
 * falha do canal e derrubaria a mídia. Então [onTouch] só converte o evento em
 * contatos **imutáveis** (o `MotionEvent` é reciclado pelo sistema depois da
 * chamada) e enfileira; quem envia é uma thread própria, em ordem.
 *
 * A fila tem teto **rígido** ([MAX_PENDING]) e funde movimentos: um MOVE pendente
 * é substituído pelo MOVE mais novo, porque o relatório é de **estado** e só o
 * último importa. Cheia, ela primeiro descarta movimentos velhos; se só restam
 * DOWN/UP, colapsa tudo num único relatório com o estado mais novo **mais a
 * soltura** de todo dedo que saiu no meio (R2-11) — o iPhone pula estados
 * intermediários, mas nunca fica com um dedo preso.
 *
 * ## Coordenada normalizada, pelo retângulo desenhado
 *
 * O CarPlay recebe 0..1 e a `AirPlayMediaSession` multiplica pelo tamanho anunciado
 * no `/info`. A conta usa o retângulo onde o vídeo está **de fato** na Surface:
 * [contentRect] quando a tela informa, senão o encaixe com proporção preservada,
 * centralizado (letterbox). A escala linear antiga só acertava quando Surface e
 * vídeo tinham a mesma proporção. Toque fora do retângulo (na faixa preta) vai
 * para a borda mais próxima.
 *
 * ## Relatório de estado, não de evento
 *
 * Um `ACTION_POINTER_UP` manda o dedo que sai com `down=false` **junto** com os que
 * ficam; só o relatório seguinte o omite.
 *
 * ## Fim da sessão (R2-10)
 *
 * [close] não interrompe um envio no meio. Ele descarta o pendente e pede ao
 * próprio worker o último passo: terminar o envio em curso e então mandar a
 * soltura de todo dedo que o iPhone ainda vê pressionado. Como os dois saem da
 * mesma thread, em ordem, a soltura é sempre o último relatório — nunca um DOWN
 * atrasado depois dela. Se o worker não termina em [CLOSE_JOIN_MS] (escrita presa
 * num socket morto), o canal já está caindo e o log registra.
 */
class CarPlayTouchForwarder(
    private val sendTouch: (List<AirPlayContact>) -> Boolean,
    private val contentRect: () -> TouchContentRect? = { null },
    /** `false` nos testes: sem thread, quem envia é [flush]. */
    private val threaded: Boolean = true,
    private val onTouchSent: (Long, Long) -> Unit = { _, _ -> },
) : TouchForwarder, Closeable {

    private class Report(val contacts: List<AirPlayContact>, val isMove: Boolean)

    private val lock = ReentrantLock()
    private val pending = lock.newCondition()
    private val queue = ArrayDeque<Report>()
    private var closed = false
    @Volatile private var lastSent: List<AirPlayContact> = emptyList()
    /** O relatório que o worker está escrevendo agora (fora da fila, ainda não em [lastSent]). */
    private var inFlight: List<AirPlayContact> = emptyList() // guardado por `lock`
    @Volatile private var droppedMoves = 0L
    @Volatile private var collapses = 0L
    private var worker: Thread? = null

    /** Relatórios pendentes agora (para os testes e o log). */
    internal val pendingCount: Int get() = lock.withLock { queue.size }

    override fun onTouch(
        event: MotionEvent,
        surfaceWidth: Int,
        surfaceHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
    ) {
        if (surfaceWidth <= 0 || surfaceHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val action = event.actionMasked
        val allUp = when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN -> false
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
            MotionEvent.ACTION_POINTER_UP -> false
            else -> return
        }
        val leaving = if (action == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val rect = contentRect() ?: fitRect(surfaceWidth, surfaceHeight, videoWidth, videoHeight)
        val count = minOf(event.pointerCount, MAX_CONTACTS)
        val contacts = ArrayList<AirPlayContact>(count)
        for (index in 0 until count) {
            val (x, y) = normalize(event.getX(index), event.getY(index), rect)
            contacts += AirPlayContact(
                id = event.getPointerId(index),
                x = x,
                y = y,
                down = !allUp && index != leaving,
            )
        }
        enqueue(contacts, isMove = action == MotionEvent.ACTION_MOVE)
    }

    /** Entrada pura (sem `MotionEvent`): o que [onTouch] produz, já em contatos. */
    internal fun enqueue(contacts: List<AirPlayContact>, isMove: Boolean) {
        lock.withLock {
            if (closed) return
            val tail = queue.lastOrNull()
            if (isMove && tail != null && tail.isMove && sameFingers(tail.contacts, contacts)) {
                // Estado novo substitui o estado velho ainda não enviado.
                queue.removeLast()
            } else if (queue.size >= MAX_PENDING) {
                // Fila cheia: primeiro saem movimentos velhos.
                val oldestMove = queue.indexOfFirst { it.isMove }
                if (oldestMove >= 0) {
                    queue.removeAt(oldestMove)
                    if (droppedMoves++ == 0L) OalLog.w(TAG, "carplay touch queue full; dropping stale moves")
                } else {
                    // Só DOWN/UP: colapsa num relatório só, sem perder soltura.
                    val merged = collapseLocked(contacts)
                    queue.clear()
                    queue.addLast(Report(merged, isMove = false))
                    if (collapses++ == 0L) OalLog.w(TAG, "carplay touch queue saturated; collapsing to current state")
                    ensureWorkerLocked()
                    pending.signal()
                    return
                }
            }
            queue.addLast(Report(contacts, isMove))
            ensureWorkerLocked()
            pending.signal()
        }
    }

    /**
     * O estado mais novo ([latest]) mais a soltura (`down=false`) de cada dedo que
     * o iPhone viu ou veria pressionado — no último enviado ou em algum pendente — e
     * que não está em [latest]. Limitado aos dedos que o HID descreve.
     */
    private fun collapseLocked(latest: List<AirPlayContact>): List<AirPlayContact> {
        val present = latest.map { it.id }.toSet()
        // O que o iPhone viu, ou pode estar vendo agora: o último enviado e o que está
        // sendo escrito. Mais os pendentes, que podem sair antes do colapso.
        val released = (lastSent + inFlight + queue.flatMap { it.contacts })
            .filter { it.down && it.id !in present }
            .associateBy { it.id }
            .values
            .map { it.copy(down = false) }
        return (latest + released).take(MAX_CONTACTS)
    }

    /** Só para testes ([threaded] = `false`): envia o que está pendente, em ordem. */
    internal fun flush() {
        while (true) {
            val report = lock.withLock { queue.removeFirstOrNull() } ?: return
            send(report.contacts)
        }
    }

    override fun close() {
        val thread = lock.withLock {
            if (closed) return
            closed = true
            queue.clear()
            pending.signalAll()
            worker
        }
        if (thread == null) {
            // Sem worker (testes, ou nenhum toque ainda): a soltura sai daqui mesmo.
            sendFinalRelease()
            return
        }
        if (thread === Thread.currentThread()) return
        // Sem interrupt(): o envio em curso termina, e o worker manda a soltura depois.
        try {
            thread.join(CLOSE_JOIN_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (thread.isAlive) {
            OalLog.w(TAG, "carplay touch worker still writing after ${CLOSE_JOIN_MS}ms; channel is going away")
            thread.interrupt()
        }
    }

    /** Solta todo dedo que o iPhone ainda vê pressionado. Melhor esforço: o canal pode já ter caído. */
    private fun sendFinalRelease() {
        val held = lastSent
        if (held.any { it.down }) send(held.map { it.copy(down = false) })
    }

    private fun ensureWorkerLocked() {
        if (!threaded || worker != null) return
        worker = Thread({ runWorker() }, "leaplink-carplay-touch").apply {
            isDaemon = true
            start()
        }
    }

    private fun runWorker() {
        try {
            while (true) {
                val report = lock.withLock {
                    while (queue.isEmpty() && !closed) pending.await()
                    if (closed) null else queue.removeFirst().also { inFlight = it.contacts }
                } ?: break
                try {
                    send(report.contacts)
                } finally {
                    lock.withLock { inFlight = emptyList() }
                }
            }
        } catch (_: InterruptedException) {
            return
        }
        // Fechado: o último relatório desta thread é a soltura (ver "Fim da sessão").
        sendFinalRelease()
    }

    private fun send(contacts: List<AirPlayContact>) {
        val startedNs = System.nanoTime()
        val sent = runCatching { sendTouch(contacts) }.getOrDefault(false)
        if (sent && contacts.any { it.down }) runCatching { onTouchSent(startedNs, System.nanoTime()) }
        if (sent) lastSent = contacts
    }

    private fun sameFingers(a: List<AirPlayContact>, b: List<AirPlayContact>): Boolean =
        a.size == b.size && a.indices.all { a[it].id == b[it].id && a[it].down == b[it].down }

    internal companion object {
        private const val TAG = "CarPlayTouch"

        /** O descritor HID do `AirPlayHid` declara dois dedos; mandar mais é ruído. */
        const val MAX_CONTACTS = 2

        /** Teto rígido de relatórios pendentes. */
        const val MAX_PENDING = 16

        /** Quanto o [close] espera o envio em curso e a soltura. */
        const val CLOSE_JOIN_MS = 500L

        /** O retângulo do vídeo encaixado na Surface com a proporção preservada. */
        fun fitRect(surfaceWidth: Int, surfaceHeight: Int, videoWidth: Int, videoHeight: Int): TouchContentRect {
            val scale = minOf(surfaceWidth.toFloat() / videoWidth, surfaceHeight.toFloat() / videoHeight)
            val width = videoWidth * scale
            val height = videoHeight * scale
            return TouchContentRect((surfaceWidth - width) / 2f, (surfaceHeight - height) / 2f, width, height)
        }

        /** Pixel da Surface → 0..1 dentro do retângulo desenhado, preso às bordas. */
        fun normalize(x: Float, y: Float, rect: TouchContentRect): Pair<Double, Double> {
            if (rect.width <= 0f || rect.height <= 0f) return 0.0 to 0.0
            val nx = ((x - rect.left) / rect.width).toDouble().coerceIn(0.0, 1.0)
            val ny = ((y - rect.top) / rect.height).toDouble().coerceIn(0.0, 1.0)
            return nx to ny
        }
    }
}
