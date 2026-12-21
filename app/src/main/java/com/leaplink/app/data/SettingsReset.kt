package com.leaplink.app.data

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process

/**
 * "Limpar configurações" (aba Geral, 25/10/2026): tudo o que é escolha volta ao padrão e o
 * app reinicia, porque vários ajustes ficam em memória desde o início do processo
 * ([com.leaplink.app.audio.AudioBufferSettings], vídeo do CarPlay, resolução e FPS do AA...).
 *
 * Não apaga: aparelhos salvos e o histórico de conexão automática, pareamentos Bluetooth, a rede
 * do hotspot, a identidade e a credencial da telemetria, permissões já pedidas, a gravação de
 * chamada, o que foi aprendido sobre o Wi-Fi da central e a identificação do dongle Carlinkit.
 * O que fica no [AppPreferences] está em [AppPreferences.resetSettings].
 */
object SettingsReset {
    /** Arquivos só de escolhas: apagados inteiros. */
    private val SETTINGS_FILES = listOf(
        "audio_buffer", "aa_wireless_audio", "carplay_wireless_audio", "carplay_video_diagnostics",
        "android_auto_video", "projection_frame_rate", "android_auto_wireless", "panel_map_settings",
        "panel_screen", "panel_map", "overlay_positions",
    ) + com.leaplink.app.audio.WiredMusicBufferSettings.PREFS_FILES

    /** Arquivos mistos: só as chaves de escolha. */
    private val SETTINGS_KEYS = mapOf(
        // CarPlay: rede manual, SSID, senha e iPhone preferido ficam.
        "carplay_wireless" to listOf("p2p_channel", "bt_audio4", "main_buffered_audio", "hevc_video",
            "alac_media", "navigation_opus_high", "local_hotspot2"),
        // Carlinkit: o endereço e os nomes do dongle ficam.
        "carlinkit" to listOf("auto_connect", "audio_via_bluetooth", "phone_mic", "fps"),
    )

    /** Apaga, grava em disco e reinicia o app. Chamar fora da thread principal. */
    suspend fun resetAndRestart(context: Context) {
        val app = context.applicationContext
        AppPreferences.getInstance(app).resetSettings()
        SETTINGS_FILES.forEach { app.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        SETTINGS_KEYS.forEach { (file, keys) ->
            val editor = app.getSharedPreferences(file, Context.MODE_PRIVATE).edit()
            keys.forEach(editor::remove)
            editor.commit()
        }
        com.leaplink.app.diagnostics.OalLog.i("SettingsReset", "Settings reset to defaults; restarting")
        Handler(Looper.getMainLooper()).post {
            app.startActivity(Intent(app, com.leaplink.app.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            // Um respiro para o pedido sair antes do fim do processo.
            Handler(Looper.getMainLooper()).postDelayed({ Process.killProcess(Process.myPid()) }, 300)
        }
    }
}
