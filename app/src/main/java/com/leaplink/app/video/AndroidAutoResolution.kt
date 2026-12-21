package com.leaplink.app.video

import android.content.Context

/**
 * A resolução do Android Auto escolhida pelo usuário, como a do CarPlay
 * ([CarPlayResolution]).
 *
 * [AUTO] oferece da maior que a central decodifica (até 2560×1440) para baixo, e o
 * celular escolhe. As outras são o teto: a central oferece dela para baixo. Pedir
 * só uma resolução não funciona no sem fio: o celular recusou 1080p e 1440p sozinhas
 * e nunca mandou vídeo (teste47, 19/10); pelo hotspot local ele só aceita 720p.
 */
enum class AndroidAutoResolution(
    val label: String,
    val key: String,
    /** O tamanho da interface recomendado nesta resolução (testado no C10); `null` na automática. */
    val recommendedDpi: Int? = null,
) {
    AUTO("Automática", ""),
    HD("1280×720 (HD)", "720p", 160),
    FULL_HD("1920×1080 (Full HD)", "1080p", 200),
    QHD("2560×1440 (2K)", "1440p", 240),
    ;

    companion object {
        /** Da menor para a maior, como em [VideoAutoConfigurator]. */
        private val ORDER = listOf("480p", "720p", "1080p", "1440p")

        @Volatile var selected: AndroidAutoResolution = AUTO
            private set
        private var context: Context? = null

        fun init(context: Context) {
            this.context = context.applicationContext
            selected = entries.firstOrNull {
                it.name == context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            } ?: AUTO
        }

        fun update(value: AndroidAutoResolution) {
            context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(KEY, value.name)?.apply()
            selected = value
        }

        /** A opção desta largura de vídeo (1280, 1920, 2560); `null` fora delas. */
        fun forWidth(width: Int): AndroidAutoResolution? = when (width) {
            1280 -> HD
            1920 -> FULL_HD
            2560 -> QHD
            else -> null
        }

        /** O teto da sessão: o escolhido, sem passar de [decodable]. */
        fun resolutionFor(decodable: String): String {
            val chosen = selected.takeIf { it != AUTO }?.key ?: return decodable
            val max = ORDER.indexOf(decodable)
            return if (max >= 0 && ORDER.indexOf(chosen) > max) decodable else chosen
        }

        /** A negociação fica como salva: a escolha só baixa o teto. */
        fun autoNegotiate(saved: Boolean): Boolean = saved

        private const val PREFS = "android_auto_video"
        private const val KEY = "resolution"
    }
}
