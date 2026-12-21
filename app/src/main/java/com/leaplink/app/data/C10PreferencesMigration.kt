package com.leaplink.app.data

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey

/** Retira ajustes técnicos antigos, preservando as escolhas úteis e celulares USB. */
object C10PreferencesMigration : DataMigration<Preferences> {
    /** Suba junto ao adicionar um passo novo abaixo. */
    const val CURRENT_VERSION = 2

    private val profileVersion = intPreferencesKey("c10_simple_profile_version")
    private val knownUsbPhones = stringPreferencesKey("known_usb_phones_json")
    private val knownUsbPhonesBackup = stringPreferencesKey("known_usb_phones_backup_json")
    private val retainedNames = setOf("display_mode", "mic_source", "known_usb_phones_json",
        "known_phones_json", "default_phone_id", "default_phone_name", "usb_auto_connect",
        "car_bar_top_permille", "car_bar_bottom_permille",
        "car_bar_top_enabled", "car_bar_bottom_enabled",
        "log_upload_enabled", "file_logging_enabled", "file_logging_autostart_usb")

    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        !com.leaplink.app.FeatureFlags.LEGACY_SETTINGS &&
            (currentData[profileVersion] ?: 0) < CURRENT_VERSION

    override suspend fun migrate(currentData: Preferences): Preferences {
        val result = currentData.toMutablePreferences()
        val from = currentData[profileVersion] ?: 0

        if (from < 1) {
            currentData.asMap().keys.filter { it.name !in retainedNames }.forEach {
                result.remove(it)
            }
        }

        if (from < 2) {
            // 0.3.1.1 — limpeza única da lista de celulares memorizados.
            //
            // Até a 0.3.1 a lista acumulou entradas que nunca projetaram, e os
            // registros antigos não têm VID/PID, que é o que permite
            // reconhecer um celular salvo antes da permissão USB. Zerar é mais
            // barato que adivinhar: a próxima conexão real regrava a entrada
            // completa. A cópia fica guardada para diagnóstico.
            //
            // Este passo é versionado justamente para não repetir: atualizações
            // futuras entram com `from >= 2` e preservam o que o usuário
            // acumulou daqui em diante.
            currentData[knownUsbPhones]?.let { result[knownUsbPhonesBackup] = it }
            result.remove(knownUsbPhones)
        }

        result[profileVersion] = CURRENT_VERSION
        return result
    }

    override suspend fun cleanUp() = Unit
}
