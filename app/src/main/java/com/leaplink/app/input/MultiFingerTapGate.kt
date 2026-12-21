package com.leaplink.app.input

import kotlin.math.hypot

/**
 * Portão do gesto da central: **toque triplo com três dedos** alterna "Tela cheia".
 *
 * Fica entre a camada de toque e o encaminhador do protocolo (AA ou CarPlay), e
 * resolve o problema de qualquer gesto de vários dedos: o primeiro dedo encosta
 * antes dos outros. Encaminhar esse DOWN e depois cancelar não serve — o HID do
 * CarPlay não tem cancelamento (soltar é soltar, vira um toque onde o dedo
 * estava) e o AA trata o cancelamento como RELEASE.
 *
 * Por isso o começo de cada sequência é **retido** por [holdMs]:
 * - se o terceiro dedo chega dentro da retenção, a sequência é da central e
 *   nada dela chega ao telefone;
 * - se o dedo se mexe além de [slopPx], solta, ou a retenção vence, tudo o que
 *   foi retido é entregue na ordem e o resto passa direto. Um terceiro dedo que
 *   chega depois disso é do telefone.
 *
 * O custo é até [holdMs] de atraso no **pressionar** de um toque parado; arrastar
 * passa assim que sai do slop, e um toque curto chega inteiro na soltura.
 *
 * Por que três dedos e três toques: dois dedos são do telefone (pinça e toque de
 * dois dedos no Maps/Waze do AA e no Apple Maps), e o HID do CarPlay declara só
 * dois contatos — um terceiro dedo nunca chega ao iPhone. Nenhum app de AA usa
 * gesto de três dedos. Três toques seguidos tornam o disparo acidental
 * (passageiro apoiando a mão) praticamente impossível.
 *
 * Não depende de `MotionEvent`: [E] é o que o chamador precisa para reentregar o
 * evento depois (cópia do evento mais a geometria). O chamador agenda o
 * vencimento da retenção e chama [onHoldExpired]. Tudo na mesma thread (UI).
 */
class MultiFingerTapGate<E>(
    private val forward: (E) -> Unit,
    private val discard: (E) -> Unit,
    private val scheduleHold: (delayMs: Long) -> Unit,
    private val cancelHold: () -> Unit,
    private val onGesture: (Detail) -> Unit,
    private val fingers: Int = 3,
    private val taps: Int = 3,
    private val holdMs: Long = 70L,
    private val tapMaxMs: Long = 350L,
    private val gapMaxMs: Long = 450L,
    private val slopPx: Float = 24f,
) {
    /** O que disparou: quanto os dedos demoraram a encostar, para calibrar [holdMs]. */
    data class Detail(val spreadsMs: List<Long>)

    /** Um evento já reduzido ao que o portão precisa. */
    data class Sample(
        val action: Action,
        val pointerCount: Int,
        val timeMs: Long,
        val centroidX: Float,
        val centroidY: Float,
    )

    enum class Action { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL, OTHER }

    private enum class State { IDLE, HOLDING, PASSING, CAPTURING }

    private var state = State.IDLE
    private val held = ArrayList<E>()
    private var downTimeMs = 0L
    private var startX = 0f
    private var startY = 0f
    private var captureInvalid = false
    private var captureSpreadMs = 0L
    private var tapCount = 0
    private var lastTapEndMs = 0L
    private val spreads = ArrayList<Long>()

    /** `true` se o evento foi consumido pelo portão (retido ou capturado). */
    fun onEvent(sample: Sample, event: E): Boolean {
        if (sample.action == Action.DOWN) startSequence(sample)
        return when (state) {
            State.IDLE -> {
                // Sequência sem DOWN visto (a camada nasceu no meio de um toque): passa.
                forward(event)
                false
            }
            State.HOLDING -> onHolding(sample, event)
            State.PASSING -> {
                forward(event)
                if (sample.action == Action.UP || sample.action == Action.CANCEL) state = State.IDLE
                false
            }
            State.CAPTURING -> {
                onCapturing(sample)
                discard(event)
                true
            }
        }
    }

    /** A retenção venceu sem o terceiro dedo: a sequência é do telefone. */
    fun onHoldExpired() {
        if (state == State.HOLDING) flushHeld()
    }

    /** Descarta o que está retido sem entregar (tela saiu, sessão trocou). */
    fun reset() {
        cancelHold()
        held.forEach(discard)
        held.clear()
        state = State.IDLE
        tapCount = 0
        spreads.clear()
    }

    private fun startSequence(sample: Sample) {
        if (state == State.HOLDING) {
            // DOWN novo com retenção pendente (perdemos um UP): entrega o velho antes.
            flushHeld()
        }
        cancelHold()
        held.forEach(discard)
        held.clear()
        state = State.HOLDING
        downTimeMs = sample.timeMs
        startX = sample.centroidX
        startY = sample.centroidY
        // Um toque que demorou demais desde o anterior começa a contagem de novo.
        if (tapCount > 0 && sample.timeMs - lastTapEndMs > gapMaxMs) {
            tapCount = 0
            spreads.clear()
        }
        scheduleHold(holdMs)
    }

    private fun onHolding(sample: Sample, event: E): Boolean {
        if (sample.action == Action.POINTER_DOWN && sample.pointerCount >= fingers) {
            cancelHold()
            held.forEach(discard)
            held.clear()
            discard(event)
            state = State.CAPTURING
            captureInvalid = sample.pointerCount > fingers
            captureSpreadMs = sample.timeMs - downTimeMs
            startX = sample.centroidX
            startY = sample.centroidY
            return true
        }
        val moved = sample.action == Action.MOVE && sample.pointerCount == 1 &&
            hypot(sample.centroidX - startX, sample.centroidY - startY) > slopPx
        val ended = sample.action == Action.UP || sample.action == Action.CANCEL
        val expired = sample.timeMs - downTimeMs >= holdMs
        held += event
        if (moved || ended || expired) {
            flushHeld()
            if (ended) state = State.IDLE
            return false
        }
        return true
    }

    private fun onCapturing(sample: Sample) {
        when (sample.action) {
            Action.POINTER_DOWN -> if (sample.pointerCount > fingers) captureInvalid = true
            Action.MOVE -> if (sample.pointerCount == fingers &&
                hypot(sample.centroidX - startX, sample.centroidY - startY) > slopPx
            ) {
                captureInvalid = true
            }
            Action.UP, Action.CANCEL -> finishCapture(sample)
            else -> Unit
        }
    }

    private fun finishCapture(sample: Sample) {
        state = State.IDLE
        val isTap = sample.action == Action.UP && !captureInvalid &&
            sample.timeMs - downTimeMs <= tapMaxMs
        if (!isTap) {
            tapCount = 0
            spreads.clear()
            return
        }
        tapCount++
        spreads += captureSpreadMs
        lastTapEndMs = sample.timeMs
        if (tapCount >= taps) {
            val detail = Detail(spreads.toList())
            tapCount = 0
            spreads.clear()
            onGesture(detail)
        }
    }

    private fun flushHeld() {
        cancelHold()
        state = State.PASSING
        // Um toque do telefone no meio quebra a série de toques da central.
        tapCount = 0
        spreads.clear()
        val pending = held.toList()
        held.clear()
        pending.forEach(forward)
    }
}
