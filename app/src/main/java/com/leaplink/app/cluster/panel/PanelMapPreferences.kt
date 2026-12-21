package com.leaplink.app.cluster.panel

import android.content.Context

/**
 * Mapa no painel do motorista, para o Android Auto e o CarPlay (aba Painel).
 *
 * Duas camadas: [request] oferece a segunda tela ao celular na negociação — vale na
 * próxima conexão; [show] decide se o mapa que chega aparece no painel — com o painel
 * do LeapLink aberto, vale na hora. Antes eram uma opção em cada aba de protocolo
 * (CarPlay ligada, Android Auto desligada); as escolhas antigas não foram migradas.
 */
object PanelMapPreferences {
    private const val PREFS = "panel_map_settings"
    const val KEY_REQUEST = "request_projection"
    const val KEY_SHOW = "show_minimap"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * "Receber mapa e manobras do celular": o celular recebe a oferta da segunda tela. Depende de
     * "Usar o painel do motorista" (23/10/2026): com o painel desligado, nada é pedido.
     */
    fun request(context: Context): Boolean =
        PanelScreenPreferences.enabled(context) && requestSaved(context)

    /** O valor salvo de [request]; a tela mostra a escolha mesmo com o painel desligado. */
    fun requestSaved(context: Context): Boolean = prefs(context).getBoolean(KEY_REQUEST, true)

    /** "Mostrar mini-mapa no painel": só vale com [request] ligada. */
    fun show(context: Context): Boolean = request(context) && prefs(context).getBoolean(KEY_SHOW, true)

    /** O valor salvo de [show], para o interruptor mostrar a escolha mesmo com [request] desligada. */
    fun showSaved(context: Context): Boolean = prefs(context).getBoolean(KEY_SHOW, true)

    fun save(context: Context, key: String, enabled: Boolean) {
        prefs(context).edit().putBoolean(key, enabled).apply()
        if (key == KEY_REQUEST) PanelMapAndroidAuto.resetRejection()
    }
}
