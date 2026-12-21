package com.leaplink.app.data

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class C10PreferencesMigrationTest {

    private val display = stringPreferencesKey("display_mode")
    private val mic = stringPreferencesKey("mic_source")
    private val autoConnect = booleanPreferencesKey("usb_auto_connect")
    private val history = stringPreferencesKey("known_usb_phones_json")
    private val historyBackup = stringPreferencesKey("known_usb_phones_backup_json")
    private val version = intPreferencesKey("c10_simple_profile_version")
    private val resolution = stringPreferencesKey("aa_resolution")
    private val autoDpi = booleanPreferencesKey("aa_auto_dpi")
    private val gain = intPreferencesKey("volume_offset_media")
    private val upload = booleanPreferencesKey("log_upload_enabled")

    @Test fun `upgrade preserves user choices while removing technical overrides`() = runBlocking {
        val original = mutablePreferencesOf(
            display to "system_ui_visible", mic to "phone", autoConnect to false,
            resolution to "4k", autoDpi to false, gain to 100, upload to true,
        )
        assertTrue(C10PreferencesMigration.shouldMigrate(original))
        val migrated = C10PreferencesMigration.migrate(original)
        assertEquals("system_ui_visible", migrated[display])
        assertEquals("phone", migrated[mic])
        assertEquals(false, migrated[autoConnect])
        // Compartilhar diagnostico e uma escolha do usuario, nao um ajuste
        // tecnico: quem ligou nao pode perder isso numa atualizacao, senao o
        // log para de chegar justamente durante um teste de campo.
        assertEquals(true, migrated[upload])
        for (key in listOf(resolution, autoDpi, gain)) assertNull(migrated[key])
        assertFalse(C10PreferencesMigration.shouldMigrate(migrated))
        assertEquals("4k", original[resolution])
    }

    @Test fun `the one-off cleanup clears the USB history and keeps a copy`() = runBlocking {
        // 0.3.1.1: os registros antigos não têm VID/PID, que é o que permite
        // reconhecer um celular memorizado antes da permissão USB. A próxima
        // conexão real regrava a entrada completa.
        val saved = """[{"phone_id":"usb:R5CT1","friendly_name":"SAMSUNG_Android"}]"""
        val original = mutablePreferencesOf(version to 1, history to saved)
        assertTrue(C10PreferencesMigration.shouldMigrate(original))

        val migrated = C10PreferencesMigration.migrate(original)

        assertNull(migrated[history])
        assertEquals(saved, migrated[historyBackup])
    }

    @Test fun `a later update keeps whatever the user accumulated after the cleanup`() = runBlocking {
        // A limpeza é versionada justamente para acontecer uma vez só: quem já
        // está na 2 não pode perder a lista na próxima atualização.
        val saved = """[{"phone_id":"usb:R5CT1","vendor_id":1256,"product_id":26720}]"""
        val current = mutablePreferencesOf(
            version to C10PreferencesMigration.CURRENT_VERSION,
            history to saved,
        )

        assertFalse(C10PreferencesMigration.shouldMigrate(current))
        assertEquals(saved, current[history])
    }

    @Test fun `a fresh install goes straight to the current version without a backup`() = runBlocking {
        val migrated = C10PreferencesMigration.migrate(mutablePreferencesOf())

        assertEquals(C10PreferencesMigration.CURRENT_VERSION, migrated[version])
        assertNull(migrated[history])
        assertNull(migrated[historyBackup])
    }
}
