package com.leaplink.app.transport.usb.carplay

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.input.TouchForwarder
import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Stage
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayControlServer
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayMediaSession
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayMediaEvents
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayMediaOwnership
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayMediaSink
import com.leaplink.app.transport.usb.carplay.iap2.Iap2IdentificationConfig
import com.leaplink.app.transport.usb.carplay.iap2.Iap2MfiAuthenticationClient
import com.leaplink.app.transport.usb.carplay.iap2.Iap2Session
import com.leaplink.app.transport.usb.carplay.iap2.Iap2WirelessCarPlayEndpoint
import com.leaplink.app.transport.usb.carplay.iap2.Iap2WirelessControlClient
import com.leaplink.app.transport.usb.carplay.iap2.Iap2WirelessControlTerminal
import com.leaplink.app.transport.usb.carplay.iap2.Iap2WirelessIdentification
import com.leaplink.app.transport.usb.carplay.iap2.Iap2WirelessLinkRole
import com.leaplink.app.transport.usb.carplay.iap2.forWirelessLink
import com.leaplink.app.transport.usb.carplay.vmfi.VmfiInstaller
import com.leaplink.app.transport.usb.carplay.wireless.BluetoothRfcommDuplexStream
import com.leaplink.app.transport.usb.carplay.wireless.WirelessBootstrapPolicy
import com.leaplink.app.transport.usb.carplay.wireless.WirelessMediaLiveness
import com.leaplink.app.transport.usb.carplay.wireless.CarPlayBonjour
import com.leaplink.app.transport.usb.carplay.wireless.diagnosticSummary
import com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotBackend
import com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotInfo
import com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotManager
import com.leaplink.app.transport.usb.carplay.wireless.WirelessScanLog
import com.leaplink.app.transport.usb.carplay.wireless.CarPlayWirelessPreferences
import com.leaplink.app.transport.usb.carplay.wireless.CarPlayBluetoothCandidate
import com.leaplink.app.transport.usb.carplay.wireless.selectCarPlayBluetoothDevice
import java.io.File
import java.io.IOException
import java.net.Inet6Address
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * O CarPlay sem fio, pela mesma costura ([CarPlayWiredStack]) que o
 * [CarPlaySessionCoordinator] já dirige no cabo — o coordenador não sabe qual dos dois
 * está rodando.
 *
 * ## A montagem, como no DiPlay
 *
 * 1. **Hotspot local**: criar a rede e preparar AirPlay/Bonjour.
 * 2. **Bluetooth**: abrir RFCOMM, negociar iAP2, identificação, prova MFi,
 *    rede (`0x5703`) e `0x4301`, com o receptor já disponível, como no DiPlay.
 * 3. **AirPlay pelo Wi-Fi**: o receptor escuta direto no endereço do grupo — sem VPN,
 *    sem NCM — e o Bonjour o anuncia na mesma interface.
 * 4. **Túnel iAP (fluxo 130)**: depois do SETUP o iAP2 passa a correr dentro do
 *    AirPlay, e o Bluetooth pode sair. Quando o iPhone manda `disableBluetooth` e o
 *    túnel já está autenticado, o RFCOMM fecha.
 *
 * ## Por que existe agora
 *
 * No cabo, a bancada (Tab M9) e o C10 terminaram com vídeo e o áudio no alto-falante
 * do iPhone. O DiPlay no sem fio, no mesmo M9 e iPhone, levou o áudio para a central
 * (11/10). Ter os dois caminhos no LeapLink separa "defeito do cabo" de "defeito do
 * áudio".
 *
 * Android e rádio puros — como a pilha com fio, não há teste de JVM para esta classe.
 */
