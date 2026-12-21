package com.leaplink.app.transport.usb.carplay

import android.annotation.SuppressLint
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509TrustManager

/**
 * Monta o motor TLS cliente (ainda sem handshake) do canal de lockdown no USB.
 *
 * ## Atenção: este motor **não autentica o par**
 *
 * O [UsbLockdownTrustManager] aceita qualquer certificado. Isso é deliberado e
 * corresponde ao que o lockdown faz — mas é uma propriedade de segurança que
 * precisa ficar dita em voz alta, porque num outro contexto seria um defeito
 * grave.
 *
 * Por que é aceitável **aqui**, e só aqui:
 *
 * - O canal é **ponto a ponto sobre o cabo USB**. Não há rede, não há DNS, não
 *   há roteador no meio. O "par" é o aparelho fisicamente plugado.
 * - A confiança real do emparelhamento já foi estabelecida antes, no `Pair`
 *   ([LockdownPairingClient]): o iPhone só aceita a sessão se o `HostID` e o
 *   `SystemBUID` casarem com o PairRecord que ele guardou.
 * - `endpointIdentificationAlgorithm = null` pelo mesmo motivo: não existe
 *   hostname para conferir.
 *
 * **Este motor não pode ser reusado para TLS de internet ou de uso geral.** Se
 * algum dia alguém precisar de um `SSLContext` em outro lugar do LeapLink, que
 * construa o seu — não importe este.
 *
 * ## A identidade apresentada é a raiz, não a do host
 *
 * O lockdown apresenta a identidade **raiz** do PairRecord nos dois canais TLS
 * (sessão e serviço). O `HostCertificate` faz parte do emparelhamento, **não**
 * desta identidade TLS. Trocar um pelo outro aqui é um erro fácil de cometer e
 * difícil de diagnosticar: o handshake falha sem dizer por quê.
 *
 * Todo material sensível transitório é zerado no `finally`.
 *
 * Portado do xcertplay (`transport/LockdownTlsEngineFactory.kt`, GPL-3.0).
 */
object LockdownTlsEngineFactory {

    @Throws(GeneralSecurityException::class)
    fun create(pairRecord: LockdownPairRecord): SSLEngine {
        val password = charArrayOf('l', 'o', 'c', 'k', 'd', 'o', 'w', 'n')
        // Identidade RAIZ, não a do host — ver o KDoc do objeto.
        val privateKeyPem = pairRecord.rootPrivateKeyPem
        val certificatePem = pairRecord.rootCertificatePem
        var privateKeyDer: ByteArray? = null
        try {
            privateKeyDer = decodePkcs8Pem(privateKeyPem)
            val privateKey = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(privateKeyDer))
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certificatePem)) as X509Certificate
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, password)
                setKeyEntry(KEY_ALIAS, privateKey, password, arrayOf(certificate))
            }
            val keyManagers = KeyManagerFactory.getInstance("PKIX").apply {
                init(keyStore, password)
            }.keyManagers
            val context = SSLContext.getInstance("TLS").apply {
                init(keyManagers, arrayOf(UsbLockdownTrustManager), null)
            }
            return context.createSSLEngine(PEER_HOST, PEER_PORT).apply {
                useClientMode = true
                // Não há hostname a conferir num cabo. Ver o KDoc.
                sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = null }
            }
        } finally {
            password.fill('\u0000')
            privateKeyPem.fill(0)
            certificatePem.fill(0)
            privateKeyDer?.fill(0)
        }
    }

    private fun decodePkcs8Pem(pem: ByteArray): ByteArray {
        val begin = pem.indexOf(BEGIN_PRIVATE_KEY)
        val end = pem.indexOf(END_PRIVATE_KEY, begin + BEGIN_PRIVATE_KEY.size)
        if (begin < 0 || end < 0) {
            throw GeneralSecurityException("PEM de chave privada PKCS#8 inválido")
        }
        val encoded = pem.copyOfRange(begin + BEGIN_PRIVATE_KEY.size, end)
        return try {
            // Decodificador MIME: pula as quebras de linha do PEM.
            Base64.getMimeDecoder().decode(encoded)
        } catch (error: IllegalArgumentException) {
            throw GeneralSecurityException("PEM de chave privada PKCS#8 inválido", error)
        } finally {
            encoded.fill(0)
        }
    }

    private fun ByteArray.indexOf(needle: ByteArray, startIndex: Int = 0): Int {
        if (needle.isEmpty()) return startIndex.coerceIn(0, size)
        for (offset in startIndex.coerceAtLeast(0)..size - needle.size) {
            var matches = true
            for (index in needle.indices) {
                if (this[offset + index] != needle[index]) {
                    matches = false
                    break
                }
            }
            if (matches) return offset
        }
        return -1
    }

    /**
     * Aceita qualquer certificado — ver o aviso no KDoc do objeto.
     *
     * Os `@SuppressLint` estão aqui porque o lint do Android está **certo** em
     * reclamar: num app comum isto seria um defeito. A justificativa é o canal
     * ser ponto a ponto no cabo, com a confiança vinda do emparelhamento.
     */
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private object UsbLockdownTrustManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private const val KEY_ALIAS = "lockdown-host"
    private const val PEER_HOST = "Device"
    private const val PEER_PORT = 0
    private val BEGIN_PRIVATE_KEY =
        "-----BEGIN PRIVATE KEY-----".toByteArray(StandardCharsets.US_ASCII)
    private val END_PRIVATE_KEY =
        "-----END PRIVATE KEY-----".toByteArray(StandardCharsets.US_ASCII)
}
