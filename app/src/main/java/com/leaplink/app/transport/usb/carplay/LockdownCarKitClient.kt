package com.leaplink.app.transport.usb.carplay

import java.io.Closeable
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Abre o fluxo de bytes do `com.apple.carkit.service` — o serviço do iPhone por
 * onde o CarPlay realmente conversa.
 *
 * É o último degrau do lockdown. A sequência tem **duas** passagens por TLS, e
 * é fácil confundi-las:
 *
 * 1. `StartSession` no canal em **texto claro**. A resposta traz
 *    `EnableSessionSSL`; se não vier `true`, não há como seguir.
 * 2. O mesmo fluxo TCP é **destacado** ([LockdownPlistChannel.detach]) e
 *    envolvido em TLS. O canal de lockdown **seguro** nasce aí.
 * 3. `StartService` no canal seguro devolve uma **porta** e, opcionalmente,
 *    `EnableServiceSSL`.
 * 4. Uma conexão TCP **nova** é aberta nessa porta — e se `EnableServiceSSL`
 *    vier, ela também é envolvida em TLS, com o mesmo PairRecord.
 *
 * ## Por que a sessão de lockdown fica viva
 *
 * O serviço carkit só existe enquanto a sessão de lockdown que o criou estiver
 * aberta. Fechar o canal seguro depois do `StartService` derrubaria o serviço
 * que acabamos de pedir. Por isso [CarkitServiceStream] amarra os dois: fechar o
 * fluxo do serviço fecha a sessão, nessa ordem, e só uma vez.
 *
 * O fluxo devolvido é **do chamador**. Este cliente nunca fecha o [UsbMuxHost]
 * que recebeu, não persiste registro, não manda iAP2 e não faz nada de UI.
 *
 * Portado do xcertplay (`transport/LockdownCarKitClient.kt`, GPL-3.0).
 */
