package com.leaplink.app.transport.usb.carplay

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Identidade de acessório para o desafio-resposta do CarPlay.
 *
 * O CarPlay autentica o acessório por um desafio-resposta: o iPhone manda a
 * própria chave pública, o acessório devolve a dele, o certificado e uma
 * assinatura sobre as duas chaves. A assinatura tem de vir de uma identidade
 * que a Apple provisionou a um fabricante licenciado (o coprocessador MFi).
 *
 * Esta interface é a **fronteira**: ela usa uma identidade, nunca a contém. São
 * duas implementações, e a diferença entre elas é o que decide se há vídeo:
 *
 * - [Synthetic], o padrão: um par P-256 gerado em memória no boot. Serve para
 *   **uma** coisa — carregar o handshake até o ponto em que o iPhone verifica a
 *   assinatura, e lá ele **rejeita**, porque um certificado autoassinado não está
 *   na cadeia da Apple. Esse ponto de rejeição é o diagnóstico (ver
 *   [CarPlayHandshake]): só se chega nele se o iPhone reenumerou, abriu o canal e
 *   mandou o desafio. Isto observa o handshake, não o vence.
 * - [vmfi.VmfiIdentity]: uma identidade **autorizada**, carregada em runtime de um
 *   par chave+certificado provisionado por fora da árvore (`assets/offline-mfi/`,
 *   barrado pelo `.gitignore`). Foi o caminho (b) decidido pelo dono do projeto em
 *   08/10/2026 e registrado em `docs/PORTING-CARPLAY.md`, seções 7 e 8. O código
 *   não muda entre os dois casos — é esse o ponto da abstração.
 *
 * O que o repositório carrega continua sendo só o **mecanismo**: material de chave
 * nunca entra no Git, nos testes (que geram pares descartáveis) ou no log.
 *
 * ## O que vale hoje (09/10/2026)
 *
 * Uma sessão CarPlay aceita exige uma identidade **autorizada**, e ela existe:
 * o par provisionado em `assets/offline-mfi/` é um certificado emitido pela Apple
 * Accessories Certification Authority com a chave que casa com ele — e o DiPlay,
 * com a mesma identidade, roda na C10. Chega aqui por [Provider]
 * (`VmfiInstaller.provider`). A [Synthetic] continua existindo só como recurso
 * de diagnóstico: ela nunca autentica, e é usada quando não há identidade
 * provisionada no APK.
 *
 * Decisões que **não** são técnicas, e ficam com o dono do projeto: é a mesma
 * identidade de toda instalação do DiPlay (queimável e revogável pela Apple), e
 * um APK com ela entrega a chave a quem o descompactar. O `.gitignore` protege
 * o Git, não o APK.
 */
interface CarPlayAuthIdentity {

    /**
     * Assina um desafio de 32 bytes e devolve a assinatura ECDSA P-256 no
     * formato cru de 64 bytes (r‖s), que é o que o protocolo espera — não o
     * DER do JCA.
     *
     * O desafio **já** é um digest; não é hasheado de novo.
     */
    fun signChallenge(challenge: ByteArray): ByteArray

    /**
     * A chave pública do acessório, em X.509 (SubjectPublicKeyInfo).
     *
     * É o que vai no campo de certificado da resposta. Não é uma cadeia
     * confiável — é a chave sintética, que o iPhone recusa. Daí o nome do
     * método não ser "certificate": não há certificado de verdade a oferecer.
     */
    fun publicKeyInfo(): ByteArray

    /**
     * O certificado de acessório que vai no `/auth-setup` (MFiSAP).
     *
     * É o que o iPhone verifica contra a cadeia de confiança da Apple. Para a
     * identidade autorizada ([vmfi.VmfiIdentity]) são os bytes do arquivo
     * `certificate.p7b` **como estão** — o container PKCS#7 com o X.509 da Apple,
     * igual ao `LocalMfiAuthenticationClient.readCertificate` do upstream. Não
     * extrair o X.509 de dentro: o iPhone espera o container.
     *
     * Para a [Synthetic] não há certificado de verdade a oferecer, então devolve a
     * própria chave pública ([publicKeyInfo]) — o iPhone recusa, que é o
     * comportamento esperado dela.
     */
    fun certificate(): ByteArray = publicKeyInfo()

