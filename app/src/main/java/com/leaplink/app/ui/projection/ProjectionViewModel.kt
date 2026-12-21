package com.leaplink.app.ui.projection

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.leaplink.app.audio.AudioStats
import com.leaplink.app.data.AppPreferences
import com.leaplink.app.data.KnownPhone
import com.leaplink.app.data.KnownPhonesStore
import com.leaplink.app.input.KeyRemapParser
import com.leaplink.app.input.SteeringWheelController
import com.leaplink.app.input.TouchForwarder
import com.leaplink.app.input.TouchForwarderImpl
import com.leaplink.app.input.TouchCoordinateSpace
import com.leaplink.app.navigation.ManeuverState
import com.leaplink.app.session.SessionManager
import com.leaplink.app.session.SessionState
import com.leaplink.app.video.VideoStats
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.diagnostics.FileLogWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock

data class ProjectionUiState(
    /** Quem está projetando agora: muda a geometria do quadro (ver `ProjectionGeometry`). */
    val projectingProtocol: com.leaplink.app.protocol.ProtocolKind = com.leaplink.app.protocol.ProtocolKind.DEFAULT,
    val sessionState: SessionState = SessionState.IDLE,
    /**
     * Projecao pausada: o celular segue conectado, tocando som e navegando,
     * so a imagem saiu da tela. Nao e um [SessionState] porque a sessao nao
     * mudou de estado — ver SessionManager.projectionFocused.
     */
    val projectionPaused: Boolean = false,
    /** Sessao aberta e o video parou quase sem quadros. Ver SessionManager.awaitingPhoneApproval. */
    val awaitingPhoneApproval: Boolean = false,
    val statusMessage: String = "Ready",
    val phoneName: String? = null,
    val videoStats: VideoStats = VideoStats(),
    val audioStats: AudioStats = AudioStats(),
    val showStats: Boolean = false,
    val maneuver: ManeuverState? = null,
    val phoneBatteryLevel: Int? = null,
    val phoneBatteryCritical: Boolean = false,
    val voiceSessionActive: Boolean = false,
    val phoneSignalStrength: Int? = null,
    val wifiFrequencyMhz: Int = 0,
    val displayMode: String = AppPreferences.DEFAULT_DISPLAY_MODE,
    val safeAreaTop: Int = AppPreferences.DEFAULT_SAFE_AREA_TOP,
    val safeAreaBottom: Int = AppPreferences.DEFAULT_SAFE_AREA_BOTTOM,
    val safeAreaLeft: Int = AppPreferences.DEFAULT_SAFE_AREA_LEFT,
    val safeAreaRight: Int = AppPreferences.DEFAULT_SAFE_AREA_RIGHT,
    val videoScalingMode: String = AppPreferences.DEFAULT_VIDEO_SCALING_MODE,
    val aaPixelAspect: Int = -1,
    val aaDpi: Int = 160,
    /** Base density calculated from the saved resolution.
     *  Native auto negotiation derives the actual density independently for
     *  every advertised tier. 0 until the first session is built. */
    val effectiveDpi: Int = 0,
    val aaWidthMargin: Int = 0,
    val aaHeightMargin: Int = 0,
    val aaAutoMargins: Boolean = AppPreferences.DEFAULT_AA_AUTO_MARGINS,
    val fileLoggingActive: Boolean = false,
    val fileLoggingPath: String? = null,
    val fileLoggingEnabled: Boolean = false,
    /**
     * Non-zero while the session is retrying after a drop.
     *
     * The idle screen showed a bare "Disconnected", which reads as "gave up"
     * when the app is in fact retrying every few seconds — exactly the state the
     * car sits in after an ignition cycle while it waits for the phone.
     */
    val reconnectAttempt: Int = 0,
    /** Shows the floating "simulate ignition cycle" button. Maintainer tool. */
    val simulateIgnitionButton: Boolean = false,
    /** Visibility of the user-configurable floating controls. */
    val overlayStatsButton: Boolean = AppPreferences.DEFAULT_OVERLAY_STATS_BUTTON,
    val overlayPhoneSwitchButton: Boolean = AppPreferences.DEFAULT_OVERLAY_PHONE_SWITCH_BUTTON,
    val overlayReconnectButton: Boolean = AppPreferences.DEFAULT_OVERLAY_RECONNECT_BUTTON,
)

