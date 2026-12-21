package com.leaplink.app.audio

import android.content.Context

/**
 * Buffer de áudio configurável: quanto atraso o player aceita antes de descartar.
 *
 * Desde 25/10/2026 o Android Auto não usa mais este ajuste: o cabo tem
 * [AndroidAutoWiredAudioSettings] e o sem fio [AndroidAutoWirelessAudioSettings]. Fica para
 * quem ainda abre a música com o modo "buffered" padrão, sem tela própria.
 * CarPlay por USB e fluxos de voz usam uma política separada sem pré-acúmulo.
 * No CarPlay sem fio (11/10/2026, M9)
 * a música chega em rajadas a cada ~400 ms; com teto de 250–300 ms parte de cada
 * rajada era descartada e o som engasgava. O iPhone declara 1000 ms de latência
 * para o fluxo de mídia. Desde 12/10/2026 o padrão é acumular até 1000 ms e
 * tocar a partir de ~500 ms guardados (metade do teto, em [AudioPurposeSlot]):
 * Mínimo 500/250, Médio 1000/500, Máximo 1500/750 (Android Auto).
 *
 * É lido em [AudioPurposeSlot] quando o slot é criado ou reinicia, então uma troca
 * vale a partir da próxima conexão. SharedPreferences, não DataStore: o player lê
 * de forma síncrona, fora de corrotina.
 */
object AudioBufferSettings {
    const val DEFAULT_MS = 1000
    /** Nomes de intensidade usados também pelo seletor independente do CarPlay. */
    val OPTIONS = listOf(500 to "Mínimo", 1000 to "Médio", 1500 to "Máximo")
    val OPTIONS_MS = OPTIONS.map { it.first }

    fun label(ms: Int): String = OPTIONS.first { it.first == sanitize(ms) }.second

    private const val PREFS = "audio_buffer"
    /** Chave nova em 12/10/2026: o 500 salvo de antes (Médio) viraria Mínimo. */
    private const val KEY = "buffer_ms2"

    @Volatile var bufferMs: Int = DEFAULT_MS
        private set

    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        bufferMs = sanitize(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, DEFAULT_MS))
    }

    fun update(ms: Int) {
        val value = sanitize(ms)
        bufferMs = value
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY, value)?.apply()
    }

    /** Valor fora da lista (de uma versão anterior) vira a opção mais próxima. */
    private fun sanitize(ms: Int): Int = OPTIONS_MS.minBy { kotlin.math.abs(it - ms) }
}
