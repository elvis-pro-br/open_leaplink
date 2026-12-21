package com.leaplink.app.audio

import com.leaplink.app.transport.AudioPurpose

/** Wired music has an automatic reserve; conversation never borrows the music jitter buffer. */
internal object AudioBufferPolicy {
    const val REALTIME_QUEUE_MS = 60
    /**
     * Voz da navegação e do assistente (AA e CarPlay, cabo e sem fio): o celular manda
     * a fala em rajadas, e com o teto de 60 ms o excedente era descartado no meio da
     * frase (teste61: 59 descartes de 4–128 ms, o áudio "picotava"). Uma fala tolera
     * algumas centenas de ms de fila; a chamada continua em 60 ms por causa do eco.
     */
    const val SPEECH_QUEUE_MS = 400
    fun queueMs(purpose: AudioPurpose): Int =
        if (purpose == AudioPurpose.NAVIGATION || purpose == AudioPurpose.ASSISTANT) SPEECH_QUEUE_MS else REALTIME_QUEUE_MS
    const val REALTIME_TRACK_MS = 20
    const val WIRED_MEDIA_PENDING_MS = 200
    const val WIRED_MEDIA_PREROLL_MS = 100
    data class Plan(val pendingMs: Int, val prerollMs: Int, val trackBytes: Int, val targetFrames: Int)
    fun wirelessReserveFrames(plan: Plan, sampleRate: Int): Int =
        maxOf(plan.targetFrames, (sampleRate.toLong() * plan.prerollMs / 1000).toInt())
    fun plan(purpose: AudioPurpose, bufferedMedia: Boolean, sampleRate: Int, channels: Int,
             minimumBytes: Int, mediaMs: Int, boundedWirelessCarPlay: Boolean = false,
             wirelessTargetMs: Int = CarPlayWirelessAudioSettings.DEFAULT_TARGET_MS,
             wirelessCeilingMs: Int = CarPlayWirelessAudioSettings.MAX_PENDING_MS): Plan {
        require(sampleRate > 0 && channels in 1..2)
        val frameBytes = channels * 2
        // getMinBufferSize devolve erro (negativo) quando o audioserver da central
        // está morto ou reiniciando — teste de campo de 15/10/2026, nove quedas em
        // sete minutos no C10. Antes isto era um require e derrubava o app inteiro;
        // agora vale um mínimo estimado de 40 ms e quem cria o AudioTrack decide.
        @Suppress("NAME_SHADOWING")
        val minimumBytes = if (minimumBytes > 0) minimumBytes
            else (sampleRate.toLong() * frameBytes * 40 / 1000).toInt().coerceAtLeast(frameBytes)
        val buffered = purpose == AudioPurpose.MEDIA && bufferedMedia
        val wiredMedia = purpose == AudioPurpose.MEDIA && !bufferedMedia
        val pendingMs = when { buffered && boundedWirelessCarPlay -> wirelessCeilingMs
            buffered -> mediaMs.coerceIn(500, 1500)
            wiredMedia -> WIRED_MEDIA_PENDING_MS
            else -> queueMs(purpose) }
        // O piso também vale para setBufferSizeInFrames: pedir o mínimo no Builder
        // e depois reduzi-lo a 20 ms desfaz a proteção. Na central isso limitou a
        // reprodução a ~500 ms/s com chegada regular de ~1000 ms/s.
        val minimumFrames = ((minimumBytes.toLong() + frameBytes - 1) / frameBytes).toInt()
        val targetFrames = maxOf(minimumFrames,
            (sampleRate.toLong() * REALTIME_TRACK_MS / 1000).toInt().coerceAtLeast(1))
        val requested = if (buffered && boundedWirelessCarPlay) {
            // Do not hide another 1-2 seconds of WCP audio inside AudioTrack.
            maxOf(minimumBytes, (sampleRate.toLong() * frameBytes * pendingMs / 1000).toInt())
        } else if (buffered) {
            maxOf(minimumBytes * 4, 16384, (sampleRate.toLong() * frameBytes * (pendingMs + 1000) / 1000).toInt())
        } else maxOf(minimumBytes, targetFrames * frameBytes)
        val aligned = ((requested.toLong() + frameBytes - 1) / frameBytes * frameBytes).toInt()
        // O alvo já vem da lista de quem chamou (WCP ou AA sem fio); aqui só não passa do teto.
        return Plan(pendingMs, when { buffered && boundedWirelessCarPlay -> wirelessTargetMs.coerceIn(1, wirelessCeilingMs)
            buffered -> pendingMs / 2
            wiredMedia -> WIRED_MEDIA_PREROLL_MS
            else -> 0 }, aligned, targetFrames)
    }
}
