package com.leaplink.app.carlinkit

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.leaplink.app.carlinkit.CarlinkitHandshake.Outcome
import com.leaplink.app.carlinkit.CarlinkitHandshake.Stage
import com.leaplink.app.carlinkit.protocol.CarlinkitConfig
import com.leaplink.app.carlinkit.protocol.CarlinkitMessage
import com.leaplink.app.carlinkit.protocol.CarlinkitSerializer
import com.leaplink.app.carlinkit.protocol.MessageType
import com.leaplink.app.carlinkit.transport.CarlinkitLink
import com.leaplink.app.carlinkit.transport.CarlinkitUsbAccess
import com.leaplink.app.carlinkit.transport.CarlinkitUsbPipe
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.session.ProjectionArbiter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sondagem do dongle: abre, inicializa e espera um celular conectar, gravando
 * na telemetria **até onde foi**. Não projeta.
 *
 * Mesmo espírito da sondagem do CarPlay: medir no carro antes de ligar o
 * protocolo. Chegar a [Stage.PHONE_PLUGGED] prova USB, enquadramento,
 * batimento, inicialização e a conexão sem fio do dongle com o celular — tudo o
 * que a fase de mídia vai precisar por baixo.
 *
 * ## A sequência
 *
 * 1. Reserva a projeção no [ProjectionArbiter]. Com o AA ou o CarPlay nativos de
 *    pé, não roda: o dongle chamaria o celular pelo sem fio por cima deles.
 * 2. Permissão USB: a implícita do attach primeiro, o diálogo só se ela não vier.
 * 3. Abre o par bulk e inicializa (ver [CarlinkitLink]).
 * 4. Registra a resposta do dongle (versão, aparelhos pareados) e espera o
 *    `PLUGGED`. Com o celular conectado, observa uns segundos — fase, se o vídeo
 *    começa — e encerra a sessão do celular no dongle.
 */
