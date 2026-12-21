package com.leaplink.app.activation

import android.content.Context
import java.io.File

/**
 * Guarda o resultado da ativação no armazenamento privado. Nada aqui é segredo:
 * a chave de acessório mora no Keystore ([ActivationKeystore]); o que fica em
 * disco é o certificado do acessório e a licença (ambos públicos, X.509) mais
 * marcas de tempo. O diretório é `noBackupFilesDir` para não ir a backup.
 */
class ActivationStore(context: Context) {
    private val dir = File(context.noBackupFilesDir, "activation").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("activation", Context.MODE_PRIVATE)
    private val accessoryFile = File(dir, "accessory.der")
    private val licenseFile = File(dir, "license.der")

    val isActivated: Boolean get() = prefs.getBoolean("activated", false)
    val isRevoked: Boolean get() = prefs.getBoolean("revoked", false)
    val vin: String? get() = prefs.getString("vin", null)
    val lastValidated: Long get() = prefs.getLong("last_validated", 0)
    val licenseExpires: Long get() = prefs.getLong("license_expires", 0)

    fun accessoryCert(): ByteArray? = accessoryFile.takeIf { it.isFile }?.readBytes()
    fun license(): ByteArray? = licenseFile.takeIf { it.isFile }?.readBytes()

    fun saveActivation(vin: String, accessoryCertDer: ByteArray, licenseDer: ByteArray,
                       licenseExpires: Long, validatedAt: Long) {
        accessoryFile.writeBytes(accessoryCertDer)
        licenseFile.writeBytes(licenseDer)
        prefs.edit().putBoolean("activated", true).putBoolean("revoked", false)
            .putString("vin", vin).putLong("license_expires", licenseExpires)
            .putLong("last_validated", validatedAt).apply()
    }

    fun saveValidated(licenseDer: ByteArray?, licenseExpires: Long, validatedAt: Long) {
        licenseDer?.let { licenseFile.writeBytes(it) }
        prefs.edit().putLong("last_validated", validatedAt)
            .putLong("license_expires", licenseExpires).apply()
    }

    fun markRevoked() {
        prefs.edit().putBoolean("revoked", true).apply()
    }

    fun clear() {
        accessoryFile.delete()
        licenseFile.delete()
        prefs.edit().clear().apply()
    }
}
