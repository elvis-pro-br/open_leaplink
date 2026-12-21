package com.leaplink.app.audio

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.transport.AudioPurpose

/** One request for the active purpose, with stale callback generations retired. */
class AudioFocusManager(private val audioManager: AudioManager) {
    private var currentRequest: AudioFocusRequest? = null
    private var purpose: AudioPurpose? = null
    @Volatile private var generation = 0L

    fun updatePurposes(purposes: Set<AudioPurpose>, onChange: (Int) -> Unit) {
        val nextPurpose = AudioFocusPolicy.primary(purposes)
        if (purpose == nextPurpose && currentRequest != null) return
        releaseFocus()
        if (nextPurpose == null) return
        purpose = nextPurpose
        val expected = generation
        val attributes = AudioAttributes.Builder()
            .setUsage(when (nextPurpose) {
                AudioPurpose.PHONE_CALL -> AudioAttributes.USAGE_VOICE_COMMUNICATION
                AudioPurpose.ASSISTANT -> AudioAttributes.USAGE_ASSISTANT
                else -> AudioAttributes.USAGE_MEDIA
            })
            .setContentType(if (nextPurpose == AudioPurpose.MEDIA) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val gain = when (nextPurpose) {
            AudioPurpose.PHONE_CALL -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            AudioPurpose.ASSISTANT -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            else -> AudioManager.AUDIOFOCUS_GAIN
        }
        val request = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener({ change ->
                if (generation == expected) {
                    DiagnosticLog.i("audio", "Audio focus change=$change purpose=$nextPurpose generation=$expected")
                    onChange(change)
                }
            }, Handler(Looper.getMainLooper()))
            .build()
        currentRequest = request
        val result = runCatching { audioManager.requestAudioFocus(request) }.getOrElse {
            DiagnosticLog.w("audio", "Audio focus request failed purpose=$nextPurpose class=${it.javaClass.simpleName}")
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        DiagnosticLog.i("audio", "Audio focus requested purpose=$nextPurpose gain=$gain result=$result generation=$expected")
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) onChange(AudioManager.AUDIOFOCUS_GAIN)
    }

    fun releaseFocus() {
        generation++
        val old = currentRequest
        currentRequest = null
        purpose = null
        if (old != null) runCatching { audioManager.abandonAudioFocusRequest(old) }.onFailure {
            DiagnosticLog.w("audio", "Audio focus abandon failed class=${it.javaClass.simpleName}")
        }
    }
}
