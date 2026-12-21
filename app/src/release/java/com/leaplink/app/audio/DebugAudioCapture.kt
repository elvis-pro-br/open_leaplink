package com.leaplink.app.audio

import com.leaplink.app.transport.AudioPurpose

/** Recording is absent from release builds. R8 removes these empty calls. */
internal object DebugAudioCapture {
    fun received(purpose: AudioPurpose, rate: Int, channels: Int, data: ByteArray) = Unit
    fun accepted(purpose: AudioPurpose, rate: Int, channels: Int, data: ByteArray,
                 offset: Int, length: Int) = Unit
}