class LockdownCarKitClient(
    private val host: UsbMuxHost,
) {

    @Throws(CarPlayUsbException::class, GeneralSecurityException::class)
    fun open(pairedRecord: PairedRecord, label: String): BlockingDuplexByteStream =
        open(pairedRecord.pairRecord, label, pairedRecord.escrowBag)

    @Throws(CarPlayUsbException::class, GeneralSecurityException::class)
    fun open(
        pairRecord: LockdownPairRecord,
        label: String,
        escrowBag: ByteArray? = null,
    ): BlockingDuplexByteStream =
        openService(pairRecord, label, CARKIT_SERVICE, escrowBag)

    fun openService(
        pairRecord: LockdownPairRecord,
        label: String,
        serviceName: String,
        escrowBag: ByteArray? = null,
    ): BlockingDuplexByteStream {
        require(label.isNotBlank()) { "label não pode ser vazio" }
        require(serviceName.isNotBlank()) { "serviceName não pode ser vazio" }

        val lockdownConnection = host.connect(
            destinationPort = UsbMuxHost.LOCKDOWN_PORT,
            timeoutMillis = STEP_TIMEOUT_MILLIS,
        )
        val sessionTls = LockdownPlistChannel(lockdownConnection).use { plaintext ->
            val response = plaintext.request(
                LockdownPlistValue.Dictionary(
                    linkedMapOf<String, LockdownPlistValue>(
                        "Label" to LockdownPlistValue.Text(label),
                        "Request" to LockdownPlistValue.Text("StartSession"),
                        "HostID" to LockdownPlistValue.Text(pairRecord.hostId),
                        "SystemBUID" to LockdownPlistValue.Text(pairRecord.systemBuid),
                        // Com o escrow o iPhone destrava o pareamento sem repetir "Confiar".
                    ).apply {
                        escrowBag?.let { this["EscrowBag"] = LockdownPlistValue.Data(it) }
                    },
                ),
                STEP_TIMEOUT_MILLIS,
            )
            rejectError(response, "StartSession")
            val enableSessionSsl =
                (response.entries["EnableSessionSSL"] as? LockdownPlistValue.Boolean)?.value
                    ?: throw CarPlayUsbException.Protocol(
                        "resposta de StartSession sem o booleano EnableSessionSSL",
                    )
            if (!enableSessionSsl) {
                throw CarPlayUsbException.Protocol("StartSession não habilitou TLS")
            }
            // detach, não close: o MESMO fluxo TCP passa a falar TLS.
            TlsDuplexChannel.open(
                underlying = plaintext.detach(),
                pairRecord = pairRecord,
                handshakeTimeoutMillis = STEP_TIMEOUT_MILLIS,
            )
        }

        val secureLockdown = LockdownPlistChannel(sessionTls)
        var serviceStream: BlockingDuplexByteStream? = null
        try {
            val response = secureLockdown.request(
                LockdownPlistValue.Dictionary(
                    linkedMapOf(
                        "Request" to LockdownPlistValue.Text("StartService"),
                        "Service" to LockdownPlistValue.Text(serviceName),
                    ),
                ),
                STEP_TIMEOUT_MILLIS,
            )
            rejectError(response, "StartService")
            val port = (response.entries["Port"] as? LockdownPlistValue.Integer)?.value
                ?: throw CarPlayUsbException.Protocol(
                    "resposta de StartService sem o inteiro Port",
                )
            if (port !in 1..0xFFFF) {
                throw CarPlayUsbException.Protocol("StartService devolveu uma Port inválida")
            }
            val enableServiceSsl =
                (response.entries["EnableServiceSSL"] as? LockdownPlistValue.Boolean)?.value
                    ?: false

            val serviceConnection = host.connect(
                destinationPort = port.toInt(),
                timeoutMillis = STEP_TIMEOUT_MILLIS,
            )
            val readyStream = if (enableServiceSsl) {
                TlsDuplexChannel.open(
                    underlying = serviceConnection,
                    pairRecord = pairRecord,
                    handshakeTimeoutMillis = STEP_TIMEOUT_MILLIS,
                )
            } else {
                serviceConnection
            }
            serviceStream = readyStream
            val ownedStream = CarkitServiceStream(readyStream, secureLockdown)
            // Posse transferida: o finally abaixo não deve mais fechar nada.
            serviceStream = null
            return ownedStream
        } finally {
            if (serviceStream != null) {
                try {
                    serviceStream.close()
                } finally {
                    secureLockdown.close()
                }
            }
        }
    }

    /**
     * Mantém viva a sessão de lockdown que criou o carkit, pelo tempo de vida do
     * fluxo do serviço. Ver "por que a sessão fica viva" no KDoc da classe.
     */
    private class CarkitServiceStream(
        private val service: BlockingDuplexByteStream,
        private val lockdown: Closeable,
    ) : BlockingDuplexByteStream {
        private val closed = AtomicBoolean(false)

        override fun send(data: ByteArray) = service.send(data)

        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? =
            service.recv(maxBytes, timeoutMillis)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                service.close()
            } finally {
                lockdown.close()
            }
        }
    }

    /** Mesma regra de `Error` texto-ou-inteiro do [LockdownPairingClient]. */
    private fun rejectError(response: LockdownPlistValue.Dictionary, request: String) {
        val code = when (val error = response.entries["Error"] ?: return) {
            is LockdownPlistValue.Text -> error.value
            is LockdownPlistValue.Integer ->
                (response.entries["ErrorString"] as? LockdownPlistValue.Text)?.value
                    ?: error.value.toString()
            else -> throw CarPlayUsbException.Protocol(
                "o Error da resposta de $request não era texto nem inteiro",
            )
        }
        throw CarPlayUsbException.Protocol("o $request do lockdown falhou: $code")
    }

    private companion object {
        const val STEP_TIMEOUT_MILLIS = 5_000L
        const val CARKIT_SERVICE = "com.apple.carkit.service"
    }
}
