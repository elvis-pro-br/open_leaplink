package com.leaplink.app.activation

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import android.security.keystore.WrappedKeyEntry
import com.leaplink.app.diagnostics.OalLog
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * As chaves da ativação no **Android Keystore** do carro. Três aliases:
 *
 * - [DEVICE_ALIAS]: par EC P-256 que **identifica a central**. A chave pública
 *   vira o subject da licença; a privada assina os desafios do servidor
 *   (SHA256withECDSA). Gerada no TEE, não exportável.
 * - [WRAP_ALIAS]: par RSA de **embrulho** (PURPOSE_WRAP_KEY, OAEP SHA-256). O
 *   servidor cifra a identidade de acessório para a chave pública dele; o
 *   Keymaster desembrulha **dentro** do TEE ao importar.
 * - [ACCESSORY_ALIAS]: a identidade de acessório (chave MFi P-256) **importada**
 *   via [WrappedKeyEntry]. Entra como `SECURELY_IMPORTED`, assina os desafios do
 *   CarPlay (NONEwithECDSA, digest NONE) e não sai do TEE.
 *
 * A chave de acessório em claro nunca toca a memória do app, a rede ou o disco:
 * chega embrulhada e o Keymaster a abre internamente. Nenhum byte de chave é
 * logado; todo log leva [MARK], como o experimento da 0.4.0q.
 */
object ActivationKeystore {
    private const val TAG = "ActivationKeystore"
    const val MARK = "★★★ VMFI-KEYSTORE ★★★"
    const val DEVICE_ALIAS = "leaplink.device.v1"
    const val WRAP_ALIAS = "leaplink.vmfi.wrap.v1"
    const val ACCESSORY_ALIAS = "leaplink.vmfi.v1"
    private const val PROVIDER = "AndroidKeyStore"

    private fun store(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
    private fun log(m: String) = OalLog.i(TAG, "$MARK $m")
    private fun warn(m: String, e: Throwable? = null) =
        OalLog.w(TAG, "$MARK $m" + (e?.let { " (${it.javaClass.simpleName})" } ?: ""))

    /** Garante a chave da central e devolve o SPKI (X.509 SubjectPublicKeyInfo) dela. */
    fun ensureDeviceKey(): ByteArray {
        val ks = store()
        if (!ks.containsAlias(DEVICE_ALIAS)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
                initialize(KeyGenParameterSpec.Builder(DEVICE_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256).build())
                generateKeyPair()
            }
            log("central: par EC gerado alias=$DEVICE_ALIAS ${securityOf(DEVICE_ALIAS)}")
        }
        return ks.getCertificate(DEVICE_ALIAS).publicKey.encoded
    }

