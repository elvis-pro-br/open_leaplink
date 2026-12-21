package com.leaplink.app.audio

import android.media.AudioTrack
import com.leaplink.app.transport.AudioPurpose

/** No test properties, buffer overrides or packet delays in release. */
internal class DebugAudioTestHooks(purpose: AudioPurpose, rate: Int, channels: Int) {
    fun creationBytes(normal: Int) = normal
    fun platformStartThreshold(): Boolean = false
    fun applyTrackLimit(track: AudioTrack, requestedBytes: Int) = Unit
    fun offerPcm(data: ByteArray, deliver: (ByteArray) -> Unit) = false
    fun retire() = Unit
}
