package com.leaplink.app.cluster.panel

import android.content.Context

/**
 * Aba "Painel" das configurações: o que o LeapLink mostra no painel do motorista fora do
 * mapa. O mapa do celular fica em [PanelMapPreferences], na mesma aba.
 */
object PanelScreenPreferences {
    private const val PREFS = "panel_screen"
    const val KEY_ENABLED = "enabled"
    const val KEY_WELCOME = "welcome"
    const val KEY_DEVICES = "devices"
    const val KEY_CONNECTION = "connection"
    const val KEY_NOW_PLAYING = "now_playing"
    const val KEY_NAVIGATION = "navigation"
    const val KEY_NAVIGATION_PRIORITY = "navigation_priority"
    const val KEY_ANNOUNCE_MEDIA = "announce_media"
    const val KEY_CALIBRATION = "calibration"
    const val PRIORITY_MAP = "map"
    const val PRIORITY_MANEUVERS = "maneuvers"
    const val KEY_CAROUSEL = "carousel"
    private const val KEY_CAROUSEL_SECONDS = "carousel_seconds"

    /** Intervalo do carrossel: mínimo, padrão e máximo, em segundos. */
    const val CAROUSEL_MIN_S = 10
    const val CAROUSEL_DEFAULT_S = 15
    const val CAROUSEL_MAX_S = 60

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Ocupar a área do mini-mapa do painel enquanto o LeapLink estiver aberto. */
    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)
    /**
     * "Bem-vindo ao LeapLink" por 5 s ao abrir. Tela base do app desde 23/10/2026: sempre
     * ligada, a opção saiu da aba Painel (um valor antigo salvo não vale mais).
     */
    @Suppress("UNUSED_PARAMETER")
    fun welcome(context: Context): Boolean = true
    /** A lista de aparelhos recentes, sem projeção. Tela base, como [welcome]. */
    @Suppress("UNUSED_PARAMETER")
    fun devices(context: Context): Boolean = true
    /** Protocolo, celular, vídeo e tempo da conexão, quando o mapa não está no painel. */
    fun connection(context: Context): Boolean = prefs(context).getBoolean(KEY_CONNECTION, true)

    /** A tela "tocando agora" entra no carrossel (com música). */
    fun nowPlaying(context: Context): Boolean = prefs(context).getBoolean(KEY_NOW_PLAYING, true)
    /** A tela "Navegação" (os cartões de manobra do LeapLink) entra no carrossel, com rota ativa. */
    fun navigation(context: Context): Boolean = PanelMapPreferences.request(context) && navigationSaved(context)
    fun navigationSaved(context: Context): Boolean = prefs(context).getBoolean(KEY_NAVIGATION, true)
    /** Com rota ativa, a tela que fica no painel: [PRIORITY_MAP] ou [PRIORITY_MANEUVERS]. */
    fun navigationPriority(context: Context): String =
        prefs(context).getString(KEY_NAVIGATION_PRIORITY, PRIORITY_MAP) ?: PRIORITY_MAP
    /** "Anunciar mídia": a música nova aparece por 5 s e o painel volta para onde estava. Depende do "Tocando agora". */
    fun announceMedia(context: Context): Boolean = nowPlaying(context) && announceMediaSaved(context)
    fun announceMediaSaved(context: Context): Boolean = prefs(context).getBoolean(KEY_ANNOUNCE_MEDIA, true)
    /** Alternar sozinho entre as telas da projeção (mini-mapa, navegação, conexão, tocando agora). */
    fun carousel(context: Context): Boolean = prefs(context).getBoolean(KEY_CAROUSEL, false)
    fun carouselSeconds(context: Context): Int =
        prefs(context).getInt(KEY_CAROUSEL_SECONDS, CAROUSEL_DEFAULT_S).coerceIn(CAROUSEL_MIN_S, CAROUSEL_MAX_S)

    fun save(context: Context, key: String, value: Boolean) {
        prefs(context).edit().putBoolean(key, value).apply()
    }

    /** Gabarito da área útil no lugar das telas (teste, para medir as sombras do painel). */
    fun calibration(context: Context): Boolean = prefs(context).getBoolean(KEY_CALIBRATION, false)

    fun saveNavigationPriority(context: Context, value: String) {
        prefs(context).edit().putString(KEY_NAVIGATION_PRIORITY, value).apply()
    }

    fun saveCarouselSeconds(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_CAROUSEL_SECONDS, seconds.coerceIn(CAROUSEL_MIN_S, CAROUSEL_MAX_S)).apply()
    }
}
