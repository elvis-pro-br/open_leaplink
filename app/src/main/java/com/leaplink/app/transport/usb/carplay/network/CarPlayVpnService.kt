package com.leaplink.app.transport.usb.carplay.network

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity
import com.leaplink.app.transport.usb.carplay.NcmUsbBridge
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayConfig
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayControlServer
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayIdentity
import com.leaplink.app.transport.usb.carplay.airplay.PairingStore
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Fase 3b, adaptada de network/CarPlayVpnService do DiPlay shared (GPL-3.0).
 * Somente cabo; rota fe80::/64 e somente o UID do pacote em execução, inclusive builds qqmusic.
 * attach assume posse do NCM inclusive em falha. Consentimento deve existir ANTES do bind/attach.
 * Quem liga e desliga é a `CarPlayUsbWiredStack`, dirigida pelo `CarPlaySessionCoordinator`.
 *
 * ## Vida em segundo plano
 *
 * Não há `startForeground` aqui, e é deliberado: com o túnel estabelecido, o próprio
 * sistema se vincula a este serviço (`BIND_VPN_SERVICE`) com prioridade de primeiro
 * plano, enquanto a VPN existir — é o mecanismo do Android para VPN, e o mesmo do
 * upstream. Sem túnel, o serviço só existe pelo vínculo da sessão. O que **não** é
 * suportado é VPN sempre ativa (o manifesto declara
 * `android.net.VpnService.SUPPORTS_ALWAYS_ON = false`): sem sessão com fio não há o
 * que tunelar.
 *
 * ## Revogação
 *
 * Se o usuário (ou outra VPN) revoga esta, o túnel cai na hora; o [onRevoke] avisa o
 * dono da sessão pelo mesmo `onError` do [attach], para a sessão terminar como
 * falha em vez de seguir "ativa" sem túnel.
 *
 * [probeTunnel] existe para a sondagem de diagnóstico: ela responde se esta LeapOS
 * deixa o túnel subir, sem NCM, sem listener e sem sessão — ver
 * `diagnostics/carplay/CarPlayVpnProbe`.
 */
