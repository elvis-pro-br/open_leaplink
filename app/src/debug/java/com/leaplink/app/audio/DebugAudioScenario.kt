package com.leaplink.app.audio

import android.content.Context
import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.transport.AudioPurpose
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.sin

/** Controlled LPCM source through the real slot; explicitly not a phone session. */
internal object DebugAudioScenario {
    private val running = AtomicBoolean()
    fun start(context: Context, seconds: Int, name: String) {
        check(running.compareAndSet(false, true)) { "Scenario already running" }
        val duration = seconds.coerceIn(1, 24)
        val label = name.replace(Regex("[^a-zA-Z0-9_-]"), "").take(40).ifEmpty { "scenario" }
        Thread({
            var slot: AudioPurposeSlot? = null
            try {
                check(DebugAudioCapture.start(context, duration + 3, "synthetic")) { "Capture already active" }
                slot = AudioPurposeSlot(AudioPurpose.MEDIA, 48000, 2, bufferedMedia = false)
                slot.start()
                val started = System.nanoTime()
                val shortTail = label.contains("tail")
                if (shortTail) Thread.sleep(800)
                var generatedFrames = 0
                var firstPlaybackMs = -1L
                var maxPendingBytes = 0L
                val totalFrames = if (shortTail) 2400 else 48000 * duration
                // The observed stream payload is 1416 bytes = 354 stereo PCM frames.
                while (generatedFrames < totalFrames) {
                    val count = minOf(354, totalFrames - generatedFrames)
                    val data = ByteArray(count * 4)
                    for (frame in 0 until count) {
                        val value = (sin(2 * PI * 440 * (generatedFrames + frame) / 48000) * 6000).toInt()
                        val index = frame * 4
                        data[index] = value.toByte(); data[index + 1] = (value shr 8).toByte()
                        data[index + 2] = data[index]; data[index + 3] = data[index + 1]
                    }
                    slot.feedPcm(data)
                    maxPendingBytes = maxOf(maxPendingBytes, slot.totalPendingAudioBytes)
                    if (firstPlaybackMs < 0 && slot.playbackHeadFrames > 0)
                        firstPlaybackMs = (System.nanoTime() - started) / 1_000_000
                    generatedFrames += count
                    val deadline = started + generatedFrames * 1_000_000_000L / 48000
                    while (System.nanoTime() < deadline) LockSupport.parkNanos(deadline - System.nanoTime())
                }
                val settleDeadline = System.nanoTime() + 1_200_000_000L
                while (System.nanoTime() < settleDeadline) {
                    maxPendingBytes = maxOf(maxPendingBytes, slot.totalPendingAudioBytes)
                    if (firstPlaybackMs < 0 && slot.playbackHeadFrames > 0)
                        firstPlaybackMs = (System.nanoTime() - started) / 1_000_000
                    Thread.sleep(5)
                }
                val result = JSONObject().put("scenario", label).put("source", "SYNTHETIC LPCM")
                    .put("seconds", duration).put("sampleRate", 48000).put("channels", 2).put("packetFrames", 354)
                    .put("capMs", DebugAudioTestHooks.property("debug.leaplink.track_cap_ms"))
                    .put("jitter", DebugAudioTestHooks.property("debug.leaplink.audio_jitter"))
                    .put("legacyResize", DebugAudioTestHooks.property("debug.leaplink.legacy_resize"))
                    .put("receivedFrames", generatedFrames).put("writtenFrames", slot.framesWritten.get())
                    .put("playedFrames", slot.playbackHeadFrames).put("dropBytes", slot.staleAudioBytesDropped)
                    .put("hardwareUnderruns", slot.hwUnderrunCount).put("pendingBytes", slot.pendingAudioBytes)
                    .put("maxWriteMs", slot.maxWriteMs).put("maxIngressGapMs", slot.maxGapMs)
                    .put("firstPlaybackMs", firstPlaybackMs).put("maxPendingAudioBytes", maxPendingBytes)
                    .put("musicRebuffers", slot.musicRebuffers).put("totalPendingAudioBytes", slot.totalPendingAudioBytes)
                    .put("silencePaddingFrames", slot.tailSilenceFrames.get())
                    .put("nativeStartThreshold", DebugAudioTestHooks.property("debug.leaplink.legacy_start"))
                File(context.noBackupFilesDir, "debug-audio/$label-result.json").writeText(result.toString(2))
                DiagnosticLog.i("audio", "DEBUG scenario result $result")
            } catch (e: Exception) {
                DiagnosticLog.w("audio", "DEBUG scenario failed name=$label error=${e.javaClass.simpleName}")
            } finally {
                slot?.release()
                DebugAudioCapture.stop()
                running.set(false)
            }
        }, "DebugLpcmSource").apply { isDaemon = true; start() }
    }
}