class CarlinkitProbe(
    context: Context,
    private val usbManager: UsbManager,
) {
    private val appContext = context.applicationContext
    private val access = CarlinkitUsbAccess(appContext, usbManager)
    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "leaplink-carlinkit-probe").apply { isDaemon = true }
    }

    val isRunning: Boolean get() = running.get()

    /** Começa a sondagem em [device]. `false` se já há uma rodando. */
    fun start(device: UsbDevice): Boolean {
        if (!running.compareAndSet(false, true)) return false
        cancelled.set(false)
        worker.execute {
            try {
                probe(device)
            } catch (error: Throwable) {
                OalLog.e(TAG, "sondagem terminou com erro: ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                running.set(false)
            }
        }
        return true
    }

    /** Pede para parar; a sondagem confere isto entre um passo e outro. */
    fun cancel() {
        cancelled.set(true)
    }

    private fun probe(device: UsbDevice) {
        val recorder = CarlinkitHandshake.Recorder()
        var reached: Stage? = null
        fun ok(stage: Stage, detail: String? = null) {
            recorder.record(stage, Outcome.OK, detail)
            reached = stage
        }
        fun fail(stage: Stage, detail: String) {
            recorder.record(stage, Outcome.FAILED, detail)
        }

        var verdict: String? = null
        val reservation = ProjectionArbiter.tryAcquire(ProjectionArbiter.Owner.CARLINKIT)
        if (reservation == null) {
            OalLog.i(TAG, "projeção ocupada por ${ProjectionArbiter.heldBy()} — sondagem não roda")
            return
        }
        var link: CarlinkitLink? = null
        try {
            if (!access.ensurePermission(device, cancelled::get)) {
                fail(Stage.USB_OPENED, if (cancelled.get()) "cancelada" else "sem permissão USB")
                return
            }
            val pipe = try {
                CarlinkitUsbPipe.open(usbManager, device)
            } catch (e: CarlinkitUsbPipe.OpenException) {
                fail(Stage.USB_OPENED, e.message ?: "falha ao abrir")
                return
            }
            ok(Stage.USB_OPENED, pipe.description)

            val events = Events()
            link = CarlinkitLink(
                pipe = pipe,
                onMessage = events::onMessage,
                onClosed = events::onClosed,
                log = { OalLog.i(TAG, it) },
            )
            val failures = link.start(config())
            if (failures > 0) fail(Stage.INIT_SENT, "$failures mensagens falharam") else ok(Stage.INIT_SENT)
            // O dongle repete o estado da sessão anterior logo ao abrir (inclusive
            // um PLUGGED de outro app). Só vale o que chegar depois daqui.
            events.arm()

            val deadline = System.currentTimeMillis() + PROBE_TIMEOUT_MS
            while (!cancelled.get() && events.closedReason == null && System.currentTimeMillis() < deadline) {
                events.firstResponse?.let { if (reached < Stage.HEARTBEAT_OK) ok(Stage.HEARTBEAT_OK, it) }
                events.adapterInfo()?.let { if (reached < Stage.ADAPTER_INFO) ok(Stage.ADAPTER_INFO, it) }
                val plugged = events.plugged
                if (plugged != null) {
                    if (reached < Stage.PHONE_PLUGGED) ok(Stage.PHONE_PLUGGED, plugged)
                    // Observa o começo da sessão do celular e encerra.
                    events.awaitQuiet(PLUGGED_OBSERVE_MS, cancelled::get)
                    break
                }
                events.awaitChange(POLL_MS)
            }
            val closed = events.closedReason
            when {
                closed != null -> fail(next(reached), closed)
                cancelled.get() -> OalLog.i(TAG, "sondagem cancelada em ${reached?.name}")
                events.plugged == null -> fail(next(reached), "nenhum celular conectou em ${PROBE_TIMEOUT_MS / 1000}s")
            }
            OalLog.i(TAG, events.summary())
            if (events.plugged != null && events.closedReason == null && !cancelled.get()) {
                verdict = "sondagem concluída: ${events.plugged}, ${events.videoFrameCount()} quadros de vídeo"
            }
            if (events.closedReason == null) {
                // Encerra a sessão do celular no dongle: sem isto ele seguiria
                // conectado a um host que já não lê nada.
                link.send(CarlinkitSerializer.disconnectPhone())
                link.send(CarlinkitSerializer.closeDongle())
            }
        } finally {
            link?.stop()
            ProjectionArbiter.release(reservation)
            recorder.finish(reached ?: Stage.USB_OPENED, verdict)
        }
    }

    private operator fun Stage?.compareTo(other: Stage): Int = (this?.ordinal ?: -1) - other.ordinal

    private fun next(reached: Stage?): Stage =
        Stage.entries.getOrNull((reached?.ordinal ?: -1) + 1) ?: Stage.FIRST_FRAME

    /** A moldura de projeção ainda não existe nesta fase: o painel inteiro basta para o `Open`. */
    private fun config(): CarlinkitConfig {
        val metrics = appContext.resources.displayMetrics
        val width = maxOf(metrics.widthPixels, metrics.heightPixels) and 1.inv()
        val height = minOf(metrics.widthPixels, metrics.heightPixels) and 1.inv()
        return CarlinkitConfig(width = width, height = height, dpi = metrics.densityDpi)
    }

    /** O que chegou do dongle, escrito pela thread de leitura e lido pela sondagem. */
    private class Events {
        private val lock = Object()
        @Volatile var firstResponse: String? = null
        @Volatile var plugged: String? = null
        @Volatile private var armed = false
        @Volatile var closedReason: String? = null
        @Volatile private var version: String? = null
        @Volatile private var devices: Int? = null
        @Volatile private var lastPhase: String? = null
        private val videoFrames = AtomicInteger(0)
        private val audioPackets = AtomicInteger(0)
        private val types = java.util.concurrent.ConcurrentHashMap<MessageType, AtomicInteger>()

        fun onMessage(message: CarlinkitMessage) {
            types.getOrPut(message.type) { AtomicInteger() }.incrementAndGet()
            if (firstResponse == null) firstResponse = "primeira resposta=${message.type}"
            when (message) {
                is CarlinkitMessage.SoftwareVersion -> version = message.version
                is CarlinkitMessage.BoxSettings ->
                    if (!message.isPhoneInfo) devices = message.devices.size
                is CarlinkitMessage.PairedList -> if (devices == null) devices = message.devices.size
                is CarlinkitMessage.Plugged -> if (armed) {
                    plugged = "phone=${message.phoneType} (raw=${message.rawPhoneType}) wifi=${message.wifi}"
                }
                is CarlinkitMessage.Unplugged -> plugged = null
                is CarlinkitMessage.Phase -> lastPhase = "${message.phase}=${message.label}"
                is CarlinkitMessage.Video -> videoFrames.incrementAndGet()
                is CarlinkitMessage.Audio -> audioPackets.incrementAndGet()
                else -> Unit
            }
            if (message !is CarlinkitMessage.Video && message !is CarlinkitMessage.Audio &&
                message.type != MessageType.HEARTBEAT_ECHO
            ) {
                OalLog.i(TAG, "← $message")
            }
            synchronized(lock) { lock.notifyAll() }
        }

        /** A partir daqui, um `PLUGGED` é desta sessão. */
        fun arm() {
            armed = true
        }

        fun videoFrameCount(): Int = videoFrames.get()

        fun onClosed(reason: String) {
            closedReason = reason
            synchronized(lock) { lock.notifyAll() }
        }

        fun adapterInfo(): String? {
            val v = version
            val d = devices
            if (v == null && d == null) return null
            return "fw=${v ?: "?"} pareados=${d ?: "?"}"
        }

        fun awaitChange(ms: Long) = synchronized(lock) { lock.wait(ms) }

        /** Espera [ms] observando a sessão; volta antes se o enlace cair ou cancelarem. */
        fun awaitQuiet(ms: Long, isCancelled: () -> Boolean) {
            val until = System.currentTimeMillis() + ms
            while (closedReason == null && !isCancelled() && System.currentTimeMillis() < until) {
                awaitChange(POLL_MS)
            }
        }

        fun summary(): String {
            val counts = types.entries.sortedByDescending { it.value.get() }
                .joinToString(", ") { "${it.key}=${it.value.get()}" }
            return "resumo do dongle: fase=${lastPhase ?: "-"} vídeo=${videoFrames.get()} quadros " +
                "áudio=${audioPackets.get()} pacotes · $counts"
        }
    }

    private companion object {
        const val TAG = "CarlinkitProbe"
        /** Tempo para um celular pareado aparecer, contando a busca por Bluetooth. */
        const val PROBE_TIMEOUT_MS = 60_000L

        /** Quanto observar depois do `PLUGGED`: o bastante para a fase e o vídeo começarem. */
        const val PLUGGED_OBSERVE_MS = 8_000L
        const val POLL_MS = 100L
    }
}
