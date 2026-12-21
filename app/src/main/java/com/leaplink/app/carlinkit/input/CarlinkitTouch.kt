package com.leaplink.app.carlinkit.input

import com.leaplink.app.carlinkit.protocol.CarlinkitSerializer
import com.leaplink.app.carlinkit.protocol.TouchAction

/**
 * Como o toque na tela vira coordenada do dongle (0..1).
 *
 * Onde a imagem fica é conta do quadro de projeção comum
 * (`ProjectionGeometry`); aqui só a tradução que é do protocolo do dongle.
 */
object CarlinkitTouch {

    /**
     * @param x coordenada relativa ao alvo de toque da tela.
     * @param androidAuto no Android Auto pelo dongle a superfície cobre o quadro
     *        e passa dele (faixas embutidas); a coordenada é dividida pelo tamanho
     *        da **superfície** — os denominadores do AutoKit, que o carlink_native
     *        conferiu no C10. No CarPlay a imagem é o alvo de toque inteiro.
     */
    fun normalize(
        x: Float,
        y: Float,
        androidAuto: Boolean,
        targetWidth: Int,
        targetHeight: Int,
        surfaceWidth: Int,
        surfaceHeight: Int,
    ): Pair<Float, Float> = if (androidAuto && surfaceWidth > 0 && surfaceHeight > 0) {
        x / surfaceWidth to y / surfaceHeight
    } else {
        x / targetWidth to y / targetHeight
    }
}

/**
 * Guarda os dedos na tela e monta a mensagem de cada protocolo.
 *
 * - **CarPlay** (0x17): todos os dedos ativos, coordenadas 0..1.
 * - **Android Auto** (0x05): só o primeiro dedo, 0..10000, com os movimentos
 *   limitados a um a cada [AA_MOVE_INTERVAL_NS] — o mesmo freio do
 *   carlink_native.
 *
 * Um movimento menor que [DEADBAND] (fração da superfície) é descartado: tira
 * o tremor do dedo parado sem perder um arraste de verdade.
 */
class CarlinkitTouchTracker(private val nanoTime: () -> Long = System::nanoTime) {

    private data class Point(val x: Float, val y: Float, val action: TouchAction)

    private val active = linkedMapOf<Int, Point>()
    private var lastAaMoveNs = Long.MIN_VALUE / 2

    /**
     * Um evento já normalizado. [moves] traz todos os dedos num MOVE.
     *
     * @return a mensagem a mandar, ou `null` quando não há o que mandar.
     */
    fun onEvent(
        action: TouchAction,
        pointerId: Int,
        x: Float,
        y: Float,
        moves: Map<Int, Pair<Float, Float>> = emptyMap(),
        androidAuto: Boolean,
        encoderType: Int = 2,
        offScreen: Int = 0,
    ): ByteArray? {
        when (action) {
            TouchAction.DOWN, TouchAction.UP -> active[pointerId] = Point(x, y, action)
            TouchAction.MOVE -> {
                var moved = false
                for ((id, pos) in moves) {
                    val old = active[id] ?: continue
                    if (kotlin.math.abs(old.x - pos.first) > DEADBAND || kotlin.math.abs(old.y - pos.second) > DEADBAND) {
                        active[id] = Point(pos.first, pos.second, TouchAction.MOVE)
                        moved = true
                    }
                }
                if (!moved) return null
            }
        }
        val message = if (androidAuto) aaMessage(action, encoderType, offScreen) else carPlayMessage()
        active.entries.removeAll { it.value.action == TouchAction.UP }
        return message
    }

    private fun carPlayMessage(): ByteArray? {
        if (active.isEmpty()) return null
        return CarlinkitSerializer.multiTouch(
            active.map { (id, p) -> CarlinkitSerializer.TouchPoint(p.x, p.y, p.action, id) },
        )
    }

    private fun aaMessage(action: TouchAction, encoderType: Int, offScreen: Int): ByteArray? {
        val primary = active.values.firstOrNull() ?: return null
        if (action == TouchAction.MOVE) {
            val now = nanoTime()
            if (now - lastAaMoveNs < AA_MOVE_INTERVAL_NS) return null
            lastAaMoveNs = now
        }
        return CarlinkitSerializer.singleTouch(
            (primary.x * 10_000).toInt(),
            (primary.y * 10_000).toInt(),
            primary.action,
            encoderType,
            offScreen,
        )
    }

    companion object {
        const val DEADBAND = 0.003f
        const val AA_MOVE_INTERVAL_NS = 17_000_000L
    }
}
