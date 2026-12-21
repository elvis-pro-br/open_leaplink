package com.leaplink.app.media

import com.leaplink.app.media.LeapOsMediaPolicy.Path
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LeapOsMediaPolicyTest {
    private val bt = LeapOsMediaSource(2, false)
    private val usb = LeapOsMediaSource(5, false)

    @Test fun wiredPathIgnoresTheWirelessBluetoothAudioPreference() {
        assertEquals(Path.USB, LeapOsMediaPolicy.path(wireless = false, bluetoothAudio = false))
        assertEquals(Path.USB, LeapOsMediaPolicy.path(wireless = false, bluetoothAudio = true))
        assertEquals(Path.WIRELESS_APP, LeapOsMediaPolicy.path(wireless = true, bluetoothAudio = false))
        assertEquals(Path.WIRELESS_BT, LeapOsMediaPolicy.path(wireless = true, bluetoothAudio = true))
    }
    @Test fun allWiredMediaCommandsStayOnUsbEvenWhenOemBluetoothIsCurrentOrPlaying() {
        for (source in listOf(bt, usb, LeapOsMediaSource(2, true), LeapOsMediaSource(5, true), LeapOsMediaSource())) {
            for (key in LeapOsMediaPolicy.transportKeys) {
                val decision = LeapOsMediaPolicy.route(key, Path.USB, source)
                assertEquals(LeapOsMediaPolicy.Route.CARPLAY, decision.route)
                assertEquals("wired_usb_only", decision.reason)
            }
        }
    }
    @Test fun wiredStartupCanPauseExistingBluetoothButNeverStartsIt() {
        assertEquals(LeapOsMediaPolicy.Startup.PAUSE_CURRENT_BT, LeapOsMediaPolicy.startup(Path.USB, true, bt))
        assertEquals(LeapOsMediaPolicy.Startup.ABANDON_BT_FOCUS,
            LeapOsMediaPolicy.startup(Path.USB, true, LeapOsMediaSource(5, true)))
        assertEquals(LeapOsMediaPolicy.Startup.NONE, LeapOsMediaPolicy.startup(Path.USB, true, usb))
        assertEquals(LeapOsMediaPolicy.Startup.NONE, LeapOsMediaPolicy.startup(Path.USB, false, bt))
    }
    @Test fun wirelessAppAudioUsesCarPlayWhenCentralIsNotBluetooth() {
        for (key in LeapOsMediaPolicy.transportKeys) {
            assertEquals(LeapOsMediaPolicy.Route.CARPLAY, LeapOsMediaPolicy.route(key, Path.WIRELESS_APP, usb).route)
        }
    }
    @Test fun wirelessAppAudioAvoidsDuplicateAvrcpWhenLastMediaTypeIsStillBluetooth() {
        for (key in LeapOsMediaPolicy.transportKeys) {
            assertEquals(LeapOsMediaPolicy.Route.CENTRAL_AVRCP, LeapOsMediaPolicy.route(key, Path.WIRELESS_APP, bt).route)
        }
    }
    @Test fun bluetoothPlayingOverridesAnotherReportedSource() {
        assertEquals("central_bt_playing", LeapOsMediaPolicy.route(87, Path.WIRELESS_APP, LeapOsMediaSource(5, true)).reason)
    }
    @Test fun wirelessBluetoothAudioNeverDuplicatesMediaKeysThroughCarPlay() {
        for (source in listOf(bt, usb, LeapOsMediaSource())) for (key in LeapOsMediaPolicy.transportKeys) {
            assertEquals(LeapOsMediaPolicy.Route.CENTRAL_AVRCP, LeapOsMediaPolicy.route(key, Path.WIRELESS_BT, source).route)
        }
    }
    @Test fun siriStillUsesCarPlayEvenWhenMusicUsesBluetooth() {
        assertEquals(LeapOsMediaPolicy.Route.CARPLAY, LeapOsMediaPolicy.route(84, Path.WIRELESS_BT, bt).route)
    }
    @Test fun volumeIsNeverPartOfTheMediaKeysWeOwn() {
        assertFalse(24 in LeapOsMediaPolicy.transportKeys)
        assertFalse(25 in LeapOsMediaPolicy.transportKeys)
        assertFalse(164 in LeapOsMediaPolicy.transportKeys)
    }
    @Test fun tabletWithoutMultimediaRetainsCarPlayMediaControl() {
        val route = LeapOsMediaPolicy.route(88, Path.WIRELESS_APP, LeapOsMediaSource())
        assertEquals(LeapOsMediaPolicy.Route.CARPLAY, route.route)
        assertEquals("media_source_unavailable", route.reason)
    }
    @Test fun partialQueryFailurePreservesKnownBluetoothOwnership() {
        val partial = bt.merge(LeapOsMediaSource(null, false))
        assertEquals(LeapOsMediaPolicy.Route.CENTRAL_AVRCP, LeapOsMediaPolicy.route(87, Path.WIRELESS_APP, partial).route)
        assertEquals(LeapOsMediaPolicy.Route.CARPLAY,
            LeapOsMediaPolicy.route(87, Path.WIRELESS_APP, partial.merge(LeapOsMediaSource(5, false))).route)
    }
    @Test fun appAudioPausesOnlyTheCurrentBluetoothSource() {
        assertEquals(LeapOsMediaPolicy.Startup.PAUSE_CURRENT_BT, LeapOsMediaPolicy.startup(Path.WIRELESS_APP, true, bt))
    }
    @Test fun playingBluetoothBehindAnotherSourceOnlyLosesItsOwnFocus() {
        assertEquals(LeapOsMediaPolicy.Startup.ABANDON_BT_FOCUS,
            LeapOsMediaPolicy.startup(Path.WIRELESS_APP, true, LeapOsMediaSource(4, true)))
    }
    @Test fun inactiveOtherSourceDoesNotStartOrPauseAnotherPlayer() {
        assertEquals(LeapOsMediaPolicy.Startup.NONE, LeapOsMediaPolicy.startup(Path.WIRELESS_APP, true, usb))
        assertEquals(LeapOsMediaPolicy.Startup.NONE, LeapOsMediaPolicy.startup(Path.WIRELESS_APP, true, LeapOsMediaSource()))
    }
    @Test fun wirelessBluetoothRequestsPlayWhenOemServiceExists() {
        assertEquals(LeapOsMediaPolicy.Startup.PLAY_BT, LeapOsMediaPolicy.startup(Path.WIRELESS_BT, true, usb))
    }
    @Test fun missingOemServiceHasNoStartupSideEffectsInEitherAudioMode() {
        assertEquals(LeapOsMediaPolicy.Startup.NONE, LeapOsMediaPolicy.startup(Path.WIRELESS_BT, false, bt))
        assertEquals(LeapOsMediaPolicy.Startup.NONE, LeapOsMediaPolicy.startup(Path.WIRELESS_APP, false, bt))
    }
    @Test fun onlyCarPlayRouteForwardsOneKey() = runBlocking {
        var sent = 0
        dispatchCarPlayMediaKey({ LeapOsMediaPolicy.route(87, Path.WIRELESS_APP, usb) }, { true }) { sent++ }
        assertEquals(1, sent)
        dispatchCarPlayMediaKey({ LeapOsMediaPolicy.route(87, Path.WIRELESS_APP, bt) }, { true }) { sent++ }
        assertEquals(1, sent)
    }
    @Test fun phoneChangedWhileSourceQueryWasPendingDoesNotReceiveTheOldKey() = runBlocking {
        var current = true
        var sent = 0
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = async {
            dispatchCarPlayMediaKey({ started.complete(Unit); release.await(); LeapOsMediaPolicy.route(87, Path.WIRELESS_APP, usb) },
                { current }) { sent++ }
        }
        started.await()
        current = false
        release.complete(Unit)
        assertNull(job.await())
        assertEquals(0, sent)
    }
    @Test fun noProjectionDoesNotEvenQueryOrForward() = runBlocking {
        var queried = false
        val result = dispatchCarPlayMediaKey({ queried = true; LeapOsMediaPolicy.route(87, Path.WIRELESS_APP, usb) },
            { false }) { fail("No session must receive a key") }
        assertNull(result)
        assertFalse(queried)
    }
}
