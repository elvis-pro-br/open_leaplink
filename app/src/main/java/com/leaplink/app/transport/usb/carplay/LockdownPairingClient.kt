package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.diagnostics.OalLog
import java.io.IOException
import java.security.GeneralSecurityException

/**
 * Emparelhamento lockdown em texto claro, sobre um [UsbMuxHost] já aberto.
 *
 * É o "Confiar neste computador?" do iPhone, visto do lado do carro. O fluxo:
 * pede `DevicePublicKey` e `WiFiAddress`, gera o PairRecord local
 * ([LockdownPairRecordGenerator]) e manda `Pair`.
 *
 * ## O laço de "pendente" é a parte que importa
 *
 * O iPhone responde `PairingDialogResponsePending` enquanto o diálogo de
 * confiança está na tela dele. Isso **não** é erro: é o usuário ainda não tendo
 * tocado em "Confiar". O cliente então **reconecta** e tenta de novo, de segundo
 * em segundo, até o prazo total. Tratar esse código como falha faria o
 * emparelhamento desistir exatamente no instante em que o usuário ia aceitar —
 * e no carro isso apareceria como "nunca conecta".
 *
 * As respostas que **são** terminais estão tipadas em [LockdownPairingException]:
 * `UserDeniedPairing` (ele recusou) e `PasswordProtected` (celular com senha e
 * bloqueado). Separá-las importa porque pedem ações opostas do usuário — a mesma
 * lição do teste de campo de 07/10 no Android Auto.
 *
 * [totalTimeoutMillis] cobre a operação inteira, diálogo pendente incluído.
 * [isCancelled] é checado entre operações bloqueantes; ele **não** interrompe
 * uma leitura de plist já em curso, que é limitada a 5 s.
 *
 * Este cliente é dono só da conexão que ele cria: fecha o canal (e com ele a
 * conexão) em todo desfecho, e deixa o [UsbMuxHost] aberto para quem o chamou.
 * Não persiste material, não abre sessão, não negocia TLS.
 *
 * Chame de uma thread de trabalho, nunca da principal.
 *
 * Portado do xcertplay (`transport/LockdownPairingClient.kt`, GPL-3.0).
 */
