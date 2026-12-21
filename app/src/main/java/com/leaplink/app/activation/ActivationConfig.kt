package com.leaplink.app.activation

import com.leaplink.app.BuildConfig
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.util.Base64

/**
 * Parâmetros da ativação, embutidos no build (ver `app/build.gradle.kts`):
 * endpoint do `leapativa`, selo HMAC e a **chave pública** da CA de licenças.
 * Nenhum deles é segredo forte — o selo é só uma barreira para cliente
 * improvisado, e a chave da CA é pública por natureza.
 *
 * Sem os três configurados ([isConfigured] = false), a ativação fica desligada
 * e o app não trava por isso: é o estado de um build de dev sem credenciais.
 */
object ActivationConfig {
    val endpoint: String = BuildConfig.LEAPATIVA_ENDPOINT.trimEnd('/')

    val sealKey: ByteArray by lazy {
        BuildConfig.LEAPATIVA_SEAL.takeIf { it.length >= 32 }
            ?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray() ?: ByteArray(0)
    }

    val caPublicKey: PublicKey? by lazy {
        BuildConfig.LEAPATIVA_CA_SPKI.takeIf { it.isNotBlank() }?.let { spki ->
            runCatching {
                val der = Base64.getDecoder().decode(spki)
                // SPKI puro -> PublicKey, via um X509EncodedKeySpec sobre EC.
                java.security.KeyFactory.getInstance("EC")
                    .generatePublic(java.security.spec.X509EncodedKeySpec(der))
            }.getOrNull()
        }
    }

    val isConfigured: Boolean
        get() = endpoint.startsWith("https://") && sealKey.isNotEmpty() && caPublicKey != null

    /** Intervalo entre validações em segundo plano. */
    const val VALIDATE_EVERY_MS = 24L * 60 * 60 * 1000

    /** Sem uma validação bem-sucedida por este tempo, o app bloqueia. */
    const val GRACE_MS = 72L * 60 * 60 * 1000

    internal fun x509Factory(): CertificateFactory = CertificateFactory.getInstance("X.509")
}
