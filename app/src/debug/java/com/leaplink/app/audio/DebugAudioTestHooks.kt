package com.leaplink.app.audio

import android.media.AudioTrack
import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.transport.AudioPurpose
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Virtual device controls are read once per slot; callers reconnect after setprop. */
internal class DebugAudioTestHooks(private val purpose: AudioPurpose, private val rate: Int,
                                  private val channels: Int) {
    private val capMs = property("debug.leaplink.track_cap_ms").toIntOrNull()?.takeIf { it in 1..1000 }
    private val legacy = property("debug.leaplink.legacy_resize") == "1"
    private val nativeThreshold = property("debug.leaplink.legacy_start") == "1"
    fun platformStartThreshold(): Boolean = nativeThreshold
    private val profileName = property("debug.leaplink.audio_jitter")
    private val profile = if (purpose == AudioPurpose.MEDIA &&
        (profileName == "11out" || profileName.toIntOrNull()?.let { it in 1..1000 } == true))
        ArrivalPauseProfile(profileName) else null
    private data class Pending(val pcm: ByteArray, val deliver: (ByteArray) -> Unit)
    private val lock = Any()
    private val pending = ArrayDeque<Pending>()
    private var pendingBytes = 0
    private var startedNs = 0L
    private var generation = 0L
    private var scheduled: ScheduledFuture<*>? = null
    private var loggedPauses = 0
    private var injectionDrops = 0L

    fun creationBytes(normal: Int): Int = capMs?.let {
        (rate.toLong() * channels * 2 * it / 1000).toInt().coerceAtLeast(channels * 2)
    } ?: normal

    fun applyTrackLimit(track: AudioTrack, requestedBytes: Int) {
        if (capMs == null && !legacy) return
        val desiredMs = if (legacy) 20 else capMs!!
        val frames = (rate.toLong() * desiredMs / 1000).toInt().coerceAtLeast(1)
        val before = track.bufferSizeInFrames
        val result = track.setBufferSizeInFrames(frames)
        DiagnosticLog.i("audio", "DEBUG AudioTrack simulated purpose=$purpose requested=${requestedBytes}B " +
            "createdFrames=$before capMs=$capMs legacyResize=$legacy targetFrames=$frames " +
            "result=$result actualFrames=${track.bufferSizeInFrames} actualMs=${track.bufferSizeInFrames * 1000L / rate}")
    }

    /** Packet gate on a separate worker; audio/video/network callbacks never sleep. */
    fun offerPcm(data: ByteArray, deliver: (ByteArray) -> Unit): Boolean {
        if (profile == null) return false
        synchronized(lock) {
            if (startedNs == 0L) startedNs = System.nanoTime()
            val maxBytes = rate * channels * 2 * 2
            while (pending.isNotEmpty() && pendingBytes + data.size > maxBytes) {
                val removed = pending.removeFirst()
                pendingBytes -= removed.pcm.size; injectionDrops += removed.pcm.size
            }
            if (data.size > maxBytes) { injectionDrops += data.size; return true }
            pending.addLast(Pending(data, deliver)); pendingBytes += data.size
            if (scheduled == null) scheduleLocked()
        }
        return true
    }

    private fun scheduleLocked() {
        val elapsed = (System.nanoTime() - startedNs) / 1_000_000
        val releaseAt = profile!!.releaseAt(elapsed)
        if (profile.events.size > loggedPauses) {
            val (at, duration) = profile.events.last()
            DiagnosticLog.i("audio", "DEBUG audio jitter profile=$profileName seed=2 atMs=$at pauseMs=$duration")
            loggedPauses = profile.events.size
        }
        val owner = generation
        scheduled = worker.schedule({ flush(owner) }, (releaseAt - elapsed).coerceAtLeast(0), TimeUnit.MILLISECONDS)
    }

    private fun flush(owner: Long) {
        val batch: List<Pending>
        synchronized(lock) {
            if (owner != generation) return
            scheduled = null
            val elapsed = (System.nanoTime() - startedNs) / 1_000_000
            if (profile!!.releaseAt(elapsed) > elapsed) { scheduleLocked(); return }
            batch = pending.toList(); pending.clear(); pendingBytes = 0
        }
        for (packet in batch) packet.deliver(packet.pcm)
    }

    fun retire() = synchronized(lock) {
        generation++
        scheduled?.cancel(false); scheduled = null
        val cleared = pendingBytes
        pending.clear(); pendingBytes = 0
        if (profile != null) DiagnosticLog.i("audio", "DEBUG audio jitter retired profile=$profileName " +
            "injectionDropBytes=$injectionDrops clearedBytes=$cleared")
    }

    companion object {
        private val worker = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "DebugAudioJitter").apply { isDaemon = true }
        }
        internal fun property(name: String): String = runCatching {
            val process = ProcessBuilder("getprop", name).start()
            process.inputStream.bufferedReader().use { it.readText().trim() }
                .also { process.waitFor() }
        }.getOrDefault("")
    }
}
