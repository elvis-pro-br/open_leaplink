package com.leaplink.app.transport.usb.carplay.airplay

import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * /auth-setup MFiSAP, portado do DiPlay shared/airplay/MfiSapAuthSetup.kt (GPL-3.0).
 * Mantém o formato MFi v3 P-256 do VMFI; BAA e coprocessadores MFi v2 não são anunciados.
 * O digest é SHA-256 das duas chaves efêmeras, sem um segundo hash ao assinar.
 */
object MfiSapAuthSetup {
    fun handle(body: ByteArray, identity: CarPlayAuthIdentity): ByteArray? {
        if (body.size != 33 || body[0] != 1.toByte()) return null
        val peerPublicKey = body.copyOfRange(1, 33)
        val pair = AirPlayCrypto.x25519Generate()
        val shared = try {
            AirPlayCrypto.x25519Shared(pair.privateKey, peerPublicKey)
        } catch (_: IllegalStateException) {
            return null // Ponto de baixa ordem / segredo X25519 nulo.
        } finally {
            pair.privateKey.fill(0)
        }
        try {
            if (shared.all { it == 0.toByte() }) return null
            val key = digest("SHA-1", "AES-KEY".asciiBytes(), shared).copyOf(16)
            val iv = digest("SHA-1", "AES-IV".asciiBytes(), shared).copyOf(16)
            try {
                val certificate = identity.certificate()
                val signature = identity.signChallenge(digest("SHA-256", pair.publicKey, peerPublicKey))
                val encrypted = try {
                    Cipher.getInstance("AES/CTR/NoPadding").apply {
                        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                    }.doFinal(signature)
                } finally {
                    signature.fill(0)
                }
                return pair.publicKey + u32(certificate.size) + certificate + u32(encrypted.size) + encrypted
            } finally {
                key.fill(0)
                iv.fill(0)
            }
        } finally {
            shared.fill(0)
        }
    }

    private fun digest(algorithm: String, vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance(algorithm).apply { parts.forEach(::update) }.digest()

    private fun u32(value: Int) = byteArrayOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte(),
    )
}