    /** Garante a chave de embrulho e devolve a pública RSA para o servidor cifrar. */
    fun ensureWrapKey(): RSAPublicKey {
        val ks = store()
        if (!ks.containsAlias(WRAP_ALIAS)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, PROVIDER).run {
                initialize(KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_WRAP_KEY)
                    .setKeySize(2048).setDigests(KeyProperties.DIGEST_SHA256)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                    .setBlockModes(KeyProperties.BLOCK_MODE_ECB).build())
                generateKeyPair()
            }
            log("embrulho: par RSA gerado alias=$WRAP_ALIAS ${securityOf(WRAP_ALIAS)}")
        }
        return ks.getCertificate(WRAP_ALIAS).publicKey as RSAPublicKey
    }

    /** Assina a mensagem do servidor com a chave da central (ECDSA sobre SHA-256). */
    fun signDevice(message: ByteArray): ByteArray {
        val key = store().getKey(DEVICE_ALIAS, null) as PrivateKey
        return Signature.getInstance("SHA256withECDSA").run { initSign(key); update(message); sign() }
    }

    /**
     * Importa a identidade de acessório embrulhada. As autorizações da chave
     * (SIGN, digest NONE) vão **dentro** do SecureKeyWrapper; o spec aqui é o da
     * chave de embrulho, como a sonda de 25/10 fez com sucesso no C10.
     */
    fun importAccessory(wrapped: ByteArray): Boolean = try {
        val spec = KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_WRAP_KEY)
            .setDigests(KeyProperties.DIGEST_SHA256).build()
        store().setEntry(ACCESSORY_ALIAS,
            WrappedKeyEntry(wrapped, WRAP_ALIAS, "RSA/ECB/OAEPPadding", spec), null as KeyProtection?)
        log("acessório: importado alias=$ACCESSORY_ALIAS ${securityOf(ACCESSORY_ALIAS)}")
        true
    } catch (t: Throwable) {
        warn("acessório: importação FALHOU", t)
        false
    }

    /**
     * Prova que a chave importada assina e casa com o certificado do acessório:
     * assina 32 bytes aleatórios e verifica com a pública do certificado. Só loga;
     * é o sinal decisivo no log do carro de que o CarPlay vai conseguir assinar.
     */
    fun selfTestAccessory(certificate: ByteArray): Boolean = try {
        val challenge = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val der = signAccessory(challenge)
        val public = ActivationConfig.x509Factory()
            .generateCertificate(certificate.inputStream()).publicKey
        val ok = Signature.getInstance("NONEwithECDSA").run { initVerify(public); update(challenge); verify(der) }
        if (ok) log("acessório: autoteste de assinatura OK") else warn("acessório: assinatura NÃO casa com o certificado")
        ok
    } catch (t: Throwable) {
        warn("acessório: autoteste de assinatura FALHOU", t)
        false
    }

    fun hasAccessory(): Boolean = runCatching { store().containsAlias(ACCESSORY_ALIAS) }.getOrDefault(false)

    /** Assina um desafio do CarPlay (32 bytes já são digest) com a chave do acessório. DER. */
    fun signAccessory(challenge: ByteArray): ByteArray {
        val key = store().getKey(ACCESSORY_ALIAS, null) as PrivateKey
        return Signature.getInstance("NONEwithECDSA").run { initSign(key); update(challenge); sign() }
    }

    /**
     * Apaga as três chaves: no acesso revogado, ou quando o servidor diz que esta
     * chave foi substituída por outra central (a próxima ativação gera chaves novas).
     */
    fun clear(reason: String = "acesso revogado") {
        val ks = store()
        for (alias in listOf(ACCESSORY_ALIAS, DEVICE_ALIAS, WRAP_ALIAS)) {
            runCatching { if (ks.containsAlias(alias)) ks.deleteEntry(alias) }
        }
        warn("chaves apagadas ($reason)")
    }

    /**
     * Apaga as chaves `leaplink.*` que não são as três atuais (restos de versões de
     * teste). Não toca na sonda de diagnóstico, que limpa as dela, nem em outras chaves
     * do app (ex.: `lockdown-host` do CarPlay).
     */
    fun purgeStale(): Int = try {
        val ks = store()
        val keep = setOf(DEVICE_ALIAS, WRAP_ALIAS, ACCESSORY_ALIAS)
        val stale = ks.aliases().toList().filter {
            it.startsWith("leaplink.") && it !in keep && !it.startsWith(PROBE_PREFIX)
        }
        stale.forEach { alias -> runCatching { ks.deleteEntry(alias) } }
        if (stale.isNotEmpty()) log("limpeza: ${stale.size} chave(s) antiga(s) apagada(s): ${stale.joinToString()}")
        stale.size
    } catch (t: Throwable) {
        warn("limpeza de chaves antigas falhou", t)
        0
    }

    private const val PROBE_PREFIX = "leaplink.vmfi.probe."

    @Suppress("DEPRECATION")
    private fun securityOf(alias: String): String = runCatching {
        val key = store().getKey(alias, null) as PrivateKey
        val info = KeyFactory.getInstance(key.algorithm, PROVIDER).getKeySpec(key, KeyInfo::class.java)
        val level = if (Build.VERSION.SDK_INT >= 31) when (info.securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> "STRONGBOX"
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE"
            KeyProperties.SECURITY_LEVEL_SOFTWARE -> "SOFTWARE"
            else -> "outro"
        } else if (info.isInsideSecureHardware) "HARDWARE(TEE)" else "SOFTWARE"
        "seguranca=$level origem=${info.origin}"
    }.getOrElse { "seguranca=desconhecida(${it.javaClass.simpleName})" }
}
