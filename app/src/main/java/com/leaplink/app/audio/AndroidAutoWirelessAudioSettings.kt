package com.leaplink.app.audio

import android.content.Context

/**
 * Música do Android Auto sem fio (25/10/2026, pedido do dono): a reserva limitada do
 * CarPlay sem fio ([CarPlayWirelessAudioSettings]), com os mesmos valores e um alvo salvo próprio.
 *
 * Antes o AA sem fio usava a política do cabo ([AudioBufferSettings]): fila de 1000 ms,
 * começo com 500 ms e mais até 1 s escondido no AudioTrack; depois de secar, acumulava os
 * 500 ms inteiros de novo. Agora:
 * - fila máxima (acumulador) de [MAX_PENDING_MS], contando o que já está no AudioTrack;
 * - toca a partir do alvo: os mesmos do WCP (desde 29/10/2026, 500/1000/1500/2000 ms, padrão 1000);
 * - depois de secar, volta com [CarPlayWirelessAudioSettings.RESUME_MS] e, por
 *   [CarPlayWirelessAudioSettings.CATCH_UP_WINDOW_MS], pula o atrasado que passar do alvo
 *   mais [CarPlayWirelessAudioSettings.CATCH_UP_SLACK_MS] — os mesmos valores do WCP.
 *
 * Em teste (25/10/2026, pedido do dono): teto, alvos e padrão iguais aos do WCP; a lista e o
 * teto vêm de lá, então mudam juntos.
 *
 * O alvo é lido quando a sessão nativa começa: uma troca vale na próxima conexão.
 * Por cabo o AA continua em [AudioBufferSettings].
 */
object AndroidAutoWirelessAudioSettings {
    const val MAX_PENDING_MS = CarPlayWirelessAudioSettings.MAX_PENDING_MS
    const val DEFAULT_TARGET_MS = CarPlayWirelessAudioSettings.DEFAULT_TARGET_MS
    val OPTIONS = CarPlayWirelessAudioSettings.OPTIONS
    @Volatile var targetMs = DEFAULT_TARGET_MS
        private set
    private var context: Context? = null
    fun init(context: Context) {
        this.context = context.applicationContext
        targetMs = sanitize(this.context!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(TARGET_KEY, DEFAULT_TARGET_MS))
    }
    fun update(ms: Int) {
        targetMs = sanitize(ms)
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putInt(TARGET_KEY, targetMs)?.apply()
    }
    fun label(ms: Int): String = OPTIONS.first { it.first == sanitize(ms) }.second
    internal fun sanitize(ms: Int): Int = OPTIONS.minBy { kotlin.math.abs(it.first.toLong() - ms) }.first
    private const val PREFS = "aa_wireless_audio"
    private const val TARGET_KEY = "media_target_ms_v2"
}
