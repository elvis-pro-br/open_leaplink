package com.leaplink.app.media

internal data class LeapOsMediaSource(val type: Int? = null, val btPlaying: Boolean? = null) {
    fun merge(observed: LeapOsMediaSource) = LeapOsMediaSource(observed.type ?: type, observed.btPlaying ?: btPlaying)
}

/** USB always owns its media commands; wireless may delegate them to native AVRCP. */
internal object LeapOsMediaPolicy {
    const val BLUETOOTH = 2
    val transportKeys = setOf(79, 85, 86, 87, 88, 89, 90, 126, 127)
    enum class Route { CARPLAY, CENTRAL_AVRCP }
    enum class Path { USB, WIRELESS_APP, WIRELESS_BT }
    enum class Startup { NONE, PLAY_BT, PAUSE_CURRENT_BT, ABANDON_BT_FOCUS }
    data class Decision(val route: Route, val reason: String)

    fun path(wireless: Boolean, bluetoothAudio: Boolean): Path = when {
        !wireless -> Path.USB
        bluetoothAudio -> Path.WIRELESS_BT
        else -> Path.WIRELESS_APP
    }

    fun route(key: Int, path: Path, source: LeapOsMediaSource): Decision = when {
        key !in transportKeys -> Decision(Route.CARPLAY, "non_media_key")
        path == Path.USB -> Decision(Route.CARPLAY, "wired_usb_only")
        path == Path.WIRELESS_BT -> Decision(Route.CENTRAL_AVRCP, "wcp_bluetooth_audio")
        source.type == BLUETOOTH -> Decision(Route.CENTRAL_AVRCP, "central_source_bt")
        source.btPlaying == true -> Decision(Route.CENTRAL_AVRCP, "central_bt_playing")
        source.type == null -> Decision(Route.CARPLAY, "media_source_unavailable")
        else -> Decision(Route.CARPLAY, "app_audio_source_not_bt")
    }

    fun startup(path: Path, servicePresent: Boolean, source: LeapOsMediaSource): Startup = when {
        !servicePresent -> Startup.NONE
        path == Path.WIRELESS_BT -> Startup.PLAY_BT
        source.type == BLUETOOTH -> Startup.PAUSE_CURRENT_BT
        source.btPlaying == true -> Startup.ABANDON_BT_FOCUS
        else -> Startup.NONE
    }
}

/** The source query may suspend. A retired phone must never receive a queued key. */
internal suspend fun dispatchCarPlayMediaKey(
    decide: suspend () -> LeapOsMediaPolicy.Decision,
    current: () -> Boolean,
    forward: () -> Unit,
): LeapOsMediaPolicy.Decision? {
    if (!current()) return null
    val decision = decide()
    if (!current()) return null
    if (decision.route == LeapOsMediaPolicy.Route.CARPLAY) forward()
    return decision
}
