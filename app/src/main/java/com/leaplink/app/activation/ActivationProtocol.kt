package com.leaplink.app.activation

import java.io.ByteArrayInputStream
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Núcleo **em JVM pura** da ativação pelo servidor `leapativa` — sem Android, para
 * ser testável em `src/test`. Cuida de três coisas que não dependem do Keystore:
 *
 * 1. a mensagem que a central assina e sela (`activationMessage`);
 * 2. a validação da **licença** (X.509 da nossa CA) contra a CA embutida no APK,
 *    o VIN observado e a data;
 * 3. a remontagem do container **PKCS#7** (`certificate.p7b`) a partir do X.509 do
 *    acessório — o iPhone espera o container, e o servidor manda só o X.509 de
 *    dentro. O modelo DER abaixo foi conferido byte a byte contra o `.p7b` real.
 *
 * O material de chave (a chave do acessório) nunca passa por aqui: ele chega
 * embrulhado no SecureKeyWrapper e vai direto ao Keystore ([ActivationKeystore]).
 */
object ActivationProtocol {

    /** Separador das partes da mensagem; igual ao `b"\x00".join(...)` do servidor. */
    private const val SEP = 0x00.toByte()

    /** Mensagem assinada pela central e selada por HMAC. Ordem fixa, igual ao servidor. */
    fun activationMessage(nonce: String, vin: String, deviceSpki: ByteArray, wrapSpki: ByteArray): ByteArray =
        join(nonce.toByteArray(Charsets.UTF_8), vin.toByteArray(Charsets.UTF_8), deviceSpki, wrapSpki)

    /** Mensagem da renovação (sem a chave de embrulho). */
    fun renewalMessage(nonce: String, vin: String, deviceSpki: ByteArray): ByteArray =
        join(nonce.toByteArray(Charsets.UTF_8), vin.toByteArray(Charsets.UTF_8), deviceSpki)

    private fun join(vararg parts: ByteArray): ByteArray {
        var size = parts.sumOf { it.size } + (parts.size - 1).coerceAtLeast(0)
        val out = ByteArray(size)
        var i = 0
        parts.forEachIndexed { index, part ->
            if (index > 0) out[i++] = SEP
            part.copyInto(out, i); i += part.size
        }
        return out
    }

    /** HMAC-SHA256 do selo (chave embutida no APK), em hex minúsculo, como o servidor. */
    fun seal(sealKey: ByteArray, message: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sealKey, "HmacSHA256"))
        return mac.doFinal(message).joinToString("") { "%02x".format(it) }
    }

    /**
     * Relógio de central costuma vir errado (fuso da China, hora acertada na mão, sem
     * sincronizar logo ao ligar): no C10 (26/10) a central estava 1 h atrasada e a
     * licença recém-emitida "ainda não valia". Até 24 h fora da validade passa; o
     * desvio vai ao servidor só como registro ([clockSkewMs]).
     */
    const val CLOCK_TOLERANCE_MS = 24L * 60 * 60 * 1000

    /**
     * Quanto [now] está fora da validade da licença: negativo antes do início,
     * positivo depois do fim, 0 dentro, `null` se a licença não se lê.
     */
    fun clockSkewMs(licenseDer: ByteArray, now: Date): Long? {
        val cert = runCatching { parseX509(licenseDer) }.getOrNull() ?: return null
        return when {
            now.before(cert.notBefore) -> now.time - cert.notBefore.time
            now.after(cert.notAfter) -> now.time - cert.notAfter.time
            else -> 0L
        }
    }

    /**
     * Valida a licença: assinada pela CA embutida, CN = VIN observado, dentro da
     * validade com [CLOCK_TOLERANCE_MS] de folga. Devolve `null` se válida, ou um
     * motivo curto se não.
     */
    fun validateLicense(
        licenseDer: ByteArray,
        caPublicKey: PublicKey,
        expectedVin: String,
        now: Date,
    ): String? {
        val cert = runCatching { parseX509(licenseDer) }.getOrNull()
            ?: return "licenca_ilegivel"
        runCatching { cert.verify(caPublicKey) }.getOrElse { return "assinatura_ca" }
        if (now.time < cert.notBefore.time - CLOCK_TOLERANCE_MS ||
            now.time > cert.notAfter.time + CLOCK_TOLERANCE_MS) return "fora_da_validade"
        if (commonName(cert) != expectedVin) return "vin_divergente"
        return null
    }

    fun parseX509(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    /** CN do subject, sem depender de parser de LDAP name. */
    fun commonName(cert: X509Certificate): String? {
        val name = cert.subjectX500Principal.getName("RFC2253")
        // RFC2253 escapa vírgulas dentro de valores; o CN aqui é um VIN, sem vírgula.
        return Regex("(?:^|,)CN=([^,]+)").find(name)?.groupValues?.get(1)
    }

    /**
     * Remonta o `certificate.p7b` (PKCS#7 SignedData, só com o certificado, sem
     * assinantes) a partir do X.509 DER do acessório.
     *
     * Estrutura, conferida contra o arquivo real:
     * ```
     * SEQUENCE {
     *   OBJECT pkcs7-signedData (1.2.840.113549.1.7.2)
     *   [0] { SEQUENCE {
     *     INTEGER 1                         -- version
     *     SET {}                            -- digestAlgorithms
     *     SEQUENCE { OBJECT pkcs7-data }    -- contentInfo
     *     [0] <x509>                        -- certificates (IMPLICIT)
     *     [1] {}                            -- crls (vazio)
     *     SET {}                            -- signerInfos
     *   } }
     * }
     * ```
     */
    fun reconstructPkcs7(x509Der: ByteArray): ByteArray {
        val oidSignedData = hex("06092a864886f70d010702")
        val content = concat(
            hex("020101"),                         // version = 1
            hex("3100"),                            // digestAlgorithms = {}
            hex("300b06092a864886f70d010701"),      // contentInfo = SEQ(OID pkcs7-data)
            der(0xA0, x509Der),                     // certificates [0]
            hex("a100"),                            // crls [1] = {}
            hex("3100"),                            // signerInfos = {}
        )
        val signedData = der(0x30, content)
        return der(0x30, concat(oidSignedData, der(0xA0, signedData)))
    }

    /** TLV DER com forma curta ou longa de comprimento. */
    private fun der(tag: Int, value: ByteArray): ByteArray {
        val length = when {
            value.size < 0x80 -> byteArrayOf(value.size.toByte())
            else -> {
                var n = value.size
                val bytes = ArrayList<Byte>()
                while (n > 0) { bytes.add(0, (n and 0xFF).toByte()); n = n ushr 8 }
                (byteArrayOf((0x80 or bytes.size).toByte()) + bytes.toByteArray())
            }
        }
        return byteArrayOf(tag.toByte()) + length + value
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var i = 0
        for (p in parts) { p.copyInto(out, i); i += p.size }
        return out
    }

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { ((s[it * 2].digitToInt(16) shl 4) or s[it * 2 + 1].digitToInt(16)).toByte() }

    /** Verifica uma assinatura ECDSA(SHA-256) — usada só em teste da mensagem. */
    internal fun verifyEcdsaSha256(publicKey: PublicKey, message: ByteArray, signature: ByteArray): Boolean =
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey); update(message); verify(signature)
        }
}