    /** Rótulo para a telemetria. Nunca inclui material de chave. */
    val label: String

    /** Um provedor autorizado foi ligado? Falso para a identidade sintética. */
    val isAuthorized: Boolean

    /**
     * Onde uma identidade autorizada entraria.
     *
     * O padrão é [Synthetic]. Trocar por um provedor legítimo é a única forma
     * de o iPhone aceitar — e é responsabilidade de quem tiver a licença, não
     * deste código.
     */
    fun interface Provider {
        fun identity(): CarPlayAuthIdentity
    }

    /**
     * Identidade autoassinada, gerada em runtime. Prova consistência de chave,
     * nunca confiança: a assinatura fecha contra a própria chave pública, e é
     * só isso que [CarPlayHandshake] precisa para exercitar o fluxo.
     */
    class Synthetic private constructor(private val keyPair: KeyPair) : CarPlayAuthIdentity {

        override val label: String = "sintética (autoassinada, não autenticável)"
        override val isAuthorized: Boolean = false

        override fun signChallenge(challenge: ByteArray): ByteArray {
            require(challenge.size == CHALLENGE_BYTES) {
                "o desafio do CarPlay é um digest de $CHALLENGE_BYTES bytes"
            }
            val signer = Signature.getInstance("NONEwithECDSA")
            signer.initSign(keyPair.private)
            signer.update(challenge)
            return derToRawP256(signer.sign())
        }

        override fun publicKeyInfo(): ByteArray = keyPair.public.encoded

        companion object {
            fun generate(): Synthetic {
                val generator = KeyPairGenerator.getInstance("EC")
                generator.initialize(ECGenParameterSpec("secp256r1"))
                return Synthetic(generator.generateKeyPair())
            }
        }
    }

    companion object {
        const val CHALLENGE_BYTES = 32

        /** Tamanho de cada metade (r, s) da assinatura crua P-256. */
        const val P256_COORD_BYTES = 32

        /** O provedor padrão: identidade sintética nova a cada chamada. */
        val SYNTHETIC: Provider = Provider { Synthetic.generate() }

        /**
         * Converte a assinatura ECDSA de DER (`SEQUENCE { INTEGER r, INTEGER
         * s }`) para o formato cru de 64 bytes, com r e s à esquerda com zeros
         * até 32 bytes.
         *
         * Parser pequeno de um DER de forma conhecida. Continua independente
         * do BouncyCastle que a camada AirPlay usa para X25519/Ed25519.
         */
        fun derToRawP256(der: ByteArray): ByteArray {
            var i = 0
            require(der.size >= 8 && der[i].toInt() == 0x30) { "assinatura DER inválida" }
            i++
            // Comprimento da sequência; aceita a forma curta e a longa de 1 byte.
            if (der[i].toInt() and 0x80 != 0) {
                val lenBytes = der[i].toInt() and 0x7F
                i += 1 + lenBytes
            } else {
                i++
            }
            fun readInt(): ByteArray {
                require(der[i].toInt() == 0x02) { "esperava INTEGER na assinatura DER" }
                i++
                val len = der[i].toInt() and 0xFF
                i++
                val value = der.copyOfRange(i, i + len)
                i += len
                // DER põe um 0x00 à frente para manter o número positivo; some.
                return value.dropWhile { it.toInt() == 0 }.toByteArray()
            }
            val r = readInt()
            val s = readInt()
            val out = ByteArray(P256_COORD_BYTES * 2)
            r.copyInto(out, P256_COORD_BYTES - r.size)
            s.copyInto(out, P256_COORD_BYTES * 2 - s.size)
            return out
        }
    }
}
