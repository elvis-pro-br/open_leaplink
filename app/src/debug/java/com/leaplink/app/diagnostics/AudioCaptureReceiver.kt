package com.leaplink.app.diagnostics

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.leaplink.app.audio.AudioPurposeSlot
import com.leaplink.app.audio.DebugAudioCapture
import com.leaplink.app.audio.DebugAudioScenario
import com.leaplink.app.transport.AudioPurpose
import kotlin.math.PI
import kotlin.math.sin

/** Explicit ADB receiver in debug manifest only; DUMP permission limits callers. */
class AudioCaptureReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.leaplink.app.DEBUG_AUDIO_CAPTURE") return
        val pending = goAsync()
        val command = intent.getStringExtra("command")
        DebugAudioCapture.execute {
            try {
                when (command) {
                    "start" -> check(DebugAudioCapture.start(context.applicationContext,
                        intent.getIntExtra("seconds", 20), intent.getStringExtra("label") ?: "phone")) {
                        "Capture already active"
                    }
                    "stop" -> DebugAudioCapture.stop()
                    "tone" -> playSyntheticTone()
                    "scenario" -> DebugAudioScenario.start(context.applicationContext,
                        intent.getIntExtra("seconds", 24), intent.getStringExtra("label") ?: "scenario")
                }
            } catch (e: Exception) {
                DiagnosticLog.w("audio", "Debug PCM command=$command failed: ${e.javaClass.simpleName}")
            } finally { pending.finish() }
        }
    }

    private fun playSyntheticTone() {
        DiagnosticLog.i("audio", "Debug audio test: SYNTHETIC 440Hz, 2 seconds; not iPhone audio")
        val slot = AudioPurposeSlot(AudioPurpose.MEDIA, 48000, 2, bufferedMedia = false)
        try {
            slot.start()
            val started = System.nanoTime()
            for (chunk in 0 until 100) {
                val data = ByteArray(960 * 4)
                for (frame in 0 until 960) {
                    val value = (sin(2 * PI * 440 * (chunk * 960 + frame) / 48000) * 6000).toInt()
                    val index = frame * 4
                    data[index] = value.toByte(); data[index + 1] = (value shr 8).toByte()
                    data[index + 2] = data[index]; data[index + 3] = data[index + 1]
                }
                slot.feedPcm(data)
                val remainingMs = (started + (chunk + 1) * 20_000_000L - System.nanoTime()) / 1_000_000
                if (remainingMs > 0) Thread.sleep(remainingMs)
            }
            Thread.sleep(150)
        } finally { slot.release() }
    }
}