/** State of the maintainer log-upload action, drives the floating button color. */
@OptIn(kotlinx.coroutines.FlowPreview::class)
class ProjectionViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "ProjectionViewModel"
        private const val CABLE_STANDBY_WAIT_MS = 20_000L
        private const val MANUAL_CHOICE_HOLD_MS = 30_000L
        private const val BLUETOOTH_REQUEST_WAIT_MS = 12_000L
    }

    private val preferences = AppPreferences.getInstance(application)
    private val knownPhonesStore = KnownPhonesStore(preferences)
    private val knownUsbPhonesStore = com.leaplink.app.data.KnownUsbPhonesStore(preferences)
    private val audioManager = application.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val connectivityManager = application.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val sessionManager = SessionManager.getInstance(viewModelScope, application, audioManager)

    /**
     * O CarPlay com fio, quando ligado. A tela é uma só para os dois protocolos: o
     * estado que ela vê é o do Android Auto **ou** o do CarPlay (ver
     * [effectiveSessionState]), e o toque vai para quem está projetando.
     */
    private val carPlay = if (com.leaplink.app.FeatureFlags.PROTOCOL_CARPLAY) sessionManager.carPlay else null
    val carPlayState: StateFlow<com.leaplink.app.transport.usb.carplay.CarPlaySessionState> =
        carPlay?.state ?: MutableStateFlow(com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Idle)

    /** Pedido de consentimento de VPN do CarPlay; a tela o lança e devolve o resultado. */
    val carPlayVpnConsent: StateFlow<android.content.Intent?> =
        carPlay?.vpnConsent ?: MutableStateFlow(null)

    fun onCarPlayVpnConsentResult(granted: Boolean) {
        carPlay?.onVpnConsentResult(granted)
    }

    fun startWirelessCarPlay() {
        com.leaplink.app.session.AutoConnect.tryWireless(getApplication(), "wireless-button")
    }

    private val wirelessStore = com.leaplink.app.data.WirelessPhonesStore.get(application)
    val savedWirelessPhones = wirelessStore.phones
    private val bluetoothBrowser = com.leaplink.app.transport.bluetooth.BluetoothPhoneBrowser(application, viewModelScope)
    val nearbyBluetoothPhones = bluetoothBrowser.phones
    val bluetoothScanning = bluetoothBrowser.scanning
    private val wirelessMessageMutable = MutableStateFlow<String?>(null)
    val wirelessMessage = wirelessMessageMutable.asStateFlow()
    private val wirelessBusyMutable = MutableStateFlow(false)
    val wirelessBusy = wirelessBusyMutable.asStateFlow()

    /** Último aparelho escolhido pelo toque e até quando a automática respeita a escolha. */
    @Volatile private var lastManualAddress: String? = null
    @Volatile private var manualChoiceHoldUntil = 0L

    /** Encerrando uma projeção (CarPlay ou AA) que ainda não soltou tudo. */
    private val teardownMutable = MutableStateFlow(false)

    /**
     * Conexão ou encerramento em andamento: a lista de aparelhos fica bloqueada e só o
     * "x" cancela a tentativa (pedido de 20/10: nada de toques concorrendo).
     */
    private val connectionInProgressMutable = MutableStateFlow(false)
    val connectionInProgress = connectionInProgressMutable.asStateFlow()
    /** `true` durante uma tentativa que o "x" pode cancelar; `false` no encerramento. */
    val connectionCancelable = wirelessBusyMutable.asStateFlow()

    /** O "x" da lista: cancela a tentativa em andamento. */
    fun cancelConnectionAttempt() {
        val job = wirelessJob?.takeIf { it.isActive } ?: return
        DiagnosticLog.i("connection", "wireless attempt cancelled by the user (x)")
        wirelessMessageMutable.value = "Tentativa cancelada."
        manualChoiceHoldUntil = 0L
        job.cancel()
    }
    private val wirelessPickerMutable = MutableStateFlow(false)
    val wirelessPicker = wirelessPickerMutable.asStateFlow()
    private val wirelessHistoryPickerMutable = MutableStateFlow(false)
    val wirelessHistoryPicker = wirelessHistoryPickerMutable.asStateFlow()
    private var wirelessJob: Job? = null
    private val wirelessWake = Channel<Unit>(Channel.CONFLATED)
    private val wirelessReconnectPolicy = com.leaplink.app.transport.bluetooth.WirelessReconnectPolicy()
    private var wirelessProjectionAddress: String? = null
    private var wirelessAttemptAddress: String? = null
    private var wirelessAttemptRequiresBluetooth = false
    private var wirelessAttemptAutomatic = false
    @Volatile private var wirelessSwitching = false
    private fun wakeWirelessSelection() { wirelessWake.trySend(Unit) }
    /** A rede do Android Auto sem fio: sempre o hotspot local. */
    private var androidP2p: com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotManager? = null
    private var androidP2pLease: com.leaplink.app.transport.bluetooth.AndroidAutoP2pLease? = null
    private var androidP2pAdmission: com.leaplink.app.transport.bluetooth.WppSessionAdmission.Token? = null
    private var androidP2pInterface: String? = null
    private var androidP2pReservation: Long? = null
    private var androidP2pYieldHandler: (() -> Unit)? = null
    private val androidP2pLifecycle = kotlinx.coroutines.sync.Mutex()

    fun wirelessPermissions(): Array<String> = bluetoothBrowser.missingPermissions()
    fun dismissWirelessPicker() { wirelessPickerMutable.value = false; bluetoothBrowser.stopScan() }
    fun showWirelessHistory() { wirelessHistoryPickerMutable.value = true }
    fun dismissWirelessHistory() { wirelessHistoryPickerMutable.value = false }
    fun showWirelessPicker() {
        wirelessHistoryPickerMutable.value = false
        wirelessPickerMutable.value = true
        val trace = com.leaplink.app.diagnostics.WirelessConnectionTrace("phone_browser")
        viewModelScope.launch {
            runCatching { bluetoothBrowser.refresh(scan = true) }
                .onSuccess { trace.stage("discovery", "started", "pairedPhones=${nearbyBluetoothPhones.value.count { it.bonded }} connectedPhones=${nearbyBluetoothPhones.value.count { it.connected }}") }
                .onFailure { wirelessMessageMutable.value = it.message; trace.stage("discovery", "failed", "failureClass=${it.javaClass.simpleName}") }
        }
    }

    fun connectWirelessPhone(address: String, automatic: Boolean = false) {
        // Escolha manual recente: a automática não tenta outro aparelho enquanto ela está
        // em andamento ou projetando, nem por [MANUAL_CHOICE_HOLD_MS] depois que acaba
        // (teste62: o Galaxy era escolhido sozinho logo depois do toque no iPhone).
        if (automatic) {
            val manual = lastManualAddress
            if (manual != null && !manual.equals(address, true) &&
                SystemClock.elapsedRealtime() < manualChoiceHoldUntil) {
                DiagnosticLog.i("connection", "wireless automatic skipped address=$address reason=manual_choice_hold")
                return
            }
        }
        if (connectionInProgressMutable.value && !automatic) {
            // A tela não deixa tocar durante uma conexão; um toque que escape não cancela a outra.
            DiagnosticLog.i("connection", "wireless manual ignored address=$address reason=connection_in_progress")
            return
        }
        if (!automatic) {
            lastManualAddress = address
            manualChoiceHoldUntil = Long.MAX_VALUE
        }
        if (automatic && (com.leaplink.app.session.ProjectionArbiter.stoppedByUser.value ||
                com.leaplink.app.session.ProjectionArbiter.heldBy() == com.leaplink.app.session.ProjectionArbiter.Owner.CARLINKIT ||
                com.leaplink.app.session.ExternalProjectionRegistry.current.value?.state?.value?.ownsScreen == true)) return
        if (!automatic) com.leaplink.app.session.ProjectionArbiter.resumeAfterStop()
        if (automatic && (wirelessJob?.isActive == true || wirelessSwitching || connectInFlight ||
                carPlay?.isRunning == true || sessionManager.sessionState.value !in setOf(SessionState.IDLE, SessionState.ERROR))) return
        val trace = com.leaplink.app.diagnostics.WirelessConnectionTrace(if (automatic) "car_bluetooth" else "phone_button")
        if (automatic && com.leaplink.app.session.AutoConnect.phoneOnUsb(getApplication())) {
            trace.stage("automatic_selection", "skipped", "reason=usb_priority")
            return
        }
        // O celular sai do barramento por instantes ao reenumerar ou quando a sessão do cabo
        // cai; sem esta carência o sem fio começava no meio (teste87: "conectando sem fio" com
        // o cabo plugado, cinco vezes).
        if (automatic && com.leaplink.app.session.AutoConnect.usbPhoneRecentlyActive()) {
            trace.stage("automatic_selection", "skipped", "reason=usb_recent")
            return
        }
        val previous = wirelessJob
        if (!automatic) { wirelessSwitching = true; previous?.cancel() }
        wirelessJob = viewModelScope.launch {
            var startedCarPlay = false
            var startedAndroidAuto = false
            var confirmed = false
            var retiredPrevious = false
            wirelessBusyMutable.value = true
            wirelessMessageMutable.value = "Verificando o telefone pelo Bluetooth…"
            try {
                check(com.leaplink.app.access.VinAccess.allowed) { "Projeção indisponível para esta central." }
                if (!automatic) com.leaplink.app.transport.bluetooth.awaitPreviousWirelessRequest(previous)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                wirelessAttemptAddress = address
                wirelessAttemptAutomatic = automatic
                wirelessAttemptRequiresBluetooth = automatic || nearbyBluetoothPhones.value.any { it.address.equals(address, true) && it.connected }
                if (!automatic || sessionManager.sessionState.value == SessionState.ERROR ||
                    androidP2p != null || sessionManager.currentWirelessAdmission != null) {
                    wirelessSwitching = true
                    trace.stage("previous_connection", "stopping")
                    connectJob?.cancelAndJoin()
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        sessionManager.stop()
                        releaseAndroidP2p()
                    }
                    check(carPlay?.isRunning != true) { "A conexão anterior ainda está encerrando. Tente novamente." }
                    hasConnected = false
                    wirelessProjectionAddress = null
                    trace.stage("previous_connection", "released")
                    retiredPrevious = true
                }
                wirelessSwitching = false
                trace.stage("presence_check", "started")
                // Pareado mas fora do Bluetooth do carro (outro aparelho ocupou a central):
                // a central pede a conexão e espera um pouco antes de procurar o telefone.
                if (!automatic && nearbyBluetoothPhones.value.none { it.address.equals(address, true) && it.connected }) {
                    wirelessMessageMutable.value = "Pedindo a conexão Bluetooth ao telefone…"
                    val asked = com.leaplink.app.transport.bluetooth.CarBluetoothConnect.request(getApplication(), address)
                    trace.stage("bluetooth_request", if (asked) "requested" else "refused")
                    if (asked) {
                        val joined = kotlinx.coroutines.withTimeoutOrNull(BLUETOOTH_REQUEST_WAIT_MS) {
                            while (nearbyBluetoothPhones.value.none { it.address.equals(address, true) && it.connected }) {
                                bluetoothBrowser.refresh(scan = false)
                                kotlinx.coroutines.delay(500)
                            }
                        } != null
                        trace.stage("bluetooth_request", if (joined) "connected" else "timeout")
                    }
                    wirelessMessageMutable.value = "Verificando o telefone pelo Bluetooth…"
                }
                val phone = bluetoothBrowser.prepare(address) { step, result -> trace.stage(step, result) }
                check(!automatic || !com.leaplink.app.session.AutoConnect.phoneOnUsb(getApplication())) {
                    "Conexão por cabo detectada; o cabo tem prioridade."
                }
                val remembered = savedWirelessPhones.value.firstOrNull { it.address.equals(phone.address, true) }
                val protocol = remembered?.protocol ?: phone.protocol
                if (!automatic) {
                    val owner = if (protocol == com.leaplink.app.protocol.ProtocolKind.CARPLAY)
                        com.leaplink.app.session.ProjectionArbiter.Owner.CARPLAY
                    else com.leaplink.app.session.ProjectionArbiter.Owner.ANDROID_AUTO
                    com.leaplink.app.session.ProjectionArbiter.chooseByUser(owner)
                    // The adapter releases only after its audio/video cleanup finishes.
                    kotlinx.coroutines.withTimeout(5_000) {
                        while (com.leaplink.app.session.ProjectionArbiter.heldBy()?.let { it != owner } == true) {
                            kotlinx.coroutines.delay(50)
                        }
                    }
                }
                check(carPlay?.isRunning != true && sessionManager.sessionState.value == SessionState.IDLE) {
                    "Outro aparelho iniciou uma conexão. Aguarde a projeção terminar."
                }
                trace.stage("phone_identified", "selected", "protocol=${protocol.name} automatic=$automatic")
                // O painel mostra o protocolo e o celular já na fase do Bluetooth e da rede.
                val phoneLabel = remembered?.name?.takeIf { it.isNotBlank() } ?: phone.name
                com.leaplink.app.session.ProjectionPhoneLabel.publish(phoneLabel, protocol, wireless = true)
                com.leaplink.app.cluster.panel.ClusterStatus.publishConnecting(
                    com.leaplink.app.cluster.panel.ClusterStatus.Connecting(phoneLabel, protocol))
                wirelessPickerMutable.value = false
                wirelessHistoryPickerMutable.value = false
                if (protocol == com.leaplink.app.protocol.ProtocolKind.CARPLAY) {
                    check(carPlay?.startWireless(onStatus = { wirelessMessageMutable.value = it },
                        bluetoothAddress = phone.address, trace = trace) == true) {
                        (carPlayState.value as? com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Blocked)?.reason
                            ?: "Não foi possível iniciar o CarPlay. Confira Bluetooth, Wi-Fi e permissões."
                    }
                    startedCarPlay = true
                    kotlinx.coroutines.withTimeout(90_000) {
                        carPlayState.first { it is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Failed ||
                            it == com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Stopped ||
                            (it is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Active &&
                                it.media == com.leaplink.app.transport.usb.carplay.CarPlayMediaProgress.PROJECTING) }
                    }.let { check(it is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Active) { "A conexão CarPlay não foi concluída." } }
                } else {
                    check(com.leaplink.app.FeatureFlags.WIRELESS) { "Android Auto sem fio indisponível." }
                    // IDLE may still own the cable poller. WAA replaces that
                    // transport; automatic WCP keeps its existing cable-priority path.
                    if (!retiredPrevious) {
                        wirelessSwitching = true
                        connectJob?.cancelAndJoin()
                        kotlinx.coroutines.withContext(Dispatchers.IO) { sessionManager.stop(); releaseAndroidP2p() }
                        hasConnected = false
                        wirelessSwitching = false
                        trace.stage("previous_connection", "released", "reason=idle_usb_transport")
                    }
                    androidP2pReservation = com.leaplink.app.session.ProjectionArbiter.tryAcquire(
                        com.leaplink.app.session.ProjectionArbiter.Owner.ANDROID_AUTO,
                        othersActive = { carPlay?.isRunning == true },
                    ) ?: error("Outra projeção ainda está encerrando. Tente novamente.")
                    val reservation = checkNotNull(androidP2pReservation)
                    val yieldHandler: () -> Unit = {
                        viewModelScope.launch {
                            if (androidP2pReservation == reservation) {
                                wirelessJob?.cancelAndJoin()
                                if (androidP2pReservation == reservation) {
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                                        sessionManager.stop()
                                        releaseAndroidP2p()
                                    }
                                }
                            }
                        }
                        Unit
                    }
                    androidP2pYieldHandler = yieldHandler
                    com.leaplink.app.session.ProjectionArbiter.onYieldRequested(
                        com.leaplink.app.session.ProjectionArbiter.Owner.ANDROID_AUTO, yieldHandler,
                    )
                    // Como no CarPlay: sempre o hotspot local, com o Wi-Fi da central desligado.
                    wirelessMessageMutable.value = "Preparando o hotspot local…"
                    trace.stage("wifi_direct", "requested", "backend=LocalOnlyHotspot")
                    val manager: com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotManager =
                        com.leaplink.app.transport.usb.carplay.wireless.LocalOnlyHotspotManager(getApplication()) {
                            DiagnosticLog.i("connection", it)
                        }
                    // O Android Auto não depende do canal anunciado: não mexe no palpite do CarPlay.
                    manager.onAndroidAutoConnected()
                    val info = androidP2pLifecycle.withLock {
                        androidP2p = manager
                        // Interrompível: o cabo que chega cancela a tentativa e a subida do
                        // hotspot para na hora (antes o cabo esperava 7 a 9 s, teste87).
                        kotlinx.coroutines.runInterruptible(Dispatchers.IO) { manager.start(30_000) }
                    }
                    androidP2pInterface = info.interfaceName
                    check(sessionManager.sessionState.value == SessionState.IDLE && carPlay?.isRunning != true) {
                        "Outro aparelho iniciou uma conexão."
                    }
                    val channels = com.leaplink.app.transport.bluetooth.AndroidAutoP2pLease.supportedChannelsMhz(info)
                    trace.stage("wifi_direct", "ready", "backend=${info.backend.label} band=${info.bandLabel} " +
                        "channel=${info.channel} channelsMhz=$channels bssid=${if (info.bssid.isNullOrBlank()) "none" else "present"}")
                    if (runCatching {
                            getApplication<Application>().getSystemService(android.net.wifi.WifiManager::class.java)?.isWifiEnabled
                        }.getOrNull() == true) {
                        DiagnosticLog.w("connection", "Android Auto: hotspot local com o Wi-Fi da central ligado; as buscas de rede continuam")
                        wirelessMessageMutable.value = "Hotspot local pronto. Desligue o Wi-Fi da central para não engasgar."
                    }
                    check(!info.interfaceName.isNullOrBlank() && !info.bssid.isNullOrBlank() &&
                        info.hostAddress != null && channels.isNotEmpty()) {
                        "A rede sem fio não informou os dados necessários ao Android Auto."
                    }
                    com.leaplink.app.transport.bluetooth.AaWirelessBtControl.selectedBluetoothAddress = phone.address
                    com.leaplink.app.transport.bluetooth.AaWirelessBtControl.lastValidatedBluetoothAddress = null
                    val lease = com.leaplink.app.transport.bluetooth.AndroidAutoP2pLease(preferences)
                    androidP2pLease = lease
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { lease.install(info) }
                    connect(overrideIp = null, wppRearmSource = null, fromWirelessSelection = true)
                    startedAndroidAuto = true
                    wirelessMessageMutable.value = "Aguardando o Android Auto no telefone…"
                    trace.stage("android_auto", "waiting_for_phone")
                    val result = kotlinx.coroutines.withTimeout(60_000) {
                        while (true) {
                            val owner = sessionManager.currentWirelessAdmission
                            if (androidP2pAdmission == null && owner?.wppInterfaceName == info.interfaceName) androidP2pAdmission = owner
                            val captured = androidP2pAdmission
                            check(captured == null || com.leaplink.app.transport.bluetooth.AaWirelessBtControl.isCurrentSessionOwner(captured)) {
                                "A conexão foi substituída por outra tentativa."
                            }
                            val state = sessionManager.sessionState.value
                            if (state == SessionState.ERROR) break
                            if (state == SessionState.STREAMING && projectionStarted.value) break
                            kotlinx.coroutines.delay(100)
                        }
                        sessionManager.sessionState.value
                    }
                    check(result == SessionState.STREAMING &&
                        com.leaplink.app.transport.bluetooth.AaWirelessBtControl.lastValidatedBluetoothAddress.equals(phone.address, true)) {
                        "O telefone não concluiu o Android Auto sem fio."
                    }
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        runCatching { wirelessStore.record(phone.address, phone.name, protocol) }
                            .onFailure { trace.stage("history", "save_failed", "failureClass=${it.javaClass.simpleName}") }
                    }
                    // O hotspot local já sabe que é AA (onAndroidAutoConnected acima) e não
                    // mexe no palpite do canal.
                    manager.onCarPlayConfirmed()
                }
                wirelessMessageMutable.value = "Conectado sem fio."
                confirmed = true
                wirelessProjectionAddress = phone.address
                wirelessReconnectPolicy.succeeded(phone.address)
                trace.stage("projection", "started", "historyPolicy=wireless_only")
            } catch (error: Exception) {
                trace.stage("connection", "failed", com.leaplink.app.diagnostics.WirelessConnectionTrace.failure(error))
                // Cancelado (o cabo chegou, toque em outro aparelho): não é erro. Na versão
                // de release a mensagem era o nome embaralhado da classe, "q0 was cancelled".
                wirelessMessageMutable.value = when (error) {
                    is kotlinx.coroutines.TimeoutCancellationException ->
                        "O telefone não respondeu a tempo. Confira Bluetooth e Wi-Fi e tente novamente."
                    is kotlinx.coroutines.CancellationException -> null
                    else -> error.message ?: "Não foi possível conectar o telefone."
                }
                if (startedCarPlay) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    carPlay?.stopAndAwait(5000)
                }
                if (androidP2p != null || androidP2pReservation != null) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        connectJob?.cancelAndJoin()
                        if (androidP2pAdmission == null) androidP2pAdmission = sessionManager.currentWirelessAdmission
                            ?.takeIf { it.wppInterfaceName == androidP2pInterface &&
                                com.leaplink.app.transport.bluetooth.AaWirelessBtControl.selectedBluetoothAddress.equals(address, true) }
                        androidP2pAdmission?.let { sessionManager.stopWirelessIfOwned(it) }
                        if (startedAndroidAuto && sessionManager.currentWirelessAdmission == null &&
                            carPlay?.isRunning != true) sessionManager.stop()
                        releaseAndroidP2p()
                    }
                }
                if (error is kotlinx.coroutines.CancellationException) throw error
            } finally {
                com.leaplink.app.cluster.panel.ClusterStatus.publishConnecting(null)
                if (!confirmed) wirelessReconnectPolicy.failed(address, SystemClock.elapsedRealtime())
                // Tentativa manual que falhou: o prazo começa aqui. O coletor de "busy" pode
                // não ver um true→false rápido (StateFlow funde) e a espera ficaria infinita.
                if (!automatic && !confirmed && manualChoiceHoldUntil == Long.MAX_VALUE) {
                    manualChoiceHoldUntil = SystemClock.elapsedRealtime() + MANUAL_CHOICE_HOLD_MS
                }
                wirelessSwitching = false
                wirelessBusyMutable.value = false
                wirelessAttemptAddress = null
                wirelessAttemptRequiresBluetooth = false
                wirelessAttemptAutomatic = false
                wakeWirelessSelection()
            }
        }.also { attempt ->
            attempt.invokeOnCompletion {
                viewModelScope.launch {
                    if (wirelessJob === attempt && carPlay?.isRunning != true &&
                        sessionManager.sessionState.value == SessionState.IDLE &&
                        preferences.directTransport.first() == AppPreferences.DIRECT_TRANSPORT_USB) {
                        hasConnected = false
                        connect() // Restore cable standby after a failed/cancelled wireless attempt.
                    }
                }
            }
        }
    }

    /**
     * O celular que projeta sem fio foi plugado no cabo: o cabo assume, como nas
     * centrais de fábrica. Antes o cabo era ignorado para preservar o sem fio, e o
     * único jeito de trocar era "Encerrar" — que travava o próprio cabo até um
     * toque (carro, 22/10/2026: ~1 min até projetar).
     *
     * "O mesmo celular" é um celular memorizado do Android Auto com o mesmo
     * VID:PID; o sem fio e o cabo não têm identificador em comum. Um aparelho
     * desconhecido segue no aviso do "Alternar".
     */
    private fun handOffWirelessToCable(device: android.hardware.usb.UsbDevice) {
        if (!sessionManager.androidAutoWirelessLive) return
        if (com.leaplink.app.transport.usb.UsbConstants.isAccessoryDevice(device.vendorId, device.productId)) return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val phone = knownUsbPhonesStore.phones.first().firstOrNull {
                it.protocol == com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO &&
                    it.matches(device.vendorId, device.productId, null)
            } ?: return@launch
            if (!sessionManager.androidAutoWirelessLive) return@launch
            DiagnosticLog.i("connection", "cable handoff: ${phone.friendlyName} plugged while wireless " +
                "Android Auto is live — switching to the cable")
            wirelessJob?.cancel()
            sessionManager.stop()
            restoreCableStandby("wireless_to_cable device=${device.deviceName}")
        }
    }

    private fun restoreCableStandby(reason: String) {
        viewModelScope.launch {
            // O CarPlay publica Stopped antes de terminar o desmonte (o sem fio leva ~11 s
            // para fechar o Bluetooth); espera o controlador ficar livre.
            kotlinx.coroutines.delay(500)
            if (carPlay?.isRunning == true) teardownMutable.value = true
            try {
                kotlinx.coroutines.withTimeoutOrNull(CABLE_STANDBY_WAIT_MS) {
                    while (carPlay?.isRunning == true) kotlinx.coroutines.delay(250)
                }
            } finally {
                teardownMutable.value = false
            }
            if (wirelessJob?.isActive == true || wirelessSwitching || connectInFlight ||
                carPlay?.isRunning == true || sessionManager.sessionState.value != SessionState.IDLE ||
                com.leaplink.app.transport.usb.UsbConnectionManager.standbyRunning ||
                preferences.directTransport.first() != AppPreferences.DIRECT_TRANSPORT_USB) return@launch
            DiagnosticLog.i("connection", "cable standby restored reason=$reason")
            hasConnected = false
            connect()
        }
    }

    private suspend fun releaseAndroidP2p(
        expectedManager: com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotManager? = androidP2p,
    ) = androidP2pLifecycle.withLock {
        if (androidP2p !== expectedManager) return@withLock
        val current = sessionManager.currentWirelessAdmission
        if (current != null && current != androidP2pAdmission && current.wppInterfaceName == androidP2pInterface) {
            // Settings may replace just the AA protocol while retaining the P2P group.
            androidP2pAdmission = current
            return@withLock
        }
        val manager = androidP2p
        val lease = androidP2pLease
        val reservation = androidP2pReservation
        androidP2p = null
        androidP2pLease = null
        androidP2pAdmission = null
        androidP2pInterface = null
        androidP2pReservation = null
        androidP2pYieldHandler?.let {
            com.leaplink.app.session.ProjectionArbiter.clearYieldHandler(
                com.leaplink.app.session.ProjectionArbiter.Owner.ANDROID_AUTO, it,
            )
        }
        androidP2pYieldHandler = null
        com.leaplink.app.transport.bluetooth.AaWirelessBtControl.selectedBluetoothAddress = null
        runCatching { manager?.close() }
        runCatching { lease?.restore() }
        reservation?.let(com.leaplink.app.session.ProjectionArbiter::release)
        DiagnosticLog.i("connection", "WAA group closed; live credentials cleared; projection reservation released")
    }

    /**
     * Onde a tela desenha o vídeo do CarPlay, em pixels do alvo de toque. Vem da
     * mesma conta de geometria que posiciona a Surface, então toque e imagem não
     * descolam.
     */
    /** Tela cheia ligada/desligada: o CarPlay troca de área de visualização sem reconectar. */
    fun setCarPlayFullscreen(full: Boolean) {
        carPlay?.setFullscreen(full)
    }

    fun setCarPlayDrawRect(left: Int, top: Int, width: Int, height: Int) {
        carPlay?.setDrawRect(
            if (width > 0 && height > 0) {
                com.leaplink.app.transport.usb.carplay.TouchContentRect(
                    left.toFloat(), top.toFloat(), width.toFloat(), height.toFloat(),
                )
            } else null,
        )
    }

    /**
     * Projeção de um motor isolado (o dongle AutoKit), pela interface neutra de
     * [com.leaplink.app.session.ExternalProjectionRegistry]. A tela é a mesma: quando
     * ele é dono dela, superfície e toque vão para ele, como no CarPlay.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val externalProjection: StateFlow<com.leaplink.app.session.ExternalProjectionState> =
        com.leaplink.app.session.ExternalProjectionRegistry.current
            .flatMapLatest { it?.state ?: kotlinx.coroutines.flow.flowOf(com.leaplink.app.session.ExternalProjectionState()) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, com.leaplink.app.session.ExternalProjectionState())

    /** O motor externo, se ele é dono da tela agora. */
    private fun externalOwner(): com.leaplink.app.session.ExternalProjection? =
        com.leaplink.app.session.ExternalProjectionRegistry.current.value
            ?.takeIf { externalProjection.value.ownsScreen }

    init {
        // Troca de dono com a superfície já de pé: ela passa do decoder do AA para o
        // motor externo, e volta quando ele solta a tela.
        viewModelScope.launch {
            externalProjection.map { it.ownsScreen }.distinctUntilChanged().drop(1).collect { owns ->
                val surface = pendingSurface
                val w = pendingSurfaceWidth
                val h = pendingSurfaceHeight
                val owner = com.leaplink.app.session.ExternalProjectionRegistry.current.value
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    if (owns) {
                        // Soltar de verdade: o detach do AA mantém o codec vivo e preso
                        // à superfície (para voltar rápido de outra tela), e um codec
                        // novo não consegue usá-la — o do dongle falhava ao configurar
                        // e a tela ficava no último quadro do AA, esticado. A sessão do
                        // AA já acabou quando o motor externo assume.
                        sessionManager.videoDecoder?.let { decoder ->
                            decoder.detach()
                            decoder.release()
                        }
                        if (surface != null && surface.isValid) owner?.attachSurface(surface, w, h)
                    } else {
                        owner?.detachSurface()
                        if (surface != null && surface.isValid) sessionManager.videoDecoder?.attach(surface, w, h)
                    }
                }
                OalLog.i(TAG, "external projection ${if (owns) "took" else "released"} the screen")
            }
        }
    }

    /** Toque sobre o alvo de toque da tela, com o motor externo projetando. */
    fun onExternalTouch(
        event: MotionEvent,
        targetWidth: Int,
        targetHeight: Int,
        targetLeft: Int,
        targetTop: Int,
        surfaceWidth: Int,
        surfaceHeight: Int,
    ) {
        val owner = externalOwner() ?: return
        // A camada de toque cobre o quadro; o motor externo recebe coordenadas
        // relativas ao alvo de toque (onde a imagem está).
        val local = MotionEvent.obtain(event).apply { offsetLocation(-targetLeft.toFloat(), -targetTop.toFloat()) }
        try {
            owner.onTouch(local, targetWidth, targetHeight, surfaceWidth, surfaceHeight)
        } finally {
            local.recycle()
        }
    }

    /**
     * O estado de sessão que a tela mostra: o do CarPlay quando ele está em curso,
     * senão o do Android Auto. O CarPlay só vira `STREAMING` com o primeiro quadro
     * **desenhado** — "controle montado" é `CONNECTED`, que já pendura a Surface no
     * decoder para esse quadro ter onde aparecer.
     */
    val effectiveSessionState: StateFlow<SessionState> = combine(
        sessionManager.sessionState,
        carPlayState,
    ) { aa, cp -> com.leaplink.app.transport.usb.carplay.CarPlayUiState.sessionState(aa, cp) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, SessionState.IDLE)
    @Volatile private var selectedNetworkInterfaceName: String = ""
    @Volatile private var lastTransportNetworkEventAt: Long = 0L
    private val trackedTransportNetworks = mutableSetOf<Long>()

    /** Suppress config_echo DataStore writes while Settings is open. */
    fun setSettingsOpen(open: Boolean) {
    }

    /**
     * Push the OS-reported safe-area insets (system bars ∪ display cutouts)
     * down to SessionManager so the next start()/reconnect() can use them
     * as fallback for AA `content_insets` when the user hasn't manually
     * overridden them in settings.
     */
    fun setSystemInsets(top: Int, bottom: Int, left: Int, right: Int) {
        sessionManager.setSystemInsets(top, bottom, left, right)
    }

    /**
     * Push the live render-rect dims (Compose Box content area after
     * displayMode padding) and the panel's reported DPI down to
     * SessionManager so auto-DPI math can pick a density that produces
     * native-AAOS-equivalent UI sizes regardless of displayMode.
     */
    /** A parte do quadro do Android Auto escondida pelas barras; ver [SessionManager.setAaHiddenInsets]. */
    fun setAaHiddenInsets(top: Int, bottom: Int, left: Int, right: Int, displayMode: String) {
        sessionManager.setAaHiddenInsets(top, bottom, left, right, displayMode)
    }

    fun setRenderRect(widthPx: Int, heightPx: Int, panelDpi: Int, displayMode: String? = null) {
        sessionManager.setRenderRect(widthPx, heightPx, panelDpi, displayMode)
        // O motor externo pede a imagem no tamanho do quadro.
        com.leaplink.app.session.ExternalProjectionRegistry.current.value?.onFrameMeasured(widthPx, heightPx)
    }

    private val touchForwarder: TouchForwarder = TouchForwarderImpl { touchMessage ->
        viewModelScope.launch {
            sessionManager.sendControlMessage(touchMessage)
        }
    }

    private val steeringWheelController = SteeringWheelController(
        sendMessage = { buttonMessage ->
            viewModelScope.launch {
                sessionManager.sendControlMessage(buttonMessage)
            }
        },
        audioManager = audioManager,
        isProjectionActive = { sessionManager.sessionState.value == SessionState.STREAMING &&
            sessionManager.isProjectionInputActive() },
    )

    private val _phoneName = MutableStateFlow<String?>(null)
    private val _videoStats = MutableStateFlow(VideoStats())
    private val _projectionStarted = MutableStateFlow(false)

    /**
     * Já chegou à tela um quadro do decodificador desta sessão.
     *
     * Não dá para ler `videoStats.framesDecoded` direto: até a sessão nova
     * ligar os coletores ([bindCurrentStatsCollectors]) ele ainda traz a
     * contagem da sessão anterior, e a tela inicial USB sumiria antes da
     * imagem nova. Volta a false quando a sessão cai.
     *
     * By fmuniz.
     */
    val projectionStarted: StateFlow<Boolean> = _projectionStarted.asStateFlow()
    private val _audioStats = MutableStateFlow(AudioStats())
    private var videoStatsJob: Job? = null
    private var audioStatsJob: Job? = null
    private val _showStats = MutableStateFlow(false)
    private val _showPhoneChooser = MutableStateFlow(false)
    /**
     * Transient status surfaced inside the Car Hotspot chooser. Set when the
     * directed warm-cache loop has been trying without success long enough
     * that the user should verify their setup. Cleared on next select / dismiss.
     */
    /**
     * Companion IP of the phone connected over Bluetooth, or null when that does
     * not apply (any transport other than WPP, or no handshake yet).
     *
     * Only that phone can start Android Auto, so the picker marks it rather than
     * presenting every online phone as equally usable.
     */
    val bluetoothPhoneHost: StateFlow<String?> = preferences.directTransport
        .map { transport ->
            if (transport == AppPreferences.DIRECT_TRANSPORT_WPP) {
                com.leaplink.app.transport.bluetooth.AaWirelessBtControl
                    .activePhoneCompanionIp
            } else {
                null
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _carHotspotChooserMessage = MutableStateFlow<String?>(null)
    val carHotspotChooserMessage: StateFlow<String?> = _carHotspotChooserMessage.asStateFlow()
    // A gravação é do processo ([ProcessFileLogging]); a tela só espelha o estado.
    private val _fileLoggingPath = MutableStateFlow(com.leaplink.app.diagnostics.ProcessFileLogging.activePath)
    private val _fileLoggingActive = MutableStateFlow(_fileLoggingPath.value != null)

    // Maintainer log-upload action state (drives the floating Upload button color).

    // Pending surface — stored when surfaceCreated fires before decoder exists.
    // Attached to decoder on session start or when decoder becomes available.
    /** Rate-limit for the "no codec dimensions, dropping touch" warning. */
    private var lastNoTouchSizeWarnAt = 0L
    /** Rate-limit the positive touch-space mapping marker in uploaded logs. */
    private var lastTouchMappingLogAt = 0L

    private var pendingSurface: Surface? = null
    private var pendingSurfaceWidth: Int = 0
    private var pendingSurfaceHeight: Int = 0
    private var surfaceDebounceJob: kotlinx.coroutines.Job? = null

    private val transportNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handleTransportNetworkUpdate(network, "available")
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            handleTransportNetworkUpdate(network, "capabilities")
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            handleTransportNetworkUpdate(network, "link")
        }

        override fun onLost(network: Network) {
            val handle = network.networkHandle
            val wasTracked = synchronized(trackedTransportNetworks) {
                trackedTransportNetworks.remove(handle)
            }
            if (!wasTracked) return
            requestTransportReconnect("lost")
        }
    }

    val uiState: StateFlow<ProjectionUiState> = combine(
        effectiveSessionState,
        sessionManager.statusMessage,
        _phoneName,
        _videoStats,
        _audioStats,
        _showStats,
        sessionManager.currentManeuver,
        sessionManager.phoneBatteryLevel,
        sessionManager.phoneBatteryCritical,
        sessionManager.voiceSessionActive,
        com.leaplink.app.video.DisplayModeOverride.effective(preferences.displayMode),
        preferences.safeAreaTop,
        preferences.safeAreaBottom,
        preferences.safeAreaLeft,
        preferences.safeAreaRight,
        sessionManager.phoneSignalStrength,
        preferences.videoScalingMode,
        sessionManager.wifiFrequencyMhz,
        preferences.aaDpi,
        sessionManager.effectiveDpi,
        preferences.aaPixelAspect,
        preferences.aaWidthMargin,
        preferences.aaHeightMargin,
        preferences.aaAutoMargins,
        _fileLoggingActive,
        _fileLoggingPath,
        preferences.fileLoggingEnabled,
        preferences.simulateIgnitionButton,
        sessionManager.reconnectAttempt,
        preferences.overlayStatsButton,
        preferences.overlayPhoneSwitchButton,
        preferences.overlayReconnectButton,
        sessionManager.awaitingPhoneApproval,
        sessionManager.projectionFocused,
    ) { values ->
        ProjectionUiState(
            sessionState = values[0] as SessionState,
            // Pausada so com sessao viva: caiu ou esta reconectando, a tela
            // de conexao assume e o botao de retomar nao tem a quem pedir. By fmuniz.
            projectionPaused = !(values[values.size - 1] as Boolean) &&
                values[0] as SessionState == SessionState.STREAMING,
            awaitingPhoneApproval = values[values.size - 2] as Boolean,
            statusMessage = values[1] as String,
            phoneName = values[2] as? String,
            videoStats = values[3] as VideoStats,
            audioStats = values[4] as AudioStats,
            showStats = values[5] as Boolean,
            maneuver = values[6] as? ManeuverState,
            phoneBatteryLevel = values[7] as? Int,
            phoneBatteryCritical = values[8] as Boolean,
            voiceSessionActive = values[9] as Boolean,
            displayMode = values[10] as String,
            safeAreaTop = values[11] as Int,
            safeAreaBottom = values[12] as Int,
            safeAreaLeft = values[13] as Int,
            safeAreaRight = values[14] as Int,
            phoneSignalStrength = values[15] as? Int,
            videoScalingMode = values[16] as String,
            wifiFrequencyMhz = values[17] as Int,
            aaDpi = values[18] as Int,
            effectiveDpi = values[19] as Int,
            aaPixelAspect = values[20] as Int,
            aaWidthMargin = values[21] as Int,
            aaHeightMargin = values[22] as Int,
            aaAutoMargins = values[23] as Boolean,
            fileLoggingActive = values[24] as Boolean,
            fileLoggingPath = values[25] as? String,
            fileLoggingEnabled = values[26] as Boolean,
            simulateIgnitionButton = values[27] as Boolean,
            reconnectAttempt = values[28] as Int,
            overlayStatsButton = values[29] as Boolean,
            overlayPhoneSwitchButton = values[30] as Boolean,
            overlayReconnectButton = values[31] as Boolean,
        )
    }.combine(carPlayState) { ui, cp ->
        // Pausa e aprovação no celular são conceitos do Android Auto: com o CarPlay
        // projetando, nenhum dos dois se aplica.
        if (com.leaplink.app.transport.usb.carplay.CarPlayUiState.ownsScreen(cp)) {
            ui.copy(
                projectionPaused = false,
                awaitingPhoneApproval = false,
                projectingProtocol = com.leaplink.app.protocol.ProtocolKind.CARPLAY,
            )
        } else ui
    }.combine(externalProjection) { ui, ext ->
        // Mesma regra para o motor externo: pausa e aprovação são do Android Auto.
        val owner = com.leaplink.app.session.ExternalProjectionRegistry.current.value
        if (ext.ownsScreen && owner != null) {
            ui.copy(
                projectionPaused = false,
                awaitingPhoneApproval = false,
                projectingProtocol = owner.protocol,
                // A tela decide fundo, botões e avisos pelo estado de sessão: com o
                // motor externo é o dele, não o do Android Auto (que nem está em sessão).
                sessionState = if (ext.streaming) SessionState.STREAMING else SessionState.CONNECTING,
            )
        } else ui
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        ProjectionUiState()
    )

    // Desde quando o dono atual tem a projeção e desde quando há imagem.
    private var activeHolder: com.leaplink.app.session.ProjectionArbiter.Owner? = null
    private var activeHolderSinceMs = 0L
    private var activeStreamingSinceMs: Long? = null

    /** A projeção de agora, para o cartão das configurações. Ver [ActiveProjection]. */
    val activeProjection: StateFlow<ActiveProjectionInfo?> = combine(
        listOf(
            com.leaplink.app.session.ProjectionArbiter.holder,
            com.leaplink.app.transport.usb.UsbConnectionManager.connectedPhone,
            com.leaplink.app.session.AndroidAutoPhoneName.reported,
            sessionManager.sessionState,
            carPlayState,
            externalProjection,
            _videoStats,
            sessionManager.transportMode,
            com.leaplink.app.session.ProjectionPhoneLabel.chosen,
        )
    ) { v ->
        val holder = v[0] as com.leaplink.app.session.ProjectionArbiter.Owner?
        val cablePhone = v[1] as com.leaplink.app.transport.usb.UsbPhoneIdentity?
        val reported = v[2] as com.leaplink.app.session.AndroidAutoPhoneName.Reported?
        val aa = v[3] as SessionState
        val cp = v[4] as com.leaplink.app.transport.usb.carplay.CarPlaySessionState
        val ext = v[5] as com.leaplink.app.session.ExternalProjectionState
        val video = v[6] as VideoStats
        val now = System.currentTimeMillis()
        if (holder != activeHolder) {
            activeHolder = holder
            activeHolderSinceMs = now
            activeStreamingSinceMs = null
        }
        val external = holder == com.leaplink.app.session.ProjectionArbiter.Owner.CARLINKIT
        val info = ActiveProjection.build(
            ActiveProjection.Sources(
                holder = holder,
                cablePhoneName = cablePhone?.let { it.modelLabel.ifBlank { it.friendlyName } },
                // Só o nome informado depois que este dono pegou a projeção.
                reportedPhoneName = reported?.takeIf { it.atMs >= activeHolderSinceMs }?.name,
                androidAutoStreaming = aa == SessionState.STREAMING,
                androidAutoWirelessLive = v[7] as String != "usb" &&
                    (aa == SessionState.CONNECTED || aa == SessionState.STREAMING),
                carPlayWireless = carPlay?.isWireless == true,
                carPlayStreaming = com.leaplink.app.transport.usb.carplay.CarPlayUiState.isProjecting(cp),
                adapterStreaming = ext.streaming,
                adapterPhoneName = ext.phoneName,
                adapterPhoneProjects = ext.phoneProjects,
                adapterName = ext.adapterName,
                videoWidth = if (external) ext.videoWidth else video.width,
                videoHeight = if (external) ext.videoHeight else video.height,
                fps = if (external) 0f else video.fps,
                videoCodec = if (external) null else video.codecFormat,
                bitrateKbps = if (external) 0f else video.bitrateKbps,
                chosenPhone = v[8] as com.leaplink.app.session.ProjectionPhoneLabel.Chosen?,
            )
        ) ?: return@combine null
        if (!info.streaming) activeStreamingSinceMs = null
        else if (activeStreamingSinceMs == null) activeStreamingSinceMs = now
        info.copy(streamingSinceMs = activeStreamingSinceMs)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // Guards file-logging start/stop. Declared HERE (before the init blocks) and
    // eagerly initialized — NOT `by lazy` — because the always-log collector in
    // init { } can touch it synchronously during construction (DataStore emits
    // its cached value immediately), which raced the lazy delegate's own
    // initialization and NPE'd in the ViewModel constructor on the main thread
    // (launch-time crash, issue #44). Eager + early declaration removes the race.
    private val fileLogToggleLock = Any()

    init {
        registerTransportNetworkCallback()

        // O modo do gesto vale até a próxima transmissão: ao começar uma (AA em
        // STREAMING ou CarPlay dono da tela), volta o que está nas configurações.
        viewModelScope.launch {
            combine(sessionManager.sessionState, carPlayState) { aa, cp ->
                aa == SessionState.STREAMING ||
                    com.leaplink.app.transport.usb.carplay.CarPlayUiState.ownsScreen(cp)
            }.distinctUntilChanged().collect { transmitting ->
                if (transmitting && com.leaplink.app.video.DisplayModeOverride.mode.value != null) {
                    com.leaplink.app.video.DisplayModeOverride.clear()
                    OalLog.i("input", "display_mode override cleared: new transmission")
                }
            }
        }

        // Key remaps belong to this process-scoped input controller, not to an
        // individual AA protocol session. Keep it bound to DataStore so an
        // assignment replaces the live map immediately; Save & Reconnect only
        // restarts the AA protocol session and does not recreate this ViewModel.
        viewModelScope.launch {
            preferences.keyRemap.distinctUntilChanged()
                .collect { serialized ->
                    val map = KeyRemapParser.parse(serialized)
                    steeringWheelController.customKeyMap = map
                    OalLog.i(
                        "input",
                        "Applied custom key map update: count=${map.size} mappings=$map",
                    )
                }
        }

        // Attach the surface as soon as a decoder exists, in addition to the
        // state-change path below. Either one alone can miss: the state observer
        // needs a transition it may not see, and onSurfaceAvailable silently does
        // nothing when the decoder has not been created yet.
        // Hop to the ViewModel scope: the decoder is created on whichever thread
        // starts the session, and surface attach must not run there.
        sessionManager.onDecoderCreated = {
            viewModelScope.launch {
                attachPendingSurface()
                bindCurrentStatsCollectors()
            }
        }

        // Collect video and audio stats when streaming
        viewModelScope.launch {
            effectiveSessionState.collect { state ->
                // Attach pending surface when decoder becomes available
                if (state == SessionState.CONNECTED ||
                    state == SessionState.STREAMING) {
                    attachPendingSurface()
                }
                if (state == SessionState.STREAMING) {
                    bindCurrentStatsCollectors()
                }
                if (state != SessionState.CONNECTED && state != SessionState.STREAMING) {
                    _projectionStarted.value = false
                }
            }
        }
    }

    /** Bind the overlay to the current decoder/player, never a retired one. */
    private fun bindCurrentStatsCollectors() {
        videoStatsJob?.cancel()
        audioStatsJob?.cancel()
        _videoStats.value = VideoStats()
        _audioStats.value = AudioStats()
        sessionManager.videoStats?.let { statsFlow ->
            videoStatsJob = viewModelScope.launch {
                statsFlow.collect { stats ->
                    _videoStats.value = stats
                    if (stats.framesDecoded > 0) _projectionStarted.value = true
                }
            }
        }
        sessionManager.audioStats?.let { statsFlow ->
            audioStatsJob = viewModelScope.launch {
                statsFlow.collect { stats -> _audioStats.value = stats }
            }
        }
        DiagnosticLog.i(
            "video",
            "Stats collectors rebound: video=${sessionManager.videoStats != null} " +
                "audio=${sessionManager.audioStats != null}",
        )
    }

    @Volatile private var hasConnected = false
    /**
     * Set while a [connect] coroutine is between claiming the slot and
     * handing off to [SessionManager.start]. Prevents the parallel-connect
     * storm we saw in early logs (21 simultaneous connect() invocations
     * each running the full resolve pipeline).
     */
    @Volatile private var connectInFlight = false
    private var connectJob: Job? = null
    /** Throttle for the auto-reconnect collector (Car Hotspot mode). */
    @Volatile private var lastAutoReconnectAttemptMs: Long = 0L
    private val AUTO_RECONNECT_MIN_GAP_MS = 10_000L
    /**
     * mDNS-only grace window inside [resolveCarHotspotPhone]. mDNS is
     * passive and zero-cost, so we always give it a brief head-start
     * before kicking the active /24 sweep.
     */
    private val MDNS_GRACE_MS = 3_000L
    /**
     * "Head-start" grace given to the default phone when it isn't the
     * first one to surface in discovery. If a non-default known phone
     * shows up first, we wait this long for the default to also appear
     * before committing. Keeps the default winning in races where both
     * phones advertise within a small window of each other (common when
     * both companions are pre-warmed) without sacrificing fallback speed
     * when the default genuinely isn't going to arrive.
     */
    private val DEFAULT_HEAD_START_MS = 500L
    /**
     * Background sweep cadence while idle in Car Hotspot mode with a
     * default phone set. Covers two scenarios where mDNS alone wouldn't
     * surface the phone: (1) mid-drive session drops where mDNS is
     * filtered (e.g. AAOS 13 IPv6-only NSD), (2) car wake-from-sleep
     * before the WiFi callback fires. The sweep is fast (~400ms wall
     * time, 128-way parallel) and only runs while idle, so the cost is
     * negligible.
     */
    private val IDLE_SWEEP_INTERVAL_MS = 15_000L
    /**
     * Shorter sweep interval used briefly after a resolve failure (45s
     * give-up). Collapses the worst-case "phone joined the AP right after
     * we gave up" recovery time from ~15s to ~3s. Returns to the regular
     * cadence after [FAST_SWEEP_WINDOW_MS].
     */
    private val FAST_IDLE_SWEEP_INTERVAL_MS = 3_000L
    /** How long after a resolve failure we run the faster sweep cadence. */
    private val FAST_SWEEP_WINDOW_MS = 90_000L
    /** elapsedRealtime stamp of the last resolve failure, or 0 if none. */
    @Volatile private var lastResolveFailureMs: Long = 0L
    /**
     * Wake-gap threshold above which the in-memory active phone pick is
     * cleared so the persisted default phone re-wins. Anything past this is
     * presumed to be a "new visit to the car": mid-drive WiFi blips and brief
     * pauses are typically under 30s, while AAOS actually suspending the SoC
     * long enough to produce a >1 min gap means the user almost certainly
     * left the car (or the car genuinely powered down). Tunable from
     * always-USB-log captures once we have real wake-gap data.
     */
    private val LONG_WAKE_CLEAR_ACTIVE_PHONE_MS = 60_000L  // 1 minute
    /**
     * Consecutive auto-reconnect attempts after which we escalate to the
     * phone picker. Auto-reconnect with backoff is fine for short blips but
     * if we're this far in, the user needs to intervene (wrong phone,
     * companion not running, network change).
     *
     * Tuning: each TCP attempt is `CONNECT_TIMEOUT_MS` (5s) + `RETRY_DELAY_MS`
     * (3s) = 8s, so threshold=2 surfaces the picker ~16s after the user
     * gets in the car, vs ~24s at threshold=3. WiFi blips that come back
     * within 5-10s still ride out cleanly because the auto-reconnect
     * counter resets the moment a connection succeeds — even if the picker
     * has opened, the chooser-auto-close fix slams it shut on STREAMING.
     */
    private val PICKER_ESCALATION_THRESHOLD = 2
    /**
     * Minimum wake gap that should force an auto-reconnect re-arm. Short
     * pause/resume blips (sub-second) shouldn't trigger; anything that looks
     * like the head unit actually suspended should.
     */
    private val WAKE_AUTO_RECONNECT_MIN_GAP_MS = 3_000L

    /**
     * Cooldown held after a successful [doConnect] before [connectInFlight]
     * is released. sessionState transitions from IDLE → CONNECTING are not
     * always synchronous with start(); without this guard, the auto-reconnect
     * collector can fire a second [connect] mid-handshake and abort the
     * in-flight aasdk session with `AASDK Error 30` (OPERATION_ABORTED).
     */
    private val CONNECT_SETTLE_MS = 2_000L
    private val connectLock = Any()

    fun connect() {
        connect(overrideIp = null, wppRearmSource = null)
    }

    /**
     * Connect with an optional one-shot IP override (e.g. user picked a
     * specific phone in the Car Hotspot chooser). The override is captured
     * by-value here so a concurrent caller can't race on a shared field.
     */
    fun connect(overrideIp: String?) {
        connect(overrideIp = overrideIp, wppRearmSource = null)
    }

    private fun connectForWppRearm(source: String) {
        connect(overrideIp = null, wppRearmSource = source)
    }

    private fun connect(overrideIp: String?, wppRearmSource: String?, fromWirelessSelection: Boolean = false) {
        if ((wirelessSwitching && !fromWirelessSelection) || carPlay?.isRunning == true ||
            wirelessJob?.isActive == true && !fromWirelessSelection) return
        fun logWppRearmRejected(reason: String) {
            wppRearmSource?.let { source ->
                OalLog.i(TAG, "WPP rearm rejected: source=$source reason=$reason")
            }
        }

        // Open the chooser instead of auto-connecting when:
        //   - "Always ask" is on (Behavior 2), OR
        //   - No default phone is set yet (first-run or after Forget — the
        //     user hasn't told us which phone to prefer, so don't guess).
        // Explicit picks pass overrideIp and bypass this gate entirely.
        //
        // IMPORTANT: read these prefs via `.first()` instead of `.value` on
        // the stateIn StateFlows — the StateFlows seed an INITIAL VALUE
        // (empty / DEFAULT_*) before DataStore has actually emitted, so a
        // connect() called immediately after Activity creation (e.g. from
        // the projection screen's DisposableEffect) saw stale "no default
        // phone" and popped the chooser even when the user had a saved
        // default. DataStore's Flow guarantees the first emission carries
        // the persisted value, so awaiting it here is correct and cheap.
        if (overrideIp == null) {
            // Suppress auto-connect when ignition is known to be OFF/LOCK.
            // AAOS dispatches a "ghost wake" (onCreate → onPause → onStop)
            // ~2 minutes after ignition off; without this gate we burn the
            // full 45s "no IPv4 interface — awaiting WiFi" timeout into a
            // dead AP. Null state == unknown == don't block (covers genuine
            // cold starts before the Car API has reported a value).
            if (com.leaplink.app.input.IgnitionMonitor.isOffOrLocked()) {
                OalLog.i(
                    TAG,
                    "Auto-connect suppressed — ignition state = ${com.leaplink.app.input.IgnitionMonitor.ignitionState.value} " +
                        "(off ${com.leaplink.app.input.IgnitionMonitor.msSinceIgnitionOff()}ms ago)",
                )
                logWppRearmRejected("ignition-off")
                return
            }
            // Acquire the in-flight slot synchronously before suspending so
            // concurrent connect() callers don't all race past the gate.
            synchronized(connectLock) {
                if (hasConnected && sessionManager.sessionState.value != SessionState.IDLE) {
                    sessionManager.ensureClusterAlive()
                    logWppRearmRejected("session-not-idle")
                    return
                }
                if (connectInFlight) {
                    OalLog.d(TAG, "connect() ignored — another connect coroutine is already in flight")
                    logWppRearmRejected("connect-in-flight")
                    return
                }
                connectInFlight = true
                hasConnected = true
            }
            // IO: this block reaches SessionManager.start(), which does a
            // runBlocking DataStore read and brings up the whole session. On
            // Dispatchers.Main that is a UI-thread stall waiting on disk.
            connectJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                var settle = false
                try {
                    val mode = preferences.connectionMode.first()
                    // Both USB and WPP own their own connection path — neither
                    // needs the phone chooser, because there is no discovery step
                    // to disambiguate.
                    val transport = preferences.directTransport.first()
                    if (wppRearmSource != null &&
                        transport != AppPreferences.DIRECT_TRANSPORT_WPP
                    ) {
                        OalLog.i(TAG, "WPP rearm rejected: source=$wppRearmSource " +
                            "reason=transport-changed current=$transport")
                        return@launch
                    }
                    val usbMode = transport == AppPreferences.DIRECT_TRANSPORT_USB ||
                        transport == AppPreferences.DIRECT_TRANSPORT_WPP
                    if (!usbMode && mode == AppPreferences.CONNECTION_MODE_CAR_HOTSPOT) {
                        val defaultId = preferences.defaultPhoneId.first()
                        val askMode = preferences.alwaysAskPhone.first()
                        val noDefault = defaultId.isBlank()
                        if (noDefault || askMode) {
                            val reason = when {
                                askMode && noDefault -> "always-ask + no default"
                                askMode -> "always-ask is on"
                                else -> "no default phone set"
                            }
                            OalLog.i(TAG, "Opening chooser instead of auto-connecting: $reason")
                            _showPhoneChooser.value = true
                            phoneDiscovery.start()
                            return@launch
                        }
                    }
                    doConnect(overrideIp = null, wppRearmSource = wppRearmSource)
                    settle = true
                } catch (e: Exception) {
                    wppRearmSource?.let { source ->
                        OalLog.e(TAG, "WPP rearm outcome: source=$source " +
                            "ownerInstalled=false error=${e.message}")
                    }
                    OalLog.e(TAG, "connect() failed: ${e.message}")
                } finally {
                    // Hold the in-flight slot briefly so sessionState has
                    // time to transition out of IDLE — otherwise a second
                    // auto-reconnect edge (mDNS resolved + sweep result)
                    // can race past the state guard mid-handshake and tear
                    // down the in-flight session with AASDK Error 30.
                    try { if (settle) kotlinx.coroutines.delay(CONNECT_SETTLE_MS) }
                    finally { connectInFlight = false }
                }
            }
            return
        }

        // Explicit override (chooser tap) — bypass the chooser-open gate and
        // run the connect pipeline directly.
        synchronized(connectLock) {
            if (hasConnected && sessionManager.sessionState.value != SessionState.IDLE) {
                sessionManager.ensureClusterAlive()
                return
            }
            if (connectInFlight) {
                OalLog.d(TAG, "connect() ignored — another connect coroutine is already in flight")
                return
            }
            connectInFlight = true
            hasConnected = true
        }
        connectJob = viewModelScope.launch {
            var settle = false
            try {
                doConnect(overrideIp)
                settle = true
            } catch (e: Exception) {
                OalLog.e(TAG, "connect() failed: ${e.message}")
            } finally {
                try { if (settle) kotlinx.coroutines.delay(CONNECT_SETTLE_MS) }
                finally { connectInFlight = false }
            }
        }
    }

    /**
     * Inner connect — assumes the in-flight slot is already claimed and the
     * chooser-open gate has been cleared. Reads all remaining settings and
     * hands off to SessionManager.start.
     */
    private suspend fun doConnect(
        overrideIp: String?,
        wppRearmSource: String? = null,
    ) {
            val autoVideo = com.leaplink.app.video.VideoAutoConfigurator.detect(getApplication())
            val codec = autoVideo.codec
            val seedIdrThresholds = preferences.seedIdrThresholds.first()
            val micSrc = preferences.micSource.first()
            val scalingMode = preferences.videoScalingMode.first()
            val hotspotSsid = preferences.hotspotSsid.first()
            val hotspotPassword = preferences.hotspotPassword.first()
            val directTransport = preferences.directTransport.first()
            val wppInterfaceName = preferences.wppApInterface.first()
            if (directTransport == AppPreferences.DIRECT_TRANSPORT_WPP) {
                phoneDiscovery.setInterfaceConstraint(wppInterfaceName)
            } else {
                phoneDiscovery.setInterfaceConstraint(null)
            }
            wppRearmSource?.let {
                val rejection = WppWakeReconnectPolicy.preStartRejection(
                    wppSelectedNow = directTransport == AppPreferences.DIRECT_TRANSPORT_WPP,
                    ignitionOff = com.leaplink.app.input.IgnitionMonitor.isOffOrLocked(),
                    sessionIdle = sessionManager.sessionState.value == SessionState.IDLE,
                    currentWppOwnerPresent = sessionManager.hasCurrentWppOwner(),
                )
                if (rejection != null) {
                    OalLog.i(TAG, "WPP rearm rejected: source=$wppRearmSource reason=$rejection")
                    return
                }
            }
            // Resolução escolhida pelo usuário: o teto da negociação.
            val videoAutoNeg = com.leaplink.app.video.AndroidAutoResolution.autoNegotiate(preferences.videoAutoNegotiate.first())
            val aaRes = com.leaplink.app.video.AndroidAutoResolution.resolutionFor(autoVideo.resolution)
            val aaDpi = preferences.aaDpi.first()
            val aaAutoDpi = preferences.aaAutoDpi.first()
            OalLog.i(TAG, "Connect with aaDpi=$aaDpi (auto=$aaAutoDpi) aaRes=$aaRes codec=$codec autoNeg=$videoAutoNeg")
            val aaWM = preferences.aaWidthMargin.first()
            val aaHM = preferences.aaHeightMargin.first()
            val aaPA = preferences.aaPixelAspect.first()
            val aaTargetLayoutDp = preferences.aaTargetLayoutWidthDp.first()
            val aaViewDistMm = preferences.aaViewingDistanceMm.first()
            val aaDecAddDepth = preferences.aaDecoderAdditionalDepth.first()
            val aaAutoM = preferences.aaAutoMargins.first()
            val videoFps = autoVideo.fps
            val galVersion = preferences.galVersion.first()
            val driveSide = preferences.driveSide.first()
            val hideClock = preferences.hideAaClock.first()
            val hideSignal = preferences.hidePhoneSignal.first()
            val hideBattery = preferences.hideBatteryLevel.first()

            // Safe area insets
            val saTop = preferences.safeAreaTop.first()
            val saBottom = preferences.safeAreaBottom.first()
            val saLeft = preferences.safeAreaLeft.first()
            val saRight = preferences.safeAreaRight.first()

            // Load volume offsets
            val volMedia = preferences.volumeOffsetMedia.first()
            val volNav = preferences.volumeOffsetNavigation.first()
            val volAssistant = preferences.volumeOffsetAssistant.first()

            // Load manual IP for emulator testing
            val manualIpEnabled = preferences.manualIpEnabled.first()
            val manualIpFromPrefs = if (manualIpEnabled) preferences.manualIpAddress.first().takeIf { it.isNotBlank() } else null

            // Resolve the effective IP for this connect attempt:
            //   1. Explicit [overrideIp] from the Car Hotspot chooser wins.
            //   2. In Car Hotspot mode, look up the default (or first
            //      currently-discovered) phone via [phoneDiscovery] and use
            //      its IP. If discovery hasn't surfaced anything yet, wait
            //      briefly before giving up.
            //   3. Fall back to the persistent manual-IP setting.
            val mode = preferences.connectionMode.first()
            // USB and WPP both short-circuit wireless resolution entirely: no
            // mDNS grace, no UDP broadcast, no /24 sweep.
            //   USB — the phone is on the cable and UsbConnectionManager owns it.
            //   WPP — the phone connects INBOUND to our advertised {ip, port}
            //         after the Bluetooth handshake, so there is nothing to
            //         discover and sweeping would just burn 20s before the
            //         listener is even bound.
            val skipWirelessResolve = directTransport == AppPreferences.DIRECT_TRANSPORT_USB ||
                directTransport == AppPreferences.DIRECT_TRANSPORT_WPP
            val carHotspotPhone = if (!skipWirelessResolve &&
                overrideIp == null && mode == AppPreferences.CONNECTION_MODE_CAR_HOTSPOT) {
                // Long budget: with directed probing (no /24 sweep) this is
                // cheap — just one TCP probe per known IP every
                // [WARM_CACHE_RETRY_GAP_MS]. The user's guidance is to set a
                // static IP on the phone for the car's WiFi; once that's done
                // we want to keep retrying the known IP rather than nag the
                // user with a chooser. If the AP genuinely re-leased a new
                // IP, the user can press Scan in the chooser.
                //
                // Budget shortened from 45s → 20s: auto-recovery (ignition-ON
                // edge + fast idle sweep) typically lands within ~5s of
                // giveup anyway, so a long initial wait only delays the
                // first successful retry. We still cover the common
                // "phone joins AP shortly after car-on" case.
                resolveCarHotspotPhone(timeoutMs = 20_000)
            } else null
            val carHotspotIp: String? = carHotspotPhone?.let { phone ->
                // Append the discovered port if it differs from the canonical
                // companion port. Production phones all use 5277 so this is
                // usually a no-op; the debug discovery-injection broadcast
                // can specify other ports for emulator-via-USB testing.
                val host = phone.host ?: return@let null
                if (phone.port != 0 && phone.port != com.leaplink.app.transport.hotspot.TcpConnector.COMPANION_PORT) {
                    "$host:${phone.port}"
                } else {
                    host
                }
            }
            val manualIp = overrideIp ?: carHotspotIp ?: manualIpFromPrefs
            // WPP never has an IP to dial — the phone connects to US — so the
            // Car-Hotspot "couldn't resolve a phone, give up" branch below must
            // not run, or the session returns before startWpp() can bind the
            // listener and the advertised port stays dead.
            if (mode == AppPreferences.CONNECTION_MODE_CAR_HOTSPOT && !skipWirelessResolve) {
                OalLog.i(
                    TAG,
                    "Car Hotspot connect: overrideIp=$overrideIp resolved=$carHotspotIp final=$manualIp",
                )
                // Track which phone we're dialing so the chooser can show
                // the ACTIVE badge correctly. Explicit picks set this in
                // selectCarHotspotPhone; auto-connect sets it here.
                if (overrideIp == null && carHotspotPhone != null) {
                    val pickedId = carHotspotPhone.phoneId
                    if (!pickedId.isNullOrBlank()) {
                        _activePhoneId.value = pickedId
                    }
                }
                // Resolve failed. Don't open the chooser yet — the periodic
                // sweep + WiFi onAvailable callbacks + ignition-ON edge keep
                // retrying behind the scenes, and the user is most often
                // just "phone hasn't joined the AP yet" on a fresh car-on.
                // We leave the existing reconnect-attempt machinery to
                // escalate to the chooser via PICKER_ESCALATION_THRESHOLD
                // only if recovery genuinely fails to land. Set the message
                // for whenever the chooser does eventually open, and update
                // the status banner so the UI reflects the wait.
                if (carHotspotPhone == null && manualIp == null) {
                    val defaultName = try {
                        knownPhonesStore.phones.first()
                            .firstOrNull { it.phoneId == defaultPhoneId.value }
                            ?.friendlyName
                    } catch (_: Exception) { null }
                    val who = defaultName ?: "your phone"
                    val noIface = !phoneDiscovery.hasAnyIpv4Interface()
                    val wppMode = preferences.directTransport.first() ==
                        AppPreferences.DIRECT_TRANSPORT_WPP
                    _carHotspotChooserMessage.value = if (wppMode) {
                        // Tapping a phone still dials it — that is the recovery
                        // path when a session is stuck, and it is worth keeping.
                        //
                        // But discovery finds every phone on the network running
                        // the companion, and only the Bluetooth-connected one can
                        // actually project: Android Auto is started by that
                        // phone's own Bluetooth handshake. Dialling any other one
                        // opens a socket whose Android Auto never arrives.
                        //
                        // We cannot change which phone that is — connect() and
                        // setActiveDevice() are both @SystemApi +
                        // BLUETOOTH_PRIVILEGED — so name the retry for what it is
                        // and point at where the switch actually happens.
                        "Tap a phone to retry the connection to it. Note that Android Auto " +
                            "only starts on the phone that is currently connected to this car " +
                            "over Bluetooth — to project from a different phone, switch it in " +
                            "the car's Bluetooth settings first."
                    } else if (noIface) {
                        "Waiting for the car's WiFi network. Make sure the car hotspot is on " +
                            "(or that this head unit is connected to your phone's hotspot). " +
                            "We'll reconnect automatically as soon as it's available."
                    } else {
                        "Couldn't reach $who. Verify it's connected to this car's WiFi and the companion app is started. " +
                            "If the connection looks good, tap your phone again. If its IP changed, press Scan."
                    }
                    OalLog.w(
                        TAG,
                        if (noIface) "Car Hotspot resolve gave up after 20s \u2014 no IPv4 interface, retrying silently"
                        else "Car Hotspot resolve gave up after 20s \u2014 retrying silently (auto-recovery handles it)",
                    )
                    // Mark a recent failure so the idle sweep cadence
                    // tightens for the next ~90s. Helps the auto-recovery
                    // land in ~5s instead of waiting up to 15s.
                    lastResolveFailureMs = SystemClock.elapsedRealtime()
                    return
                }
            }

            // Load default phone name for auto-connect
            val defaultPhone = preferences.defaultPhoneName.first()
            sessionManager.setDefaultPhoneName(defaultPhone)

            // fmuniz PR #12: both manual and automatic DPI need the stable area
            // between the system bars, rather than the first full-window measure.
            // Auto-DPI also needs the renderer's measured size. Starting before
            // Compose has measured ships the user's MANUAL dpi to the phone
            // instead, and the projected UI comes up at the wrong scale until
            // something forces a rebuild — measured 2026-08-11, dpi=175 on the
            // first two sessions after launch and 131 on every one after.
            if (!sessionManager.awaitRenderRect()) {
                OalLog.w(TAG, "Renderer did not report a stable area within 3s — starting with " +
                        "the last available geometry; layout may be wrong until reconnect")
            }

            sessionManager.start(
                codecPreference = codec,
                micSourcePreference = micSrc,
                scalingMode = scalingMode,
                directTransport = directTransport,
                wppInterfaceName = wppInterfaceName,
                hotspotSsid = hotspotSsid,
                hotspotPassword = hotspotPassword,
                videoAutoNegotiate = videoAutoNeg,
                aaResolution = aaRes,
                aaDpi = aaDpi,
                aaAutoDpi = aaAutoDpi,
                aaWidthMargin = aaWM,
                aaHeightMargin = aaHM,
                aaPixelAspect = aaPA,
                aaTargetLayoutWidthDp = aaTargetLayoutDp,
                aaViewingDistanceMm = aaViewDistMm,
                aaDecoderAdditionalDepth = aaDecAddDepth,
                aaAutoMargins = aaAutoM,
                videoFps = videoFps,
                driveSide = driveSide,
                hideClock = hideClock,
                hideSignal = hideSignal,
                hideBattery = hideBattery,
                volumeOffsetMedia = volMedia,
                volumeOffsetNavigation = volNav,
                volumeOffsetAssistant = volAssistant,
                manualIpAddress = manualIp,
                safeAreaTop = saTop,
                safeAreaBottom = saBottom,
                safeAreaLeft = saLeft,
                safeAreaRight = saRight,
                galVersion = galVersion,
                wppRearmSource = wppRearmSource,
                seedIdrThresholds = seedIdrThresholds,
            )
    }

    /**
     * Force reconnect — used by "Save & Connect" button in Settings and
     * other manual reconnect triggers.
     *
     * Stops cleanly and re-runs the full connect pipeline. In Car Hotspot
     * mode that pipeline already starts with a warm-cache probe (Phase 0
     * of [resolveCarHotspotPhone]) so reconnects are sub-second when the
     * AP re-leased the same IP, and fall through gracefully when it
     * didn't. **Don't** pass a cached IP as overrideIp here: if the IP
     * is stale, [TcpConnector] will retry forever on it because manualIp
     * mode has no fallback.
     */
    /**
     * Traz a imagem do celular de volta depois de um "Sair" na gaveta do AA.
     *
     * Nao reconecta nada: a sessao nunca caiu. So avisamos o celular que a
     * tela voltou a ser dele (VIDEO_FOCUS_PROJECTED).
     */
    fun resumeProjection() {
        sessionManager.setProjectionFocus(true)
    }

    /**
     * Botao "Reconectar".
     *
     * Derruba a sessao e sobe outra. Quando o celular ja esta em modo
     * acessorio, derrubar e subir nao basta: do lado dele a sessao anterior
     * ficou encerrada e ele so recomeca o handshake depois de uma
     * reenumeracao — foi por isso que, em campo (07/10/2026), este botao
     * "nao fazia nada" e so desplugar o cabo resolvia. Entao pedimos a
     * reenumeracao aqui, no toque do usuario, antes de reconectar.
     *
     * Nem todo aparelho honra o pedido; quando ignora, seguimos com a
     * reconexao normal, que e exatamente o que o botao fazia antes.
     */
    fun reconnect() {
        // Com o motor externo na tela, "reconectar" é dele.
        externalOwner()?.let {
            OalLog.i(TAG, "reconnect(): restarting the external projection (${it.protocol})")
            it.reconnect()
            return
        }
        // Com o CarPlay na tela, "reconectar" é dele: o Android Auto nem está em sessão.
        if (carPlay != null && com.leaplink.app.transport.usb.carplay.CarPlayUiState.ownsScreen(carPlayState.value)) {
            OalLog.i(TAG, "reconnect(): restarting the CarPlay session")
            carPlay.restart()
            return
        }
        if (androidP2p != null) {
            com.leaplink.app.transport.bluetooth.AaWirelessBtControl.selectedBluetoothAddress?.let {
                connectWirelessPhone(it)
                return
            }
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            OalLog.i(TAG, "reconnect(): tearing down current session")
            sessionManager.stop()
            hasConnected = false
            val reenumerating = com.leaplink.app.transport.usb.UsbConnectionManager
                .forceReenumeration()
            if (reenumerating) {
                OalLog.i(TAG, "reconnect(): accessory restart accepted — waiting for re-attach")
                // O attach chega por broadcast e o transporte conecta sozinho.
                // Ainda assim seguimos para connect(): se o aparelho ignorar o
                // pedido e nao reenumerar, ninguem mais tentaria.
                kotlinx.coroutines.delay(1500)
            }
            connect(overrideIp = null)
        }
    }

    /** O botão de reiniciar o aparelho do motor externo (o "Reset" do AutoKit). */
    fun resetExternalDevice() {
        val external = com.leaplink.app.session.ExternalProjectionRegistry.current.value ?: return
        OalLog.i(TAG, "resetExternalDevice(): ${external.protocol}")
        external.resetDevice()
    }

    fun disconnect() {
        // stop() closes the native transport, which blocks until the native side
        // releases its lock. viewModelScope is Dispatchers.Main, so this was the
        // UI thread sitting inside JNI teardown — five archived ANRs have
        // "JniTransport stopping" as their last main-thread line.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            teardownMutable.value = true
            try { sessionManager.stop() } finally { teardownMutable.value = false }
        }
    }

    // --- Multi-phone: Phone Chooser ---

    /**
     * Live phone discovery for Car Hotspot mode. Runs mDNS passively while
     * projection is visible; sweep is on-demand from the chooser UI. Results
     * carry source tags ([PhoneDiscovery.Source.MDNS] / SWEEP / BOTH) so the
     * UX can show which mechanism worked.
     */
    private val phoneDiscovery = com.leaplink.app.transport.PhoneDiscovery.getInstance(application)
    val carHotspotPhones: StateFlow<List<com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone>> =
        phoneDiscovery.phones
    val carHotspotSweepActive: StateFlow<Boolean> = phoneDiscovery.isSweeping
    val carHotspotSweepProgress: StateFlow<String> = phoneDiscovery.sweepProgress

    /**
     * Current connection mode: phone-hotspot (default) or car-hotspot.
     * Drives whether the multi-phone UX is exposed in the projection screen.
     */
    val connectionMode: StateFlow<String> = preferences.connectionMode.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppPreferences.DEFAULT_CONNECTION_MODE,
    )

    /**
     * True when the user has selected the USB (AOAv2) transport.
     *
     * `directTransport` and `connectionMode` are independent preferences, and
     * historically only `AasdkSession` branched on the former — every wireless
     * behaviour in this ViewModel gated on `connectionMode`, which stays
     * `car_hotspot` while USB is selected. The result (car app 0.1.371,
     * 2026-07-27): in USB mode the app still ran mDNS discovery, the UDP
     * broadcast, the /24 sweep, the "no default phone" chooser gate (20s of
     * dead time before the USB session even started) and, worst of all, fired
     * `src=SWEEP` wireless auto-connects on top of a live USB session.
     *
     * The Settings help text already promises the correct behaviour — "The
     * Wi-Fi connection mode below is ignored" — so every wireless trigger now
     * consults this flow first.
     */
    /**
     * True when the active transport owns its own connection path and needs no
     * wireless discovery — USB (cable) or WPP (phone dials in to us).
     *
     * Named for its original USB-only meaning; it now gates every "should we go
     * looking for a phone" code path, so WPP must be included or the app burns
     * UDP broadcasts and /24 sweeps while waiting for an inbound connection.
     */
    val usbTransportActive: StateFlow<Boolean> = preferences.directTransport
        .map {
            it == AppPreferences.DIRECT_TRANSPORT_USB ||
                it == AppPreferences.DIRECT_TRANSPORT_WPP
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            AppPreferences.DEFAULT_DIRECT_TRANSPORT == AppPreferences.DIRECT_TRANSPORT_USB,
        )

    /**
     * True when wireless phone discovery / auto-connect should run at all.
     * Car Hotspot mode drives the multi-phone UX, but USB overrides it.
     */
    private val wirelessDiscoveryEnabled: Boolean
        get() = !usbTransportActive.value &&
            connectionMode.value == AppPreferences.CONNECTION_MODE_CAR_HOTSPOT

    /** Persistent known-phones list, surfaced for the chooser + settings. */
    val knownPhones: StateFlow<List<KnownPhone>> = knownPhonesStore.phones.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList(),
    )

    /** Currently-preferred phone_id (empty string = no default set). */
    val defaultPhoneId: StateFlow<String> = preferences.defaultPhoneId.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppPreferences.DEFAULT_DEFAULT_PHONE_ID,
    )

    /**
     * Whether the user has opted out of auto-connecting to the saved default
     * phone (Behavior 2). When true, the chooser is shown on connect even if
     * a default exists.
     */
    val alwaysAskPhone: StateFlow<Boolean> = preferences.alwaysAskPhone.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppPreferences.DEFAULT_ALWAYS_ASK_PHONE,
    )

    /** True while the car app is tearing down + redialing for a phone switch. */
    private val _carHotspotSwitching = MutableStateFlow(false)
    val carHotspotSwitching: StateFlow<Boolean> = _carHotspotSwitching.asStateFlow()

    /** Stashed WiFi callback so we can unregister in onCleared. */
    private var wifiAvailableCallback: ConnectivityManager.NetworkCallback? = null

    /**
     * High-level Car Hotspot connection status surfaced to the projection
     * screen so the user always knows what's happening when streaming
     * isn't yet active. Distinct from [SessionState] because it captures
     * pre-session phases (scanning, picking, no default set).
     */
    enum class CarHotspotStatus {
        /** Car Hotspot mode isn't selected, no banner needed. */
        INACTIVE,
        /** Need user to pick a phone (no default set, or "always ask"). */
        AWAITING_USER_PICK,
        /** Searching the network — mDNS + sweep in flight. */
        SEARCHING,
        /** Tearing down + dialing a different phone. */
        SWITCHING,
        /** Found the phone, AA handshake in progress. */
        CONNECTING,
        /** AA streaming. */
        STREAMING,
        /** Discovery cycle finished without finding the default phone. */
        PHONE_NOT_FOUND,
    }
    private val _carHotspotStatus = MutableStateFlow(CarHotspotStatus.INACTIVE)
    val carHotspotStatus: StateFlow<CarHotspotStatus> = _carHotspotStatus.asStateFlow()
    /** Optional human-readable detail line under the headline status. */
    private val _carHotspotStatusDetail = MutableStateFlow<String?>(null)
    val carHotspotStatusDetail: StateFlow<String?> = _carHotspotStatusDetail.asStateFlow()

    /**
     * Last phone_id we deliberately dialed via the Car Hotspot flow. Used by
     * the chooser UI to mark the ACTIVE phone reliably (vs. comparing by
     * friendly_name, which is user-editable and not unique).
     */
    private val _activePhoneId = MutableStateFlow<String?>(null)
    val activePhoneId: StateFlow<String?> = _activePhoneId.asStateFlow()

    init {
        // Resolve the projection overlay's "connected phone" label from
        bluetoothBrowser.onConnectedPhone = { wakeWirelessSelection() }
        viewModelScope.launch {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                if (bluetoothBrowser.missingObservationPermissions().isEmpty()) runCatching { bluetoothBrowser.refresh(scan = false) }
                wakeWirelessSelection()
                kotlinx.coroutines.delay(if (carPlay?.isRunning == true || sessionManager.sessionState.value == SessionState.STREAMING) 8_000 else 2_000)
            }
        }
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(savedWirelessPhones, nearbyBluetoothPhones,
                sessionManager.sessionState, carPlayState, com.leaplink.app.session.AutoConnect.requests) { _, _, _, _, _ -> Unit }
                .collect { wakeWirelessSelection() }
        }
        viewModelScope.launch {
            for (wake in wirelessWake) {
                val candidates = nearbyBluetoothPhones.value
                wirelessReconnectPolicy.observe(candidates)
                if (wirelessJob?.isActive == true && wirelessAttemptAutomatic && androidP2p != null &&
                    !projectionStarted.value && com.leaplink.app.session.AutoConnect.phoneOnUsb(getApplication())) {
                    DiagnosticLog.i("connection", "WAA pending cancelled: cable arrived before projection; restoring USB standby")
                    wirelessJob?.cancel()
                    continue
                }
                val aaHandoff = androidP2p != null && sessionManager.currentWirelessAdmission != null &&
                    com.leaplink.app.transport.bluetooth.AaWirelessBtControl.lastValidatedBluetoothAddress
                        .equals(wirelessAttemptAddress, true)
                if (wirelessJob?.isActive == true && wirelessAttemptRequiresBluetooth && carPlay?.wirelessProjecting != true &&
                    carPlay?.wirelessHandoffInProgress != true &&
                    !aaHandoff &&
                    sessionManager.sessionState.value != SessionState.STREAMING && candidates.none {
                        it.address.equals(wirelessAttemptAddress, true) && it.connected && it.bonded }) {
                    DiagnosticLog.i("connection", "wireless pending cancelled: selected Bluetooth disconnected")
                    wirelessJob?.cancel()
                    continue
                }
                if (wirelessJob?.isActive == true || wirelessSwitching || connectInFlight || carPlay?.isRunning == true ||
                    sessionManager.sessionState.value !in setOf(SessionState.IDLE, SessionState.ERROR)) continue
                wirelessProjectionAddress?.let {
                    wirelessReconnectPolicy.failed(it, SystemClock.elapsedRealtime())
                    wirelessProjectionAddress = null
                }
                if (!com.leaplink.app.access.VinAccess.allowed ||
                    wirelessPermissions().isNotEmpty() ||
                    com.leaplink.app.input.IgnitionMonitor.isOffOrLocked() ||
                    com.leaplink.app.session.AutoConnect.phoneOnUsb(getApplication())) continue
                wirelessReconnectPolicy.select(savedWirelessPhones.value, candidates, SystemClock.elapsedRealtime())?.let {
                    DiagnosticLog.i("connection", "wireless automatic selected=${it.address} protocol=${it.protocol} priority=most_recent_connected")
                    connectWirelessPhone(it.address, automatic = true)
                }
            }
        }
        // O toque no iPhone sem fio desliga a espera do cabo (sessionManager.stop()); o
        // invokeOnCompletion da tentativa só a religa se o sem fio não chegou a projetar.
        // Terminada a sessão sem fio, ou plugado um aparelho sem espera, religa (teste57:
        // o iPhone plugado depois de parar o CarPlay sem fio ficou sem resposta).
        viewModelScope.launch {
            var wasRunning = false
            carPlayState.collect { state ->
                val running = state !is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Idle &&
                    state !is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Failed &&
                    state !is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Blocked &&
                    state != com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Stopped
                if (wasRunning && !running) restoreCableStandby("carplay_ended")
                wasRunning = running
            }
        }
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(wirelessBusyMutable, teardownMutable, carPlayState,
                sessionManager.sessionState) { attempt, teardown, cp, aa ->
                val carPlayConnecting = cp is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Starting ||
                    cp is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.AwaitingVpnConsent ||
                    (cp is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Active &&
                        cp.media != com.leaplink.app.transport.usb.carplay.CarPlayMediaProgress.PROJECTING)
                val aaConnecting = aa == SessionState.CONNECTING || aa == SessionState.CONNECTED
                val projecting = com.leaplink.app.transport.usb.carplay.CarPlayUiState.isProjecting(cp) ||
                    aa == SessionState.STREAMING
                (attempt || teardown || carPlayConnecting || aaConnecting) to projecting
            }.collect { (busy, projecting) ->
                connectionInProgressMutable.value = busy
                // A escolha manual vale enquanto conecta ou projeta; depois, mais um tempo.
                if (!busy && !projecting && manualChoiceHoldUntil == Long.MAX_VALUE) {
                    manualChoiceHoldUntil = SystemClock.elapsedRealtime() + MANUAL_CHOICE_HOLD_MS
                }
            }
        }
        viewModelScope.launch {
            com.leaplink.app.transport.usb.UsbConnectionManager.attachWithoutStandby.collect { device ->
                restoreCableStandby("usb_attach device=$device")
            }
        }
        viewModelScope.launch {
            com.leaplink.app.transport.usb.UsbConnectionManager.attachIntents.collect { device ->
                handOffWirelessToCable(device)
            }
        }
        viewModelScope.launch {
            sessionManager.sessionState.collect { state ->
                if ((state == SessionState.IDLE || state == SessionState.ERROR) && androidP2p != null &&
                    sessionManager.currentWirelessAdmission == null && wirelessJob?.isActive != true) {
                    val manager = androidP2p
                    val owner = androidP2pAdmission
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        // IDLE is published before native teardown finishes. The
                        // lifecycle mutex inside this call is the completion barrier.
                        owner?.let { sessionManager.stopWirelessIfOwned(it) }
                        releaseAndroidP2p(manager)
                    }
                }
            }
        }
        // whatever we currently know: prefer the live mDNS friendly_name for
        // [_activePhoneId], fall back to the known-phones store entry, and
        // null out when no phone is active. Recomputes when any of the three
        // inputs change. Must live in this init block (not the earlier one)
        // because phoneDiscovery and _activePhoneId are declared between the
        // two init blocks and Kotlin initializes properties in declaration
        // order.
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                _activePhoneId,
                phoneDiscovery.phones,
                knownPhonesStore.phones,
            ) { activeId, discovered, known ->
                if (activeId.isNullOrBlank()) return@combine null
                discovered.firstOrNull { it.phoneId == activeId }?.friendlyName
                    ?: known.firstOrNull { it.phoneId == activeId }?.friendlyName
            }.collect { name -> _phoneName.value = name }
        }

        // Continuously run mDNS discovery while in Car Hotspot mode. This
        // keeps `knownPhones` "online" status fresh and lets the floating
        // switcher button surface phones the moment they appear on the AP.
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                connectionMode,
                usbTransportActive,
            ) { mode, usb -> mode to usb }
                .collect { (mode, usb) ->
                    if (!usb && mode == AppPreferences.CONNECTION_MODE_CAR_HOTSPOT) {
                        phoneDiscovery.start()
                    } else {
                        // USB transport: the phone is on the cable, there is
                        // nothing to discover. Keep mDNS/sweep off entirely.
                        phoneDiscovery.stop()
                    }
                }
        }
        // WPP: bind the inbound listener as soon as the transport is selected.
        //
        // Every other transport has an event that starts the session — discovery
        // resolving a phone (hotspot) or a cable attach (USB). WPP has neither:
        // the phone connects INBOUND to the {ip, port} we advertised over
        // Bluetooth, so the socket must already be listening before there is
        // anything to react to. Waiting for a trigger here is circular, and is
        // why an earlier revision advertised a port with nothing bound to it.
        //
        // So treat "transport == wpp" itself as the trigger: start the session,
        // which binds the listener and then idles until the phone arrives.
        viewModelScope.launch {
            preferences.directTransport
                .map { it == AppPreferences.DIRECT_TRANSPORT_WPP }
                .distinctUntilChanged()
                .collect { isWpp ->
                    if (com.leaplink.app.FeatureFlags.WAA_DIRECT) {
                        if (!isWpp && wirelessJob?.isActive != true && carPlay?.isRunning != true &&
                            sessionManager.sessionState.value == SessionState.IDLE) {
                            hasConnected = false
                            connect()
                        }
                        return@collect // Selection owns WAA startup; never resurrect an old companion session.
                    }
                    if (!isWpp) return@collect
                    if (sessionManager.sessionState.value != SessionState.IDLE) return@collect
                    if (connectInFlight) return@collect
                    OalLog.i(TAG, "WPP transport selected — binding inbound listener")
                    hasConnected = false
                    connect()
                }
        }
        // Debug aid for emulator testing: when manualIpEnabled is on, inject
        // a synthetic resolved phone into PhoneDiscovery so the picker /
        // auto-reconnect / IP-cache flows exercise the same code paths as
        // the car. The AVD's 10.0.2.0/24 NAT prevents real discovery from
        // ever surfacing a phone on the host's WiFi, but outbound TCP to a
        // home-WiFi IP still works (NAT'd through the host). On real
        // hardware the user shouldn't have manualIpEnabled on, so this is
        // a no-op there.
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                preferences.manualIpEnabled,
                preferences.manualIpAddress,
            ) { enabled, ip -> if (enabled && ip.isNotBlank()) ip else "" }
                .distinctUntilChanged()
                .collect { ip ->
                    if (ip.isNotBlank()) {
                        phoneDiscovery.injectDebugPhone(host = ip)
                    }
                }
        }
        // Auto-touch known phones as their identity becomes visible. We
        // distinct on (id, name, host) tuple so identical successive
        // emissions don't drive any DataStore writes (KnownPhonesStore.touch
        // also throttles by lastSeen, but cutting off here saves the
        // suspend round-trip entirely).
        viewModelScope.launch {
            phoneDiscovery.phones
                .map { list ->
                    list.mapNotNull { p ->
                        val id = p.phoneId
                        if (id.isNullOrBlank()) null
                        else id to (p.friendlyName ?: "")
                    }.toSet()
                }
                .distinctUntilChanged()
                .collect { tuples ->
                    if (!wirelessDiscoveryEnabled) return@collect
                    tuples.forEach { (id, name) ->
                        knownPhonesStore.touch(
                            phoneId = id,
                            friendlyName = name.takeIf { it.isNotBlank() },
                        )
                    }
                }
        }
        // Clear the in-memory active-phone pick on a long wake gap. The pick
        // sticks across mid-drive WiFi blips and short pit-stops (intentional:
        // "I picked phone B for this drive"), but a long sleep gap proxies for
        // "user left the car / fresh visit," after which the default phone
        // should win again. Threshold tuned conservatively — see
        // [LONG_WAKE_CLEAR_ACTIVE_PHONE_MS].
        viewModelScope.launch {
            sessionManager.wakeEvents.collect { event ->
                if (event.gapMs >= LONG_WAKE_CLEAR_ACTIVE_PHONE_MS &&
                    _activePhoneId.value != null) {
                    OalLog.i(
                        TAG,
                        "Wake gap ${event.gapMs}ms ≥ ${LONG_WAKE_CLEAR_ACTIVE_PHONE_MS}ms — " +
                            "clearing active phone pick (reason=${event.reason})",
                    )
                    _activePhoneId.value = null
                }
                // Force-kick session ownership on wake. WPP is deliberately
                // independent of the legacy phone picker and IP discovery: the
                // Bluetooth dial-back cannot happen until this car first binds
                // its listener and publishes SDP. Requiring a discovered default
                // here produced a 78s owner-less wait in one wake and no owner at
                // all in the next capture.
                val wppSelected = preferences.directTransport.first() ==
                    AppPreferences.DIRECT_TRANSPORT_WPP
                val shouldKick = event.gapMs >= WAKE_AUTO_RECONNECT_MIN_GAP_MS &&
                    WppWakeReconnectPolicy.shouldKickWake(
                        wppSelected = wppSelected,
                        wirelessDiscoveryEnabled = wirelessDiscoveryEnabled,
                        alwaysAskPhone = alwaysAskPhone.value,
                        defaultPhonePresent = defaultPhoneId.value.isNotBlank(),
                        resolvedPhonePresent = phoneDiscovery.phones.value.any { it.isResolved },
                        connectInFlight = connectInFlight,
                        sessionIdle = sessionManager.sessionState.value == SessionState.IDLE,
                        currentWppOwnerPresent = sessionManager.hasCurrentWppOwner(),
                    )
                if (shouldKick) {
                    val now = SystemClock.elapsedRealtime()
                    if (WppWakeReconnectPolicy.cooldownAllows(
                            wppSelected = wppSelected,
                            elapsedSinceAttemptMs = now - lastAutoReconnectAttemptMs,
                            minimumGapMs = AUTO_RECONNECT_MIN_GAP_MS,
                        )) {
                        lastAutoReconnectAttemptMs = now
                        if (wppSelected) {
                            connectForWppRearm(source = "wake")
                        } else {
                            OalLog.i(
                                TAG,
                                "Wake event (gap=${event.gapMs}ms) — kicking auto-reconnect",
                            )
                            hasConnected = false
                            connect()
                        }
                    }
                }
            }
        }
        // Ignition ON edge: when the user starts the car (IGNITION_STATE
        // transitions to ON=4 or START=5), kick an auto-reconnect even if
        // no other signal fired. This is the authoritative "car is alive
        // now" event — earlier triggers (WiFi onAvailable, periodic sweep,
        // phoneDiscovery edge) may race ahead of it, but on slow boots
        // they're noisier and this edge is the canonical wake.
        viewModelScope.launch {
            com.leaplink.app.input.IgnitionMonitor.ignitionState
                .collect { state ->
                    val on = state == 4 || state == 5
                    if (!on) return@collect
                    val wppSelected = preferences.directTransport.first() ==
                        AppPreferences.DIRECT_TRANSPORT_WPP
                    if (!WppWakeReconnectPolicy.shouldKickIgnition(
                            wppSelected = wppSelected,
                            wirelessDiscoveryEnabled = wirelessDiscoveryEnabled,
                            alwaysAskPhone = alwaysAskPhone.value,
                            defaultPhonePresent = defaultPhoneId.value.isNotBlank(),
                            connectInFlight = connectInFlight,
                            sessionIdle = sessionManager.sessionState.value == SessionState.IDLE,
                            currentWppOwnerPresent = sessionManager.hasCurrentWppOwner(),
                        )) return@collect
                    val now = SystemClock.elapsedRealtime()
                    if (!WppWakeReconnectPolicy.cooldownAllows(
                            wppSelected = wppSelected,
                            elapsedSinceAttemptMs = now - lastAutoReconnectAttemptMs,
                            minimumGapMs = AUTO_RECONNECT_MIN_GAP_MS,
                        )) return@collect
                    lastAutoReconnectAttemptMs = now
                    if (wppSelected) {
                        connectForWppRearm(source = "ignition")
                    } else {
                        OalLog.i(TAG, "Ignition ON — kicking auto-reconnect")
                        hasConnected = false
                        connect()
                    }
                }
        }
        // Ignition OFF edge: tell the phone we're going away.
        //
        // Previously the head unit just stopped — the socket died with the
        // process and the phone only noticed when its ~9s ping watchdog fired.
        // From the phone's point of view that is indistinguishable from driving
        // out of range, so it burns the full timeout and then flails through a
        // reconnect storm. Sending the protocol ByeBye turns an ambiguous
        // disappearance into a clean, expected teardown.
        //
        // Deliberately narrow: only fires on a real ON -> OFF/LOCK transition
        // while a session is actually up. The initial null -> OFF read on a cold
        // start must not count, or we would ByeBye a session we never had.
        viewModelScope.launch {
            var wasOn = false
            com.leaplink.app.input.IgnitionMonitor.ignitionState
                .collect { state ->
                    if (state == null) return@collect
                    val on = state == 4 || state == 5
                    if (on) {
                        // Re-arm the advertiser on every ignition ON. Bluetooth
                        // cycles with the car, and a socket created before that
                        // is dead — but nothing else notices, because the
                        // advertiser normally only starts on a preference
                        // change. Idempotent: a healthy advertiser is left alone.
                        com.leaplink.app.transport.bluetooth.AaWirelessBtControl
                            .ensureAdvertising()
                        wasOn = true
                        return@collect
                    }
                    // OFF (2) or LOCK (1), and we previously saw ON.
                    if (!wasOn) return@collect
                    if (state != 1 && state != 2) return@collect
                    wasOn = false
                    // Clear what we learned about the phone's whereabouts. The
                    // telematics AP comes back on a different subnet with a
                    // different phone address, and the companion reopens its
                    // proxy on a different port, so every cached value is known
                    // to be wrong before we even try it.
                    //
                    // Runs BEFORE the IDLE check and unconditionally: the reset
                    // matters most when there is no live session, and gating it
                    // behind the ByeBye meant an ignition cycle from an idle
                    // state kept stale addresses and never told the companion.
                    com.leaplink.app.transport.bluetooth.AaWirelessBtControl
                        .resetForNextIgnition()
                    if (sessionManager.sessionState.value == SessionState.IDLE) return@collect
                    OalLog.i(TAG, "Ignition OFF — sending ByeBye before teardown")
                    sessionManager.shutdownGracefully("ignition_off")
                }
        }
        // Auto-close the phone chooser once we successfully reach STREAMING.
        // Without this the picker stays up after a successful tap-reconnect
        // and the user has to dismiss it manually.
        viewModelScope.launch {
            sessionManager.sessionState
                .collect { state ->
                    if (state == SessionState.STREAMING && _showPhoneChooser.value) {
                        OalLog.i(TAG, "Session STREAMING — auto-closing phone chooser")
                        _showPhoneChooser.value = false
                        _carHotspotChooserMessage.value = null
                    }
                }
        }
        // Escalate to the picker after [PICKER_ESCALATION_THRESHOLD]
        // consecutive auto-reconnect failures. The reconnect itself is fine
        // (keeps retrying with backoff) but if we're failing this much, the
        // user almost certainly needs to intervene — wrong phone selected,
        // companion not running, network changed, etc. Open the chooser with
        // a contextual message so they have one tap to resolve it.
        viewModelScope.launch {
            sessionManager.reconnectAttempt
                .collect { attempt ->
                    if (attempt < PICKER_ESCALATION_THRESHOLD) return@collect
                    // Don't fight the user: if the chooser is already open
                    // (they might be mid-selection) or always-ask is on
                    // (chooser-driven mode), don't re-open or re-set the
                    // message.
                    if (_showPhoneChooser.value) return@collect
                    if (alwaysAskPhone.value) return@collect
                    // USB has no phone picker — escalating there would pop a
                    // wireless chooser over a working cable session.
                    if (!wirelessDiscoveryEnabled) return@collect

                    val activeId = _activePhoneId.value
                    val defaultId = defaultPhoneId.value
                    val targetId = activeId ?: defaultId.takeIf { it.isNotBlank() }
                    val targetName = targetId?.let { id ->
                        knownPhonesStore.phones.first()
                            .firstOrNull { it.phoneId == id }?.friendlyName
                    } ?: "your phone"
                    OalLog.w(
                        TAG,
                        "Reconnect attempt $attempt reached escalation threshold — opening chooser",
                    )
                    _carHotspotChooserMessage.value =
                        "Couldn't reach $targetName after $attempt attempts. " +
                            "Pick a phone or press Scan."
                    _showPhoneChooser.value = true
                }
        }
        // Drive the [carHotspotStatus] flow from connection mode +
        // sessionState + chooser visibility + switching flag + default-set
        // state. The projection UI uses this to render a clear "what's
        // happening" banner whenever streaming isn't yet active.
        viewModelScope.launch {
            // Tipo explícito: sem ele o Kotlin infere a interseção dos seis tipos
            // (Comparable & Serializable), o que o compilador avisa que vira erro.
            kotlinx.coroutines.flow.combine<Any, _>(
                connectionMode,
                sessionManager.sessionState,
                _carHotspotSwitching,
                defaultPhoneId,
                alwaysAskPhone,
                preferences.directTransport,
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                computeCarHotspotStatus(
                    mode = values[0] as String,
                    state = values[1] as SessionState,
                    switching = values[2] as Boolean,
                    defaultId = values[3] as String,
                    askMode = values[4] as Boolean,
                    transportIsWpp = values[5] as String == AppPreferences.DIRECT_TRANSPORT_WPP,
                )
            }.collect { status ->
                if (_carHotspotStatus.value != status) {
                    OalLog.d(TAG, "carHotspotStatus: ${_carHotspotStatus.value} -> $status")
                }
                _carHotspotStatus.value = status
            }
        }
        // Periodic background sweep while idle in Car Hotspot mode + has
        // a default phone. Covers two cases the auto-reconnect collector
        // alone can't handle:
        //   1. Mid-drive session drop where mDNS is filtered (AAOS 13
        //      IPv6-only NSD). phoneDiscovery.phones never changes →
        //      collector never fires → stuck IDLE forever. Periodic
        //      sweep produces a fresh mDNS-equivalent hit.
        //   2. Car wake-from-sleep where the phone is on a brand new
        //      subnet and nothing has triggered a re-resolve yet.
        viewModelScope.launch {
            while (true) {
                // Tighten cadence briefly after a resolve failure so the
                // common case (phone joined the AP a few seconds after we
                // gave up) recovers in ~3s instead of ~15s.
                val sinceFailure = if (lastResolveFailureMs == 0L) Long.MAX_VALUE
                    else SystemClock.elapsedRealtime() - lastResolveFailureMs
                val interval = if (sinceFailure < FAST_SWEEP_WINDOW_MS)
                    FAST_IDLE_SWEEP_INTERVAL_MS else IDLE_SWEEP_INTERVAL_MS
                kotlinx.coroutines.delay(interval)
                try {
                    val mode = connectionMode.value
                    val state = sessionManager.sessionState.value
                    val askMode = alwaysAskPhone.value
                    val haveDefault = defaultPhoneId.value.isNotBlank()
                    val idleAndCarHotspot = mode == AppPreferences.CONNECTION_MODE_CAR_HOTSPOT &&
                        state == SessionState.IDLE
                    // USB has nothing to sweep for. WPP does: the sweep is how we
                    // learn the companion's address, which the Bluetooth advertiser
                    // needs to ask for its AA proxy port. The sweep itself never
                    // dials; a later admitted Bluetooth handshake may choose the
                    // companion proxy and source-bind the car's outbound dial.
                    val transportNow = preferences.directTransport.first()
                    if (transportNow == AppPreferences.DIRECT_TRANSPORT_USB) continue
                    if (!idleAndCarHotspot) continue
                    if (askMode) continue          // user wants to pick manually
                    if (!haveDefault) continue     // no default → chooser path handles it
                    if (connectInFlight) continue
                    if (phoneDiscovery.isSweeping.value) continue
                    OalLog.d(TAG, "Periodic idle probe (Car Hotspot, default set, no session)")
                    // Cheap-first: a single UDP broadcast costs ~1 packet
                    // and ~600ms wall time. Only escalate to the full /24
                    // sweep if broadcast comes back empty.
                    val hits = try {
                        if (transportNow == AppPreferences.DIRECT_TRANSPORT_WPP) {
                            val wppInterface = preferences.wppApInterface.first()
                            phoneDiscovery.udpBroadcastOnInterface(wppInterface, listenWindowMs = 600L)
                        } else {
                            phoneDiscovery.udpBroadcastAllInterfaces(listenWindowMs = 600L)
                        }
                    } catch (_: Exception) { 0 }
                    if (hits == 0) {
                        kickSweep()
                    }
                } catch (_: Exception) { /* keep loop alive */ }
            }
        }
        // WiFi-up trigger: when the head unit's WiFi (re)connects to the
        // car AP — typically the car waking from sleep — kick a discovery
        // immediately rather than waiting for the next [IDLE_SWEEP_INTERVAL_MS]
        // tick. Best-effort; if the callback fails we still have the
        // periodic timer above.
        try {
            val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!wirelessDiscoveryEnabled) return
                    if (sessionManager.sessionState.value != SessionState.IDLE) return
                    if (!defaultPhoneId.value.isNotBlank()) return
                    if (alwaysAskPhone.value) return
                    if (connectInFlight) return
                    OalLog.i(TAG, "WiFi onAvailable — kicking sweep to find phone")
                    kickSweep()
                }
            }
            cm?.registerNetworkCallback(req, cb)
            // Stash for cleanup
            wifiAvailableCallback = cb
        } catch (e: Exception) {
            OalLog.w(TAG, "Couldn't register WiFi NetworkCallback: ${e.message}")
        }
        // Car Hotspot mode auto-reconnect: when we're idle and a phone
        // appears in discovery, kick off a connect. Throttled to one attempt
        // every [AUTO_RECONNECT_MIN_GAP_MS] so a flapping discovery flow
        // doesn't hammer connect() — sessionState transitions can briefly
        // dip back to IDLE during reconnect retries, which would otherwise
        // re-trigger this collector immediately.
        viewModelScope.launch {
            phoneDiscovery.phones
                .map { list -> list.any { it.isResolved } }
                .distinctUntilChanged()
                .collect { anyResolved ->
                    if (!wirelessDiscoveryEnabled) return@collect
                    if (alwaysAskPhone.value) return@collect
                    if (!anyResolved) return@collect
                    // First-run / data-wipe path: no default yet. Promote the
                    // first resolved phone to default and use it. selectCar-
                    // HotspotPhone handles the upsert + setDefaultPhoneId.
                    if (defaultPhoneId.value.isBlank()) {
                        val firstResolved = phoneDiscovery.phones.value
                            .firstOrNull { it.isResolved && !it.phoneId.isNullOrBlank() && !it.host.isNullOrBlank() }
                        if (firstResolved != null) {
                            OalLog.i(TAG, "No default phone yet — auto-promoting first discovered '${firstResolved.friendlyName}'")
                            selectCarHotspotPhone(firstResolved)
                        }
                        return@collect
                    }
                    // Bail before logging if a connect is already running or
                    // the session is already past IDLE — saves logging spam
                    // when discovery emits multiple times during sweep.
                    if (connectInFlight) return@collect
                    if (sessionManager.sessionState.value != SessionState.IDLE) return@collect
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastAutoReconnectAttemptMs < AUTO_RECONNECT_MIN_GAP_MS) {
                        // Note: keep this at debug — under sweep flapping it
                        // can fire dozens of times in a few ms.
                        return@collect
                    }
                    lastAutoReconnectAttemptMs = now
                    OalLog.i(TAG, "Car Hotspot auto-reconnect: phone discovered while idle")
                    hasConnected = false
                    connect()
                }
        }

        // Auto-start file logging on USB whenever the pref is on AND a USB
        // drive is mounted. Watch both the pref and storage-volume mount
        // events so attaching a stick mid-session also starts logging.
        registerUsbStorageReceiver()
        viewModelScope.launch {
            preferences.fileLoggingAutoStartUsb.collect { enabled ->
                evaluateAutoUsbLogging(enabled, "pref-change")
            }
        }
        // Maintainer "always log" mode: when the persisted pref is on, start
        // file logging as soon as the projection screen comes up so the whole
        // drive is captured without a manual toggle. Observe the pref so
        // enabling it mid-session starts logging immediately too. Idempotent —
        // startFileLoggingLocked no-ops when already active (e.g. USB-autostart
        // or a manual toggle already started it).
        viewModelScope.launch {
            preferences.logPersistEnabled.collect { persist ->
                if (persist) {
                    synchronized(fileLogToggleLock) {
                        if (!_fileLoggingActive.value) {
                            OalLog.i(TAG, "Always-log mode on — starting file logging")
                            startFileLoggingLocked(requireRemovable = false)
                        }
                    }
                }
            }
        }
    }

    /**
     * Pure mapping from inputs → [CarHotspotStatus]. Keeps the side-effect-
     * free logic out of the collector.
     */
    private fun computeCarHotspotStatus(
        mode: String,
        state: SessionState,
        switching: Boolean,
        defaultId: String,
        askMode: Boolean,
        transportIsWpp: Boolean,
    ): CarHotspotStatus {
        if (mode != AppPreferences.CONNECTION_MODE_CAR_HOTSPOT) {
            _carHotspotStatusDetail.value = null
            return CarHotspotStatus.INACTIVE
        }
        // Connection Mode and Transport are separate settings, and Connection
        // Mode still defaults to Car Hotspot — so on a Wireless (WPP) head unit
        // this banner appeared anyway, duplicating the status already shown
        // under the logo and describing a discovery flow WPP does not use.
        if (transportIsWpp) {
            _carHotspotStatusDetail.value = null
            return CarHotspotStatus.INACTIVE
        }
        if (switching) {
            _carHotspotStatusDetail.value = null
            return CarHotspotStatus.SWITCHING
        }
        return when (state) {
            SessionState.STREAMING -> {
                _carHotspotStatusDetail.value = null
                CarHotspotStatus.STREAMING
            }
            SessionState.CONNECTED, SessionState.CONNECTING -> {
                _carHotspotStatusDetail.value = null
                CarHotspotStatus.CONNECTING
            }
            SessionState.IDLE, SessionState.ERROR -> when {
                askMode -> {
                    _carHotspotStatusDetail.value = "Pick a phone in the chooser"
                    CarHotspotStatus.AWAITING_USER_PICK
                }
                defaultId.isBlank() -> {
                    _carHotspotStatusDetail.value = "Tap the phone icon to choose"
                    CarHotspotStatus.AWAITING_USER_PICK
                }
                phoneDiscovery.isSweeping.value || connectInFlight -> {
                    _carHotspotStatusDetail.value = phoneDiscovery.sweepProgress.value.takeIf { it.isNotBlank() }
                    CarHotspotStatus.SEARCHING
                }
                else -> {
                    // Idle, default set, not actively scanning — between
                    // sweep cycles. Treat as "searching" rather than the
                    // alarming "not found"; the periodic sweep will fire
                    // within IDLE_SWEEP_INTERVAL_MS.
                    _carHotspotStatusDetail.value = "Looking for your phone…"
                    CarHotspotStatus.SEARCHING
                }
            }
        }
    }

    /** Whether the phone chooser overlay is showing. */
    val showPhoneChooser: StateFlow<Boolean> = _showPhoneChooser.asStateFlow()

    /** Active transport ("hotspot" or "usb") — used by the projection screen
     *  to decide whether to render the USB device picker. */
    val transportMode: StateFlow<String> = sessionManager.transportMode

    /** Show the phone chooser: disconnect, restart discovery showing all phones. */
    fun showPhoneChooser() {
        _showPhoneChooser.value = true
        // Same reason as disconnect(): never tear the native session down on the
        // thread that draws the UI.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { sessionManager.stop() }
        hasConnected = false
        // Temporarily clear the default filter so all phones appear in discovery,
        // but don't persist — the saved default stays unchanged.
        viewModelScope.launch {
            val savedDefault = sessionManager.getDefaultPhoneName()
            sessionManager.setDefaultPhoneName("")
            connect()
            // Restore after discovery starts (the chooser UI handles selection)
        }
    }

    /**
     * Show the Car Hotspot phone chooser. Does NOT disconnect the active
     * session — the user can browse and dismiss without interruption.
     * Switching is only triggered by an explicit pick of a different phone.
     */
    fun showCarHotspotChooser() {
        _showPhoneChooser.value = true
        // mDNS keeps running passively while in Car Hotspot mode; don't fire
        // a sweep here. The user can press the explicit "Scan" button in
        // the chooser if mDNS hasn't found their phone.
    }

    /** User explicitly requested a re-scan from inside the chooser. */
    fun rescanCarHotspotPhones() {
        kickSweep()
    }

    /**
     * Start a sweep, honoring the user's auto-vs-manual interface preference.
     * When manual is selected, only the configured interface is scanned;
     * when auto is on, the full preferred → fallback two-phase sweep runs.
     */
    private fun kickSweep() {
        viewModelScope.launch {
            val transport = try { preferences.directTransport.first() } catch (_: Exception) { "" }
            if (transport == AppPreferences.DIRECT_TRANSPORT_WPP) {
                val wppInterface = try {
                    preferences.wppApInterface.first()
                } catch (_: Exception) {
                    AppPreferences.DEFAULT_WPP_AP_INTERFACE
                }
                phoneDiscovery.startSweep(forcedInterfaceName = wppInterface)
                return@launch
            }
            val auto = try { preferences.carHotspotAutoInterface.first() } catch (_: Exception) { true }
            if (auto) {
                phoneDiscovery.startSweep()
            } else {
                val name = try { preferences.carHotspotInterfaceName.first() } catch (_: Exception) { "" }
                phoneDiscovery.startSweep(forcedInterfaceName = name.takeIf { it.isNotBlank() })
            }
        }
    }

    /**
     * User picked a phone from the Car Hotspot chooser. Persists the phone,
     * sets it as the default if no default exists yet, and triggers a
     * session reconnect to that phone's IP.
     *
     * Identity match is by `phone_id` (stable UUID), not `friendly_name`
     * (user-editable, not unique).
     *
     * The [carHotspotSwitching] flag tracks the actual session-state
     * transition: it stays true until the new session reaches STREAMING,
     * times out at 30s, or the user dismisses the projection.
     */
    /** Reentrancy guard for [selectCarHotspotPhone]. The chooser row's
     *  click handler can fire many times per physical tap on AAOS touch
     *  surfaces (observed: 21× in 36ms in production logs). Without this
     *  guard each fire launches a coroutine that does sessionManager.stop()
     *  + connect(), racing 20 stops against one in-flight startup. */
    @Volatile private var selectPhoneInFlight = false

    fun selectCarHotspotPhone(phone: com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone) {
        if (selectPhoneInFlight) {
            OalLog.d(TAG, "selectCarHotspotPhone ignored — another selection is in flight")
            return
        }
        _showPhoneChooser.value = false
        _carHotspotChooserMessage.value = null
        val phoneId = phone.phoneId
        val host = phone.host
        if (phoneId.isNullOrBlank() || host.isNullOrBlank()) {
            OalLog.w(TAG, "Cannot select phone — missing phone_id or host: $phone")
            return
        }
        selectPhoneInFlight = true
        // IO: this path calls sessionManager.stop(), which blocks in native
        // teardown. viewModelScope alone is Dispatchers.Main.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                runSelectCarHotspotPhone(phone, phoneId, host)
            } finally {
                selectPhoneInFlight = false
            }
        }
    }

    private suspend fun runSelectCarHotspotPhone(
        phone: com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone,
        phoneId: String,
        host: String,
    ) {
            // Persist into the known-phones list. Auto-promote to default
            // only if there's no default set yet.
            knownPhonesStore.upsert(
                KnownPhone(
                    phoneId = phoneId,
                    friendlyName = phone.friendlyName ?: "Phone-${phoneId.take(4)}",
                    lastSeenMs = System.currentTimeMillis(),
                )
            )
            val currentDefault = preferences.defaultPhoneId.first()
            if (currentDefault.isBlank()) {
                preferences.setDefaultPhoneId(phoneId)
                OalLog.i(TAG, "Auto-promoted ${phone.friendlyName} to default phone")
            }

            // If this phone is already the active session, do nothing.
            if (_activePhoneId.value == phoneId) {
                OalLog.i(TAG, "Already connected to id=${phoneId.take(8)}; no switch needed")
                return
            }

            OalLog.i(
                TAG,
                "Switching to ${phone.friendlyName} ($host:${phone.port}) src=${phone.source}",
            )
            // Feed the resolved address to the Bluetooth advertiser so it can ask
            // the companion for its AA proxy port. Discovery is the authoritative
            // source here — the advertiser's own probe runs on the BT dial-back,
            // seconds after association, and can fire before the phone has
            // finished coming up on the network.
            com.leaplink.app.transport.bluetooth.AaWirelessBtControl
                .lastKnownPhoneIp = host
            _carHotspotSwitching.value = true
            _activePhoneId.value = phoneId
            // In WPP mode the session owns the listening socket the phone is
            // about to connect to. Restarting it on every discovery result tore
            // the listener down repeatedly mid-attempt (observed in-vehicle:
            // "WPP TCP server stopped/listening" four times in two minutes).
            // Discovery in WPP mode exists only to learn the phone's address.
            if (preferences.directTransport.first() == AppPreferences.DIRECT_TRANSPORT_WPP) {
                // Do not tear the session down — in WPP mode it owns the socket the
                // phone is about to use.
                //
                // Only dial a phone that is the one currently connected over
                // Bluetooth. On 17.4 the ONLY thing that starts Android Auto is
                // that phone's own Bluetooth handshake, so dialling a different
                // phone opens a socket to a companion whose Android Auto will
                // never connect — the session then sits waiting forever.
                //
                // Switching phones means switching which one the head unit is
                // Bluetooth-connected to, and no third-party app can do that:
                // BluetoothDevice.connect() and BluetoothAdapter.setActiveDevice()
                // are both @SystemApi + BLUETOOTH_PRIVILEGED. It belongs to the
                // car's own Bluetooth settings.
                val btPhone = com.leaplink.app.transport.bluetooth
                    .AaWirelessBtControl.activePhoneBt
                OalLog.i(TAG, "WPP transport — dialling $host" +
                        (btPhone?.let { " (Bluetooth session held by $it)" } ?: ""))
                sessionManager.dialCompanionNow(host)
                _carHotspotSwitching.value = false
                return
            }
            sessionManager.stop()
            hasConnected = false
            // Encode the port into the override string when it isn't the
            // canonical 5277 — TcpConnector parses "host:port" form so the
            // debug discovery-injection path can target USB-forwarded ports.
            val overrideStr = if (
                phone.port != 0 &&
                phone.port != com.leaplink.app.transport.hotspot.TcpConnector.COMPANION_PORT
            ) "$host:${phone.port}" else host
            connect(overrideIp = overrideStr)

            // Wait for the new session to settle. STREAMING means success;
            // any IDLE *after* we've seen at least one CONNECTING means the
            // attempt finished and bounced back without streaming (network
            // unreachable, handshake failed, etc.). 30s is the absolute
            // ceiling.
            val timeoutMs = 30_000L
            var sawConnecting = false
            val outcome = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                sessionManager.sessionState.first { state ->
                    if (state == SessionState.CONNECTING ||
                        state == SessionState.CONNECTED) sawConnecting = true
                    when {
                        state == SessionState.STREAMING -> true
                        state == SessionState.ERROR -> true
                        sawConnecting && state == SessionState.IDLE -> true
                        else -> false
                    }
                }
            }
            when (outcome) {
                null -> {
                    OalLog.w(TAG, "Switch to id=${phoneId.take(8)} timed out after ${timeoutMs}ms")
                    _activePhoneId.value = null
                }
                SessionState.STREAMING -> {
                    OalLog.i(TAG, "Switch to id=${phoneId.take(8)} succeeded")
                }
                else -> {
                    OalLog.w(
                        TAG,
                        "Switch to id=${phoneId.take(8)} failed: state settled to $outcome",
                    )
                    _activePhoneId.value = null
                }
            }
            _carHotspotSwitching.value = false
    }

    /** Mark a phone as the auto-connect default and persist. */
    fun setDefaultPhoneId(phoneId: String) {
        viewModelScope.launch {
            preferences.setDefaultPhoneId(phoneId)
            OalLog.i(TAG, "Default phone set to id=${phoneId.take(8)}")
        }
    }

    /** Celulares que já conectaram pelo cabo — conteúdo da tela inicial. */
    val knownUsbPhones: StateFlow<List<com.leaplink.app.data.KnownUsbPhone>> =
        knownUsbPhonesStore.phones.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            emptyList(),
        )

    // As telas do LeapLink no painel do motorista (ClusterHost) leem daqui: a projeção de
    // agora e a lista de aparelhos, a mesma da tela inicial, simplificada. Fica depois de
    // knownUsbPhones porque a inicialização segue a ordem das declarações.
    init {
        viewModelScope.launch {
            activeProjection.collect {
                com.leaplink.app.cluster.panel.ClusterStatus.publishActive(it)
                // O formato de áudio de uma projeção não vale para a próxima.
                if (it == null) com.leaplink.app.audio.AudioStreamFormats.clear()
            }
        }
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(knownUsbPhonesStore.phones, savedWirelessPhones) { cable, wireless ->
                RecentConnections.merge(cable, wireless, emptyList())
                    .map { com.leaplink.app.cluster.panel.ClusterStatus.Device(it.name, it.projects) }
            }.collect { com.leaplink.app.cluster.panel.ClusterStatus.publishDevices(it) }
        }
    }

    /**
     * Celular Android no cabo esperando enquanto outra projeção está no ar: a
     * tela mostra um aviso e as configurações, o "Alternar". Ver
     * [ActiveProjection.waitingOnCable].
     */
    val cableWaitingPhone: StateFlow<CableWaitingPhone?> = combine(
        activeProjection,
        com.leaplink.app.transport.usb.UsbConnectionManager.availableDevices,
        knownUsbPhones,
    ) { active, candidates, known ->
        ActiveProjection.waitingOnCable(active, candidates, known)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** O toque no aviso ou no "Alternar": o mesmo caminho do toque na lista do cabo. */
    fun switchToCablePhone(phone: CableWaitingPhone) {
        com.leaplink.app.transport.usb.UsbConnectionManager.selectDevice(phone.deviceName)
    }

    fun forgetWirelessPhone(address: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { wirelessStore.forget(address) }
    }

    fun forgetUsbPhone(phoneId: String) {
        viewModelScope.launch {
            knownUsbPhonesStore.forget(phoneId)
        }
    }

    /** Conexão automática por cabo; alimenta o aviso da tela inicial. */
    val usbAutoConnect: StateFlow<Boolean> = preferences.usbAutoConnect.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        com.leaplink.app.data.AppPreferences.DEFAULT_USB_AUTO_CONNECT,
    )

    /** Forget a known phone (also clears it as default if it was set). */
    fun forgetKnownPhone(phoneId: String) {
        viewModelScope.launch {
            knownPhonesStore.remove(phoneId)
        }
    }

    /** Toggle Behavior 2: always show chooser instead of auto-connecting. */
    fun setAlwaysAskPhone(enabled: Boolean) {
        viewModelScope.launch { preferences.setAlwaysAskPhone(enabled) }
    }

    /**
     * Resolve a usable phone for the Car Hotspot connect flow.
     *
     * Strategy: **mDNS first, /24 sweep on fallback.** No IP cache —
     * automotive APs re-randomize their entire DHCP scope every boot
     * (`10.220.23.0/24` one drive, `10.59.121.0/24` the next), so any
     * cached "last known IP" is wrong as often as it's right. We always
     * re-discover fresh.
     *
     *   - mDNS passive grace window of [MDNS_GRACE_MS]. Returns
     *     immediately on AAOS 14+ if NSD's IPv4 path is healthy.
     *   - On expiry, kick a /24 TCP sweep on the AP-bridge interface(s)
     *     (`ap_br_swlan0` etc.). With high parallelism this completes in
     *     well under a second.
     *
     * Identity is keyed on `phone_id` — the chooser still tracks "your
     * phones" across drives even when their IPs change.
     */
    private suspend fun resolveCarHotspotPhone(
        timeoutMs: Long,
    ): com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone? {
        // Make sure discovery is actually running. The init-block flow starts
        // it on connectionMode change, but the user might call connect()
        // before that emit lands. Never start it in USB mode — doConnect()
        // already short-circuits, but guard here too so no future caller
        // resurrects the sweep on a cable session.
        if (usbTransportActive.value) {
            OalLog.i(TAG, "USB transport — skipping wireless phone resolution")
            return null
        }
        phoneDiscovery.start()

        val defaultId = try {
            preferences.defaultPhoneId.first().takeIf { it.isNotBlank() }
        } catch (_: Exception) { null }

        // Phase 1: mDNS-only grace. Cheapest, fastest, no socket pressure.
        OalLog.i(TAG, "Resolving phone — mDNS grace ${MDNS_GRACE_MS}ms")
        val mdnsHit = kotlinx.coroutines.withTimeoutOrNull(MDNS_GRACE_MS) {
            collectWithDefaultHeadStart(defaultId)
        }
        if (mdnsHit != null) {
            OalLog.i(TAG, "Resolved via mDNS within ${MDNS_GRACE_MS}ms")
            return mdnsHit
        }

        // Phase 2: UDP broadcast. ~50ms when the AP allows it. Sits
        // between mDNS (often broken on AAOS 12/13) and the full /24
        // sweep (always works, ~400ms wall time).
        OalLog.i(TAG, "mDNS grace expired — trying UDP broadcast")
        val broadcastHits = phoneDiscovery.udpBroadcastAllInterfaces(listenWindowMs = 600L)
        if (broadcastHits > 0) {
            val picked = pickBestPhone(phoneDiscovery.phones.value, defaultId)
            if (picked != null) {
                OalLog.i(TAG, "Resolved via UDP broadcast ($broadcastHits hit(s))")
                return picked
            }
        }

        // Phase 3: full /24 TCP sweep. Always works on cooperative APs.
        OalLog.i(TAG, "UDP broadcast empty — kicking /24 sweep")
        kickSweep()
        val remaining = (timeoutMs - MDNS_GRACE_MS - 600L).coerceAtLeast(2_000L)
        return kotlinx.coroutines.withTimeoutOrNull(remaining) {
            collectWithDefaultHeadStart(defaultId)
        }
    }

    /**
     * Collect from discovery emitting the best-pick at each step, but if the
     * first non-null pick isn't the default phone, give the default a brief
     * head-start window ([DEFAULT_HEAD_START_MS]) to also appear before
     * committing. If the default shows up during the window, return it
     * instead. If it doesn't, return whatever non-default we have.
     *
     * No head-start when no default is configured — falls through to first
     * resolved phone immediately.
     *
     * Caller is expected to wrap this in a `withTimeoutOrNull(...)` so the
     * outer phase budget bounds total wait.
     */
    private suspend fun collectWithDefaultHeadStart(
        defaultId: String?,
    ): com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone? {
        if (defaultId.isNullOrBlank()) {
            // No default — first resolved phone wins, no head-start logic.
            return phoneDiscovery.phones
                .map { list -> pickBestPhone(list, null) }
                .first { it != null }
        }
        return kotlinx.coroutines.coroutineScope {
            // Concurrent collectors: one watches specifically for the default,
            // the other for any pick. We need both running in parallel because
            // a sequential .first{} chain would block on whichever we asked
            // for first.
            val defaultJob = async {
                phoneDiscovery.phones
                    .map { list ->
                        list.firstOrNull {
                            it.isResolved && it.phoneId == defaultId &&
                                !isUnusableHost(it.host.orEmpty())
                        }
                    }
                    .first { it != null }!!
            }
            val anyJob = async {
                phoneDiscovery.phones
                    .map { list -> pickBestPhone(list, defaultId) }
                    .first { it != null }!!
            }

            val firstPick = anyJob.await()
            if (firstPick.phoneId == defaultId) {
                defaultJob.cancel()
                return@coroutineScope firstPick
            }
            // Non-default came up first. Race the default-finder against a
            // short head-start window. Whichever wins decides.
            OalLog.i(
                TAG,
                "Non-default '${firstPick.friendlyName}' arrived first — " +
                    "waiting ${DEFAULT_HEAD_START_MS}ms for default head-start",
            )
            val maybeDefault = kotlinx.coroutines.withTimeoutOrNull(DEFAULT_HEAD_START_MS) {
                defaultJob.await()
            }
            if (maybeDefault != null) {
                OalLog.i(TAG, "Default arrived during head-start — using ${maybeDefault.friendlyName}")
                return@coroutineScope maybeDefault
            }
            OalLog.i(TAG, "Default head-start elapsed — using ${firstPick.friendlyName}")
            defaultJob.cancel()
            firstPick
        }
    }

    /**
     * Pick the most appropriate phone from the current discovery snapshot.
     * Prefers the default phone if it's currently resolved; otherwise the
     * first resolved phone in the list. Returns null if nothing is resolved.
     */
    private fun pickBestPhone(
        list: List<com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone>,
        defaultId: String?,
    ): com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone? {
        // Defensive: drop IPv6 link-local hosts that slipped through. They
        // aren't usable for TCP without a scope ID (e.g. %wlan0).
        val resolved = list.filter {
            it.isResolved && !it.host.isNullOrBlank() && !isUnusableHost(it.host)
        }
        if (resolved.isEmpty()) return null
        if (defaultId != null) {
            resolved.firstOrNull { it.phoneId == defaultId }?.let { return it }
        }
        return resolved.first()
    }

    private fun isUnusableHost(host: String): Boolean {
        // Delegates to the shared pure predicate so every selection site applies
        // the same rule. Rejects all IPv6 literals (link-local AND global): the
        // companion only ever serves IPv4 on the local link, and on a phone
        // hotspot a global IPv6 (e.g. cellular 2607:…) is advertised over mDNS
        // but not routable over the SoftAP bridge — dialing it pins the
        // connector to a dead address and never falls back to the IPv4 the
        // sweep already knows (issue #48).
        return com.leaplink.app.transport.HostUsability.isUnusable(host)
    }

    /**
     * Close the phone chooser without picking a new phone.
     *
     * In **Car Hotspot mode** this is purely a UI op — the chooser overlays
     * a live session and should never tear it down on dismiss. The user's
     * intent is "I changed my mind / closed the picker."
     *
     * In **Phone Hotspot mode** the chooser was historically opened by
     * actively disconnecting (so the user could pick from the discovery
     * list), so dismissing has to restore the default phone and reconnect.
     */
    fun dismissPhoneChooser() {
        _showPhoneChooser.value = false
        _carHotspotChooserMessage.value = null
        if (connectionMode.value == AppPreferences.CONNECTION_MODE_CAR_HOTSPOT) {
            // Car Hotspot: chooser was opened over a live session. Do nothing.
            return
        }
        // Phone Hotspot path: chooser was opened with the session torn down — restore.
        viewModelScope.launch {
            val savedDefault = preferences.defaultPhoneName.first()
            sessionManager.setDefaultPhoneName(savedDefault)
            hasConnected = false
            connect()
        }
    }

    /**
     * Resolve a saved network interface name to an [android.net.Network] for socket binding.
     * Uses two-tier lookup: first by interface name via ConnectivityManager, then falls back
     * to default routing if not found. Skips binding for loopback addresses.
     *
     * When no interface is configured (empty string), auto-selects eth0 if available.
     * On GM AAOS head units, a USB NIC always appears as eth0.
     */
    private fun resolveNetwork(interfaceName: String): Network? {
        val targetName = interfaceName.ifBlank {
            // Auto-select: prefer eth0 (USB NIC on GM AAOS), then any Ethernet interface
            val autoName = findDefaultEthernetInterface()
            if (autoName != null) {
                Log.i(TAG, "Auto-selected network interface: $autoName")
                com.leaplink.app.diagnostics.DiagnosticLog.i("transport",
                    "Auto-selected network interface: $autoName")
            }
            autoName ?: return null // no ethernet found — default routing
        }
        try {
            for (network in connectivityManager.allNetworks) {
                val linkProps = connectivityManager.getLinkProperties(network) ?: continue
                if (linkProps.interfaceName == targetName) {
                    val caps = connectivityManager.getNetworkCapabilities(network)
                    val transport = when {
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_USB) == true -> "USB"
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "WiFi"
                        else -> "other"
                    }
                    Log.i(TAG, "Bound to interface '$targetName' ($transport) handle=${network.networkHandle}")
                    com.leaplink.app.diagnostics.DiagnosticLog.i("transport",
                        "Bound to interface '$targetName' ($transport)")
                    return network
                }
            }
            Log.w(TAG, "Interface '$targetName' not found in ConnectivityManager — default routing")
            com.leaplink.app.diagnostics.DiagnosticLog.w("transport",
                "Interface '$targetName' not found — default routing")
        } catch (e: Exception) {
            Log.w(TAG, "Network resolution failed: ${e.message}")
        }
        return null
    }

    /**
     * Find the best default Ethernet interface for bridge communication.
     * Prefers eth0 (USB NIC on GM AAOS), then any other Ethernet/USB transport interface.
     */
    private fun findDefaultEthernetInterface(): String? {
        var fallback: String? = null
        try {
            for (network in connectivityManager.allNetworks) {
                val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
                val linkProps = connectivityManager.getLinkProperties(network) ?: continue
                val name = linkProps.interfaceName ?: continue
                val isEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)
                if (!isEthernet) continue
                if (name == "eth0") return name // preferred — GM AAOS USB NIC
                if (fallback == null) fallback = name
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ethernet interface scan failed: ${e.message}")
        }
        return fallback
    }

    fun toggleStats() {
        _showStats.value = !_showStats.value
    }

    /** True while the auto-start-on-USB pref owns the current file-logger session.
     *  When the user manually stops via the overlay record button we clear this
     *  so the auto-start observer won't immediately restart it on the next USB
     *  mount event \u2014 they'll have to toggle the pref off/on or restart the app. */
    @Volatile private var autoUsbLoggingActive = false

    /** A sessão de log em curso foi aberta pelo auto-início do pendrive (e grava nele).
     *  Só esta o "pendrive saiu" pode encerrar: a do gravar-sempre (memória interna)
     *  ou a manual não dependem do pendrive. Teste de 10/10 à noite: sem pendrive, a
     *  reemissão do DataStore (reason=pref-change) parava o gravar-sempre 4 s depois de
     *  abrir o app, e a sessão de CarPlay inteira ficou sem log. */
    @Volatile private var autoUsbOwnsSession = false

    /**
     * Internal start helper \u2014 must be called under [fileLogToggleLock].
     * Returns true if logging actually started.
     */
    private fun startFileLoggingLocked(requireRemovable: Boolean): Boolean {
        if (_fileLoggingActive.value) return true
        val path = com.leaplink.app.diagnostics.ProcessFileLogging.start(
            getApplication(), requireRemovable, reason = "ui") ?: return false
        _fileLoggingActive.value = true
        _fileLoggingPath.value = path
        return true
    }

    /**
     * Internal stop helper — must be called under [fileLogToggleLock]. Só o pendrive da gravação
     * automática para; a gravação volta na hora para a memória interna, porque desde 28/10/2026
     * ela é sempre ligada.
     */
    private fun stopFileLoggingLocked() {
        autoUsbOwnsSession = false
        com.leaplink.app.diagnostics.ProcessFileLogging.stop(reason = "ui")
        _fileLoggingActive.value = false
        _fileLoggingPath.value = null
        startFileLoggingLocked(requireRemovable = false)
    }

    /** Receiver for USB storage mount/unmount so auto-USB logging can react
     *  to a stick being plugged in or yanked mid-session. */
    private var usbStorageReceiver: android.content.BroadcastReceiver? = null

    private fun registerUsbStorageReceiver() {
        if (usbStorageReceiver != null) return
        val ctx = getApplication<Application>()
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                val action = intent?.action ?: return
                viewModelScope.launch {
                    val enabled = preferences.fileLoggingAutoStartUsb.first()
                    evaluateAutoUsbLogging(enabled, action)
                }
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_MEDIA_MOUNTED)
            addAction(android.content.Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(android.content.Intent.ACTION_MEDIA_EJECT)
            addAction(android.content.Intent.ACTION_MEDIA_REMOVED)
            addAction(android.content.Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(r, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(r, filter)
            }
            usbStorageReceiver = r
        } catch (e: Exception) {
            OalLog.w(TAG, "USB storage receiver registration failed: ${e.message}")
        }
    }

    private fun unregisterUsbStorageReceiver() {
        val ctx = getApplication<Application>()
        usbStorageReceiver?.let {
            try { ctx.unregisterReceiver(it) } catch (_: Exception) {}
        }
        usbStorageReceiver = null
    }

    /**
     * Apply the auto-USB-logging pref against current storage state.
     *
     * - Pref on + USB present + not currently logging → start (USB-only).
     * - Pref on + USB present + manually-stopped session → don't restart
     *   (user explicitly stopped via overlay button this app-run).
     * - Pref off + auto-owned session active → stop.
     * - USB removed while auto-owned session active → stop.
     */
    private fun evaluateAutoUsbLogging(prefEnabled: Boolean, reason: String) {
        synchronized(fileLogToggleLock) {
            if (!prefEnabled) {
                if (autoUsbLoggingActive && _fileLoggingActive.value) {
                    OalLog.i(TAG, "USB auto-logging: stopping (pref off, reason=$reason)")
                    stopFileLoggingLocked()
                }
                autoUsbLoggingActive = false
                return
            }
            val probe = FileLogWriter(getApplication())
            val hasUsb = probe.hasRemovableStorage()
            if (!hasUsb) {
                if (autoUsbOwnsSession && _fileLoggingActive.value) {
                    OalLog.i(TAG, "USB auto-logging: stopping (USB removed, reason=$reason)")
                    stopFileLoggingLocked()
                }
                // Keep autoUsbLoggingActive flag so we restart on next mount.
                autoUsbLoggingActive = true
                return
            }
            if (_fileLoggingActive.value) {
                autoUsbLoggingActive = true
                return
            }
            val started = startFileLoggingLocked(requireRemovable = true)
            if (started) {
                autoUsbLoggingActive = true
                autoUsbOwnsSession = true
                OalLog.i(TAG, "USB auto-logging: started (reason=$reason)")
            }
        }
    }

    /**
     * Forward a touch event from the projection surface to the bridge.
     *
     * In Crop margin-zoom rendering, the SurfaceView is INFLATED beyond the
     * panel and anchored top-left, so codec [0..innerW]x[0..innerH] maps
     * directly to the visible panel rect. Touch coords from the SurfaceView's
     * MotionEvent come in inflated-view space, but only the visible portion
     * (the panel rect) is reachable.
     *
     * Map by: codec_xy = event_xy / scale, where scale was the inflate factor
     * the renderer chose. Equivalently: codec_xy = event_xy * innerW /
     * panelW. We pass [innerW]/[innerH] explicitly so the touch math doesn't
     * have to re-derive margins from prefs.
     *
     * Antes de chegar ao protocolo, o toque passa pelo [centralGesture]: o toque
     * triplo com três dedos é da central (alterna Tela cheia) e nunca chega ao
     * telefone. O evento é copiado porque o portão pode reentregá-lo depois.
     */
    fun onTouchEvent(
        event: MotionEvent,
        surfaceWidth: Int,
        surfaceHeight: Int,
        innerW: Int = 0,
        innerH: Int = 0,
        panelW: Int = 0,
        panelH: Int = 0,
    ) {
        val call = HeldTouch(MotionEvent.obtain(event), surfaceWidth, surfaceHeight, innerW, innerH, panelW, panelH)
        centralGesture.onEvent(gateSample(event), call)
    }

    /** Um toque retido pelo portão, com a geometria do momento em que chegou. */
    private class HeldTouch(
        val event: MotionEvent,
        val surfaceWidth: Int,
        val surfaceHeight: Int,
        val innerW: Int,
        val innerH: Int,
        val panelW: Int,
        val panelH: Int,
    )

    private val gestureHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val holdExpired = Runnable { centralGesture.onHoldExpired() }

    private val centralGesture: com.leaplink.app.input.MultiFingerTapGate<HeldTouch> =
        com.leaplink.app.input.MultiFingerTapGate(
            forward = { held ->
                try {
                    dispatchTouch(held.event, held.surfaceWidth, held.surfaceHeight,
                        held.innerW, held.innerH, held.panelW, held.panelH)
                } finally {
                    held.event.recycle()
                }
            },
            discard = { held -> held.event.recycle() },
            scheduleHold = { delayMs ->
                gestureHandler.removeCallbacks(holdExpired)
                gestureHandler.postDelayed(holdExpired, delayMs)
            },
            cancelHold = { gestureHandler.removeCallbacks(holdExpired) },
            onGesture = { detail -> toggleFullscreenFromGesture(detail) },
        )

    private fun gateSample(event: MotionEvent): com.leaplink.app.input.MultiFingerTapGate.Sample {
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> com.leaplink.app.input.MultiFingerTapGate.Action.DOWN
            MotionEvent.ACTION_POINTER_DOWN -> com.leaplink.app.input.MultiFingerTapGate.Action.POINTER_DOWN
            MotionEvent.ACTION_MOVE -> com.leaplink.app.input.MultiFingerTapGate.Action.MOVE
            MotionEvent.ACTION_POINTER_UP -> com.leaplink.app.input.MultiFingerTapGate.Action.POINTER_UP
            MotionEvent.ACTION_UP -> com.leaplink.app.input.MultiFingerTapGate.Action.UP
            MotionEvent.ACTION_CANCEL -> com.leaplink.app.input.MultiFingerTapGate.Action.CANCEL
            else -> com.leaplink.app.input.MultiFingerTapGate.Action.OTHER
        }
        var sumX = 0f
        var sumY = 0f
        for (i in 0 until event.pointerCount) {
            sumX += event.getX(i)
            sumY += event.getY(i)
        }
        return com.leaplink.app.input.MultiFingerTapGate.Sample(
            action = action,
            pointerCount = event.pointerCount,
            timeMs = event.eventTime,
            centroidX = sumX / event.pointerCount,
            centroidY = sumY / event.pointerCount,
        )
    }

    /**
     * Toque triplo com três dedos: alterna entre Tela cheia e o quadro com as barras
     * **só nesta transmissão** — não grava na preferência ([DisplayModeOverride]).
     */
    private fun toggleFullscreenFromGesture(detail: com.leaplink.app.input.MultiFingerTapGate.Detail) {
        val current = uiState.value.displayMode
        val next = if (current == com.leaplink.app.video.ProjectionFrame.MODE_FULLSCREEN_IMMERSIVE) {
            com.leaplink.app.video.ProjectionFrame.MODE_SYSTEM_UI_VISIBLE
        } else {
            com.leaplink.app.video.ProjectionFrame.MODE_FULLSCREEN_IMMERSIVE
        }
        // spreads: quanto o 3º dedo demorou em cada toque — calibra a retenção de 70 ms.
        DiagnosticLog.i("input", "gesture=three_finger_triple_tap display_mode $current -> $next " +
            "temporary=true spreadsMs=${detail.spreadsMs}")
        com.leaplink.app.video.DisplayModeOverride.set(next)
    }

    private fun dispatchTouch(
        event: MotionEvent,
        surfaceWidth: Int,
        surfaceHeight: Int,
        innerW: Int,
        innerH: Int,
        panelW: Int,
        panelH: Int,
    ) {
        val stats = _videoStats.value
        // CarPlay projetando: o toque é dele. A geometria vem do retângulo de
        // desenho que a tela informou ([setCarPlayDrawRect]); sem ele, o encaixe
        // com proporção dentro do alvo de toque.
        carPlay?.touchForwarder?.let { forwarder ->
            if (stats.width > 0 && stats.height > 0) {
                forwarder.onTouch(event, surfaceWidth, surfaceHeight, stats.width, stats.height)
            }
            return
        }
        // O celular lê o toque nos pixels do vídeo que ele escolheu, não no tamanho
        // declarado na negociação. Com 2560×1440 declarado e 1280×720 escolhido (sem
        // fio, testes 47 e 48) o toque saía deslocado; com 1280×720 nos dois, certo.
        val advertisedW = sessionManager.touchWidth.value
        val advertisedH = sessionManager.touchHeight.value
        val videoKnown = stats.width > 0 && stats.height > 0
        val protocolW = if (videoKnown) stats.width else advertisedW
        val protocolH = if (videoKnown) stats.height else advertisedH
        val videoW = if (videoKnown) stats.width else protocolW
        val videoH = if (videoKnown) stats.height else protocolH
        if (protocolW <= 0 || protocolH <= 0) {
            // The other way touch dies silently: video stats only start being
            // collected on SessionState.STREAMING, so a session that comes up via
            // a recovery path without publishing that state leaves these at zero
            // and every touch returns here. touchWidth/Height default to 1920x1080
            // so this should be unreachable — say so if it ever is not.
            val now = System.currentTimeMillis()
            if (now - lastNoTouchSizeWarnAt > 5_000L) {
                lastNoTouchSizeWarnAt = now
                com.leaplink.app.diagnostics.DiagnosticLog.w("input",
                    "Dropping touch — no advertised touchscreen dimensions yet " +
                        "(${protocolW}x${protocolH})")
            }
            return
        }
        // When inner+panel are provided, pretend the view is the panel rect
        // and the codec is the inner rect — this maps edge-of-panel to
        // edge-of-AA-UI (codec col innerW, row innerH) regardless of how the
        // SurfaceView is sized/clipped.
        val effSurfW: Int
        val effSurfH: Int
        val effCodecW: Int
        val effCodecH: Int
        if (innerW > 0 && innerH > 0 && panelW > 0 && panelH > 0) {
            effSurfW = panelW
            effSurfH = panelH
            val protocolInner = TouchCoordinateSpace.innerForProtocol(
                protocolWidth = protocolW,
                protocolHeight = protocolH,
                videoWidth = videoW,
                videoHeight = videoH,
                videoInnerWidth = innerW,
                videoInnerHeight = innerH,
            )
            effCodecW = protocolInner.first
            effCodecH = protocolInner.second
        } else {
            effSurfW = surfaceWidth
            effSurfH = surfaceHeight
            effCodecW = protocolW
            effCodecH = protocolH
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val sx = event.x * effCodecW / effSurfW
            val sy = event.y * effCodecH / effSurfH
            Log.d("TouchDebug", "viewSurf=${surfaceWidth}x${surfaceHeight} " +
                "video=${videoW}x${videoH} protocol=${protocolW}x${protocolH} " +
                "effSurf=${effSurfW}x${effSurfH} effTouch=${effCodecW}x${effCodecH} " +
                "raw=(${event.x.toInt()},${event.y.toInt()}) scaled=(${sx.toInt()},${sy.toInt()})")
            val now = System.currentTimeMillis()
            if (now - lastTouchMappingLogAt > 5_000L) {
                lastTouchMappingLogAt = now
                com.leaplink.app.diagnostics.DiagnosticLog.i(
                    "input",
                    "Touch mapping active: video=${videoW}x${videoH} " +
                        "protocol=${protocolW}x${protocolH} " +
                        "panel=${effSurfW}x${effSurfH} " +
                        "innerTouch=${effCodecW}x${effCodecH}",
                )
            }
        }
        touchForwarder.onTouch(event, effSurfW, effSurfH, effCodecW, effCodecH)
    }

    /** Handle a steering wheel key event. Returns true if consumed. */
    private val suppressedWheelEdges = mutableSetOf<Pair<Int, Long>>()

    fun onKeyEvent(event: KeyEvent): Boolean {
        if (!sessionManager.isProjectionInputActive()) {
            suppressedWheelEdges.clear()
            return false
        }
        val edge = event.keyCode to event.downTime
        val mapped = com.leaplink.app.input.ProjectionKeyPolicy.map(event.keyCode, steeringWheelController.customKeyMap)
        if (edge in suppressedWheelEdges) {
            if (event.action == KeyEvent.ACTION_UP) suppressedWheelEdges.remove(edge)
            return true
        }
        // All CarPlay paths (Activity, MediaSession, accessibility, OEM broadcasts) use
        // the same source-aware router. Do not bypass it with direct HID dispatch.
        if (com.leaplink.app.transport.usb.carplay.CarPlayUiState.isProjecting(carPlayState.value)) {
            return sessionManager.onExternalProjectionKey(event, "key_event")
        }
        if (mapped in com.leaplink.app.input.ProjectionKeyPolicy.forwarded &&
            event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            sessionManager.duplicateHardwareKey(mapped)) {
            if (suppressedWheelEdges.size >= 32) suppressedWheelEdges.clear()
            suppressedWheelEdges += edge
            return true
        }
        return steeringWheelController.onKeyEvent(event)
    }

    /**
     * Run a simulated ignition cycle: shutdown, Bluetooth loss, then reconnect.
     *
     * Exists so the sequence where every recent failure has occurred can be
     * exercised in the driveway, repeatedly, instead of once per drive.
     */
    fun simulateIgnitionCycle() {
        sessionManager.debugSimulateIgnitionCycle()
    }

    /** Called when the SurfaceView surface is created or changed. */
    fun onSurfaceAvailable(surface: Surface, width: Int, height: Int) {
        pendingSurface = surface
        pendingSurfaceWidth = width
        pendingSurfaceHeight = height

        // Debounce surface changes — AAOS animates surface size on launch (788→864 in ~30 steps).
        // Without debounce, each step resets the codec, losing the codec config frame.
        surfaceDebounceJob?.cancel()
        surfaceDebounceJob = viewModelScope.launch {
            kotlinx.coroutines.delay(150)
            Log.d(TAG, "Surface stabilized at ${width}x${height}")
            com.leaplink.app.diagnostics.DiagnosticLog.i("video",
                "Surface stabilized: ${width}x${height}")
            // Motor externo projetando: a superfície é dele, não do decoder do AA.
            externalOwner()?.let { owner ->
                owner.attachSurface(surface, width, height)
                return@launch
            }
            // Publish to the SessionManager so the surface survives decoder
            // recreation regardless of which lifecycle moves first.
            sessionManager.publishSurface(surface, width, height)
            val decoder = sessionManager.videoDecoder
            if (decoder == null) {
                // Say so. This is a silent no-op that produced a black screen
                // with a perfectly healthy 41fps stream behind it: the surface
                // was ready 42s before the decoder existed, and nothing later
                // handed it over. The pending surface is kept and attached when
                // a decoder appears — the log line matters because "Surface
                // stabilized" above makes it look like something happened.
                com.leaplink.app.diagnostics.DiagnosticLog.i("video",
                    "Surface ready but no decoder yet — will attach when one exists")
                return@launch
            }
            decoder.attach(surface, width, height)
            // Surface may have attached after the bridge's SPS/PPS+IDR replay arrived,
            // meaning the IDR was dropped (codec wasn't configured yet). Request a
            // fresh keyframe so the bridge sends a new IDR now that the codec is ready.
            sessionManager.requestKeyframe()
        }
    }

    /** Called when the SurfaceView surface is destroyed. */
    fun onSurfaceDestroyed() {
        pendingSurface = null
        pendingSurfaceWidth = 0
        pendingSurfaceHeight = 0
        com.leaplink.app.session.ExternalProjectionRegistry.current.value?.detachSurface()
        sessionManager.publishSurface(null, 0, 0)
        // detach() touches MediaCodec, which blocks. This is a SurfaceView
        // callback, so it arrives on the main thread.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            sessionManager.videoDecoder?.detach()
        }
    }

    /** Attach pending surface to a newly created decoder. Called by session observer. */
    internal fun attachPendingSurface() {
        val s = pendingSurface
        val d = sessionManager.videoDecoder
        if (s == null || d == null) {
            // Both silent returns produced a black screen with a healthy stream
            // behind it, and neither left a trace. Say which half was missing.
            com.leaplink.app.diagnostics.DiagnosticLog.w("video",
                "Cannot attach surface: pendingSurface=${s != null} decoder=${d != null}")
            return
        }
        d.attach(s, pendingSurfaceWidth, pendingSurfaceHeight)
    }

    private fun registerTransportNetworkCallback() {
        try {
            connectivityManager.registerNetworkCallback(
                NetworkRequest.Builder().build(),
                transportNetworkCallback,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register transport network callback: ${e.message}")
        }
    }

    private fun handleTransportNetworkUpdate(network: Network, reason: String) {
        if (!isTransportNetwork(network)) return
        synchronized(trackedTransportNetworks) {
            trackedTransportNetworks.add(network.networkHandle)
        }
        requestTransportReconnect(reason)
    }

    private fun isTransportNetwork(network: Network): Boolean {
        val linkProps = connectivityManager.getLinkProperties(network)
        val interfaceName = linkProps?.interfaceName
        if (selectedNetworkInterfaceName.isNotBlank() && interfaceName == selectedNetworkInterfaceName) {
            return true
        }

        val caps = connectivityManager.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)
    }

    private fun requestTransportReconnect(reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTransportNetworkEventAt < 750L) return
        lastTransportNetworkEventAt = now
        Log.i(TAG, "Transport network event: $reason")
    }

    override fun onCleared() {
        wirelessWake.close()
        bluetoothBrowser.close()
        centralGesture.reset()
        try {
            connectivityManager.unregisterNetworkCallback(transportNetworkCallback)
        } catch (_: Exception) {}
        wifiAvailableCallback?.let {
            try { connectivityManager.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        wifiAvailableCallback = null
        sessionManager.onDecoderCreated = null
        videoStatsJob?.cancel()
        audioStatsJob?.cancel()
        // A gravação em arquivo segue: é do processo, não desta tela (teste35, 10:12).
        unregisterUsbStorageReceiver()
        // onCleared() runs on the main thread. Hand the native teardown to a
        // plain thread — viewModelScope is already cancelled by this point, so a
        // coroutine here would never run.
        Thread({
            kotlinx.coroutines.runBlocking { sessionManager.stop(); releaseAndroidP2p() }
        }, "oal-session-stop").start()
        super.onCleared()
    }
}
