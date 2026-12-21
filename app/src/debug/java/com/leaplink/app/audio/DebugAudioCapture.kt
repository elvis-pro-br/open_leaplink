package com.leaplink.app.audio

import android.content.Context
import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.transport.AudioPurpose
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Opt-in MEDIA PCM capture. No microphone/call recording and no upload. */
internal object DebugAudioCapture {
    private data class Format(val rate: Int, val channels: Int)
    private class Session(val directory: File, val seconds: Int, val label: String) {
        val received = PcmWaveBuffer(8 * 1024 * 1024)
        val accepted = PcmWaveBuffer(8 * 1024 * 1024)
        val format = AtomicReference<Format?>()
        val rejectedFormatBytes = AtomicLong()
        val startedNs = System.nanoTime()
        var timer: ScheduledFuture<*>? = null
    }
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "DebugAudioCapture").apply { isDaemon = true }
    }
    @Volatile private var session: Session? = null

    fun execute(task: () -> Unit) { worker.execute(task) }

    @Synchronized fun start(context: Context, seconds: Int, label: String): Boolean {
        if (session != null) return false
        val duration = seconds.coerceIn(1, 30)
        val safeLabel = if (label == "synthetic") "synthetic" else "phone"
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        // Outside DiagnosticLog/LogUploader directories, and excluded from backup.
        val directory = File(context.noBackupFilesDir, "debug-audio/$stamp-$safeLabel")
        check(directory.mkdirs()) { "Cannot create debug audio directory" }
        val capture = Session(directory, duration, safeLabel)
        session = capture
        capture.timer = worker.schedule({ stop(capture) }, duration.toLong(), TimeUnit.SECONDS)
        DiagnosticLog.i("audio", "Debug PCM capture started label=$safeLabel seconds=$duration MEDIA only")
        return true
    }

    fun received(purpose: AudioPurpose, rate: Int, channels: Int, data: ByteArray) =
        tap(false, purpose, rate, channels, data, 0, data.size)

    fun accepted(purpose: AudioPurpose, rate: Int, channels: Int, data: ByteArray,
                 offset: Int, length: Int) = tap(true, purpose, rate, channels, data, offset, length)

    private fun tap(accepted: Boolean, purpose: AudioPurpose, rate: Int, channels: Int,
                    data: ByteArray, offset: Int, length: Int) {
        if (purpose != AudioPurpose.MEDIA) return
        val capture = session ?: return
        if (rate <= 0 || channels !in 1..2) return
        var format = capture.format.get()
        if (format == null) {
            capture.format.compareAndSet(null, Format(rate, channels))
            format = capture.format.get()
        }
        if (format?.rate != rate || format.channels != channels) {
            capture.rejectedFormatBytes.addAndGet(length.toLong())
            return
        }
        // Capture buffers have separate locks; neither producer can block the other.
        (if (accepted) capture.accepted else capture.received)
            .offer(data, offset, length, System.nanoTime())
    }

    @Synchronized fun stop() { session?.let { stop(it) } }

    @Synchronized private fun stop(capture: Session) {
        if (session !== capture) return
        session = null
        capture.timer?.cancel(false)
        val format = capture.format.get()
        val summary = JSONObject().put("label", capture.label)
            .put("requestedSeconds", capture.seconds)
            .put("elapsedMs", (System.nanoTime() - capture.startedNs) / 1_000_000)
            .put("rejectedFormatBytes", capture.rejectedFormatBytes.get())
            .put("interpretation", "Concatenated PCM; gaps are not replaced with silence. Accepted PCM is not acoustic output.")
        for ((name, buffer) in listOf("received" to capture.received, "track-accepted" to capture.accepted)) {
            val snapshot = buffer.finish()
            val entry = JSONObject().put("seenBytes", snapshot.seenBytes)
                .put("captureContentionBytes", snapshot.contentionBytes)
                .put("captureCapacityDropBytes", snapshot.seenBytes - snapshot.bytes)
                .put("chunks", snapshot.chunks)
                .put("spanMs", (snapshot.lastNs - snapshot.firstNs) / 1_000_000)
                .put("maxChunkGapMs", snapshot.maxGapNs / 1_000_000)
            if (format != null) {
                val bytes = File(capture.directory, "$name.wav").outputStream().use {
                    snapshot.writeWave(it, format.rate, format.channels)
                }
                entry.put("wavBytes", bytes).put("pcmDurationMs", bytes * 1000L / (format.rate * format.channels * 2))
            }
            summary.put(name, entry)
        }
        if (format != null) summary.put("sampleRate", format.rate).put("channels", format.channels)
        summary.put("receivedMedia", format != null)
        File(capture.directory, "capture.json").writeText(summary.toString(2))
        DiagnosticLog.i("audio", "Debug PCM capture saved label=${capture.label} receivedMedia=${format != null} dir=${capture.directory.name}")
    }
}
