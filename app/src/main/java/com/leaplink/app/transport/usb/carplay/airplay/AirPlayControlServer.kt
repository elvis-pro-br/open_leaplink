package com.leaplink.app.transport.usb.carplay.airplay

import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity
import com.leaplink.app.transport.usb.carplay.network.AirPlayPortSelector
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/** Listener com fio da fase 3b. Cada TCP tem seus contadores/chaves; desligar fecha todos. */
class AirPlayControlServer(
    address: InetAddress,
    config: AirPlayConfig,
    identity: AirPlayIdentity,
    pairings: PairingStore,
    mfi: CarPlayAuthIdentity,
    private val onDiagnostic: (String) -> Unit = {},
    private val onPaired: () -> Unit = {},
    private val onAuthSetupSent: () -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
    /** Repassada a cada sessão: a metade de mídia das fases 5/6. Ver AirPlayControlSession. */
    private val mediaFactory: ((sharedSecret: ByteArray, peer: java.net.InetAddress?) -> AirPlayMediaSession)? = null,
    additionalAddresses: List<InetAddress> = emptyList(),
    private val onAccepted: () -> Unit = {},
) : Closeable {
    private val servers = AirPlayPortSelector.bindAll(listOf(address) + additionalAddresses, config.port)
    private val server = servers.first()
    val advertisedConfig = config.copy(port = server.localPort)
    val boundPort: Int get() = server.localPort
    private val closed = AtomicBoolean(false)
    private val sessions = mutableSetOf<AirPlayControlSession>()
    private val workers = servers.map { bound -> Thread({
        try {
            while (!closed.get()) {
                val socket = bound.accept()
                runCatching { onAccepted() }
                val accepted = synchronized(sessions) {
                    if (closed.get() || sessions.size >= 8) {
                        socket.close()
                        false
                    } else {
                        lateinit var session: AirPlayControlSession
                        session = AirPlayControlSession(socket, advertisedConfig, identity, pairings, mfi,
                            onDiagnostic, onPaired, onAuthSetupSent, onClosed = {
                                synchronized(sessions) { sessions.remove(session) }
                            }, mediaFactory = mediaFactory)
                        sessions.add(session)
                        session.start()
                        true
                    }
                }
                if (!accepted) continue
            }
        } catch (error: Exception) {
            if (!closed.get()) onError(error)
        }
    }, "leaplink-airplay-accept").apply { isDaemon = true; start() } }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        servers.forEach { runCatching { it.close() } }
        val active = synchronized(sessions) { sessions.toList().also { sessions.clear() } }
        active.forEach { it.close() }
        workers.filter { it !== Thread.currentThread() }.forEach { worker ->
            try { worker.join(2000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }
}
