// Mapeamento portado de airplay/CarPlayMediaButton.kt do DiPlay/xcertplay (GPL-3.0).
package com.leaplink.app.transport.usb.carplay

import android.view.KeyEvent

/**
 * Teclas físicas (volante, painel) → comandos do CarPlay.
 *
 * As teclas de mídia viram um "aperta e solta" no HID de mídia (os índices do
 * relatório do `AirPlayHid`); a tecla de voz abre a Siri. Play e pause físicos viram
 * [PLAY_PAUSE] aqui, e na hora de enviar [resolvePlayPause] escolhe pelo estado que o
 * iPhone informou.
 *
 * As F-keys que a GM usa no volante também entram, pelo mesmo mapa que o Android
 * Auto já aplica (`SteeringWheelController`).
 */
object CarPlayKeys {
    const val PLAY = 1
    const val PAUSE = 2
    const val PLAY_PAUSE = 3
    const val NEXT = 4
    const val PREVIOUS = 5

    sealed interface Action {
        data class Media(val index: Int) : Action
        data object Siri : Action
    }

    /**
     * O comando de play/pausa pelo estado de reprodução do iPhone ([CarPlayNowPlaying.playbackStatus]).
     * Logo depois de conectar nada toca, e o "alternar" pode não fazer nada: o iPhone
     * ainda não tem música em andamento a alternar, e o Spotify só começava pela tela.
     * Um play explícito retoma o último app. Sem estado conhecido fica o alternar, a
     * escolha do upstream para quando a central não sabe se o iPhone está tocando.
     */
    fun resolvePlayPause(status: Int?): Int = when (status) {
        STATUS_PLAYING, STATUS_SEEK_FORWARD, STATUS_SEEK_BACKWARD -> PAUSE
        STATUS_STOPPED, STATUS_PAUSED -> PLAY
        else -> PLAY_PAUSE
    }

    private const val STATUS_STOPPED = 0
    private const val STATUS_PLAYING = 1
    private const val STATUS_PAUSED = 2
    private const val STATUS_SEEK_FORWARD = 3
    private const val STATUS_SEEK_BACKWARD = 4

    /** O que [keyCode] faz no CarPlay, ou `null` se a tecla não é dele. */
    fun actionFor(keyCode: Int): Action? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_F7 -> Action.Media(NEXT)
        KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_F6, KeyEvent.KEYCODE_F9 -> Action.Media(PREVIOUS)
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK,
        KeyEvent.KEYCODE_F8 -> Action.Media(PLAY_PAUSE)
        KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_SEARCH -> Action.Siri
        else -> null
    }
}