class CarPlayWirelessStack(
    context: Context,
    private val displayWidthPixels: Int,
    private val displayHeightPixels: Int,
    private val panelDpi: Int = 0,
    private val sinkFactory: (
        requestKeyFrame: () -> Boolean,
        onFirstFrameRendered: () -> Unit,
        onFatalVideoError: (Throwable) -> Unit,
    ) -> CarPlayMediaSink,
    private val androidAutoActive: () -> Boolean,
    private val onStatus: (String) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
    private val touchRect: () -> TouchContentRect? = { null },
    private val requestedBluetoothAddress: String? = null,
    private val connectionTrace: com.leaplink.app.diagnostics.WirelessConnectionTrace =
        com.leaplink.app.diagnostics.WirelessConnectionTrace("automatic_carplay"),
    private val onAudioRouteEvent: (WirelessAudioRouteEvent) -> Unit = {},
    /** Session-thread focus lease, acquired before network/audio negotiation. */
    private val prepareAudioRoute: () -> AutoCloseable = { AutoCloseable {} },
) : CarPlayWiredStack {
    /** Faixa e canal do hotspot local, para as mensagens de status da tentativa. */
    @Volatile private var networkNote: String? = null

    private fun centralWifiEnabled(): Boolean = runCatching {
        appContext.getSystemService(android.net.wifi.WifiManager::class.java)?.isWifiEnabled
    }.getOrNull() == true

    @Volatile private var live: WirelessSession? = null

    /** O iPhone desta montagem, para lembrar o último que projetou. */
    @Volatile var iphoneAddress: String? = null
        private set

    fun liveSession(): CarPlayWiredStack.Session? = live

    fun liveTouchForwarder(): TouchForwarder? = live?.touchForwarder()

    /** The Wi-Fi transition already owns recovery; losing Bluetooth must not abort it. */
    val wifiHandoffInProgress: Boolean get() = live?.wifiHandoffInProgress == true

    private val appContext = context.applicationContext
    private val preferences = CarPlayWirelessPreferences(appContext)
    /** Match the audio advertised by this session even if Settings changes mid-projection. */
    val mainBufferedAudio: Boolean = preferences.mainBufferedAudio
    val bluetoothAudio: Boolean = preferences.bluetoothAudio && !mainBufferedAudio
    val selectedPhoneAddress: String? get() = iphoneAddress ?: requestedBluetoothAddress?.takeIf { it.isNotBlank() }
        ?: preferences.bluetoothAddress.takeIf { it.isNotBlank() }
    private val store = LockdownPairRecordStore(
        File(appContext.noBackupFilesDir, LockdownPairRecordStore.DIRECTORY),
    )
    private val airPlayStore = AirPlayIdentityStore(
        File(appContext.noBackupFilesDir, AirPlayIdentityStore.DIRECTORY),
    )

    /** O sem fio não usa VPN: o receptor escuta direto na interface do grupo. */
    override fun hasVpnConsent(): Boolean = true

    override fun isAndroidAutoActive(): Boolean = androidAutoActive()

    override fun bringUp(
        isCancelled: () -> Boolean,
        onStage: (Stage, String?) -> Unit,
    ): CarPlayWiredStack.Session {
        val opened = ArrayDeque<AutoCloseable>()
        try {
            val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
                ?: throw CarPlayUsbException.DeviceUnavailable("sem Bluetooth na central")
            if (!adapter.isEnabled) throw CarPlayUsbException.DeviceUnavailable("Bluetooth desligado")
            val device = selectIphone(adapter)
            iphoneAddress = device.address
            connectionTrace.stage("phone_selection", "selected", "protocol=carplay bond=reused")
            opened.addLast(prepareAudioRoute())

            onStatus("CarPlay sem fio: preparando a rede Wi-Fi…")
            val hotspot = preferences.manager(appContext, onDiagnostic)
            opened.addLast(hotspot)
            val info = hotspot.start(if (preferences.manualHotspot) MANUAL_HOTSPOT_READY_MS else HOTSPOT_READY_MS)
            connectionTrace.stage("wifi_direct", "ready", "backend=${info.backend.label} band=${info.bandLabel} channel=${info.channel}" +
                (info.channelSource?.let { " channelSource=\"$it\"" } ?: ""))
            networkNote = info.channelSource?.let { "hotspot ${info.bandLabel.replace('.', ',')}, canal ${info.channel} ($it)" }
            // Com o Wi-Fi da central ligado, ela segue buscando redes a cada 10 s e a música
            // engasga (DiPlay #570; teste40 só teve 0 buscas desligado).
            if (info.backend == WirelessHotspotBackend.LOCAL_ONLY_HOTSPOT && centralWifiEnabled()) {
                onDiagnostic("carplay wireless: hotspot local com o Wi-Fi da central ligado; as buscas de rede continuam")
                networkNote = (networkNote?.let { "$it · " } ?: "") + "desligue o Wi-Fi da central para não engasgar"
            }
            networkNote?.let { onStatus("CarPlay sem fio: $it") }
            opened.addLast(WirelessScanLog(appContext, onDiagnostic))
            checkNotCancelled(isCancelled)
            val host = info.hostAddress
                ?: throw CarPlayUsbException.Protocol("grupo Wi-Fi sem endereço")
            if (host is Inet6Address && (!host.isLinkLocalAddress || host.scopeId == 0)) {
                throw CarPlayUsbException.Protocol("endereço IPv6 do grupo sem escopo")
            }
            onDiagnostic(
                "carplay wireless rede backend=${info.backend.label} iface=${info.interfaceName} " +
                    "host=${host.hostAddress} band=${info.bandLabel} channel=${info.channel}",
            )
            onStage(Stage.ENUMERATED, "wifi-p2p ch=${info.channel}")
            onStage(Stage.NCM_LINK_UP, "iface=${info.interfaceName ?: "?"}")

            // Network first, as in DiPlay. The supervisor then attaches AirPlay/Bonjour
            // before runControl opens RFCOMM and negotiates iAP2.
            return WirelessSession(hotspot, info, device, opened, isCancelled).also { live = it }
        } catch (error: Throwable) {
            connectionTrace.stage("bootstrap", "failed", com.leaplink.app.diagnostics.WirelessConnectionTrace.failure(error))
            closeAll(opened)
            throw error
        }
    }

    /**
     * O iPhone pareado por Bluetooth com a central. Um só pareado: é ele. Vários: o
     * que estiver conectado agora. Como o `selectWirelessBluetoothDevice` do DiPlay,
     * sem a escolha manual (ainda não há tela para isso).
     */
    @SuppressLint("MissingPermission")
    private fun selectIphone(adapter: BluetoothAdapter): BluetoothDevice {
        val bonded = try {
            adapter.bondedDevices.orEmpty()
        } catch (error: SecurityException) {
            throw CarPlayUsbException.PermissionDenied("sem permissão de Bluetooth")
        }
        val uuid = UUID.fromString(IAP2_IPHONE_UUID)
        val requested = requestedBluetoothAddress ?: preferences.bluetoothAddress
        if (requested.isNotEmpty()) {
            return bonded.firstOrNull { it.address.equals(requested, ignoreCase = true) }
                ?: throw CarPlayUsbException.DeviceUnavailable("o iPhone escolhido precisa estar pareado por Bluetooth")
        }
        // O último iPhone que projetou ganha, se estiver conectado ou se nenhum estiver.
        val connectedAddresses = com.leaplink.app.transport.bluetooth.PhoneBluetoothConnections.connectedAddresses(appContext, adapter)
        val last = com.leaplink.app.session.AutoConnect.lastIphoneAddress(appContext)
        bonded.firstOrNull { last.isNotEmpty() && it.address.equals(last, ignoreCase = true) }?.let { lastDevice ->
            val connected = bonded.filter { it.address in connectedAddresses }
            if (connected.isEmpty() || lastDevice in connected) return lastDevice
        }
        val selected = selectCarPlayBluetoothDevice(bonded.map { device ->
            CarPlayBluetoothCandidate(device.address, safeName(device), device.address in connectedAddresses,
                runCatching { device.uuids?.any { it.uuid == uuid } == true }.getOrDefault(false))
        })
        return bonded.firstOrNull { it.address == selected }
            ?: throw CarPlayUsbException.DeviceUnavailable(
                if (bonded.isEmpty()) "pareie o iPhone nas configurações de Bluetooth"
                else "mais de um aparelho pareado; conecte apenas o iPhone desejado pelo Bluetooth")
    }

    @SuppressLint("MissingPermission")
    private fun safeName(device: BluetoothDevice): String = runCatching { device.name }.getOrNull().orEmpty()

    /** `BluetoothDevice.isConnected` é escondido; a reflexão é o que o DiPlay também usa. */
    private fun isConnected(device: BluetoothDevice): Boolean = runCatching {
        device.javaClass.getMethod("isConnected").invoke(device) as? Boolean
    }.getOrNull() == true

    /** `connect()` do RFCOMM não tem prazo: roda numa thread e é cortado no [RFCOMM_CONNECT_TIMEOUT_MS]. */
    @SuppressLint("MissingPermission")
    private fun connectRfcomm(socket: BluetoothSocket, address: String) {
        val failure = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        Thread({
            try {
                socket.connect()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                done.countDown()
            }
        }, "leaplink-rfcomm-connect").apply { isDaemon = true; start() }
        val completed = try {
            done.await(RFCOMM_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { socket.close() }
            throw CarPlaySessionCancelledException()
        }
        if (!completed) {
            runCatching { socket.close() }
            throw CarPlayUsbException.TimedOut("RFCOMM sem resposta do iPhone em ${RFCOMM_CONNECT_TIMEOUT_MS} ms ($address)")
        }
        failure.get()?.let { throw CarPlayUsbException.DeviceUnavailable("RFCOMM falhou: ${it.javaClass.simpleName}") }
    }

    private fun checkNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CarPlaySessionCancelledException()
    }

    /**
     * Uma sessão sem fio montada: o grupo Wi-Fi e o iAP2 do Bluetooth de pé.
     *
     * O [runControl] bloqueia a sessão inteira, como no cabo. A diferença é que o
     * controle troca de link no meio: o laço do Bluetooth termina quando o RFCOMM
     * fecha, e a sessão segue enquanto o túnel iAP dentro do AirPlay estiver vivo.
     */
    private inner class WirelessSession(
        private val hotspot: WirelessHotspotManager,
        private val info: WirelessHotspotInfo,
        private val device: BluetoothDevice,
        private val opened: ArrayDeque<AutoCloseable>,
        private val isCancelled: () -> Boolean,
    ) : CarPlayWiredStack.Session {

        private val lifecycle = Any()
        @Volatile private var closed = false // Writes under lifecycle; receiver/watchdog threads also read it.
        private val failure = AtomicReference<Throwable?>()
        private val ended = CountDownLatch(1)
        @Volatile private var iap2: Iap2Session? = null

        private val ownership = CarPlayMediaOwnership()
        @Volatile private var sink: CarPlayMediaSink? = null
        @Volatile private var touch: CarPlayTouchForwarder? = null
        @Volatile private var server: AirPlayControlServer? = null
        @Volatile private var bonjour: CarPlayBonjour? = null
        @Volatile private var onMedia: (CarPlayMediaProgress) -> Unit = {}
        @Volatile private var onStage: (Stage, String?) -> Unit = { _, _ -> }

        private val mediaWatchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "leaplink-carplay-wireless-watchdog").apply { isDaemon = true }
        }
        private val tunnelExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "leaplink-carplay-iap-tunnel").apply { isDaemon = true }
        }
        @Volatile private var mediaLossCheck: java.util.concurrent.ScheduledFuture<*>? = null
        @Volatile private var airPlayOpenCheck: java.util.concurrent.ScheduledFuture<*>? = null
        @Volatile private var airPlayOpened = false
        @Volatile private var mediaNegotiated = false
        @Volatile private var bootstrapCheck: java.util.concurrent.ScheduledFuture<*>? = null
        @Volatile private var handoffCheck: java.util.concurrent.ScheduledFuture<*>? = null
        @Volatile private var videoRenderedFor: AirPlayMediaSession? = null
        private val mediaLiveness = WirelessMediaLiveness()
        @Volatile private var mediaProgressCheck: java.util.concurrent.ScheduledFuture<*>? = null
        @Volatile private var airPlayTcpAccepted = false
        @Volatile private var firstFrameCheck: java.util.concurrent.ScheduledFuture<*>? = null
        /** Ver [CarPlayFirstFrameWatch]; existe entre a mídia negociada e o primeiro quadro. */
        @Volatile private var firstFrameWatch: CarPlayFirstFrameWatch? = null
        private val recoveryProbePending = AtomicBoolean(false)
        private val recoveryExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "leaplink-carplay-media-recovery").apply { isDaemon = true }
        }

        /** O iAP2 do fluxo 130 autenticou: a partir daqui o Bluetooth é dispensável. */
        private val tunnelReady = AtomicBoolean(false)
        private val handoffRequested = AtomicBoolean(false)
        private val bluetoothReleased = AtomicBoolean(false)
        @Volatile private var tunnelSession: Iap2Session? = null

        val wifiHandoffInProgress: Boolean
            get() = !closed && WirelessBootstrapPolicy.handoffInProgress(
                handoffRequested.get(), tunnelSession != null, ownership.current != null)

        private val identity = airPlayStore.loadOrCreate()
        private val pairings = airPlayStore.pairingStore()
        private val bluetoothMac = CarPlayAccessory.localBluetoothAddress(appContext)

        /**
         * O `deviceID` do receptor. O DiPlay usa o MAC da interface do grupo (é o que o
         * iPhone vê na rede); sem ele, o derivado da identidade, como no cabo.
         */
        private val deviceIdentifier: String = info.bssid
            ?.takeIf(CarPlayAccessory::isRealMac)
            ?.uppercase()
            ?: CarPlayAccessory.deviceIdFor(identity)

        private val identification: Iap2IdentificationConfig =
            CarPlayAccessory.identification(store.accessorySerial())
        private val wirelessIdentification = Iap2WirelessIdentification(
            bluetoothMac = (bluetoothMac ?: deviceIdentifier).uppercase(),
            ssid = info.ssid,
        )

        @Volatile private var endpoint: Iap2WirelessCarPlayEndpoint? = null
        /**
         * Canal por tentativas no mesmo hotspot quando o canal real não é legível (28/10/2026):
         * 0 primeiro, depois 1/6/11 ([com.leaplink.app.transport.usb.carplay.iap2.Iap2WifiChannelPlan]).
         */
        @Volatile private var channelPlan: com.leaplink.app.transport.usb.carplay.iap2.Iap2WifiChannelPlan? = null
        @Volatile private var nightMode: Boolean? = null

        override fun touchForwarder(): TouchForwarder? = touch

        override fun setNightMode(night: Boolean) {
            nightMode = night
            ownership.current?.setNightMode(night)
        }

        override fun updateViewArea(index: Int, count: Int) {
            ownership.current?.sendCommand(
                com.leaplink.app.transport.usb.carplay.airplay.AirPlayInfoPlist.viewAreaCommand(index, count))
        }

        override fun sendMediaKey(index: Int) {
            val current = ownership.current
            if (index in setOf(CarPlayKeys.NEXT, CarPlayKeys.PREVIOUS)) {
                onDiagnostic("carplay wireless track command index=$index mediaOwnerPresent=${current != null} " +
                    "atNs=${System.nanoTime()}")
            }
            current?.sendMedia(index)
        }

        override fun invokeSiri() {
            ownership.current?.invokeSiri()
        }

        private fun fail(cause: Throwable) {
            synchronized(lifecycle) { if (closed) return }
            if (!failure.compareAndSet(null, cause)) return
            OalLog.w(TAG, "carplay wireless session lost failureClass=${cause.javaClass.simpleName}")
            // Wake the supervisor before native teardown can wait on another thread.
            ended.countDown()
            Thread({
                runCatching { iap2?.close() }
                runCatching { tunnelSession?.close() }
            }, "leaplink-carplay-control-retire").apply { isDaemon = true; start() }
        }

        private fun armMediaProgressCheck() = synchronized(lifecycle) {
            if (closed || mediaProgressCheck != null) return@synchronized
            var lastState = WirelessMediaLiveness.State.PROJECTING
            var probeSent = false
            mediaProgressCheck = mediaWatchdog.scheduleWithFixedDelay({
                if (closed || failure.get() != null) return@scheduleWithFixedDelay
                val silentMs = mediaLiveness.silenceMs()
                // A static menu may be quiet. Probe it without letting an event write
                // block the 1.5/4.5-second deadlines on this watchdog thread.
                if (silentMs < 1000) probeSent = false
                if (silentMs >= 1000 && !probeSent && recoveryProbePending.compareAndSet(false, true)) {
                    probeSent = true
                    val target = ownership.current
                    runCatching { recoveryExecutor.execute {
                        try {
                            if (!closed && failure.get() == null && ownership.current === target)
                                target?.requestKeyFrame()
                        } finally { recoveryProbePending.set(false) }
                    } }.onFailure { recoveryProbePending.set(false) }
                }
                val next = mediaLiveness.poll()
                if (next != lastState) {
                    lastState = next
                    onDiagnostic("carplay wireless media progress=$next silenceMs=$silentMs")
                    when (next) {
                        WirelessMediaLiveness.State.RECONNECTING -> {
                            onMedia(CarPlayMediaProgress.RECONNECTING)
                            onStatus("Tentando reconectar…")
                            connectionTrace.stage("media_recovery", "waiting", "silenceMs=$silentMs")
                        }
                        WirelessMediaLiveness.State.PROJECTING -> {
                            onMedia(CarPlayMediaProgress.PROJECTING)
                            connectionTrace.stage("media_recovery", "recovered")
                        }
                        WirelessMediaLiveness.State.EXPIRED -> fail(CarPlayTransportLostException(
                            "sem áudio ou vídeo autenticado por ${WirelessMediaLiveness.DISCONNECT_AFTER_MS} ms"))
                        WirelessMediaLiveness.State.STARTING -> Unit
                    }
                }
            }, WirelessMediaLiveness.POLL_MS, WirelessMediaLiveness.POLL_MS, TimeUnit.MILLISECONDS)
        }

        private val mediaEvents = object : CarPlayMediaEvents {
            override fun onMediaOwnershipAcquired(session: AirPlayMediaSession) {
                if (!closed && session.isOwner) onAudioRouteEvent(WirelessAudioRouteEvent.MEDIA_SESSION_STARTED)
            }

            override fun onEventChannelReady(session: AirPlayMediaSession) {
                recoveryExecutor.execute {
                    if (closed || failure.get() != null || !session.isOwner) return@execute
                    val sent = session.requestWirelessAudioRoute()
                    onDiagnostic("wcp audio changeModes requested=${if (bluetoothAudio) "native_bt" else "airplay"} " +
                        "sent=$sent confirmed=false")
                    connectionTrace.stage("audio_route", if (sent) "requested" else "request_failed",
                        "route=${if (bluetoothAudio) "native_bt" else "airplay"}")
                }
            }

            override fun onAudioStreamOpened(session: AirPlayMediaSession,
                id: com.leaplink.app.transport.usb.carplay.airplay.AudioStreamId) {
                if (!closed && session.isOwner) onAudioRouteEvent(WirelessAudioRouteEvent.SETUP_OPENED)
            }

            override fun onAudioFirstPacket(session: AirPlayMediaSession,
                id: com.leaplink.app.transport.usb.carplay.airplay.AudioStreamId) {
                if (!closed && session.isOwner) onAudioRouteEvent(WirelessAudioRouteEvent.FIRST_PACKET)
            }

            override fun onMediaPacket(session: AirPlayMediaSession, arrivalNanos: Long) {
                if (!closed && failure.get() == null && session.isOwner) {
                    mediaLiveness.receivedMedia(arrivalNanos)
                    firstFrameWatch?.onMedia(android.os.SystemClock.elapsedRealtime())
                }
            }
            override fun onBufferedAudioProgress(session: AirPlayMediaSession, playbackNanos: Long) {
                if (!closed && failure.get() == null && session.isOwner)
                    mediaLiveness.bufferedPlayback(playbackNanos)
            }
            override fun onRecord(session: AirPlayMediaSession) {
                if (!closed && session.isOwner) {
                    if (!bluetoothAudio) mediaWatchdog.schedule({
                        if (!closed && session.isOwner && !session.hasReceivedAudio)
                            onAudioRouteEvent(WirelessAudioRouteEvent.WAITING_FOR_AUDIO)
                    }, 15, TimeUnit.SECONDS)
                    mediaNegotiated = true
                    bootstrapCheck?.cancel(false)
                    if (!mediaLiveness.isArmed()) onMedia(CarPlayMediaProgress.MEDIA_NEGOTIATED)
                    synchronized(lifecycle) {
                        if (!closed && !mediaLiveness.isArmed() && firstFrameCheck == null) {
                            val watch = CarPlayFirstFrameWatch(MEDIA_SETUP_TIMEOUT_MS, android.os.SystemClock.elapsedRealtime())
                            firstFrameWatch = watch
                            var wasVisible = com.leaplink.app.session.LeapLinkScreenVisibility.visible
                            firstFrameCheck = mediaWatchdog.scheduleAtFixedRate({
                                if (mediaLiveness.isArmed()) {
                                    firstFrameCheck?.cancel(false)
                                    return@scheduleAtFixedRate
                                }
                                val visible = com.leaplink.app.session.LeapLinkScreenVisibility.visible
                                if (visible != wasVisible) {
                                    wasVisible = visible
                                    onDiagnostic(if (visible) "carplay espera do primeiro quadro: tela à vista, prazo correndo " +
                                        "(${watch.visibleWaitedMs / 1000} s já esperados)"
                                    else "carplay espera do primeiro quadro: LeapLink em segundo plano, prazo parado enquanto a mídia chegar")
                                }
                                when (watch.tick(android.os.SystemClock.elapsedRealtime(), visible)) {
                                    CarPlayFirstFrameWatch.Verdict.NO_FRAME_ON_SCREEN -> fail(CarPlayMediaLostException(
                                        "AirPlay negociado, mas sem primeiro quadro em ${MEDIA_SETUP_TIMEOUT_MS / 1000} s com a tela à vista"))
                                    CarPlayFirstFrameWatch.Verdict.NO_MEDIA -> fail(CarPlayMediaLostException(
                                        "AirPlay negociado, mas sem mídia nenhuma por ${MEDIA_SETUP_TIMEOUT_MS / 1000} s"))
                                    CarPlayFirstFrameWatch.Verdict.WAITING -> Unit
                                }
                            }, FIRST_FRAME_TICK_MS, FIRST_FRAME_TICK_MS, TimeUnit.MILLISECONDS)
                        }
                    }
                }
            }

            override fun onPhoneCommand(session: AirPlayMediaSession, type: String, params: Map<String, Any?>) {
                onDiagnostic("carplay phone command type=$type")
                if (!session.isOwner) return
                if (CarPlayHostUi.onPhoneCommand(type)) {
                    onDiagnostic("carplay requestUI: abrindo as configurações do LeapLink")
                    return
                }
                if (type.equals("disableBluetooth", ignoreCase = true) ||
                    type.equals("disable-bluetooth", ignoreCase = true)
                ) {
                    if (handoffRequested.compareAndSet(false, true)) {
                        armHandoffCheck()
                        onDiagnostic("carplay wireless: iPhone pediu para soltar o Bluetooth")
                    }
                    maybeReleaseBluetooth()
                }
            }

            override fun onClosed(session: AirPlayMediaSession, cause: Throwable?, wasOwner: Boolean) {
                if (!wasOwner || closed) return
                if (mediaLiveness.isArmed()) {
                    mediaLiveness.transportClosed()
                    onMedia(CarPlayMediaProgress.RECONNECTING)
                    onDiagnostic("carplay media owner closed; active media deadline retained")
                    return
                }
                onMedia(CarPlayMediaProgress.CONTROL_ONLY)
                synchronized(lifecycle) { if (closed) return }
                onDiagnostic("carplay media owner closed cause=${cause?.javaClass?.simpleName ?: "orderly"}")
                mediaLossCheck?.cancel(false)
                mediaLossCheck = runCatching {
                    mediaWatchdog.schedule({
                        if (ownership.current == null) {
                            fail(cause ?: CarPlayMediaLostException("o iPhone não reabriu a mídia"))
                        }
                    }, MEDIA_REOPEN_GRACE_MS, TimeUnit.MILLISECONDS)
                }.getOrNull()
            }
        }

        /** O túnel autenticou e o iPhone pediu: o RFCOMM sai, a sessão segue pelo Wi-Fi. */
        private fun maybeReleaseBluetooth() {
            if (!handoffRequested.get() || !tunnelReady.get()) return
            val bootstrap = iap2 ?: return // Bonjour may reconnect a known phone before RFCOMM opens.
            if (!bluetoothReleased.compareAndSet(false, true)) return
            onDiagnostic("carplay wireless: túnel pronto; fechando o Bluetooth")
            runCatching { bootstrap.close() }
            // Áudio pelo CarPlay: o iPhone também precisa sair do A2DP e do viva-voz do
            // carro, senão a música e as chamadas ficam no Bluetooth e o fluxo de áudio
            // não abre (C10, 15/10). Com o áudio pelo Bluetooth, o carro fica com ele.
            if (!bluetoothAudio) synchronized(lifecycle) {
                if (!closed && carBluetooth == null) {
                    carBluetooth = CarPlayCarBluetooth.hold(appContext, "carplay sem fio com áudio pelo CarPlay",
                        phoneMac = selectedPhoneAddress, phoneName = null, log = onDiagnostic)
                }
            }
        }

        /** O iPhone fora do Bluetooth do carro; só com o áudio pelo CarPlay. */
        @Volatile private var carBluetooth: CarPlayCarBluetooth? = null

        override fun attachAirPlay(linkLocal: String): Int {
            val host = info.hostAddress ?: throw CarPlayUsbException.Protocol("grupo Wi-Fi sem endereço")
            val config = CarPlayAccessory.airPlayConfig(
                displayWidthPixels,
                displayHeightPixels,
                panelDpi,
                deviceId = deviceIdentifier,
                bluetoothAddress = bluetoothMac,
                audioCapabilities = CarPlayAudioCapabilities.read(appContext),
                disableAudioOutput = bluetoothAudio,
                mainBufferedAudio = mainBufferedAudio,
                hevc = CarPlayAccessory.sessionHevc(appContext, onDiagnostic),
                clusterMap = com.leaplink.app.cluster.panel.PanelMapPreferences.request(appContext),
                icons = CarPlayOemIcon.icons(appContext),
                navigationOpusHigh = com.leaplink.app.transport.usb.carplay.wireless.CarPlayWirelessPreferences(appContext).navigationOpusHigh,
            )
            onDiagnostic("carplay navigation opus24/48=${config.navigationOpusHigh}")
            onDiagnostic("carplay cluster probe declared=${config.cluster != null} mapaNoPainel=${config.clusterRender}")
            onDiagnostic("carplay wireless audioViaBluetooth=${config.disableAudioOutput} mainBuffered=${config.mainBufferedAudio}")
            onDiagnostic("carplay audio capabilities microphone=${config.microphone} opusOutput=${config.opusOutputSupported} opusInput=${config.microphoneOpus}")
            val mediaSink = sinkFactory(
                { ownership.current?.requestKeyFrame() ?: false },
                rendered@ {
                    if (closed || failure.get() != null) return@rendered
                    val current = ownership.current ?: return@rendered
                    if (!current.isOwner) return@rendered
                    videoRenderedFor = current
                    val initial = !mediaLiveness.isArmed()
                    mediaLiveness.firstFrameRendered()
                    firstFrameCheck?.cancel(false)
                    armMediaProgressCheck()
                    if (initial) onMedia(CarPlayMediaProgress.PROJECTING)
                    onStage(Stage.VIDEO_FIRST_FRAME, null)
                    if (initial) {
                        hotspot.onCarPlayConfirmed()
                        connectionTrace.stage("projection", "first_frame_rendered")
                    }
                },
                { error -> fail(CarPlayMediaLostException("decoder de mídia falhou: ${error.javaClass.simpleName}")) },
            )
            val forwarder = CarPlayTouchForwarder(
                sendTouch = { contacts -> ownership.current?.sendTouch(contacts) ?: false },
                contentRect = touchRect,
                onTouchSent = { start, end -> (mediaSink as? CarPlayMediaBridge)?.onTouchSent(start, end) },
            )
            synchronized(lifecycle) {
                if (closed || isCancelled()) {
                    (mediaSink as? java.io.Closeable)?.let { runCatching { it.close() } }
                    forwarder.close()
                    throw CarPlaySessionCancelledException()
                }
                sink = mediaSink
                touch = forwarder
            }
            val listener = AirPlayControlServer(
                address = host,
                config = config,
                identity = identity,
                pairings = pairings,
                mfi = VmfiInstaller.provider(appContext).identity(),
                onDiagnostic = onDiagnostic,
                onPaired = {
                    connectionTrace.stage("airplay_pairing", "confirmed")
                    airPlayOpened = true
                    airPlayOpenCheck?.cancel(false)
                    onDiagnostic("airplay paired")
                    onStage(Stage.AIRPLAY_PAIRED, null)
                    if (!mediaLiveness.isArmed()) onMedia(CarPlayMediaProgress.AIRPLAY_PAIRED)
                },
                onAuthSetupSent = {
                    onDiagnostic("airplay auth-setup sent")
                    onStage(Stage.AUTH_SETUP_SENT, null)
                },
                onError = { error -> fail(CarPlayTransportLostException("listener AirPlay falhou", error)) },
                mediaFactory = { shared, peer ->
                    mediaLossCheck?.cancel(false)
                    AirPlayMediaSession(
                        config, shared, peer, mediaSink, onDiagnostic, mediaEvents, ownership,
                        iapTunnelHandler = ::startTunnelControl,
                        wirelessMedia = true,
                    ).also { media -> nightMode?.let(media::setNightMode) }
                },
                additionalAddresses = info.hostAddresses.filter { it != host },
                onAccepted = {
                    airPlayTcpAccepted = true
                    airPlayOpenCheck?.cancel(false)
                    connectionTrace.stage("airplay_tcp", "accepted")
                },
            )
            own(listener) // Covers failure while constructing/starting Bonjour.
            val advertised = config.copy(port = listener.boundPort)
            val discovery = CarPlayBonjour(
                context = appContext,
                config = advertised,
                identity = identity,
                advertisedHost = host.hostAddress,
                useInterfaceMdns = true,
                onEvent = { event -> onDiagnostic("carplay wireless bonjour: ${event.diagnosticSummary()}") },
                additionalAddresses = info.hostAddresses.filter { it != host },
            )
            synchronized(lifecycle) {
                if (closed) {
                    runCatching { listener.close() }
                    throw CarPlaySessionCancelledException()
                }
                server = listener
                bonjour = discovery
            }
            try {
                discovery.start()
            } catch (error: Exception) {
                throw CarPlayTransportLostException("Bonjour sem fio não iniciou (${error.javaClass.simpleName})", error)
            }
            onDiagnostic("carplay wireless AirPlay escutando ${host.hostAddress}:${listener.boundPort}")
            channelPlan = if (info.backend == WirelessHotspotBackend.LOCAL_ONLY_HOTSPOT &&
                info.channelSource?.contains("sem verificação") == true && info.channel in 1..14
            ) {
                com.leaplink.app.transport.usb.carplay.iap2.Iap2WifiChannelPlan(
                    com.leaplink.app.transport.usb.carplay.iap2.Iap2WifiChannelPlan.guessesStartingAt(info.channel),
                )
            } else null
            endpoint = Iap2WirelessCarPlayEndpoint(
                ssid = info.ssid,
                passphrase = info.passphrase,
                channel = info.channel,
                security = info.security,
                ipAddresses = (listOf(host) + info.hostAddresses).distinct().mapNotNull {
                    it.hostAddress?.substringBefore('%')
                },
                airPlayPort = listener.boundPort,
                deviceIdentifier = deviceIdentifier,
                publicKey = identity.publicKeyHex,
                sourceVersion = CarPlayAccessory.SOURCE_VERSION,
                accessPointBssid = info.accessPointBssid,
            )
            return listener.boundPort
        }

        /**
         * O iAP2 que chega pelo fluxo 130: segunda rodada do controle sem fio, agora
         * com o papel de túnel de longa duração. Roda no [tunnelExecutor].
         */
        private fun startTunnelControl(stream: BlockingDuplexByteStream): Boolean {
            val target = endpoint ?: return false
            synchronized(lifecycle) { if (closed) return false }
            onDiagnostic("carplay wireless: túnel iAP (130) aceito")
            val channel = try {
                Iap2Session.openTunnel(stream, traceContext = "wireless-tunnel", onTrace = onDiagnostic,
                    onArtwork = CarPlayNowPlaying.artworkSink(onDiagnostic))
            } catch (error: Throwable) {
                onDiagnostic("carplay wireless: túnel iAP não abriu failureClass=${error.javaClass.simpleName}")
                return false
            }
            val previous = synchronized(lifecycle) {
                if (closed || isCancelled()) { channel.close(); return false }
                tunnelSession.also { tunnelSession = channel; tunnelReady.set(false) }
            }
            runCatching { previous?.close() }
            fun current() = synchronized(lifecycle) { !closed && tunnelSession === channel }
            return runCatching {
                tunnelExecutor.execute {
                    try {
                        val result = Iap2WirelessControlClient(
                            session = channel,
                            mfi = Iap2MfiAuthenticationClient(VmfiInstaller.provider(appContext).identity()),
                        ).run(
                            identification = identification.forWirelessLink(
                                Iap2WirelessLinkRole.RUNTIME_TUNNEL,
                                wirelessIdentification,
                            ),
                            endpoint = target,
                            timeoutMillis = Iap2WirelessControlClient.NO_TIMEOUT_MILLIS,
                            onReady = ready@ {
                                if (!current()) return@ready
                                tunnelReady.set(true)
                                handoffCheck?.cancel(false)
                                            onDiagnostic("carplay wireless: iAP2 do túnel pronto")
                                maybeReleaseBluetooth()
                            },
                            onProgress = { onDiagnostic("iap tunnel $it") },
                            onMediaTrackChanged = {
                                synchronized(lifecycle) {
                                    if (current()) {
                                        onDiagnostic("carplay nowplaying identity update source=iap_tunnel " +
                                            "atNs=${System.nanoTime()}")
                                        sink?.onMediaTrackChanged()
                                    }
                                }
                            },
                        )
                        onDiagnostic("carplay wireless: túnel iAP terminou terminal=${result.terminal}")
                        if (current() && result.terminal == Iap2WirelessControlTerminal.CHANNEL_CLOSED) {
                            fail(CarPlayTransportLostException("túnel iAP sem fio fechou"))
                        }
                    } catch (error: Throwable) {
                        if (current()) fail(CarPlayTransportLostException("controle do túnel iAP falhou", error))
                    } finally {
                        synchronized(lifecycle) {
                            if (tunnelSession === channel) { tunnelSession = null; tunnelReady.set(false) }
                        }
                        runCatching { channel.close() }
                    }
                }
                true
            }.getOrElse {
                runCatching { channel.close() }
                false
            }
        }

        override fun runControl(
            linkLocal: String,
            airPlayPort: Int,
            onStage: (Stage, String?) -> Unit,
            onMedia: (CarPlayMediaProgress) -> Unit,
        ) {
            this.onStage = onStage
            this.onMedia = onMedia
            failure.get()?.let { throw it }
            // A known phone can use Bonjour before RFCOMM. Replay progress that
            // occurred while the supervisor was attaching its listener.
            if (airPlayOpened) onMedia(CarPlayMediaProgress.AIRPLAY_PAIRED)
            if (mediaNegotiated) onMedia(CarPlayMediaProgress.MEDIA_NEGOTIATED)
            ownership.current?.let { current ->
                if (videoRenderedFor === current) {
                    onMedia(CarPlayMediaProgress.PROJECTING)
                    onStage(Stage.VIDEO_FIRST_FRAME, "wifi-early")
                }
            }
            checkNotCancelled(isCancelled)
            hotspot.validateReady()
            check(endpoint != null && server != null && bonjour != null) { "AirPlay/Bonjour must precede RFCOMM" }
            connectionTrace.stage("airplay_bonjour", "ready", "order=before_rfcomm")
            onStatus("CarPlay sem fio: conectando Bluetooth após preparar a rede…" + (networkNote?.let { " · $it" } ?: ""))
            val socket = device.createRfcommSocketToServiceRecord(UUID.fromString(IAP2_IPHONE_UUID))
            own(AutoCloseable { socket.close() })
            val connectStarted = System.nanoTime()
            connectRfcomm(socket, device.address)
            val connectMillis = (System.nanoTime() - connectStarted) / 1_000_000
            checkNotCancelled(isCancelled)
            val stream = BluetoothRfcommDuplexStream(socket, onDiagnostic)
            own(stream)
            val bluetooth = Iap2Session.openWireless(stream, traceContext = "wireless-rfcomm", onTrace = onDiagnostic,
                onArtwork = CarPlayNowPlaying.artworkSink(onDiagnostic))
            own(bluetooth)
            if (!bluetooth.awaitReady(RFCOMM_CONNECT_TIMEOUT_MS)) {
                if (com.leaplink.app.transport.usb.carplay.wireless.BluetoothLinkCheck.looksUnreal(connectMillis, stream.bytesReceived)) {
                    val probeStarted = System.nanoTime()
                    val probe = runCatching { device.createRfcommSocketToServiceRecord(UUID.randomUUID()).use {
                        connectRfcomm(it, device.address)
                    } }
                    val probeMillis = (System.nanoTime() - probeStarted) / 1_000_000
                    val unreal = com.leaplink.app.transport.usb.carplay.wireless.BluetoothLinkCheck.controlProvesUnreal(probe.isSuccess, probeMillis)
                    connectionTrace.stage("bluetooth_link_check", if (unreal) "unusable" else "inconclusive",
                        "connectMs=$connectMillis receivedBytes=${stream.bytesReceived} controlConnected=${probe.isSuccess} controlMs=$probeMillis")
                    if (unreal) throw CarPlayUsbException.DeviceUnavailable(
                        "O Bluetooth exposto pelo Android não alcança o telefone. Use o cabo ou o Bluetooth acessível ao LeapLink.")
                }
                throw CarPlayUsbException.Protocol("iPhone não respondeu à negociação iAP2 Bluetooth")
            }
            if (bluetooth.isClosed) throw CarPlayTransportLostException("Bluetooth fechou durante a negociação iAP2")
            checkNotCancelled(isCancelled)
            connectionTrace.stage("bluetooth_response", "validated", "protocol=iap2")
            onDiagnostic("carplay wireless Bluetooth/iAP2 ready after network and Bonjour")
            onStatus("CarPlay sem fio: enviando a rede ao iPhone pelo Bluetooth…" + (networkNote?.let { " · $it" } ?: ""))
            synchronized(lifecycle) {
                if (closed) throw CarPlaySessionCancelledException()
                iap2 = bluetooth
            }
            maybeReleaseBluetooth()
            onDiagnostic("carplay wireless RFCOMM ready; network and Bonjour preceded Bluetooth")
            onStage(Stage.LOCKDOWN_PAIRED, "rfcomm")
            val target = endpoint ?: throw CarPlayUsbException.Protocol("receptor AirPlay sem fio não subiu")
            val client = Iap2WirelessControlClient(
                session = bluetooth,
                mfi = Iap2MfiAuthenticationClient(VmfiInstaller.provider(appContext).identity()),
            )
            val result = try {
                client.run(
                    identification = identification.forWirelessLink(
                        Iap2WirelessLinkRole.BLUETOOTH_BOOTSTRAP,
                        wirelessIdentification,
                    ),
                    endpoint = target,
                    timeoutMillis = BOOTSTRAP_TIMEOUT_MS,
                    channelPlan = channelPlan,
                    iphoneOnNetwork = { airPlayOpened || mediaNegotiated || bonjour?.iphoneSeen() == true },
                    onChannelSettled = { channel ->
                        // O túnel (fluxo 130) repete 0x5703/0x4301: com o canal que funcionou.
                        endpoint = endpoint?.withChannel(channel)
                        hotspot.onChannelWorked(channel)
                    },
                    beforeStartSession = { checkNotCancelled(isCancelled); if (bluetooth.isClosed) throw CarPlayTransportLostException("Bluetooth fechado"); hotspot.validateReady() },
                    // O laço do Bluetooth só passa do prazo se a sessão já projetou.
                    keepAliveAfterDeadline = {
                        val current = ownership.current
                        current != null && videoRenderedFor === current && failure.get() == null
                    },
                    onStartSessionSent = {
                        onStage(Stage.CARPLAY_START_SENT, "port=$airPlayPort wireless")
                        armAirPlayOpenCheck()
                    },
                    onMediaTrackChanged = {
                        synchronized(lifecycle) {
                            if (!closed && !bluetoothReleased.get() && !tunnelReady.get()) {
                                onDiagnostic("carplay nowplaying identity update source=iap_bluetooth " +
                                    "atNs=${System.nanoTime()}")
                                sink?.onMediaTrackChanged()
                            }
                        }
                    },
                    onProgress = { message ->
                        onDiagnostic(message)
                        when (message) {
                            "iap2 identification accepted" -> onStage(Stage.IAP2_IDENTIFIED, "rfcomm")
                            "iap2 authentication accepted" -> {
                                onStage(Stage.IAP2_AUTH_ACCEPTED, "rfcomm")
                                // Com o plano de canais, o prazo cobre todas as tentativas e a
                                // negociação depois da última.
                                val setupTimeoutMs = channelPlan?.let { maxOf(MEDIA_SETUP_TIMEOUT_MS, it.totalMillis + PLAN_MEDIA_MARGIN_MS) }
                                    ?: MEDIA_SETUP_TIMEOUT_MS
                                bootstrapCheck = mediaWatchdog.schedule({
                                    if (!mediaNegotiated) {
                                        val plan = channelPlan
                                        onDiagnostic("carplay wireless bootstrap timeout ${bonjour?.diagnosticSnapshot()} ${hotspot.connectionDiagnosticSnapshot()}" +
                                            (plan?.let { " wifi canal: nenhuma tentativa conectou (última ${it.attempt} canal ${it.channel}; ${it.steps})" } ?: ""))
                                        fail(CarPlayMediaLostException("iPhone autenticado, mas não iniciou uma sessão de mídia AirPlay em ${setupTimeoutMs / 1000} s"))
                                    }
                                }, setupTimeoutMs, TimeUnit.MILLISECONDS)
                            }
                        }
                    },
                )
            } catch (error: Exception) {
                if (bluetoothReleased.get() && failure.get() == null) {
                    null
                } else {
                    throw failure.get() ?: error
                }
            }
            onDiagnostic(
                "carplay wireless: Bluetooth terminou terminal=${result?.terminal ?: "fechado"} " +
                    "stage=${result?.stage} tunnelReady=${tunnelReady.get()} airplay=$airPlayOpened",
            )
            failure.get()?.let { throw it }
            val handoffInProgress = WirelessBootstrapPolicy.handoffInProgress(
                handoffRequested.get(), tunnelSession != null, ownership.current != null)
            if (!tunnelReady.get() && !bluetoothReleased.get() && !handoffInProgress &&
                result?.terminal == Iap2WirelessControlTerminal.CHANNEL_CLOSED) {
                throw CarPlayTransportLostException("Bluetooth fechou antes de autenticar o túnel iAP2 pelo Wi-Fi")
            }
            // O RFCOMM acabou. Com o túnel de pé, a sessão segue pelo Wi-Fi até cair.
            if (!tunnelReady.get() && !handoffInProgress) {
                throw CarPlayTransportLostException("o Bluetooth fechou antes de o CarPlay subir pelo Wi-Fi")
            }
            if (!tunnelReady.get() && handoffRequested.get()) armHandoffCheck()
            try {
                ended.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            failure.get()?.let { throw it }
        }

        private fun armAirPlayOpenCheck() {
            if (airPlayTcpAccepted || airPlayOpened) return
            airPlayOpenCheck?.cancel(false)
            bootstrapCheck?.cancel(false)
            airPlayOpenCheck = runCatching {
                mediaWatchdog.schedule({
                    if (!airPlayTcpAccepted && !airPlayOpened) {
                        fail(CarPlayMediaLostException(
                            "o iPhone não abriu o AirPlay pelo Wi-Fi em ${AIRPLAY_OPEN_TIMEOUT_MS} ms após o 0x4301",
                        ))
                    }
                }, AIRPLAY_OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }

        /** DiPlay's 45-second tunnel watchdog requires rendered video for its fallback. */
        private fun armHandoffCheck() = synchronized(lifecycle) {
            if (closed || tunnelReady.get() || handoffCheck != null) return@synchronized
            handoffCheck = mediaWatchdog.schedule({
                synchronized(lifecycle) { if (closed || tunnelReady.get()) return@schedule }
                val current = ownership.current
                if (WirelessBootstrapPolicy.permitsRenderedFallback(current != null, videoRenderedFor === current)) {
                    onDiagnostic("carplay wireless handoff fallback: rendered video; keeping Bluetooth control until tunnel authenticates")
                } else {
                    fail(CarPlayMediaLostException("transição sem fio sem túnel iAP2 ou vídeo desenhado em 45 s"))
                }
            }, WirelessBootstrapPolicy.HANDOFF_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }

        private fun own(resource: AutoCloseable) {
            synchronized(lifecycle) {
                if (!closed && !isCancelled()) { opened.addLast(resource); return }
            }
            runCatching { resource.close() }
            throw CarPlaySessionCancelledException()
        }

        override fun close() {
            synchronized(lifecycle) {
                if (closed) return
                closed = true
            }
            if (live === this) live = null
            ended.countDown()
            synchronized(lifecycle) { carBluetooth.also { carBluetooth = null } }?.let { runCatching { it.close() } }
            mediaLossCheck?.cancel(false)
            airPlayOpenCheck?.cancel(false)
            handoffCheck?.cancel(false)
            bootstrapCheck?.cancel(false)
            mediaProgressCheck?.cancel(false)
            firstFrameCheck?.cancel(false)
            mediaWatchdog.shutdownNow()
            recoveryExecutor.shutdownNow()
            // Release our network before decoder/audio shutdown can wait in native code.
            runCatching { hotspot.close() }
            touch?.close()
            ownership.current?.let { runCatching { it.close() } }
            (sink as? java.io.Closeable)?.let { runCatching { it.close() } }
            runCatching { tunnelSession?.close() }
            tunnelExecutor.shutdownNow()
            runCatching { bonjour?.close() }
            runCatching { server?.close() }
            // Remaining resources, in reverse order; hotspot.close() is idempotent.
            val resources = synchronized(lifecycle) { ArrayDeque(opened).also { opened.clear() } }
            closeAll(resources)
        }
    }

    private fun closeAll(opened: ArrayDeque<AutoCloseable>) {
        while (opened.isNotEmpty()) {
            val resource = opened.removeLast()
            runCatching { resource.close() }
        }
    }

    private companion object {
        const val TAG = "CarPlayWireless"

        /** O UUID de serviço iAP2 que o iPhone anuncia no Bluetooth (o mesmo do DiPlay). */
        const val IAP2_IPHONE_UUID = "00000000-deca-fade-deca-deafdecacafe"

        const val HOTSPOT_READY_MS = 20_000L // DiPlay's Wi-Fi P2P deadline.
        const val MANUAL_HOTSPOT_READY_MS = 60_000L // DiPlay's manual-hotspot deadline.
        const val RFCOMM_CONNECT_TIMEOUT_MS = 15_000L

        /** Initial identification/authentication; active media has its own short loss policy. */
        const val BOOTSTRAP_TIMEOUT_MS = 5 * 60_000L

        const val MEDIA_REOPEN_GRACE_MS = 8_000L
        const val AIRPLAY_OPEN_TIMEOUT_MS = 30_000L // DiPlay's FirstTcpWatchdog.
        const val MEDIA_SETUP_TIMEOUT_MS = 45_000L
        /** Depois da última tentativa de canal: o iPhone entra na rede e negocia o AirPlay (~15 s no C10). */
        const val PLAN_MEDIA_MARGIN_MS = 30_000L
        private const val FIRST_FRAME_TICK_MS = 1_000L
    }
}
