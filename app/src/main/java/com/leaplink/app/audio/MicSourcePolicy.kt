package com.leaplink.app.audio

import android.media.MediaRecorder

/**
 * Qual `AudioSource` abrir para o microfone, e em que ordem tentar.
 *
 * Telemetria do C10 em 15/10/2026 (Android Auto, comando de voz do Google): o
 * `AudioRecord` com [MediaRecorder.AudioSource.VOICE_RECOGNITION] ficou em
 * RECORDING, no microfone embutido, com as chaves de privacidade da LeapOS
 * liberadas, e mesmo assim `read()` não devolveu um byte em até 18 s. No CarPlay de
 * outro C10 o mesmo microfone entregou áudio com
 * [MediaRecorder.AudioSource.VOICE_COMMUNICATION]. A suspeita é a LeapOS reservar o
 * reconhecimento de voz para o assistente dela; por isso a captura tenta as fontes
 * em ordem e troca quando a primeira não entrega nada em [FIRST_FRAME_TIMEOUT_MS].
 *
 * A fonte que funcionou fica lembrada ([remember]) até o app fechar: o próximo
 * comando de voz já abre nela, sem pagar a espera de novo.
 */
object MicSourcePolicy {
    /** Quanto esperar pelo primeiro bloco de áudio antes de trocar de fonte. */
    const val FIRST_FRAME_TIMEOUT_MS = 700L

    /** A ordem de tentativa, da preferida para a de último recurso. */
    // Sem VOICE_RECOGNITION: na central ela é do assistente da LeapOS, e abri-la junto
    // derrubou o serviço de áudio (16/10 no Android Auto, teste67 na Siri do CarPlay).
    val ORDER: List<Int> = listOf(
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        MediaRecorder.AudioSource.MIC,
    )

    @Volatile private var working: Int? = null

    /** As fontes a tentar agora: a que já funcionou primeiro, depois as outras. */
    fun attempts(): List<Int> {
        val known = working ?: return ORDER
        return listOf(known) + ORDER.filter { it != known }
    }

    /** Guarda [source] como a que entregou áudio. */
    fun remember(source: Int) { working = source }

    /** Nome curto para log e para a tela de diagnóstico. */
    fun name(source: Int): String = when (source) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "voice_recognition"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "voice_communication"
        MediaRecorder.AudioSource.MIC -> "mic"
        MediaRecorder.AudioSource.CAMCORDER -> "camcorder"
        MediaRecorder.AudioSource.UNPROCESSED -> "unprocessed"
        else -> "source_$source"
    }
}