class LockdownPairingClient(
    private val host: UsbMuxHost,
) {

    @Throws(
        CarPlayUsbException::class,
        LockdownPairingException::class,
        GeneralSecurityException::class,
    )
    fun pair(
        label: String,
        hostId: String,
        systemBuid: String,
        totalTimeoutMillis: Long,
        isCancelled: () -> Boolean = { false },
    ): PairedRecord {
        require(label.isNotBlank()) { "label não pode ser vazio" }
        require(hostId.isNotBlank()) { "hostId não pode ser vazio" }
        require(systemBuid.isNotBlank()) { "systemBuid não pode ser vazio" }
        require(totalTimeoutMillis in 1..MAXIMUM_TOTAL_TIMEOUT_MILLIS) {
            "totalTimeoutMillis tem de estar entre 1 e $MAXIMUM_TOTAL_TIMEOUT_MILLIS"
        }

        val deadline = Deadline(totalTimeoutMillis)
        var pairRecord: LockdownPairRecord? = null
        var attempt = 0
        while (true) {
            checkCancelled(isCancelled)
            attempt += 1
            val connection = host.connect(
                destinationPort = UsbMuxHost.LOCKDOWN_PORT,
                timeoutMillis = stepTimeoutMillis(deadline),
            )
            var pending = false
            LockdownPlistChannel(connection).use { channel ->
                setUntrustedHostBuid(channel, label, systemBuid, deadline, isCancelled)
                val record = pairRecord ?: generatePairRecord(
                    channel = channel,
                    label = label,
                    hostId = hostId,
                    systemBuid = systemBuid,
                    deadline = deadline,
                    isCancelled = isCancelled,
                ).also {
                    pairRecord = it
                    // Só tamanhos: nada de chave, certificado ou identificador.
                    OalLog.i(
                        TAG,
                        "lockdown pair prepared hostId=uuid systemBuid=uuid " +
                            "deviceKey=${it.devicePublicKeyPem.size} " +
                            "deviceCert=${it.deviceCertificatePem.size} " +
                            "hostCert=${it.hostCertificatePem.size} " +
                            "rootCert=${it.rootCertificatePem.size}",
                    )
                }
                OalLog.i(TAG, "lockdown pair attempt=$attempt")
                val response =
                    channel.request(pairRequest(label, record), stepTimeoutMillis(deadline))
                checkCancelled(isCancelled)
                when (val error = response.errorCodeOrNull()) {
                    null -> return PairedRecord(
                        record,
                        response.entries["EscrowBag"].asOptionalData(),
                    )
                    // O usuário ainda não tocou em "Confiar": reconecta e insiste.
                    "PairingDialogResponsePending" -> pending = true
                    "UserDeniedPairing" -> throw LockdownPairingException.UserDeniedPairing
                    "PasswordProtected" -> throw LockdownPairingException.PasswordProtected
                    else -> throw LockdownPairingException.RemoteError(error)
                }
            }
            if (pending) {
                OalLog.i(TAG, "lockdown trust pending; reconectando antes de repetir")
                waitForRetry(deadline, isCancelled)
            }
        }
    }

    /**
     * Lê nome, modelo e versão do iOS do telefone no cabo.
     *
     * Estas três chaves são da parte simples do lockdown: respondem **sem sessão
     * e sem registro de emparelhamento** — é o que o `ideviceinfo -s` faz. Então o
     * carro sabe quem está plugado mesmo que o usuário recuse a confiança, ou que
     * a prova MFi falhe depois. Útil exatamente quando algo dá errado.
     *
     * **Melhor esforço por princípio:** identificação nunca derruba o handshake.
     * Qualquer falha volta em [IphoneDeviceInfo.failureClass] e o fluxo segue; uma
     * chave que falta não invalida as outras. Abre e fecha a própria conexão, não
     * manda `SetValue`, não abre sessão e não toca no [UsbMuxHost] de quem chamou.
     *
     * Chame de uma thread de trabalho, nunca da principal.
     */
    fun readDeviceInfo(
        label: String,
        timeoutMillis: Long = DEVICE_INFO_TIMEOUT_MILLIS,
    ): IphoneDeviceInfo {
        require(label.isNotBlank()) { "label não pode ser vazio" }
        require(timeoutMillis in 1..MAXIMUM_TOTAL_TIMEOUT_MILLIS) {
            "timeoutMillis tem de estar entre 1 e $MAXIMUM_TOTAL_TIMEOUT_MILLIS"
        }
        val startNs = System.nanoTime()
        return try {
            val deadline = Deadline(timeoutMillis)
            val connection = host.connect(
                destinationPort = UsbMuxHost.LOCKDOWN_PORT,
                timeoutMillis = stepTimeoutMillis(deadline),
            )
            OalLog.i(TAG, "lockdown etapa: TCP ${UsbMuxHost.LOCKDOWN_PORT} conectado em ${elapsedMs(startNs)} ms")
            LockdownPlistChannel(connection).use { channel ->
                IphoneDeviceInfo(
                    deviceName = optionalText(channel, label, "DeviceName", deadline),
                    productType = optionalText(channel, label, "ProductType", deadline),
                    productVersion = optionalText(channel, label, "ProductVersion", deadline),
                )
            }
        } catch (error: Exception) {
            // O nome da classe sai embaralhado pelo R8 ("Unknown" no log de 29/10): a mensagem
            // é o que diz onde parou. Só texto nosso; nenhum dado do iPhone.
            OalLog.w(TAG, "lockdown etapa: identificação falhou em ${elapsedMs(startNs)} ms: " +
                "${error.javaClass.name}: ${error.message}")
            IphoneDeviceInfo(failureClass = error.javaClass.simpleName)
        }
    }

    /** Uma chave ausente, de outro tipo ou vazia vira `null`, não exceção. */
    private fun optionalText(
        channel: LockdownPlistChannel,
        label: String,
        key: String,
        deadline: Deadline,
    ): String? {
        val startNs = System.nanoTime()
        return runCatching {
            getValue(channel, label, key, deadline) { false } as? LockdownPlistValue.Text
        }.onSuccess {
            OalLog.i(TAG, "lockdown etapa: GetValue $key ${if (it == null) "sem valor" else "ok"} em ${elapsedMs(startNs)} ms")
        }.onFailure {
            OalLog.w(TAG, "lockdown etapa: GetValue $key falhou em ${elapsedMs(startNs)} ms: " +
                "${it.javaClass.name}: ${it.message}")
        }.getOrNull()?.value?.takeIf { it.isNotBlank() }
    }

    private fun elapsedMs(startNs: Long) = (System.nanoTime() - startNs) / 1_000_000L

    private fun generatePairRecord(
        channel: LockdownPlistChannel,
        label: String,
        hostId: String,
        systemBuid: String,
        deadline: Deadline,
        isCancelled: () -> Boolean,
    ): LockdownPairRecord {
        val devicePublicKey = getValue(channel, label, "DevicePublicKey", deadline, isCancelled)
            as? LockdownPlistValue.Data
            ?: throw LockdownPairingException.InvalidResponse("DevicePublicKey não era data")
        val wifiAddress = getValue(channel, label, "WiFiAddress", deadline, isCancelled)
            as? LockdownPlistValue.Text
            ?: throw LockdownPairingException.InvalidResponse("WiFiAddress não era texto")
        return LockdownPairRecordGenerator.generate(
            devicePublicKeyPkcs1Pem = devicePublicKey.bytes,
            wifiAddress = wifiAddress.value,
            hostId = hostId,
            systemBuid = systemBuid,
        )
    }

    private fun pairRequest(
        label: String,
        pairRecord: LockdownPairRecord,
    ): LockdownPlistValue.Dictionary = LockdownPlistValue.Dictionary(
        linkedMapOf(
            "Label" to LockdownPlistValue.Text(label),
            "PairRecord" to pairRecord.toPairRequestDictionary(),
            "Request" to LockdownPlistValue.Text("Pair"),
            "ProtocolVersion" to LockdownPlistValue.Text("2"),
            "PairingOptions" to LockdownPlistValue.Dictionary(
                linkedMapOf("ExtendedPairingErrors" to LockdownPlistValue.Boolean(true)),
            ),
        ),
    )

    /**
     * `UntrustedHostBUID` antes de tudo.
     *
     * É o que faz o iPhone reconhecer este host entre tentativas e **reusar** o
     * mesmo diálogo de confiança em vez de abrir um novo a cada reconexão do
     * laço de pendente.
     */
    private fun setUntrustedHostBuid(
        channel: LockdownPlistChannel,
        label: String,
        systemBuid: String,
        deadline: Deadline,
        isCancelled: () -> Boolean,
    ) {
        checkCancelled(isCancelled)
        val response = channel.request(
            LockdownPlistValue.Dictionary(
                linkedMapOf(
                    "Label" to LockdownPlistValue.Text(label),
                    "Request" to LockdownPlistValue.Text("SetValue"),
                    "Key" to LockdownPlistValue.Text("UntrustedHostBUID"),
                    "Value" to LockdownPlistValue.Text(systemBuid),
                ),
            ),
            stepTimeoutMillis(deadline),
        )
        checkCancelled(isCancelled)
        response.errorCodeOrNull()?.let { throw LockdownPairingException.RemoteError(it) }
        OalLog.i(TAG, "lockdown UntrustedHostBUID set")
    }

    private fun getValue(
        channel: LockdownPlistChannel,
        label: String,
        key: String,
        deadline: Deadline,
        isCancelled: () -> Boolean,
    ): LockdownPlistValue {
        checkCancelled(isCancelled)
        val response = channel.request(
            LockdownPlistValue.Dictionary(
                linkedMapOf(
                    "Label" to LockdownPlistValue.Text(label),
                    "Request" to LockdownPlistValue.Text("GetValue"),
                    "Key" to LockdownPlistValue.Text(key),
                ),
            ),
            stepTimeoutMillis(deadline),
        )
        checkCancelled(isCancelled)
        response.errorCodeOrNull()?.let { throw LockdownPairingException.RemoteError(it) }
        return response.entries["Value"]
            ?: throw LockdownPairingException.InvalidResponse("resposta de GetValue sem Value")
    }

    private fun LockdownPlistValue?.asOptionalData(): ByteArray? = when (this) {
        null -> null
        is LockdownPlistValue.Data -> bytes
        else -> throw LockdownPairingException.InvalidResponse("EscrowBag não era data")
    }

    /**
     * O código de erro da resposta, ou `null` se deu certo.
     *
     * O lockdown manda `Error` como texto **ou** como inteiro — e no caso
     * inteiro o texto legível vem em `ErrorString`. Tratar só um dos dois faria
     * metade das falhas virar "resposta inválida".
     */
    private fun LockdownPlistValue.Dictionary.errorCodeOrNull(): String? =
        when (val error = entries["Error"] ?: return null) {
            is LockdownPlistValue.Text -> error.value
            is LockdownPlistValue.Integer ->
                (entries["ErrorString"] as? LockdownPlistValue.Text)?.value
                    ?: error.value.toString()
            else -> throw LockdownPairingException.InvalidResponse("Error não era texto nem inteiro")
        }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw LockdownPairingException.Cancelled
    }

    private fun stepTimeoutMillis(deadline: Deadline): Long =
        minOf(MAXIMUM_STEP_TIMEOUT_MILLIS, deadline.remainingMillis())

    private fun waitForRetry(deadline: Deadline, isCancelled: () -> Boolean) {
        var remaining = RETRY_INTERVAL_MILLIS
        while (remaining > 0) {
            checkCancelled(isCancelled)
            val sleepMillis = minOf(RETRY_CHECK_MILLIS, remaining, deadline.remainingMillis())
            try {
                Thread.sleep(sleepMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw LockdownPairingException.Cancelled
            }
            remaining -= sleepMillis
        }
    }

    /** Prazo total; estourar vira [LockdownPairingException.TimedOut] na leitura. */
    private class Deadline(timeoutMillis: Long) {
        private val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND

        fun remainingMillis(): Long {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) throw LockdownPairingException.TimedOut
            return (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND
        }
    }

    private companion object {
        const val TAG = "LockdownPairing"
        const val RETRY_INTERVAL_MILLIS = 1_000L
        const val RETRY_CHECK_MILLIS = 100L
        const val NANOS_PER_MILLISECOND = 1_000_000L
        const val MAXIMUM_STEP_TIMEOUT_MILLIS = 5_000L
        const val MAXIMUM_TOTAL_TIMEOUT_MILLIS = 5 * 60_000L

        /** Identificação é informativa: prazo curto, para não atrasar o handshake. */
        const val DEVICE_INFO_TIMEOUT_MILLIS = 10_000L
    }
}

