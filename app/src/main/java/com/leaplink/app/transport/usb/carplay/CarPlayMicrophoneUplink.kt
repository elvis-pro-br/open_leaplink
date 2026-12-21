package com.leaplink.app.transport.usb.carplay

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.leaplink.app.transport.usb.carplay.airplay.AudioCodecKind
import com.leaplink.app.transport.usb.carplay.airplay.MicrophoneConfig
import com.leaplink.app.transport.usb.carplay.airplay.MicrophoneCounters
import com.leaplink.app.transport.usb.carplay.airplay.MicrophonePacketizer
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.concurrent.atomic.AtomicBoolean

/** The negotiated voice stream owns capture, codec and RTP counters until TEARDOWN. */
internal class CarPlayMicrophoneUplink(
    private val config: MicrophoneConfig,
    private val onDiagnostic: (String) -> Unit,
    private val context: android.content.Context? = null,
    private val echoReference: com.leaplink.app.audio.EchoReference? = null,
) : Closeable {
    private val running = AtomicBoolean(true)
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var socket: DatagramSocket? = null
    private val worker = Thread(::run, "leaplink-carplay-mic").apply { isDaemon = true; start() }

    /**
     * O fluxo de voz anunciado no `/info` não depende do microfone: sem permissão, com o
     * microfone suspenso ([com.leaplink.app.audio.MicrophoneGuard]) ou recusado, ou com a
     * leitura falhando no meio, ele segue até o TEARDOWN mandando silêncio no ritmo dos
     * quadros. Sem as entradas no `/info` o iPhone não abre nenhum áudio da central, nem a
     * música (C10, 16/10: `microphone=false` e só o vídeo 110 a sessão inteira).
     */
    @SuppressLint("MissingPermission")
    private fun run() {
        var encoder: CarPlayMicrophoneEncoder? = null
        var aec: AcousticEchoCanceler? = null
        var noise: NoiseSuppressor? = null
        var capture: AudioRecord? = null
        var output: DatagramSocket? = null
        var diagnostics: com.leaplink.app.audio.MicrophoneDiagnostics? = null
        var callMode: Closeable? = null
        var echo: com.leaplink.app.audio.SpeexEchoCanceller? = null
        val telephony = config.audioType.equals("telephony", ignoreCase = true)
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            require(config.channels == 1 && config.codec != AudioCodecKind.AAC_LC)
            if (config.codec == AudioCodecKind.OPUS) {
                encoder = CarPlayMicrophoneEncoder(config.bitrate ?: 48_000)
                check(encoder.available) { "Opus microphone encoder unavailable" }
            }
            output = DatagramSocket()
            socket = output
            val counters = MicrophoneCounters()
            val frame = ByteArray(config.frameBytes)
            // Siri: grava em 16 kHz, como o Android Auto, e sobe para a taxa do iPhone.
            val factor = CarPlayMicrophonePolicy.captureFactor(telephony, config.sampleRate, config.frameBytes)
            val captureRate = config.sampleRate / factor
            val raw = if (factor == 1) frame else ByteArray(config.frameBytes / factor)
            fun send(pcm: ByteArray) {
                val packets = encoder?.encode(pcm) ?: listOf(MicrophonePacketizer.toWirePcm(pcm))
                for (body in packets) {
                    if (!running.get() || body.isEmpty()) break
                    val sealed = MicrophonePacketizer.sealPacket(config.key, config.payloadType, counters,
                        body, config.rtpSamplesPerPacket)
                    output.send(DatagramPacket(sealed, sealed.size, config.host, config.port))
                    diagnostics?.sent(sealed.size)
                }
            }
            fun silence(reason: String) {
                onDiagnostic("carplay mic silence type=${config.audioType} codec=${config.codec} reason=${reason.take(160)}")
                val quiet = ByteArray(config.frameBytes)
                val frameNs = config.samplesPerPacket * 1_000_000_000L / config.sampleRate
                var next = System.nanoTime()
                while (running.get()) {
                    send(quiet)
                    next += frameNs
                    val waitMs = (next - System.nanoTime()) / 1_000_000L
                    if (waitMs > 0) Thread.sleep(waitMs)
                }
            }

            val opened = runCatching {
                check(context == null || context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED) { "sem permissão de microfone (RECORD_AUDIO)" }
                com.leaplink.app.audio.MicrophoneGuard.blockedReason()?.let { error("microfone suspenso: $it") }
                if (telephony) {
                    com.leaplink.app.diagnostics.CallTrace.event("carplay", "microfone da chamada abrindo", active = true)
                    callMode = com.leaplink.app.audio.CallCommunicationMode.acquire(context, onDiagnostic)
                }
                val minimum = AudioRecord.getMinBufferSize(captureRate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT)
                check(minimum > 0) { "AudioRecord unsupported rate" }
                // Recognition and telephony are different capture policies on AAOS/LeapOS.
                val source = CarPlayMicrophonePolicy.source(config.audioType)
                val bufferSize = maxOf(minimum * 2, raw.size * 4)
                // Uma tentativa só: se a abertura falha, o serviço de áudio da central pode estar
                // caindo, e abrir outra fonte logo em seguida o derrubou de novo (teste67).
                capture = com.leaplink.app.audio.MicrophoneGuard.measure("carplay mic") {
                    createRecorder(source, bufferSize, captureRate)
                }
                if (capture == null) com.leaplink.app.audio.MicrophoneGuard.trip("carplay mic: abertura falhou")
                val recording = checkNotNull(capture) { "AudioRecord not initialized" }
                recorder = recording
                if (telephony && echoReference != null) {
                    echo = com.leaplink.app.audio.SpeexEchoCanceller.create(config.frameBytes / 2, config.sampleRate, 200)
                }
                val platformAecAvailable = telephony && runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)
                if (platformAecAvailable) {
                    aec = runCatching { AcousticEchoCanceler.create(recording.audioSessionId) }.getOrNull()
                    val effect = aec
                    if (effect != null) runCatching {
                        val desired = echo == null
                        val status = effect.setEnabled(desired)
                        if (status != android.media.audiofx.AudioEffect.SUCCESS || effect.enabled != desired) {
                            echo?.close(); echo = null
                            effect.setEnabled(true)
                            onDiagnostic("carplay mic software AEC skipped: platform control rejected status=$status")
                        }
                    }.onFailure {
                        echo?.close(); echo = null
                        runCatching { effect.setEnabled(true) }
                        onDiagnostic("carplay mic software AEC skipped: platform control unavailable")
                    }
                }
                if (echo != null && platformAecAvailable && aec == null) {
                    echo?.close(); echo = null // An unowned platform AEC may already be active.
                }
                noise = runCatching {
                    if (telephony && NoiseSuppressor.isAvailable()) NoiseSuppressor.create(recording.audioSessionId)?.apply { enabled = true } else null
                }.getOrNull()
                diagnostics = com.leaplink.app.audio.MicrophoneDiagnostics(recording, context, "carplay mic type=${config.audioType}", onDiagnostic)
                recording.startRecording()
                check(recording.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone recording refused" }
                var primed = 0
                if (!telephony) {
                    // Siri: espera o primeiro áudio, mas não troca de fonte com o gravador
                    // aberto; trocar com o serviço de áudio da central instável o derrubou.
                    primed = awaitFirstAudio(recording, raw)
                    if (primed == 0 && running.get()) onDiagnostic(
                        "carplay mic source=${com.leaplink.app.audio.MicSourcePolicy.name(recording.audioSource)} " +
                            "gave no audio in ${com.leaplink.app.audio.MicSourcePolicy.FIRST_FRAME_TIMEOUT_MS}ms; keeping it type=${config.audioType}")
                }
                primed
            }
            if (opened.isFailure) {
                val error = opened.exceptionOrNull()
                if (error is InterruptedException) throw error
                runCatching { diagnostics?.close() }; diagnostics = null
                runCatching { capture?.stop() }; runCatching { capture?.release() }; capture = null; recorder = null
                if (running.get()) silence("${error?.javaClass?.simpleName}: ${error?.message}")
                return
            }
            val live = checkNotNull(capture)
            onDiagnostic("carplay mic started type=${config.audioType} codec=${config.codec} rate=${config.sampleRate} captureRate=$captureRate " +
                "source=${com.leaplink.app.audio.MicSourcePolicy.name(live.audioSource)} frameMs=${config.frameMillis} " +
                "peer=${config.host.hostAddress}:${config.port} aec=${aec?.enabled} softwareAec=${echo != null} ns=${noise?.enabled}")
            diagnostics?.started()
            val reference = ShortArray(config.frameBytes / 2)
            val captureClock = android.media.AudioTimestamp()
            var capturedFrames = 0L
            var processedFrames = 0L
            var echoProcessingNs = 0L
            var offset = opened.getOrDefault(0)
            while (running.get()) {
                // O primeiro áudio (awaitFirstAudio) pode já ter enchido o bloco: com a Siri em
                // 16 kHz o bloco tem 640 bytes, e ler "o que falta" (0 bytes) girava para sempre
                // sem enviar nada (teste68: microfone aberto, frames=0, a Siri não ouviu).
                val count = if (offset >= raw.size) 0
                    else live.read(raw, offset, raw.size - offset, AudioRecord.READ_BLOCKING)
                if (count < 0) {
                    if (!running.get()) break
                    // A entrada caiu no meio (serviço de áudio da central): o fluxo segue mudo.
                    runCatching { live.stop() }
                    silence("AudioRecord read failed code=$count")
                    break
                }
                if (count == 0 && offset < raw.size) { Thread.sleep(2); continue }
                offset += count
                if (offset < raw.size) continue
                offset = 0
                if (factor > 1) CarPlayMicrophonePolicy.upsample(raw, frame, factor)
                diagnostics?.captured(frame)
                capturedFrames += frame.size / 2
                val canceller = echo
                if (canceller != null && echoReference != null) {
                    val start = System.nanoTime()
                    val timestampOk = runCatching {
                        live.getTimestamp(captureClock, android.media.AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                    }.getOrDefault(false)
                    val endNs = if (timestampOk &&
                        captureClock.framePosition >= capturedFrames) captureClock.nanoTime -
                        (captureClock.framePosition - capturedFrames) * 1_000_000_000L / config.sampleRate else start
                    echoReference.read(reference, endNs, config.sampleRate)
                    if (canceller.process(frame, reference)) processedFrames++
                    echoProcessingNs += System.nanoTime() - start
                    if (processedFrames > 0 && processedFrames % 250L == 0L) onDiagnostic(
                        "carplay mic echo frames=$processedFrames averageUs=${echoProcessingNs / processedFrames / 1000}")
                }
                if (telephony) com.leaplink.app.audio.CallAudioCapture.sent(config.sampleRate, config.channels, frame)
                send(frame)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            if (running.get()) onDiagnostic("carplay mic failed type=${config.audioType} failureClass=${error.javaClass.simpleName} " +
                "reason=${error.message?.take(160)}")
        } finally {
            running.set(false)
            runCatching { diagnostics?.close() }
            runCatching { capture?.stop() }
            runCatching { aec?.release() }; runCatching { noise?.release() }
            runCatching { echo?.close() }
            runCatching { capture?.release() }; runCatching { encoder?.close() }
            // O modo de ligação sai só depois que o gravador foi liberado, como no DiPlay:
            // trocar o caminho do HAL com a entrada de voz ainda aberta é o suspeito das
            // travadas da central ao sair das chamadas (16/10).
            runCatching { callMode?.close() }
            output?.close()
            recorder = null; socket = null
            if (telephony) {
                com.leaplink.app.diagnostics.CallTrace.event("carplay", "microfone da chamada fechado", active = false)
            }
        }
    }

    /**
     * Lê sem bloquear até chegar o primeiro bloco ou vencer o prazo de
     * [com.leaplink.app.audio.MicSourcePolicy.FIRST_FRAME_TIMEOUT_MS]. O que chegou fica
     * no começo de [frame]; devolve quantos bytes.
     */
    private fun awaitFirstAudio(capture: AudioRecord, frame: ByteArray): Int {
        val deadline = android.os.SystemClock.elapsedRealtime() + com.leaplink.app.audio.MicSourcePolicy.FIRST_FRAME_TIMEOUT_MS
        while (running.get() && android.os.SystemClock.elapsedRealtime() < deadline) {
            val count = capture.read(frame, 0, frame.size, AudioRecord.READ_NON_BLOCKING)
            if (count < 0) return 0
            if (count > 0) return count - count % 2
            Thread.sleep(5)
        }
        return 0
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(source: Int, bufferSize: Int, rate: Int): AudioRecord? {
        var candidate: AudioRecord? = null
        try {
            candidate = AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, bufferSize)
            if (candidate.state == AudioRecord.STATE_INITIALIZED) return candidate
            onDiagnostic("carplay mic source unsupported source=$source rate=$rate state=${candidate.state}")
        } catch (error: SecurityException) {
            runCatching { candidate?.release() }
            throw error // A denied permission must not become a source-fallback attempt.
        } catch (error: IllegalArgumentException) {
            onDiagnostic("carplay mic source rejected source=$source failureClass=${error.javaClass.simpleName}")
        }
        runCatching { candidate?.release() }
        return null
    }

    override fun close() {
        running.set(false)
        // stop wakes a blocking AudioRecord.read; release remains with its worker.
        runCatching { recorder?.stop() }
        socket?.close()
        worker.interrupt()
    }

    fun awaitStopped(timeoutMs: Long): Boolean {
        if (Thread.currentThread() === worker) return false
        try { worker.join(timeoutMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        return !worker.isAlive
    }
}