class CarPlayVpnService : VpnService() {
    inner class LocalBinder : Binder() { val service: CarPlayVpnService get() = this@CarPlayVpnService }
    sealed interface AttachResult {
        /** [generation] identifica esta ligação; ver [detachIfGeneration]. */
        data class Started(val port: Int, val generation: Int = 0) : AttachResult
        data class Failed(val failureClass: String) : AttachResult
    }
    private val binder = LocalBinder()
    private var generation = 0
    private var tun: ParcelFileDescriptor? = null
    private var bridge: Ipv6NcmBridge? = null
    private var server: AirPlayControlServer? = null
    /** O `onError` do attach vivo; o [onRevoke] o usa. Guardado pelo monitor do serviço. */
    private var lostListener: ((Throwable) -> Unit)? = null

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == SERVICE_INTERFACE) super.onBind(intent) else binder

    @Synchronized
    fun attach(
        ncm: NcmUsbBridge,
        linkLocal: String,
        hostMac: ByteArray,
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        mfi: CarPlayAuthIdentity,
        onDiagnostic: (String) -> Unit = {},
        onPaired: () -> Unit = {},
        onAuthSetupSent: () -> Unit = {},
        onError: (Throwable) -> Unit = {},
        /** A metade de mídia (fases 5/6); sem ela SETUP recebe 501. */
        mediaFactory: ((sharedSecret: ByteArray, peer: java.net.InetAddress?) -> com.leaplink.app.transport.usb.carplay.airplay.AirPlayMediaSession)? = null,
    ): AttachResult {
        detach()
        val owner = ++generation
        lostListener = onError
        fun fail(error: Throwable) {
            // Sem isto o log só via "CarPlayTransportLostException" e nunca o que caiu.
            com.leaplink.app.diagnostics.OalLog.w("CarPlayVpnService", "túnel AirPlay falhou: " +
                "${error.javaClass.simpleName}: ${error.message}" +
                (error.cause?.let { " (causa ${it.javaClass.simpleName}: ${it.message})" } ?: ""))
            Thread({
                val released = synchronized(this) {
                    if (generation != owner) false else { detach(); true }
                }
                if (released) onError(error)
            }, "leaplink-carplay-teardown").apply { isDaemon = true; start() }
        }
        return try {
            require(':' in linkLocal && '%' !in linkLocal) { "IPv6 local literal exigido" }
            val address = InetAddress.getByName(linkLocal)
            require(address is Inet6Address && address.isLinkLocalAddress)
            require(hostMac.size == 6)
            // A segunda tela (painel) só como sondagem; vídeo no carro segue fora.
            require(!config.videoInCar)
            require(config.main.widthPixels in 1..2560 && config.main.heightPixels in 1..1440)
            val fd = tunnelBuilder(linkLocal, LINK_PREFIX, LINK_LOCAL_ROUTE, LINK_PREFIX)
                .establish() ?: throw IOException("VPN sem consentimento")
            tun = fd
            val ipBridge = Ipv6NcmBridge(ncm, FileInputStream(fd.fileDescriptor),
                FileOutputStream(fd.fileDescriptor), hostMac, { fd.close() }, ::fail)
            bridge = ipBridge
            ipBridge.start()
            val listener = AirPlayControlServer(address, config, identity, pairings, mfi,
                onDiagnostic, onPaired, onAuthSetupSent, ::fail, mediaFactory)
            server = listener
            AttachResult.Started(listener.boundPort, owner)
        } catch (error: Exception) {
            detach()
            runCatching { ncm.close() }
            AttachResult.Failed(error.javaClass.simpleName)
        }
    }

    /**
     * A única descrição do túnel. A sessão e a sondagem passam por aqui, para não
     * haver dois formatos divergindo — um deles sempre seria o não testado.
     */
    private fun tunnelBuilder(address: String, prefix: Int, route: String, routePrefix: Int): Builder =
        Builder()
            .addAddress(address, prefix)
            .addRoute(route, routePrefix)
            .setSession(SESSION_NAME)
            .setMtu(TUN_MTU)
            .setBlocking(true)
            .addAllowedApplication(packageName) // Falhar aqui nunca cria VPN irrestrita.

    /** Formatos que [probeTunnel] levanta e derruba na hora; nenhum vira sessão. */
    enum class ProbeShape(
        internal val address: String,
        internal val prefix: Int,
        internal val route: String,
        internal val routePrefix: Int,
    ) {
        /** O túnel da sessão real: link-local IPv6, que é o que o CarPlay exige. */
        CARPLAY_IPV6("fe80::1", 64, "fe80::", 64),

        /** Existe só para separar "VPN barrada" de "IPv6 link-local recusado". */
        IPV4_FALLBACK("10.255.254.2", 32, "10.255.254.0", 30),
    }

    sealed interface ProbeResult {
        data object Established : ProbeResult

        /** Há sessão viva: a sondagem não mexe nela. */
        data object Busy : ProbeResult
        data class Refused(val failureClass: String) : ProbeResult
    }

    /**
     * Levanta o túnel pedido e o fecha imediatamente, sem NCM, listener ou estado de
     * sessão. Exige consentimento já concedido: sem ele o `establish()` devolve null,
     * e isso é relatado como `NO_CONSENT`, não como exceção.
     */
    @Synchronized
    fun probeTunnel(shape: ProbeShape): ProbeResult {
        if (tun != null || bridge != null || server != null) return ProbeResult.Busy
        var probe: ParcelFileDescriptor? = null
        return try {
            probe = tunnelBuilder(shape.address, shape.prefix, shape.route, shape.routePrefix)
                .establish() ?: return ProbeResult.Refused("NO_CONSENT")
            ProbeResult.Established
        } catch (error: Exception) {
            ProbeResult.Refused(error.javaClass.simpleName)
        } finally {
            // O túnel da sondagem nunca sobrevive à chamada, nem em falha.
            runCatching { probe?.close() }
        }
    }

    /**
     * Desfaz a ligação [generation] — e só ela. Uma tentativa que fechou enquanto o
     * attach dela ainda corria usa isto para desmontar o túnel que acabou de criar
     * sem derrubar uma ligação mais nova (R2-13). `true` se desmontou.
     */
    @Synchronized
    fun detachIfGeneration(generation: Int): Boolean {
        if (this.generation != generation) return false
        detach()
        return true
    }

    @Synchronized
    fun detach() {
        ++generation
        lostListener = null
        server?.close()
        server = null
        bridge?.close()
        bridge = null
        runCatching { tun?.close() }
        tun = null
    }

    override fun onRevoke() {
        val listener = synchronized(this) { lostListener }
        detachOffMainThread { listener?.invoke(VpnRevokedException()) }
        super.onRevoke()
    }

    override fun onDestroy() { detachOffMainThread(); super.onDestroy() }

    /**
     * O desmonte faz join das threads de leitura (NCM, accept e sessões de controle:
     * até ~2 s cada), e estes dois retornos de chamada chegam na **main thread**.
     * Fazer isso ali é ANR — travar a UI do carro por segundos. Numa thread própria,
     * o preço passa a ser o túnel cair alguns milissegundos depois, que é o certo.
     *
     * O caminho do coordenador continua chamando [detach] direto: ele já está numa
     * thread de trabalho e precisa que o desmonte termine antes de montar de novo.
     */
    private fun detachOffMainThread(afterDetach: () -> Unit = {}) {
        Thread({
            detach()
            runCatching(afterDetach)
        }, "leaplink-carplay-detach").apply { isDaemon = true }.start()
    }

    /** A VPN foi revogada com a sessão viva. */
    class VpnRevokedException : IOException("VPN revogada")

    companion object {
        fun prepare(context: Context): Intent? = VpnService.prepare(context)

        private const val SESSION_NAME = "LeapLink CarPlay USB"
        private const val TUN_MTU = 1500
        private const val LINK_PREFIX = 64
        private const val LINK_LOCAL_ROUTE = "fe80::"
    }
}
