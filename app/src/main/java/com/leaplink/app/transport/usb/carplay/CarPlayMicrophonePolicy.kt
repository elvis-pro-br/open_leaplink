package com.leaplink.app.transport.usb.carplay

import android.media.MediaRecorder
import java.util.Locale

/**
 * Fonte do microfone do CarPlay: sempre [MediaRecorder.AudioSource.VOICE_COMMUNICATION],
 * como o Android Auto (16/10/2026), e sem segunda tentativa.
 *
 * teste67 (20/10/2026, 23:31): a Siri abriu o microfone em VOICE_RECOGNITION, a fonte
 * que o assistente da central usa, e o serviço de áudio da central morreu no meio da
 * abertura (`AudioFlinger server died!`); a troca imediata para VOICE_COMMUNICATION, com
 * o serviço ainda reiniciando, o derrubou de novo. Volante e áudio pararam, e quedas
 * repetidas do serviço de áudio podem levar a central a um reset de fábrica.
 */
internal object CarPlayMicrophonePolicy {
    @Suppress("UNUSED_PARAMETER")
    fun source(audioType: String): Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION

    /** Nunca há outra fonte depois de uma falha: a falha pode ser o serviço de áudio caindo. */
    @Suppress("UNUSED_PARAMETER")
    fun fallback(source: Int): Int? = null

    /** A taxa em que o microfone da central já funciona no Android Auto. */
    const val SAFE_CAPTURE_RATE = 16_000

    /**
     * Quantas vezes a taxa pedida pelo iPhone é maior que a gravada. A Siri pede 48 kHz;
     * grava em 16 kHz (como o Android Auto, sem forçar outra configuração de entrada no
     * serviço de áudio da central) e o LeapLink sobe para 48 kHz. A chamada fica como está.
     */
    fun captureFactor(telephony: Boolean, sampleRate: Int, frameBytes: Int): Int {
        if (telephony || sampleRate <= SAFE_CAPTURE_RATE || sampleRate % SAFE_CAPTURE_RATE != 0) return 1
        val factor = sampleRate / SAFE_CAPTURE_RATE
        return if ((frameBytes / 2) % factor == 0) factor else 1
    }

    /** PCM 16 bits mono de [input] para [output], [factor] vezes mais amostras, por interpolação linear. */
    fun upsample(input: ByteArray, output: ByteArray, factor: Int) {
        val samples = input.size / 2
        require(output.size == input.size * factor)
        fun sample(i: Int): Int = (input[2 * i].toInt() and 0xff) or (input[2 * i + 1].toInt() shl 8)
        var out = 0
        for (i in 0 until samples) {
            val current = sample(i)
            val next = if (i + 1 < samples) sample(i + 1) else current
            for (k in 0 until factor) {
                val value = current + (next - current) * k / factor
                output[out++] = value.toByte()
                output[out++] = (value shr 8).toByte()
            }
        }
    }
}
