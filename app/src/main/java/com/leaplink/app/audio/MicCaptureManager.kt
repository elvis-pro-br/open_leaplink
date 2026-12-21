package com.leaplink.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.AudioPurpose
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** AA capture owns its recorder/effects per run; retiring runs cannot stop their replacement. */
class MicCaptureManager(
    private val context: Context? = null,
    /** Como a captura aparece no log: o AA e o Carlinkit usam esta mesma classe. */
    private val label: String = "AA mic",
    private val sendMicFrame: (AudioFrame) -> Unit,
) {
    private class Capture {
        val running = AtomicBoolean(true)
        @Volatile var recorder: AudioRecord? = null
        lateinit var thread: Thread
    }
    private val lock = Any()
    private var current: Capture? = null
    private val micPurpose = AtomicReference(AudioPurpose.ASSISTANT)

    fun setMicPurpose(purpose: AudioPurpose) { micPurpose.set(purpose) }

    fun start(sampleRate: Int) = synchronized(lock) {
        if (current?.running?.get() == true) return@synchronized
        val previous = current
        val run = Capture()
        current = run
        run.thread = Thread({
            try {
                // stop wakes AudioRecord.read. Wait off the UI thread for its effects/record to release.
                previous?.thread?.join(500)
                if (previous?.thread?.isAlive == true) {
                    OalLog.w(TAG, "$label start deferred reason=previous-capture-still-closing")
                } else captureLoop(run, sampleRate)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                run.running.set(false)
                synchronized(lock) { if (current === run) current = null }
            }
        }, "leaplink-aa-mic").apply { isDaemon = true; start() }
    }

    fun stop() {
        val run = synchronized(lock) { current?.also { it.running.set(false) } } ?: return
        // Interrupt alone does not wake a native blocking read.
        runCatching { run.recorder?.stop() }
        run.thread.interrupt()
    }
    fun release() { stop(); micPurpose.set(AudioPurpose.ASSISTANT) }

    @SuppressLint("MissingPermission")
    private fun captureLoop(run: Capture, sampleRate: Int) {
        var recorder: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var agc: AutomaticGainControl? = null
        var noise: NoiseSuppressor? = null
        var diagnostics: MicrophoneDiagnostics? = null
        try {
            if (!run.running.get()) return
            if (context != null && context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
                // Sem a permissão o AudioRecord só sai "not initialized": no carro (16/10), as
                // ligações levadas ao CarPlay pelo dongle ficaram mudas assim.
                OalLog.w(TAG, "$label sem permissão de microfone (RECORD_AUDIO): o celular não recebe a voz")
                return
            }
            MicrophoneGuard.blockedReason()?.let {
                OalLog.w(TAG, "$label não abriu: $it")
                return
            }
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0) { "Unsupported $label sample rate=$sampleRate" }
            // VOICE_COMMUNICATION, como o AutoPlay e a ligação do CarPlay direto. Com
            // VOICE_RECOGNITION, e o assistente da central gravando ao mesmo tempo, a
            // abertura travou o serviço de áudio da central (carro, 16/10 10:48:35).
            recorder = MicrophoneGuard.measure(label) {
                AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, sampleRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, 2_048))
                    .also {
                        // Um AudioRecord que falhou e não é liberado segura a entrada da central.
                        if (it.state != AudioRecord.STATE_INITIALIZED) {
                            it.release()
                            error("$label AudioRecord not initialized")
                        }
                    }
            }
            run.recorder = recorder
            aec = runCatching { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
            agc = runCatching { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(recorder.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
            noise = runCatching { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
            if (!run.running.get()) return
            diagnostics = MicrophoneDiagnostics(recorder, context, label, { OalLog.i(TAG, it) }, "submittedFrames")
            MicrophoneGuard.measure(label) { recorder.startRecording() }
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "$label recording refused" }
            OalLog.i(TAG, "$label started rate=$sampleRate aec=${aec?.enabled} agc=${agc?.enabled} ns=${noise?.enabled}")
            diagnostics.started()
            val readBuffer = ByteArray(1_024)
            while (run.running.get() && !Thread.currentThread().isInterrupted) {
                val count = recorder.read(readBuffer, 0, readBuffer.size, AudioRecord.READ_BLOCKING)
                if (!run.running.get()) break
                if (count < 0) error("$label AudioRecord.read failed code=$count")
                if (count == 0) { Thread.sleep(2); continue }
                check(count % 2 == 0) { "Unaligned PCM16 read=$count" }
                diagnostics.captured(readBuffer, count)
                sendMicFrame(AudioFrame(AudioFrame.DIRECTION_MIC, micPurpose.get(), sampleRate, 1, readBuffer.copyOf(count)))
                diagnostics.sent(count) // Submitted to the session, not an acknowledgement by the phone.
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            if (run.running.get()) OalLog.w(TAG, "$label failed=${error.javaClass.simpleName} reason=${error.message?.take(160)}")
        } finally {
            run.running.set(false)
            runCatching { diagnostics?.close() }
            runCatching { recorder?.stop() }
            runCatching { aec?.release() }; runCatching { agc?.release() }; runCatching { noise?.release() }
            runCatching { recorder?.release() }
            run.recorder = null
        }
    }
    companion object { private const val TAG = "MicCaptureManager" }
}
