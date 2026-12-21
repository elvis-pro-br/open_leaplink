package com.leaplink.app.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Live state of our capture only; exposes no voice content or guessed OEM owner. */
internal object CallMicrophoneState {
    data class State(val session: Int = -1, val active: Boolean = false, val silenced: Boolean? = null, val mode: Int = -1, val levels: String = "")
    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    @Synchronized fun started(session: Int) { mutableState.value = State(session, active = true) }
    @Synchronized fun route(session: Int, silenced: Boolean?, mode: Int) {
        if (mutableState.value.session == session) mutableState.value = mutableState.value.copy(silenced = silenced, mode = mode)
    }
    @Synchronized fun levels(session: Int, levels: String) {
        if (mutableState.value.session == session) mutableState.value = mutableState.value.copy(levels = levels)
    }
    @Synchronized fun stopped(session: Int) {
        if (mutableState.value.session == session) mutableState.value = mutableState.value.copy(active = false)
    }
}
