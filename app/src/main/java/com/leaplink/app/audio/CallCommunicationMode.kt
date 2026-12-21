package com.leaplink.app.audio

import android.content.Context
import android.media.AudioManager
import java.io.Closeable

/** Shared CP call leases, requested before output/capture creation. */
internal object CallCommunicationMode {
    private var controller: CommunicationModeLeases? = null
    @Synchronized fun acquire(context: Context?, log: (String) -> Unit): Closeable {
        val audio = context?.getSystemService(AudioManager::class.java) ?: return Closeable {}
        val leases = controller ?: CommunicationModeLeases({ audio.mode }, { audio.mode = it }).also { controller = it }
        return leases.acquire(log)
    }
}
