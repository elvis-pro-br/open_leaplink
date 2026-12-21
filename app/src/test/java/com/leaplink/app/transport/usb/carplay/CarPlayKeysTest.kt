package com.leaplink.app.transport.usb.carplay

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayKeysTest {
    @Test
    fun playPauseFollowsWhatTheIphoneReported() {
        // 0 parado, 1 tocando, 2 pausado, 3/4 avançando/voltando (iAP2 0x5001).
        assertEquals(CarPlayKeys.PLAY, CarPlayKeys.resolvePlayPause(0))
        assertEquals(CarPlayKeys.PAUSE, CarPlayKeys.resolvePlayPause(1))
        assertEquals(CarPlayKeys.PLAY, CarPlayKeys.resolvePlayPause(2))
        assertEquals(CarPlayKeys.PAUSE, CarPlayKeys.resolvePlayPause(3))
        assertEquals(CarPlayKeys.PAUSE, CarPlayKeys.resolvePlayPause(4))
    }

    @Test
    fun unknownStateKeepsTheToggle() {
        assertEquals(CarPlayKeys.PLAY_PAUSE, CarPlayKeys.resolvePlayPause(null))
        assertEquals(CarPlayKeys.PLAY_PAUSE, CarPlayKeys.resolvePlayPause(9))
    }

    @Test
    fun everyPlayKeyStillMapsToPlayPause() {
        for (key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_F8)) {
            assertEquals(CarPlayKeys.Action.Media(CarPlayKeys.PLAY_PAUSE), CarPlayKeys.actionFor(key))
        }
    }
}