/**
 * Material de emparelhamento bem-sucedido, **só em memória**.
 *
 * Acessores de array devolvem cópia, e [toString] é redigido: o mesmo cuidado
 * de [LockdownPairRecord], pela mesma razão.
 */
class PairedRecord internal constructor(
    val pairRecord: LockdownPairRecord,
    escrowBag: ByteArray?,
) {
    private val storedEscrowBag = escrowBag?.copyOf()

    val escrowBag: ByteArray? get() = storedEscrowBag?.copyOf()

    override fun toString(): String = "PairedRecord(redacted)"
}

/**
 * Falhas de emparelhamento, tipadas.
 *
 * Nenhuma mensagem inclui chave, certificado ou escrow — o que vai para o log
 * é o motivo, nunca o material.
 */
sealed class LockdownPairingException(message: String) : IOException(message) {

    data object Cancelled : LockdownPairingException("o emparelhamento foi cancelado")

    data object TimedOut : LockdownPairingException("o emparelhamento expirou")

    data object UserDeniedPairing :
        LockdownPairingException("o usuário recusou confiar nesta central")

    data object PasswordProtected :
        LockdownPairingException("o iPhone está protegido por senha — destrave e tente de novo")

    class RemoteError(val code: String) :
        LockdownPairingException("o emparelhamento falhou: $code")

    class InvalidResponse(message: String) :
        LockdownPairingException("resposta de emparelhamento inválida: $message")
}
