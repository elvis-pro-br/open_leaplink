package com.leaplink.app.audio

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.os.SystemClock
import android.provider.Settings
import java.io.Closeable
import java.util.concurrent.Executors

/** Bounded measurements of our own recording. Never uploads PCM or changes global audio mode. */
internal class MicrophoneDiagnostics(
    private val recorder: AudioRecord,
    private val context: Context?,
    private val label: String,
    private val log: (String) -> Unit,
    private val deliveryName: String = "sentPackets",
) : Closeable {
    private val stats = PcmCaptureStats()
    private val carPlayCall = label == "carplay mic type=telephony"
    private val started = SystemClock.elapsedRealtime()
    private var nextReport = started + 1_000
    private var sentPackets = 0L
    private var sentBytes = 0L
    @Volatile private var closed = false
    @Volatile private var lastRoute = ""
    private var registered = false
    private val foreground = context?.let { MicrophoneForegroundService.retain(it) }
    private val callback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            if (closed) return
            reportRoute("config_changed")
        }
    }
    init {
        if (carPlayCall) CallMicrophoneState.started(recorder.audioSessionId)
        runCatching {
            recorder.registerAudioRecordingCallback(callbackExecutor, callback)
            registered = true
        }.onFailure { log("$label recording_callback unavailable=${it.javaClass.simpleName}") }
        queueRoute("configured")
    }
    fun started() {
        queueRoute("started")
        callbackExecutor.execute { if (!closed) oemPrivacyState() }
    }
    fun captured(pcm: ByteArray, bytes: Int = pcm.size) {
        stats.capture(pcm, bytes)
        val now = SystemClock.elapsedRealtime()
        if (now >= nextReport) { report("running"); nextReport = now + 5_000 }
    }
    fun sent(bytes: Int) { sentPackets++; sentBytes += bytes }
    private fun report(reason: String) {
        // levels() zera o acumulador: lido duas vezes, o log da ligação saía sempre
        // rms=0 peak=0 com voz no microfone (C10, 23/10/2026).
        val levels = stats.levels()
        if (carPlayCall) CallMicrophoneState.levels(recorder.audioSessionId,
            "capturados=${stats.frames} silenciosos=${stats.silentFrames} $levels")
        log("$label capture=$reason ageMs=${SystemClock.elapsedRealtime() - started} frames=${stats.frames} " +
            "capturedBytes=${stats.bytes} zeroFrames=${stats.silentFrames} $levels " +
            "$deliveryName=$sentPackets sentBytes=$sentBytes")
        queueRoute(reason)
    }
    private fun queueRoute(reason: String) {
        // AudioManager/Settings queries can cross Binder. Keep them off the urgent capture loop.
        callbackExecutor.execute { if (!closed) reportRoute(reason) }
    }
    @Synchronized private fun reportRoute(reason: String) {
        if (closed) return
        val route = runCatching {
            val config = recorder.activeRecordingConfiguration
            val device = recorder.routedDevice
            val manager = context?.getSystemService(AudioManager::class.java)
            if (carPlayCall) CallMicrophoneState.route(recorder.audioSessionId, config?.isClientSilenced, manager?.mode ?: -1)
            "source=${recorder.audioSource} recordState=${recorder.recordingState} session=${recorder.audioSessionId} " +
                "clientSilenced=${config?.isClientSilenced ?: "unknown"} deviceType=${device?.type ?: -1} deviceId=${device?.id ?: -1} " +
                "clientRate=${config?.clientFormat?.sampleRate ?: -1} deviceRate=${config?.format?.sampleRate ?: -1} " +
                "mode=${manager?.mode ?: -1} systemMicMute=${manager?.isMicrophoneMute ?: "unknown"}"
                .plus(" voiceVolume=${manager?.getStreamVolume(AudioManager.STREAM_VOICE_CALL) ?: -1}" +
                    " voiceMuted=${manager?.isStreamMute(AudioManager.STREAM_VOICE_CALL) ?: "unknown"}")
        }.getOrElse { "routeError=${it.javaClass.simpleName}" }
        if (route != lastRoute) { lastRoute = route; log("$label route=$reason $route") }
    }
    fun oemPrivacyState() {
        val app = context ?: return
        val values = listOf("bluetooth_mic_grant", "speech_mic_grant").joinToString(" ") { key ->
            "$key=" + runCatching { Settings.Global.getString(app.contentResolver, key) ?: "unset" }.getOrDefault("unreadable")
        }
        log("$label oem_privacy $values")
    }
    override fun close() {
        if (closed) return
        report("stopped")
        closed = true
        if (registered) runCatching { recorder.unregisterAudioRecordingCallback(callback) }
        foreground?.close()
        if (carPlayCall) CallMicrophoneState.stopped(recorder.audioSessionId)
    }
    companion object {
        private val callbackExecutor = Executors.newSingleThreadExecutor {
            Thread(it, "leaplink-recording-state").apply { isDaemon = true }
        }
    }
}
