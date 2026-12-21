package com.leaplink.app.audio

import android.content.Context

/**
 * Música por cabo (25/10/2026, pedido do dono): CarPlay ([CarPlayWiredAudioSettings], canal 100)
 * e Android Auto ([AndroidAutoWiredAudioSettings]) usam a reserva limitada do sem fio, com
 * valores de cabo: alvo de 100/200/300 ms (Baixo/Médio/Alto), padrão no Médio, e acumulador
 * (fila máxima, contando o que está no AudioTrack) de [MAX_PENDING_MS]. Cada um guarda o seu.
 *
 * Antes: o CarPlay por cabo tinha fila fixa de 200 ms e começava com 100 ms; o AA por cabo
 * usava [AudioBufferSettings] (fila de 500/1000/1500 ms, começo com metade e até 1 s a mais
 * escondido no AudioTrack).
 *
 * Depois de secar, a volta é com o menor entre o alvo e [CarPlayWirelessAudioSettings.RESUME_MS];
 * ao contrário do sem fio, nada do que chega depois é pulado ([AudioPlayer.setWiredMedia]).
 * O alvo é lido quando o fluxo de música abre (CarPlay) ou a sessão começa (AA).
 */
open class WiredMusicBufferSettings internal constructor(private val prefs: String) {
    @Volatile var targetMs = DEFAULT_TARGET_MS
        private set
    private var context: Context? = null

    fun init(context: Context) {
        this.context = context.applicationContext
        targetMs = sanitize(this.context!!.getSharedPreferences(prefs, Context.MODE_PRIVATE)
            .getInt(TARGET_KEY, DEFAULT_TARGET_MS))
    }

    fun update(ms: Int) {
        targetMs = sanitize(ms)
        context?.getSharedPreferences(prefs, Context.MODE_PRIVATE)?.edit()
            ?.putInt(TARGET_KEY, targetMs)?.apply()
    }

    fun label(ms: Int): String = OPTIONS.first { it.first == sanitize(ms) }.second

    companion object {
        /**
         * 29/10/2026 (pedido do dono, depois da bancada com travada de 1 s a cada 10 s e USB
         * lenta como a do C10): alvos de 200/500/1000/1500 ms, padrão no Alto (1000), que cobre
         * a pior coleta de lixo já vista no C10 (983 ms, `ThreadFlipBegin blocked`). O alvo fica
         * dentro do AudioTrack, que o mixer nativo continua tocando enquanto o Java está parado.
         * O acumulador vai a 2500 ms (alvo máximo + 1 s de travada): com 1000 ms, cada travada
         * de 1 s estourava o teto e ~0,8 s de música era descartado (o pulo que se ouvia).
         * Chave nova: todos começam no padrão novo.
         *

         * 1000 ms desde 28/10/2026 (era 500). No C10 a recepção por cabo para de 300 a 450 ms
         * várias vezes por minuto (coleta de lixo do app); com 500 o nível vivia em ~450 ms,
         * a travada esvaziava tudo e a rajada seguinte estourava o teto e era descartada.
         * O alvo de início continua 100/200/300 ms: o atraso só cresce depois de uma travada.
         */
        const val MAX_PENDING_MS = 2500
        const val DEFAULT_TARGET_MS = 1000
        val OPTIONS = listOf(200 to "Baixo", 500 to "Médio", 1000 to "Alto", 1500 to "Máximo")
        internal fun sanitize(ms: Int): Int = OPTIONS.minBy { kotlin.math.abs(it.first.toLong() - ms) }.first
        private const val TARGET_KEY = "media_target_ms_v2"
        /** Arquivos de preferência, para o "Limpar configurações". */
        val PREFS_FILES = listOf("carplay_wired_audio", "aa_wired_audio")
    }
}

object CarPlayWiredAudioSettings : WiredMusicBufferSettings("carplay_wired_audio")

object AndroidAutoWiredAudioSettings : WiredMusicBufferSettings("aa_wired_audio")
