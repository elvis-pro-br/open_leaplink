package com.leaplink.app.carlinkit.transport

import com.leaplink.app.carlinkit.protocol.CarlinkitConfig
import com.leaplink.app.carlinkit.protocol.CarlinkitInitSequence
import com.leaplink.app.carlinkit.protocol.CarlinkitMessage
import com.leaplink.app.carlinkit.protocol.CarlinkitParser
import com.leaplink.app.carlinkit.protocol.CarlinkitSerializer
import com.leaplink.app.carlinkit.protocol.Command
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * O enlace com o dongle: batimento, inicialização, envio e leitura.
 *
 * Portado de `AdapterDriver` do carlink_native (Unlicense). Mantém o que o
 * firmware exige e o original aprendeu em campo:
 *
 * - **Limpeza de sessão velha antes de tudo** (`DisconnectPhone` +
 *   `CloseDongle`): o dongle guarda estado entre conexões USB, e uma sessão
 *   deixada por um app morto faz ele ignorar o `Open`.
 * - **Batimento a cada 2 s, ligado antes da inicialização**: o watchdog do
 *   firmware derruba o endpoint se o primeiro batimento passa de ~10 s.
 * - **Mensagens de inicialização espaçadas** ([CarlinkitInitSequence.MESSAGE_SPACING_MS]).
 *
 * E corrige uma fragilidade declarada no original: lá, o batimento, o microfone
 * e a UI escreviam no mesmo endpoint sem trava. Aqui todo envio passa por
 * [send], serializado.
 *
 * Threads: [start] bloqueia durante a limpeza e a inicialização (chame fora da
 * thread de UI). A leitura roda numa thread própria e entrega cada mensagem a
 * [onMessage] — que deve voltar rápido. [onClosed] é chamado uma vez, quando o
 * enlace termina por conta própria (não por [stop]).
 */
