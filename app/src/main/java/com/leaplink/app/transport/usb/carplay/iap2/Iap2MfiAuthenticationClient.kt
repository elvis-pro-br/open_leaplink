package com.leaplink.app.transport.usb.carplay.iap2

import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity

/**
 * A troca MFi mínima do iAP2, por dentro do CSM, sem tomar posse da [Iap2Session].
 *
 * É o degrau que decide se o iPhone aceita a central como acessório:
 *
 * 1. o iPhone pede o certificado (`0xAA00`) e recebe o da [identity] (`0xAA01`);
 * 2. manda um desafio (`0xAA02`) e recebe a assinatura (`0xAA03`);
 * 3. responde aceito (`0xAA05`) ou recusado (`0xAA04`).
 *
 * Com a identidade sintética o fim esperado é o `0xAA04`: o certificado não está
 * na cadeia da Apple. Isso é diagnóstico, não defeito — prova que identificação,
 * CSM e link estão certos e que só falta a credencial (ver
 * `docs/PORTING-CARPLAY.md`, Trava A).
 *
 * ## Desvio do upstream
 *
 * O upstream recebe um `MfiAuthenticator` com três implementações: coprocessador
 * por I²C, serviço remoto e par local de arquivos. O LeapLink só tem a terceira,
 * e ela já existe como [CarPlayAuthIdentity] (o VMFI, ou a sintética). Então a
 * troca consome a identidade direto, e o caminho de certificado BAA (que só o
 * serviço remoto produz) ficou de fora.
 *
 * Portado do xcertplay (`mfi/Iap2MfiAuthenticationClient.kt`, GPL-3.0). A
 * sequência de mensagens e os limites foram mantidos.
 */
class Iap2MfiAuthenticationClient(
    private val identity: CarPlayAuthIdentity,
    private val maximumCertificateLength: Int = MAX_CSM_CERTIFICATE_BYTES,
) {
    init {
        require(maximumCertificateLength in 1..MAX_CSM_CERTIFICATE_BYTES) {
            "maximumCertificateLength deve estar em 1..$MAX_CSM_CERTIFICATE_BYTES"
        }
    }

    /** Bloqueia até o iPhone confirmar com `0xAA05`, ou lança [Iap2MfiAuthenticationException]. */
    fun run(
        session: Iap2Session,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        onProgress: (String) -> Unit = {},
    ) {
        require(timeoutMillis in 1..MAX_TIMEOUT_MILLIS) {
            "timeoutMillis deve estar em 1..$MAX_TIMEOUT_MILLIS"
        }
        val deadlineNanos = deadlineAfter(timeoutMillis)
        val certificate = identity.certificate()
        if (certificate.size !in 1..maximumCertificateLength) {
            throw Iap2MfiAuthenticationException(
                "Certificado do acessório com ${certificate.size} bytes, fora de 1..$maximumCertificateLength",
            )
        }
        val certificateFrame = Iap2AuthenticationMessages.accessoryCertificate(certificate)
        val certificatePayloadBytes = certificateFrame.payload.size
        // Só tamanhos e o rótulo: nada de certificado nem de chave no registro.
        onProgress(
            "mfi identidade=${identity.label} autorizada=${identity.isAuthorized} " +
                "certificado bytes=${certificate.size} payload bytes=$certificatePayloadBytes",
        )
        while (true) {
            val remaining = remainingMillis(deadlineNanos)
            if (remaining == 0L) throw Iap2MfiAuthenticationException("Tempo esgotado esperando a autenticação MFi do iAP2")
            val frame = session.recv(remaining)
                ?: throw Iap2MfiAuthenticationException("Tempo esgotado esperando a autenticação MFi do iAP2")
            when (frame.messageId) {
                REQUEST_CERTIFICATE -> {
                    onProgress("iap2 mfi rx=0xaa00 request-certificate")
                    send(session, certificateFrame, deadlineNanos)
                    onProgress("iap2 mfi tx=0xaa01 certificate bytes=$certificatePayloadBytes")
                }
                REQUEST_CHALLENGE -> {
                    val challenge = requireParameterZero(frame)
                    if (challenge.size !in 1..MAXIMUM_CHALLENGE_BYTES) {
                        throw Iap2MfiAuthenticationException("Desafio MFi do iAP2 com tamanho inválido ${challenge.size}")
                    }
                    onProgress("iap2 mfi rx=0xaa02 challenge bytes=${challenge.size}")
                    val signature = try {
                        identity.signChallenge(challenge)
                    } catch (failure: IllegalArgumentException) {
                        // A identidade só assina digests de 32 bytes (MFi v3). Outro
                        // tamanho é um iPhone falando outra versão do protocolo.
                        throw Iap2MfiAuthenticationException("A identidade recusou o desafio MFi", failure)
                    }
                    send(session, Iap2AuthenticationMessages.response(signature), deadlineNanos)
                    onProgress("iap2 mfi tx=0xaa03 signature bytes=${signature.size}")
                }
                AUTHENTICATION_SUCCEEDED -> {
                    onProgress("iap2 mfi rx=0xaa05 authentication-succeeded")
                    return
                }
                AUTHENTICATION_FAILED -> throw Iap2MfiAuthenticationException("O iPhone respondeu AuthenticationFailed")
                else -> throw Iap2MfiAuthenticationException(
                    "Mensagem MFi inesperada no iAP2: 0x${frame.messageId.toString(16).padStart(4, '0')}",
                )
            }
        }
    }

    private fun send(
        session: Iap2Session,
        frame: Iap2Frame,
        deadlineNanos: Long,
    ) {
        val remaining = remainingMillis(deadlineNanos)
        if (remaining == 0L) throw Iap2MfiAuthenticationException("Tempo esgotado enviando a resposta MFi do iAP2")
        session.send(frame, remaining)
    }

    private fun requireParameterZero(frame: Iap2Frame): ByteArray {
        return try {
            Iap2AuthenticationMessages.challenge(frame)
        } catch (failure: Exception) {
            throw Iap2MfiAuthenticationException("O desafio MFi do iAP2 veio sem o parâmetro 0", failure)
        }
    }

    private fun deadlineAfter(timeoutMillis: Long): Long {
        val now = System.nanoTime()
        val delta = timeoutMillis * NANOS_PER_MILLISECOND
        return if (Long.MAX_VALUE - now < delta) Long.MAX_VALUE else now + delta
    }

    private fun remainingMillis(deadlineNanos: Long): Long {
        val remaining = deadlineNanos - System.nanoTime()
        if (remaining <= 0) return 0
        return ((remaining + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
            .coerceAtMost(MAX_TIMEOUT_MILLIS)
    }

    companion object {
        private const val REQUEST_CERTIFICATE = 0xaa00
        private const val REQUEST_CHALLENGE = 0xaa02
        private const val AUTHENTICATION_FAILED = 0xaa04
        private const val AUTHENTICATION_SUCCEEDED = 0xaa05
        private const val MAXIMUM_CHALLENGE_BYTES = 128
        private const val MAX_CSM_CERTIFICATE_BYTES = 65_525
        private const val DEFAULT_TIMEOUT_MILLIS = 30_000L
        private const val MAX_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}

/** Troca MFi do iAP2 malformada, recusada, inesperada ou sem resposta a tempo. */
class Iap2MfiAuthenticationException(message: String, cause: Throwable? = null) : Exception(message, cause)
