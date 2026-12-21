package com.leaplink.app.input

import android.view.KeyEvent

internal object ProjectionKeyPolicy {
    val nativeVolumeKeys = setOf(24, 25, 164)
    fun isVolumeKey(key: Int): Boolean = key in nativeVolumeKeys
    val forwarded = setOf(85, 86, 87, 88, 89, 90, 126, 127, 84, 79)
    fun map(key: Int, custom: Map<Int, Int>): Int = if (isVolumeKey(key)) key else custom[key] ?: when (key) {
        KeyEvent.KEYCODE_F6, KeyEvent.KEYCODE_F9 -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        KeyEvent.KEYCODE_F7 -> KeyEvent.KEYCODE_MEDIA_NEXT
        KeyEvent.KEYCODE_F8 -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        KeyEvent.KEYCODE_VOICE_ASSIST -> KeyEvent.KEYCODE_SEARCH
        else -> key
    }
}