class CarlinkitLink(
    private val pipe: CarlinkitBytePipe,
    private val onMessage: (CarlinkitMessage) -> Unit,
    private val onClosed: (reason: String) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS,
    private val messageSpacingMs: Long = CarlinkitInitSequence.MESSAGE_SPACING_MS,
    private val staleClearDelayMs: Long = STALE_CLEAR_DELAY_MS,
    private val autoConnectDelayMs: Long = CarlinkitInitSequence.AUTO_CONNECT_DELAY_MS,
    private val firstResponseTimeoutMs: Long = FIRST_RESPONSE_TIMEOUT_MS,
    private val silenceTimeoutMs: Long = SILENCE_TIMEOUT_MS,
    private val readTimeoutMs: Int = 500,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Há tráfego a esperar agora? Sem celular conectado o dongle pode ficar
     * mudo por muito tempo (ele não ecoa o batimento); o silêncio só conta como
     * dongle travado quando há celular — e vídeo e áudio deveriam estar chegando.
     */
    private val trafficExpected: () -> Boolean = { true },
) {
    private val running = AtomicBoolean(false)
    private val closedReported = AtomicBoolean(false)
    private val writeLock = Any()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "leaplink-carlinkit-heartbeat").apply { isDaemon = true }
    }
    @Volatile private var reader: Thread? = null

    private val sent = AtomicLong(0)
    @Volatile private var heartbeatFailures = 0
    private val received = AtomicLong(0)

    val isRunning: Boolean get() = running.get()
    val messagesSent: Long get() = sent.get()
    val messagesReceived: Long get() = received.get()

    /**
     * Limpa, inicializa e começa a ler.
     *
     * @return quantas mensagens de inicialização falharam (0 = todas foram).
     */
    fun start(config: CarlinkitConfig, syncTimeSeconds: Long = clock() / 1000): Int {
        check(running.compareAndSet(false, true)) { "link already started" }
        log("limpando sessão anterior do dongle")
        write(CarlinkitSerializer.disconnectPhone())
        write(CarlinkitSerializer.closeDongle())
        sleep(staleClearDelayMs)

        scheduler.scheduleAtFixedRate(
            {
                if (!running.get()) return@scheduleAtFixedRate
                if (send(CarlinkitSerializer.heartbeat())) {
                    heartbeatFailures = 0
                } else {
                    log("batimento não foi enviado")
                    // Sem celular não há silêncio que denuncie um dongle morto; a escrita
                    // falhando seguidamente denuncia.
                    if (++heartbeatFailures >= MAX_HEARTBEAT_FAILURES) {
                        close("$heartbeatFailures batimentos seguidos não foram enviados")
                    }
                }
            },
            heartbeatIntervalMs,
            heartbeatIntervalMs,
            TimeUnit.MILLISECONDS,
        )
        startReader()

        val init = CarlinkitInitSequence.messages(config, syncTimeSeconds)
        var failures = 0
        for ((index, message) in init.withIndex()) {
            if (!running.get()) return init.size - index
            if (!send(message)) failures++
            sleep(messageSpacingMs)
        }
        log("inicialização: ${init.size - failures}/${init.size} mensagens enviadas")

        if (config.phoneAutoConnect) {
            scheduler.schedule(
                { if (running.get()) send(CarlinkitSerializer.command(Command.WIFI_CONNECT)) },
                autoConnectDelayMs,
                TimeUnit.MILLISECONDS,
            )
        }
        return failures
    }

    /** Envia uma mensagem já montada. `false` se o enlace parou ou a escrita falhou. */
    fun send(message: ByteArray): Boolean {
        if (!running.get()) return false
        return write(message)
    }

    /** Para batimento e leitura e fecha o cano. Não chama [onClosed]. */
    fun stop() {
        if (!running.getAndSet(false)) return
        closedReported.set(true)
        scheduler.shutdownNow()
        pipe.close()
        reader?.let { thread ->
            if (thread !== Thread.currentThread()) thread.join(JOIN_TIMEOUT_MS)
        }
        reader = null
        log("enlace parado (enviadas=${sent.get()} recebidas=${received.get()})")
    }

    private fun write(message: ByteArray): Boolean = synchronized(writeLock) {
        val written = runCatching { pipe.write(message, WRITE_TIMEOUT_MS) }.getOrDefault(-1)
        if (written == message.size) {
            sent.incrementAndGet()
            true
        } else {
            log("escrita incompleta: $written de ${message.size} bytes")
            false
        }
    }

    private fun startReader() {
        reader = Thread({ readLoop() }, "leaplink-carlinkit-read").apply {
            isDaemon = true
            start()
        }
    }

    private fun readLoop() {
        val frames = CarlinkitFrameReader(pipe, readTimeoutMs)
        val startedAt = clock()
        var lastData = 0L
        while (running.get()) {
            when (val result = frames.next(running::get)) {
                is CarlinkitFrameReader.Result.Received -> {
                    lastData = clock()
                    received.incrementAndGet()
                    val frame = result.frame
                    val message = CarlinkitParser.parse(frame.header.rawType, frame.payload, frame.length)
                    try {
                        onMessage(message)
                    } catch (e: Exception) {
                        log("erro tratando ${message.type}: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                CarlinkitFrameReader.Result.Idle -> {
                    val now = clock()
                    if (lastData == 0L && now - startedAt >= firstResponseTimeoutMs) {
                        return close("o dongle não respondeu em ${firstResponseTimeoutMs / 1000}s")
                    }
                    if (!trafficExpected()) {
                        // O prazo recomeça quando o celular chega.
                        lastData = now
                    } else if (lastData != 0L && now - lastData >= silenceTimeoutMs) {
                        return close("o dongle ficou ${silenceTimeoutMs / 1000}s em silêncio")
                    }
                }
                is CarlinkitFrameReader.Result.Broken -> return close(result.reason)
            }
        }
    }

    /** Fim por conta própria: avisa uma vez e para tudo. */
    private fun close(reason: String) {
        if (!running.get()) return
        log("enlace encerrado: $reason")
        val report = closedReported.compareAndSet(false, true)
        stop()
        if (report) onClosed(reason)
    }

    private fun sleep(ms: Long) {
        if (ms > 0) Thread.sleep(ms)
    }

    companion object {
        const val HEARTBEAT_INTERVAL_MS = 2_000L

        /**
         * Pausa depois da limpeza. O original mediu 230–290 ms de uso do comando
         * no firmware 2025.10; 200 ms foi o piso que parou os erros de "dongle
         * ocupado".
         */
        const val STALE_CLEAR_DELAY_MS = 200L

        /** Sem nenhum byte nesse prazo após abrir, o endpoint de entrada está morto. */
        const val FIRST_RESPONSE_TIMEOUT_MS = 15_000L

        /**
         * Silêncio aceito com um celular conectado — o mesmo minuto do
         * carlink_native (2 leituras de 30 s). O dongle não ecoa o batimento.
         */
        const val SILENCE_TIMEOUT_MS = 60_000L

        /** Batimentos seguidos que falham na escrita antes de dar o dongle por perdido. */
        const val MAX_HEARTBEAT_FAILURES = 3

        const val WRITE_TIMEOUT_MS = 1_000
        private const val JOIN_TIMEOUT_MS = 1_000L
    }
}
