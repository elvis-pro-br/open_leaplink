package com.leaplink.app.transport.usb.carplay.iap2

import com.leaplink.app.transport.usb.carplay.BlockingDuplexByteStream

/**
 * Uma sessão CSM do iAP2 pronta para ler e escrever.
 *
 * [Iap2CsmChannel] continua sendo o transporte de mensagens por baixo. Esta é a
 * fachada que os serviços usam: recebe construtores de mensagem, manda e recebe
 * mensagens completas e entrega o leitor tipado do corpo.
 *
 * O rastreio ([onTrace]) recebe por padrão só o resumo de cada mensagem — ver
 * [Iap2FrameFormatter] para o porquê. [traceBodies] liga o corpo inteiro, para
 * bancada; nunca deve ficar ligado num APK que sobe telemetria.
 *
 * Portado do xcertplay (`iap2/session/Iap2Session.kt`, GPL-3.0); [traceBodies]
 * é acréscimo do LeapLink.
 */
class Iap2Session private constructor(
    private val channel: Iap2CsmChannel,
    private val traceContext: String,
    private val onTrace: (String) -> Unit,
    private val traceBodies: Boolean,
) : AutoCloseable {
    val isClosed: Boolean get() = channel.isClosed

    fun awaitReady(timeoutMillis: Long): Boolean {
        val ready = channel.awaitReady(timeoutMillis)
        emitTrace("IAP2 READY [$traceContext] ready=$ready")
        return ready
    }

    fun send(frame: Iap2Frame, timeoutMillis: Long = DEFAULT_SEND_TIMEOUT_MILLIS) {
        try {
            channel.send(frame, timeoutMillis)
            emitFrameTrace(Iap2TraceDirection.TX, frame)
        } catch (failure: Throwable) {
            emitTrace(
                Iap2FrameFormatter.formatFailure(
                    Iap2TraceDirection.TX,
                    traceContext,
                    frame.messageId,
                    failure,
                ),
            )
            throw failure
        }
    }

    fun send(
        endpoint: Iap2Endpoint,
        timeoutMillis: Long = DEFAULT_SEND_TIMEOUT_MILLIS,
        block: Iap2BodyBuilder.() -> Unit,
    ) {
        send(Iap2Messages.build(endpoint, block), timeoutMillis)
    }

    fun sendRaw(
        messageId: Int,
        timeoutMillis: Long = DEFAULT_SEND_TIMEOUT_MILLIS,
        block: Iap2BodyBuilder.() -> Unit,
    ) {
        send(Iap2Messages.buildRaw(messageId, block), timeoutMillis)
    }

    fun recv(timeoutMillis: Long): Iap2Frame? {
        return try {
            channel.recv(timeoutMillis)?.also { emitFrameTrace(Iap2TraceDirection.RX, it) }
        } catch (failure: Throwable) {
            emitTrace(
                Iap2FrameFormatter.formatFailure(
                    Iap2TraceDirection.RX,
                    traceContext,
                    messageId = null,
                    failure = failure,
                ),
            )
            throw failure
        }
    }

    fun reader(frame: Iap2Frame): Iap2BodyReader = Iap2Messages.reader(frame)

    override fun close() {
        try {
            channel.close()
        } finally {
            emitTrace("IAP2 CLOSE [$traceContext]")
        }
    }

    private fun emitFrameTrace(direction: Iap2TraceDirection, frame: Iap2Frame) {
        try {
            emitTrace(
                if (traceBodies) Iap2FrameFormatter.format(direction, traceContext, frame)
                else Iap2FrameFormatter.summary(direction, traceContext, frame),
            )
        } catch (failure: Exception) {
            emitTrace(
                Iap2FrameFormatter.formatFailure(
                    direction,
                    traceContext,
                    frame.messageId,
                    failure,
                ),
            )
        }
    }

    private fun emitTrace(message: String) {
        try {
            onTrace(message)
        } catch (_: Exception) {
            // Registro nunca pode mudar o comportamento do protocolo.
        }
    }

    companion object {
        private const val DEFAULT_SEND_TIMEOUT_MILLIS = 5_000L

        fun open(
            underlying: BlockingDuplexByteStream,
            traceContext: String = "wired",
            onTrace: (String) -> Unit = {},
            onArtwork: (Iap2ArtworkTransfer) -> Unit = {},
            traceBodies: Boolean = false,
        ): Iap2Session =
            Iap2Session(Iap2CsmChannel.open(underlying, onArtwork), traceContext, onTrace, traceBodies)

        fun openWireless(
            underlying: BlockingDuplexByteStream,
            traceContext: String = "wireless",
            onTrace: (String) -> Unit = {},
            onArtwork: (Iap2ArtworkTransfer) -> Unit = {},
            traceBodies: Boolean = false,
        ): Iap2Session =
            Iap2Session(Iap2CsmChannel.openWireless(underlying, onArtwork), traceContext, onTrace, traceBodies)

        fun openTunnel(
            underlying: BlockingDuplexByteStream,
            traceContext: String = "wireless-tunnel",
            onTrace: (String) -> Unit = {},
            onArtwork: (Iap2ArtworkTransfer) -> Unit = {},
            traceBodies: Boolean = false,
        ): Iap2Session =
            Iap2Session(Iap2CsmChannel.openTunnel(underlying, onArtwork), traceContext, onTrace, traceBodies)

        fun wrap(
            channel: Iap2CsmChannel,
            traceContext: String = "iap2",
            onTrace: (String) -> Unit = {},
            traceBodies: Boolean = false,
        ): Iap2Session = Iap2Session(channel, traceContext, onTrace, traceBodies)
    }
}
