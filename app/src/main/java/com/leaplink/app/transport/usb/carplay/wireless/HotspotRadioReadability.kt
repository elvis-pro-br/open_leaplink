package com.leaplink.app.transport.usb.carplay.wireless

import android.content.Context
import android.os.Build

/**
 * Se esta central deixa ler o canal real do hotspot local.
 *
 * No C10 (Android 11) a leitura falha sempre com o mesmo erro (nl80211 errno=13, sem
 * permissão), e o hotspot esperava 6 s por ela em toda conexão sem fio, para no fim
 * anunciar o canal "sem verificação" (logs de 22 e 23/10/2026: ~7 s de ~10 s de subida).
 * Depois da primeira falha, as próximas conexões pulam a espera. Vale por versão do
 * firmware: uma atualização da central refaz o teste.
 */
internal object HotspotRadioReadability {
    private const val PREFS = "hotspot_radio"
    private const val KEY_UNREADABLE_ON = "unreadable_on_build"

    fun knownUnreadable(context: Context): Boolean =
        prefs(context).getString(KEY_UNREADABLE_ON, null) == Build.FINGERPRINT

    fun markUnreadable(context: Context) {
        prefs(context).edit().putString(KEY_UNREADABLE_ON, Build.FINGERPRINT).apply()
    }

    fun clear(context: Context) {
        if (prefs(context).contains(KEY_UNREADABLE_ON)) prefs(context).edit().remove(KEY_UNREADABLE_ON).apply()
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
