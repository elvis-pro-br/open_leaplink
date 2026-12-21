package com.leaplink.app.carlinkit.car

import android.view.KeyEvent
import com.leaplink.app.carlinkit.protocol.Command

/**
 * Teclas do volante e do painel para os comandos do dongle.
 *
 * Mídia e chamada vão no aperto. Voz e "OK" do direcional mandam o aperto e a
 * soltura (`SIRI` / `SIRI_BUTTON_UP`, `SELECT_DOWN` / `SELECT_UP`): o CarPlay
 * distingue toque de segurar.
 */
object CarlinkitKeys {

    /** Os comandos para [keyCode] na ação [action], ou `null` se a tecla não é do dongle. */
    fun commands(keyCode: Int, action: Int, repeat: Int = 0): List<Command>? {
        val down = action == KeyEvent.ACTION_DOWN
        val up = action == KeyEvent.ACTION_UP
        val press = down && repeat == 0
        fun onPress(command: Command) = if (press) listOf(command) else emptyList()
        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> onPress(Command.NEXT)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> onPress(Command.PREV)
            KeyEvent.KEYCODE_MEDIA_PLAY -> onPress(Command.PLAY)
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> onPress(Command.PAUSE)
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> onPress(Command.PLAY_PAUSE)
            KeyEvent.KEYCODE_CALL -> onPress(Command.PHONE_ANSWER)
            KeyEvent.KEYCODE_ENDCALL -> onPress(Command.PHONE_HANG_UP)
            KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_ASSIST -> when {
                press -> listOf(Command.SIRI)
                up -> listOf(Command.SIRI_BUTTON_UP)
                else -> emptyList()
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> onPress(Command.LEFT)
            KeyEvent.KEYCODE_DPAD_RIGHT -> onPress(Command.RIGHT)
            KeyEvent.KEYCODE_DPAD_UP -> onPress(Command.UP)
            KeyEvent.KEYCODE_DPAD_DOWN -> onPress(Command.DOWN_BUTTON)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> when {
                press -> listOf(Command.SELECT_DOWN)
                up -> listOf(Command.SELECT_UP)
                else -> emptyList()
            }
            else -> null
        }
    }

    /** Comando de mídia vindo da `MediaSession` do sistema, pelo código de tecla. */
    fun mediaCommand(keyCode: Int): Command? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY -> Command.PLAY
        KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> Command.PAUSE
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> Command.PLAY_PAUSE
        KeyEvent.KEYCODE_MEDIA_NEXT -> Command.NEXT
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> Command.PREV
        else -> null
    }
}
