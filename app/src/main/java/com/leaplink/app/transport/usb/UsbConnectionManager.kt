package com.leaplink.app.transport.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbConstants as AndroidUsbConstants
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import com.leaplink.app.data.AppPreferences
import com.leaplink.app.data.KnownUsbPhone
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.aasdk.AasdkTransportPipe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * USB connection state machine.
 */
enum class UsbConnectionState {
    IDLE,
    DEVICE_DETECTED,
    AWAITING_USER_SELECTION,
    PERMISSION_REQUESTED,
    SWITCHING_TO_ACCESSORY,
    ACCESSORY_DETECTED,
    CONNECTING,
    CONNECTED,
}

/**
 * A user-visible USB device candidate shown in the picker.
 */
data class UsbDeviceCandidate(
    val deviceName: String,        // stable id from UsbDevice.deviceName (e.g. /dev/bus/usb/001/002)
    val vendorId: Int,
    val productId: Int,
    val friendlyName: String,      // manufacturer + product, falling back to VID:PID
    val isAccessoryMode: Boolean,  // true if already in Google Accessory mode
    val isLikelyPhone: Boolean = false, // heuristic: exposes ADB/MTP/PTP/vendor interfaces
    /** Este VID:PID já respondeu ao GET_PROTOCOL do AOA. Ver [UsbAoaProbeMemory]. */
    val respondsAoa: Boolean = false,
    /** VID de fabricante de celular conhecido. Ver [UsbDevicePolicy.isKnownPhoneVendor]. */
    val isPhoneVendor: Boolean = false,
    /**
     * A qual protocolo de projeção esta identidade USB pertence, pelo
     * catálogo ([UsbGadgetCatalog]).
     *
     * `ANDROID_AUTO` é o padrão também para o que o catálogo não conhece: um
     * celular desconhecido tem de continuar alcançável pela sondagem AOA.
     */
    val protocol: com.leaplink.app.protocol.ProtocolKind =
        com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO,
)

/** Celular identificado pelos descritores USB; alimenta a lista de memorizados. */
data class UsbPhoneIdentity(
    val phoneId: String,
    val friendlyName: String,
    /**
     * VID/PID em modo normal. Gravado junto do celular memorizado para que a
     * próxima plugada seja reconhecida antes da permissão USB — a série, que
     * forma o [phoneId], só é legível depois dela.
     */
    val vendorId: Int = 0,
    val productId: Int = 0,
    /** Modelo informado pelo Android Auto, traduzido. Ver [com.leaplink.app.data.PhoneModelNames]. */
    val modelLabel: String = "",
) {
    /** Nome para frases ("aprove no ..."): o modelo, quando o Android Auto ja o disse. */
    val displayName: String get() = modelLabel.ifBlank { friendlyName }
}

/**
 * Manages the full USB transport lifecycle:
 *   1. Monitors USB attach/detach events
 *   2. Requests USB permission from the user
 *   3. Performs AOA v2 handshake to switch phone to accessory mode
 *   4. Opens bulk endpoints and creates AasdkTransportPipe
 *   5. Delivers the pipe to the session via [onTransportReady]
 *
 * Mirrors the lifecycle pattern of TcpConnector.
 */
class UsbConnectionManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onTransportReady: (AasdkTransportPipe) -> Unit,
    private val onTransportDetached: (AasdkTransportPipe, () -> Unit) -> Unit = { _, retired -> retired() },
    /**
     * Esta instancia nasce de uma sessao que morreu. Um celular que ja esta em
     * modo acessorio nao pode ser simplesmente reaberto: o Android Auto dele
     * continua preso a sessao morta e nunca termina o handshake (52 tentativas
     * seguidas no emulador em 08/10/2026). Antes de conectar, ele e
     * forcado a reenumerar. Ver [reenumerateStaleAccessory].
     */
    private val reenumerateOnStart: Boolean = false,
) {
    companion object {
        private const val TAG = "UsbConnectionManager"

        /** Quanto uma etapa de conexão sem celular no cabo espera antes de voltar ao início. */
        private const val STALLED_CONNECTION_MS = 10_000L

        /** Etapas em que a tela fica "em andamento" e a lista não responde a toque. */
        private val STALLABLE_STATES = setOf(
            UsbConnectionState.DEVICE_DETECTED,
            UsbConnectionState.PERMISSION_REQUESTED,
            UsbConnectionState.SWITCHING_TO_ACCESSORY,
            UsbConnectionState.ACCESSORY_DETECTED,
            UsbConnectionState.CONNECTING,
            // Só vale sem conexão aberta (o vigia confere currentPipe).
            UsbConnectionState.CONNECTED,
        )
        private const val ACTION_USB_PERMISSION = "com.leaplink.app.USB_PERMISSION"
        /**
         * Poll cadence while waiting for the phone to re-enumerate in accessory
         * mode. 100ms (was 500ms) so we notice within ~a tenth of a second of the
         * device appearing — on a head unit this delay is on the critical path of
         * every connect and reconnect, and the poll itself is just a HashMap read.
         */
        /**
         * Período da revarredura do barramento enquanto não há sessão.
         *
         * `usbManager.deviceList` é uma chamada de binder barata; dois
         * segundos dão reconexão perceptivelmente imediata sem pesar.
         */
        private const val RESCAN_INTERVAL_MS = 2_000L
        private const val WIRELESS_YIELD_TIMEOUT_MS = 3_000L

        /**
         * Espera antes de a conexao automatica repetir uma tentativa que
         * falhou. Longa o bastante para o usuario destravar o celular, curta o
         * bastante para ele nao desistir e tirar o cabo.
         */
        private const val FAILED_ATTEMPT_BACKOFF_MS = 15_000L

        /**
         * Carencia antes de levantar o dialogo de permissao para um aparelho
         * **em modo acessorio**.
         *
         * O Android concede a permissao de USB implicitamente ao app que
         * recebe `ACTION_USB_DEVICE_ATTACHED`, e o acessorio reenumerado gera
         * esse intent. So que a nossa varredura o encontra antes: o laco de
         * [performAoaSwitch] olha o barramento a cada 100 ms, enquanto o
         * intent ainda passa pelo ActivityManager e por uma activity que
         * precisa nascer. Quem chegava primeiro era a varredura — e pedia na
         * mao o que ia ser dado de graca um instante depois. Era esse o
         * dialogo que voltava a cada reconexao do mesmo celular.
         *
         * Vale apenas para o acessorio, porque so dele sabemos que o intent
         * esta a caminho: fomos nos que provocamos a reenumeracao.
         */
        internal const val IMPLICIT_PERMISSION_GRACE_MS = 1_500L

        /** Passo da espera por essa concessao. */
        private const val IMPLICIT_PERMISSION_POLL_MS = 50L

        private const val ACCESSORY_SCAN_INTERVAL_MS = 100L
        /** Quanto esperar o celular sair do barramento a cada degrau da reenumeracao. */
        private const val REENUMERATION_WAIT_MS = 3_000L
        /** 100ms x 100 = 10s budget, unchanged in wall-clock terms from 500ms x 20. */
        private const val ACCESSORY_SCAN_MAX_ATTEMPTS = 100

        /**
         * Device/interface classes that can never be an Android phone acting as
         * an AOA source: 0x01 audio, 0x03 HID, 0x07 printer, 0x08 mass storage,
         * 0x09 hub, 0x0B smart card, 0x0E video (webcams).
         */
        private val EXCLUDED_USB_CLASSES = setOf(0x01, 0x03, 0x07, 0x08, 0x09, 0x0B, 0x0E)

        /**
         * Este processo ja pos ou abriu um celular em modo acessorio.
         *
         * Um acessorio encontrado antes disso e heranca: o app foi fechado, ou
         * a central dormiu, com o celular no cabo. O Android Auto do celular
         * continua preso a sessao antiga e nunca termina o handshake — a
         * primeira tentativa gastava 15 s ate o timeout antes de reenumerar
         * (visto no emulador com o A54 em 09/10/2026). Ver [scanExistingDevices].
         *
         * By fmuniz.
         */
        @Volatile private var accessoryOwnedByThisProcess = false

        private val _status = MutableStateFlow("Idle")
        val status: StateFlow<String> = _status.asStateFlow()

        private val _connectionState = MutableStateFlow(UsbConnectionState.IDLE)
        val connectionState: StateFlow<UsbConnectionState> = _connectionState.asStateFlow()

        private val _availableDevices = MutableStateFlow<List<UsbDeviceCandidate>>(emptyList())
        val availableDevices: StateFlow<List<UsbDeviceCandidate>> = _availableDevices.asStateFlow()


        /** Celular da sessão USB ativa, ou null sem sessão. */
        private val _connectedPhone = MutableStateFlow<UsbPhoneIdentity?>(null)
        val connectedPhone: StateFlow<UsbPhoneIdentity?> = _connectedPhone.asStateFlow()

        @Volatile
        private var activeInstance: UsbConnectionManager? = null

        /** Called from the UI when the user picks a device from the picker. */
        fun selectDevice(deviceName: String) {
            // Um toque num aparelho desfaz o "Encerrar projeção".
            com.leaplink.app.session.ProjectionArbiter.resumeAfterStop()
            activeInstance?.onUserSelectedDevice(deviceName)
        }

        /**
         * Conecta ao celular memorizado [phoneId] se ele estiver no cabo.
         *
         * Caminho do toque na linha do celular na tela inicial. Vale também
         * com a conexão automática desligada: é uma ação explícita.
         */
        fun connectSaved(phoneId: String) {
            com.leaplink.app.session.ProjectionArbiter.resumeAfterStop()
            activeInstance?.onUserSelectedSavedPhone(phoneId)
        }

        /**
         * Dispositivo entregue pelo sistema no intent USB_DEVICE_ATTACHED.
         *
         * Vale ouro: o Android concede permissao implicita ao app que recebe
         * esse intent, e ela dura ate o cabo sair. Usar o objeto que veio no
         * intent evita o [UsbManager.requestPermission] e, com ele, o segundo
         * dialogo que o usuario via a cada plugada mesmo tendo marcado
         * "sempre abrir" - o "sempre" do resolvedor escolhe qual app abre,
         * nao concede acesso ao dispositivo.
         *
         * Guardado tambem quando ainda nao ha instancia ativa: o intent chega
         * antes de a sessao subir na partida a frio.
         */
        fun onAttachIntent(device: UsbDevice) {
            com.leaplink.app.session.AutoConnect.noteUsbPhoneActivity(device.vendorId)
            pendingAttachIntentDevice = device
            _attachIntents.tryEmit(device)
            val instance = activeInstance
            if (instance != null) instance.consumeAttachIntentDevice()
            else _attachWithoutStandby.tryEmit(device.deviceName)
        }

        /**
         * Aparelho plugado sem a espera do cabo rodando: o CarPlay sem fio aberto pelo
         * toque desliga a espera, e ninguém a religava quando ele parava (teste57: o
         * iPhone plugado depois ficou sem resposta). A tela religa a espera ao ouvir isto.
         */
        private val _attachWithoutStandby = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
        val attachWithoutStandby: kotlinx.coroutines.flow.SharedFlow<String> = _attachWithoutStandby

        /**
         * Todo aparelho plugado, com ou sem a espera do cabo. A tela usa para
         * passar o Android Auto sem fio para o cabo quando o mesmo celular é
         * plugado (ver `ProjectionViewModel.handOffWirelessToCable`).
         */
        private val _attachIntents = kotlinx.coroutines.flow.MutableSharedFlow<UsbDevice>(extraBufferCapacity = 1)
        val attachIntents: kotlinx.coroutines.flow.SharedFlow<UsbDevice> = _attachIntents

        /** A espera do cabo (ou uma sessão USB) está rodando. */
        val standbyRunning: Boolean get() = activeInstance?.isRunning == true

        @Volatile
        private var pendingAttachIntentDevice: UsbDevice? = null

        /**
         * Primeiro frame de video decodificado desta sessao.
         *
         * So aqui o aparelho e gravado na lista de memorizados. Antes a
         * gravacao acontecia assim que o transporte subia — isto e, assim que
         * os endpoints abriam, muito antes do handshake do Android Auto. No
         * teste de campo de 07/10/2026 o celular foi memorizado numa sessao em
         * que **nenhum frame chegou**, e a lista que decide a conexao
         * automatica passou a apontar para um aparelho que nunca projetou.
         * Entregar imagem e a unica prova que interessa.
         */
        fun onVideoDelivered() {
            activeInstance?.confirmMemorizedPhone()
        }

        /**
         * `device_name` da descoberta de servicos do Android Auto (ex.
         * "samsung SM-A546E"). Chega antes do primeiro quadro, entao entra na
         * identidade pendente e e gravado junto com o celular memorizado.
         */
        fun onPhoneReportedName(deviceName: String) {
            activeInstance?.applyReportedName(deviceName)
        }

        /**
         * Ultimo recurso do botao "Reconectar": pede ao aparelho em modo
         * acessorio que reinicie o acessorio, provocando a reenumeracao que
         * hoje so acontece desplugando o cabo na mao.
         *
         * Nunca automatico — ver [UsbAccessoryMode.restartAccessory].
         *
         * @return true se algum aparelho aceitou o pedido
         */
        fun forceReenumeration(): Boolean = activeInstance?.restartAccessoryDevices() ?: false

        /**
         * A proxima instancia trata o acessorio presente como heranca e o
         * reenumera antes de conectar — para quem encerrou a sessao de
         * proposito (Reconectar) e vai abrir outra no mesmo cabo.
         *
         * By fmuniz.
         */
        fun treatAccessoryAsStale() {
            accessoryOwnedByThisProcess = false
        }
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager

    /**
     * Sondagem do CarPlay com fio (diagnóstico, sem projeção). Criada na
     * primeira vez que um iPhone aparece; ver [maybeStartCarPlayProbe].
     */
    private var carPlayProbe: com.leaplink.app.transport.usb.carplay.CarPlayHandshakeProbe? = null
    private val iphoneMatcher = com.leaplink.app.transport.usb.carplay.IphoneUsbMatcher.appleVendor()

    /**
     * Já sondou o iPhone desta plugada. Volta a `false` quando não há mais
     * aparelho Apple no barramento: o pedido `0x52` reenumera o iPhone, e o
     * aparelho que volta (outro `UsbDevice`) não pode disparar outra sondagem.
     */
    @Volatile private var carPlayProbeDone = false

    @Volatile
    private var isRunning = false

    /** Aparelho identificado, aguardando o primeiro frame para ser memorizado. */
    private val pendingMemorize =
        java.util.concurrent.atomic.AtomicReference<UsbPhoneIdentity?>(null)

    @Volatile
    private var currentPipe: UsbTransportPipe? = null

    @Volatile
    private var currentAasdkPipe: AasdkTransportPipe? = null

    private val transportOwnership = UsbTransportOwnership()
    private val transportStateLock = Any()
    private val detachedDeviceNames =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val retirementPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Guards the connect path against being entered twice for the same
     * accessory. Two independent callers race here on every USB session:
     *
     *  1. the [ACTION_USB_PERMISSION] broadcast → [onPermissionGranted], and
     *  2. the [performAoaSwitch] re-enumeration poll loop, which rescans for
     *     the switched accessory and calls [requestPermissionOrConnect] again.
     *
     * Before this guard both paths reached [connectToAccessory] and each one
     * invoked [onTransportReady], so `AasdkSession` ran `nativeCreateSession`
     * + `nativeStartSession` a second time on a live session. The duplicate
     * start forced a `nativeStopSession` from the wrong thread and tripped the
     * `JniSession::stop()` io_service join — an ANR (observed 2026-07-27 on
     * car app 0.1.371: two tombstoned dumps in three minutes, every session
     * showing a duplicate "USB endpoints opened" / "Starting native aasdk
     * session (USB)" pair ~5ms apart).
     *
     * Claiming is atomic via [connectClaimed] so whichever path arrives first
     * wins and the loser becomes a no-op.
     */
    private val connectClaimed = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Uma troca para modo acessório (AOA) em andamento; ver [onPermissionGranted]. */
    private val aoaSwitchInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val wirelessYieldInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** A reserva de protocolo do AA, tomada junto com [connectClaimed]. */
    @Volatile private var aaReservation: Long? = null

    /** Solta o slot de conexão e, com ele, a reserva de protocolo do AA. */
    private fun releaseConnectClaim() {
        connectClaimed.set(false)
        aaReservation?.let(com.leaplink.app.session.ProjectionArbiter::release)
        aaReservation = null
    }

    /**
     * deviceName of the device we currently have a permission dialog in flight for,
     * or null. Prevents a second dialog being stacked for the same device when both
     * the existing-device scan and the ATTACHED broadcast fire for one plug-in.
     * Cleared as soon as the request resolves (granted, denied, or device detached).
     */
    private val pendingPermissionDevice =
        java.util.concurrent.atomic.AtomicReference<String?>(null)

    @Volatile
    private var currentConnection: UsbDeviceConnection? = null

    private var scanJob: Job? = null
    private var preferencesJob: Job? = null

    /**
     * Espelho de `usb_auto_connect`. Volátil e não suspenso porque é lido
     * dentro do receiver de broadcast e do tick de varredura.
     */
    @Volatile
    private var autoConnectEnabled: Boolean = AppPreferences.DEFAULT_USB_AUTO_CONNECT

    /**
     * A conexão automática vale agora? Depois de "Encerrar projeção" não: o
     * cabo fica como com ela desligada até o usuário tocar num aparelho.
     */
    private val autoConnectAllowed: Boolean
        get() = autoConnectEnabled && !com.leaplink.app.session.ProjectionArbiter.stoppedByUser.value

    /** Espelho da lista de celulares memorizados, pelo mesmo motivo. */
    @Volatile
    private var knownPhones: List<KnownUsbPhone> = emptyList()

    /** Espelho de quem já respondeu / recusou AOA. Ver [UsbAoaProbeMemory]. */
    @Volatile
    private var aoaProbes = UsbAoaProbeMemory()

    /**
     * A memória de AOA gravada já foi lida. Até lá não se sonda nada: a primeira
     * varredura roda antes do DataStore responder, e era assim que o hardware da
     * central já marcado como mudo voltava a ser sondado — com diálogo de
     * permissão USB — a cada abertura do app (C10, 10/10/2026).
     */
    @Volatile private var aoaProbesLoaded = false
    private val aoaProbesLock = Any()

    /**
     * O usuário pediu esta conexão tocando na tela.
     *
     * Com a conexão automática desligada nada conecta sozinho — mas a volta
     * da troca AOA chega como uma reenumeração nova, e sem esta marca ela
     * seria recusada no meio do caminho que o próprio usuário iniciou.
     */
    @Volatile
    private var userInitiatedConnect: Boolean = false

    /**
     * Dispositivos cuja permissao USB o usuario recusou.
     *
     * A revarredura periodica tornaria a recusa inutil: dois segundos depois o
     * app levantaria o mesmo dialogo, para sempre. Uma recusa vale ate o
     * dispositivo ser replugado ou o usuario tocar nele de proposito.
     */
    private val permissionDeniedDevices =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Acessorios que ja gastaram a carencia de [IMPLICIT_PERMISSION_GRACE_MS].
     *
     * A carencia vale uma vez por aparelho: se a concessao implicita nao veio,
     * ela nao vai vir, e repeti-la a cada tentativa somaria 1,5 s de espera a
     * cada tique da revarredura sem trazer nada. Limpa ao desplugar — cada
     * plugada nova tem a sua.
     */
    private val graceWaited =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Dispositivos em espera depois de uma tentativa que falhou sem ser
     * recusa - tipicamente troca AOA malsucedida com o celular bloqueado.
     *
     * Vale tentar de novo, mas nao a cada tique: o valor e o instante a partir
     * do qual a conexao automatica pode voltar a tentar.
     */
    private val retryNotBeforeMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Dispositivos cuja permissão foi pedida só para sondar, sem trocar. */
    private val probeOnlyDevices = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * O AA cedeu a projeção (outro protocolo, "Encerrar projeção") com o celular
     * em modo acessório: o próximo toque nele reenumera antes de conectar, como
     * o "Reconectar".
     */
    @Volatile private var restartAccessoryOnTap = false

    /** Reenumeracao de [reenumerateOnStart] ainda nao feita (uma vez por instancia). */
    private val reenumerationPending = java.util.concurrent.atomic.AtomicBoolean(true)

    /** Reenumeracao em curso: a revarredura nao pode reconectar no acessorio velho. */
    private val reenumerating = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Ultima decisao registrada no log.
     *
     * A revarredura reavalia a cada [RESCAN_INTERVAL_MS]; sem isto, esperar o
     * usuario escolher encheria o log com a mesma linha de dois em dois
     * segundos e enterraria o que importa num diagnostico.
     */
    @Volatile
    private var lastLoggedDecision: UsbAutoConnectPolicy.Decision? = null

    /**
     * Identidade lida do celular antes da troca AOA. Alguns aparelhos expõem
     * descritores genéricos no modo acessório; o nome de antes da troca é o útil.
     */
    @Volatile
    private var preSwitchIdentity: UsbPhoneIdentity? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (device != null) UsbAttachClock.onAttached(device)
                    if (device != null && isRunning) {
                        OalLog.i(TAG, "USB device attached: ${device.deviceName} " +
                                "VID=${String.format("%04X", device.vendorId)} " +
                                "PID=${String.format("%04X", device.productId)}")
                        handleDeviceAttached(device)
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (device == null) {
                        OalLog.w(TAG, "USB detach had no device identity — leaving active transport alone")
                    } else {
                        UsbAttachClock.onDetached(device)
                        OalLog.i(TAG, "USB device detached: ${device.deviceName}")
                        handleDeviceDetached(device)
                    }
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    // The dialog has resolved either way — release the guard so a
                    // later, legitimate request (e.g. user retries, or the phone is
                    // re-plugged) is not suppressed.
                    val prompted = pendingPermissionDevice.getAndSet(null)
                    if (granted && device != null) {
                        OalLog.i(TAG, "USB permission granted for: ${device.deviceName}")
                        permissionDeniedDevices.remove(device.deviceName)
                        onPermissionGranted(device)
                    } else {
                        val deniedName = device?.deviceName ?: prompted
                        OalLog.w(TAG, "USB permission denied for $deniedName — not asking " +
                                "again until it is re-plugged or tapped")
                        deniedName?.let { permissionDeniedDevices.add(it) }
                        userInitiatedConnect = false
                        _status.value = "USB permission denied"
                        _connectionState.value = UsbConnectionState.IDLE
                    }
                }
            }
        }
    }

    fun start() {
        if (isRunning) return
        isRunning = true
        activeInstance = this
        // O usuário escolheu o dongle com o AA projetando: o AA cede como numa
        // queda de transporte, e a trava abaixo o impede de voltar sozinho.
        com.leaplink.app.session.ProjectionArbiter.onYieldRequested(
            com.leaplink.app.session.ProjectionArbiter.Owner.ANDROID_AUTO,
        ) {
            scope.launch(Dispatchers.IO) {
                OalLog.i(TAG, "User chose another protocol — Android Auto yields the projection")
                // Do lado do celular a sessão acabou; reabrir o mesmo acessório
                // não termina o handshake (08/10/2026). O próximo toque reenumera.
                restartAccessoryOnTap = true
                closePipe()
                // Sem isto o estado ficava em CONNECTED sem conexão: a tela seguia em
                // "Conectando ao celular" depois do "Encerrar", e um desplugue nem era
                // notado (o cabo já não tinha dono) — carro, 15/10 16:20.
                _connectionState.value = UsbConnectionState.IDLE
                _status.value = ""
                publishCandidates()
            }
        }
        _connectionState.value = UsbConnectionState.IDLE
        _status.value = "Waiting for USB device..."

        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        androidx.core.content.ContextCompat.registerReceiver(
            context, usbReceiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        observePreferences()

        // Enumerate currently-attached devices and either auto-connect to an
        // already-switched accessory or publish the candidate list for the UI.
        scanExistingDevices()
        consumeAttachIntentDevice()
        startRescanTicker()
    }

    /**
     * Conecta ao dispositivo que veio no intent de attach, se houver um
     * guardado e ele ainda estiver no barramento.
     */
    private fun consumeAttachIntentDevice() {
        if (!isRunning) return
        val device = pendingAttachIntentDevice ?: return
        pendingAttachIntentDevice = null
        if (usbManager.deviceList[device.deviceName] == null) {
            OalLog.i(TAG, "Attach-intent device ${device.deviceName} is already gone — ignoring")
            return
        }
        val implicit = usbManager.hasPermission(device)
        OalLog.i(TAG, "Attach intent for ${device.deviceName} " +
                "(${"%04X:%04X".format(device.vendorId, device.productId)}) " +
                "implicitPermission=$implicit")
        // O intent e um evento fisico de plugar: desfaz recusa e espera.
        permissionDeniedDevices.remove(device.deviceName)
        retryNotBeforeMs.remove(device.deviceName)
        detachedDeviceNames.remove(device.deviceName)
        // iPhone ou adaptador: nada de AOA. O GET_PROTOCOL num iPhone so volta
        // -1 e o marca como "nao responde AOA" — e chega a ele logo antes do
        // pedido de modo do CarPlay (visto no emulador com iPhone, 09/10/2026).
        if (UsbGadgetCatalog.isForeignToAndroidAuto(device.vendorId, device.productId)) {
            publishCandidates()
            maybeStartCarPlayProbe()
            maybeNotifyCarlinkit()
            return
        }
        if (!implicit && !autoConnectAllowed && !userInitiatedConnect) {
            // Sem a concessao implicita, conectar aqui levantaria um dialogo -
            // e com a conexao automatica desligada nada deve acontecer sozinho.
            publishCandidates()
            return
        }
        requestPermissionOrConnect(device)
    }

    /**
     * Mantém [autoConnectEnabled] em dia e descarta o histórico antigo de telefones no cabo.
     *
     * Ler o DataStore é suspenso e a decisão de conectar acontece em
     * callbacks síncronos (broadcast de USB, tick de varredura), então o valor
     * é espelhado em campo volátil em vez de consultado na hora.
     */
    private fun observePreferences() {
        val preferences = AppPreferences.getInstance(context)
        preferencesJob = scope.launch(Dispatchers.IO) {
            launch { watchStalledConnection() }
            launch {
                // "Encerrar projeção": um toque anterior não vale mais como pedido.
                com.leaplink.app.session.ProjectionArbiter.stoppedByUser.collect { stopped ->
                    if (stopped) userInitiatedConnect = false
                    // O que já estava no cabo quando o usuário encerrou: só um aparelho
                    // fora desta lista libera a trava (ver releaseUserStopForNewDevice).
                    busAtUserStop = if (stopped) {
                        val onBus = runCatching { usbManager.deviceList.values.map(::busKey).toSet() }
                            .getOrDefault(emptySet())
                        // No AA o celular estava em modo acessório; ao sair dele volta com o
                        // VID:PID normal, que não pode contar como aparelho novo.
                        val aaPhone = lastAaPhoneKey.takeIf {
                            com.leaplink.app.session.ProjectionArbiter.ownerAtUserStop ==
                                com.leaplink.app.session.ProjectionArbiter.Owner.ANDROID_AUTO
                        }
                        onBus + listOfNotNull(aaPhone)
                    } else {
                        emptySet()
                    }
                }
            }
            launch {
                preferences.usbAutoConnect.collect { enabled ->
                    val changed = autoConnectEnabled != enabled
                    autoConnectEnabled = enabled
                    // Ligar a conexão automática com o cabo já plugado deve
                    // valer na hora, sem exigir replugar.
                    if (changed && enabled) autoConnectIfPossible()
                }
            }
            launch {
                com.leaplink.app.data.KnownUsbPhonesStore(preferences).phones.collect {
                    knownPhones = it
                }
            }
            launch {
                preferences.usbAoaResponders
                    .combine(preferences.usbAoaNonResponders) { yes, no ->
                        UsbAoaProbeMemory(UsbAoaProbeMemory.parse(yes), UsbAoaProbeMemory.parse(no))
                    }
                    .collect { stored ->
                        synchronized(aoaProbesLock) {
                            // Soma ao que esta sessao ja descobriu e ainda nao gravou.
                            aoaProbes = UsbAoaProbeMemory(
                                aoaProbes.responders + stored.responders,
                                (aoaProbes.nonResponders + stored.nonResponders) -
                                    (aoaProbes.responders + stored.responders),
                            )
                        }
                        val firstLoad = !aoaProbesLoaded
                        aoaProbesLoaded = true
                        publishCandidates()
                        if (firstLoad) autoConnectIfPossible()
                    }
            }
        }
    }

    /**
     * Registra a resposta de [device] ao GET_PROTOCOL e grava.
     *
     * Um mudo também sai da lista de celulares memorizados: versões até a
     * 0.3.4 memorizavam na identificação, antes de qualquer frame, e é assim
     * que hardware da própria central foi parar em "Seus celulares".
     */
    private fun recordAoaProbe(device: UsbDevice, responded: Boolean) {
        val vid = device.vendorId
        val pid = device.productId
        val updated = synchronized(aoaProbesLock) {
            val next = if (responded) aoaProbes.withResponder(vid, pid)
                       else aoaProbes.withNonResponder(vid, pid)
            if (next == aoaProbes) return
            aoaProbes = next
            next
        }
        if (!responded && updated.isKnownSilent(vid, pid)) {
            OalLog.i(TAG, "${UsbAoaProbeMemory.key(vid, pid)} (${friendlyNameFor(device)}) " +
                    "does not answer AOA — hidden from the device list from now on")
        }
        val preferences = AppPreferences.getInstance(context)
        scope.launch(Dispatchers.IO) {
            runCatching {
                preferences.setUsbAoaProbes(
                    UsbAoaProbeMemory.serialize(updated.responders),
                    UsbAoaProbeMemory.serialize(updated.nonResponders),
                )
            }.onFailure { OalLog.w(TAG, "Failed to store AOA probe result: ${it.message}") }
        }
    }

    /**
     * Revarre o barramento enquanto não há sessão.
     *
     * ACTION_USB_DEVICE_ATTACHED só é emitido na transição física. Um celular
     * que já estava no cabo quando o app subiu — depois de sair do LeapLink e
     * voltar, o caso relatado em campo em 07/10/2026 — nunca gera o broadcast,
     * e o app ficava em "aguardando conexão USB" com o cabo plugado até o
     * usuário tirar e pôr de novo. A varredura periódica fecha esse buraco
     * independentemente do motivo pelo qual o evento não veio.
     */
    private fun startRescanTicker() {
        scanJob?.cancel()
        scanJob = scope.launch(Dispatchers.IO) {
            while (isActive && isRunning) {
                delay(RESCAN_INTERVAL_MS)
                if (!isRunning) break
                // Sessão viva ou conexão em andamento: nada a revarrer.
                if (currentPipe != null || connectClaimed.get()) continue
                if (_connectionState.value == UsbConnectionState.PERMISSION_REQUESTED) continue
                runCatching {
                    publishCandidates()
                    autoConnectIfPossible()
                    maybeStartCarPlayProbe()
                    maybeNotifyCarlinkit()
                }.onFailure { OalLog.w(TAG, "Rescan tick failed: ${it.message}") }
            }
        }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        if (activeInstance === this) {
            activeInstance = null
            com.leaplink.app.session.ProjectionArbiter.onYieldRequested(
                com.leaplink.app.session.ProjectionArbiter.Owner.ANDROID_AUTO, null,
            )
        }
        scanJob?.cancel()
        scanJob = null
        preferencesJob?.cancel()
        preferencesJob = null
        userInitiatedConnect = false
        permissionDeniedDevices.clear()
        graceWaited.clear()
        retryNotBeforeMs.clear()
        lastLoggedDecision = null
        try {
            context.unregisterReceiver(usbReceiver)
        } catch (_: IllegalArgumentException) { }
        carPlayProbe?.cancel()
        closePipe()
        retirementPending.set(false)
        pendingPermissionDevice.set(null)
        _availableDevices.value = emptyList()
        _connectionState.value = UsbConnectionState.IDLE
        _status.value = "Stopped"
    }

    private fun scanExistingDevices() {
        val devices = usbManager.deviceList
        OalLog.i(TAG, "Scanning ${devices.size} existing USB devices")

        // Auto-handle a device already in accessory mode — this is the return
        // path after we triggered an AOA switch on a previous selection, so
        // there's no point re-prompting the user. Permission is still requested
        // (it persists across the re-enumeration on most cars but not all).
        for ((_, device) in devices) {
            if (UsbConstants.isAccessoryDevice(device.vendorId, device.productId)) {
                if (!autoConnectAllowed && !userInitiatedConnect) {
                    OalLog.i(TAG, "Accessory-mode device present but auto-connect is off — waiting for a tap")
                    break
                }
                // Reenumera antes de conectar quando a sessao anterior morreu
                // ou quando o acessorio veio de antes deste processo.
                val inherited = !accessoryOwnedByThisProcess
                if ((reenumerateOnStart || inherited) &&
                    reenumerationPending.compareAndSet(true, false)
                ) {
                    if (inherited && !reenumerateOnStart) {
                        OalLog.i(TAG, "Accessory ${device.deviceName} predates this process — " +
                                "restarting it before the first attempt")
                    }
                    // Daqui em diante o acessorio e deste processo: se a
                    // reenumeracao nao surtir efeito, a proxima tentativa
                    // segue o caminho normal de falha, sem repetir isto.
                    accessoryOwnedByThisProcess = true
                    detachedDeviceNames.remove(device.deviceName)
                    _connectionState.value = UsbConnectionState.SWITCHING_TO_ACCESSORY
                    _status.value = "Restarting the phone's USB connection..."
                    reenumerating.set(true)
                    scope.launch(Dispatchers.IO) {
                        try { reenumerateStaleAccessory(device) } finally { reenumerating.set(false) }
                    }
                    return
                }
                OalLog.i(TAG, "Found device already in accessory mode: ${device.deviceName}")
                detachedDeviceNames.remove(device.deviceName)
                if (keepClaimedSession(device)) return
                if (restartAccessoryIfYielded(device)) return
                _connectionState.value = UsbConnectionState.ACCESSORY_DETECTED
                requestPermissionOrConnect(device)
                return
            }
        }

        publishCandidates()
        autoConnectIfPossible()
    }

    /**
     * Conecta sozinho sempre que der, delegando a escolha a
     * [UsbAutoConnectPolicy].
     *
     * O escolhedor continua existindo como saída de emergência, mas no caso
     * normal — celular já memorizado, ou primeiro celular num cabo que só tem
     * ele — não deve aparecer.
     */
    private fun autoConnectIfPossible() {
        if (!isRunning) return
        if (!aoaProbesLoaded) return // ver aoaProbesLoaded
        if (carPlayRunning() || carlinkitHasProjection()) return
        if (!userInitiatedConnect && com.leaplink.app.session.ProjectionArbiter.stoppedByUser.value) return
        // A seleção automática pelo cabo preserva a sessão AA sem fio.
        if (!userInitiatedConnect && androidAutoWirelessLive()) return
        if (reenumerating.get()) return
        if (currentPipe != null || connectClaimed.get()) return
        if (_connectionState.value == UsbConnectionState.PERMISSION_REQUESTED) return

        val now = System.currentTimeMillis()
        val candidates = _availableDevices.value.filterNot { candidate ->
            candidate.deviceName in permissionDeniedDevices ||
                (retryNotBeforeMs[candidate.deviceName] ?: 0L) > now ||
                // iPhones e adaptadores ficam na lista — é o que o cabo tem —
                // mas fora da conexão automática. Um iPhone não responde AOA e
                // um adaptador responde coisa que não é AOA; em ambos os casos
                // a tentativa termina em GET_PROTOCOL -1 e num recuo de 15 s
                // que atrasa o celular de verdade. Mesmo desperdício que a
                // ponte interna do C10 causava; ver [UsbDevicePolicy].
                candidate.protocol != com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO
        }
        val decision = UsbAutoConnectPolicy.decide(
            candidates = candidates,
            autoConnectEnabled = autoConnectAllowed || userInitiatedConnect,
        )
        when (decision) {
            is UsbAutoConnectPolicy.Decision.Connect -> {
                val target = candidates.firstOrNull { it.deviceName == decision.deviceName } ?: return
                val device = usbManager.deviceList[decision.deviceName] ?: return
                OalLog.i(TAG, "Auto-connecting USB device: ${target.friendlyName} " +
                        "(${"%04X:%04X".format(target.vendorId, target.productId)}, " +
                        "${decision.reason}) — no picker needed")
                if (restartAccessoryIfYielded(device)) return
                _status.value = "Connecting to ${target.friendlyName}..."
                requestPermissionOrConnect(device)
            }
            UsbAutoConnectPolicy.Decision.AskUser ->
                if (lastLoggedDecision != decision) {
                    OalLog.i(TAG, "Not auto-connecting: ${candidates.size} candidates and none " +
                            "memorized — falling back to picker")
                }
            is UsbAutoConnectPolicy.Decision.Probe -> {
                val device = usbManager.deviceList[decision.deviceName] ?: return
                probeOnlyDevices.add(device.deviceName)
                requestPermissionOrConnect(device)
            }
            UsbAutoConnectPolicy.Decision.Wait -> Unit
        }
        lastLoggedDecision = decision
    }

    /** VID:PID em modo normal do último celular do Android Auto pelo cabo. */
    @Volatile private var lastAaPhoneKey: String? = null

    /** VID:PID de cada aparelho no barramento quando o usuário encerrou a projeção. */
    @Volatile private var busAtUserStop: Set<String> = emptySet()

    private fun busKey(device: UsbDevice): String = "%04X:%04X".format(device.vendorId, device.productId)

    /**
     * Um celular ou adaptador que não estava no cabo quando o usuário encerrou é
     * pedido claro: libera o "Encerrar projeção". No carro em 15/10 o Samsung
     * plugado depois de encerrar o CarPlay ficou parado até um toque. O mesmo
     * aparelho voltando (reenumeração, o watchdog do dongle) segue sem conectar,
     * que era o motivo da trava; o modo acessório (18D1) é sempre o mesmo celular.
     */
    private fun releaseUserStopForNewDevice(device: UsbDevice) {
        if (!com.leaplink.app.session.ProjectionArbiter.stoppedByUser.value) return
        if (UsbConstants.isAccessoryDevice(device.vendorId, device.productId)) return
        val projectable = iphoneMatcher.matches(device.vendorId, device.productId) ||
            UsbDevicePolicy.isKnownPhoneVendor(device.vendorId) ||
            CarlinkitUsbGadget.isAdapter(device.vendorId, device.productId)
        if (!projectable || busKey(device) in busAtUserStop) return
        OalLog.i(TAG, "Projection was ended by the user, but ${busKey(device)} is a new device on the cable — releasing the stop")
        com.leaplink.app.session.ProjectionArbiter.resumeAfterStop()
    }

    private fun handleDeviceAttached(device: UsbDevice) {
        com.leaplink.app.session.AutoConnect.noteUsbPhoneActivity(device.vendorId)
        detachedDeviceNames.remove(device.deviceName)
        releaseUserStopForNewDevice(device)
        if (UsbConstants.isAccessoryDevice(device.vendorId, device.productId) &&
            (userInitiatedConnect || (autoConnectAllowed && !androidAutoWirelessLive()))
        ) {
            // Accessory came back after our AOA switch — connect without prompting again.
            if (keepClaimedSession(device)) return
            _connectionState.value = UsbConnectionState.ACCESSORY_DETECTED
            _status.value = "Accessory device detected"
            requestPermissionOrConnect(device)
        } else {
            // Newly-attached non-accessory device: refresh the picker list, then
            // auto-connect if it is unambiguously the phone. This is the plug-in
            // path an OEM head unit handles with no user interaction at all.
            publishCandidates()
            autoConnectIfPossible()
        }
    }

    /**
     * O aviso de "anexado" do sistema pode chegar depois que a sessão já abriu
     * pelo mesmo acessório (visto no A54 em 08/10/2026: CONNECTED às .429,
     * attach às .440). Voltar o estado para ACCESSORY_DETECTED aí deixava a
     * tela inicial "Conectando ao celular…" por cima do vídeo.
     */
    private fun keepClaimedSession(device: UsbDevice): Boolean {
        if (currentPipe == null && !connectClaimed.get()) return false
        OalLog.i(TAG, "Accessory ${device.deviceName} reported again — session already claimed, " +
                "keeping state=${_connectionState.value}")
        return true
    }

    /**
     * Vigia de etapa presa: uma etapa de conexão que dura [STALLED_CONNECTION_MS] sem
     * conexão em curso e sem celular nenhum no cabo volta a "Conecte o celular". No
     * carro em 15/10 a tela ficou em "aguardando conexão" sem aparelho, com a lista
     * bloqueada (ela não responde a toque enquanto a conexão está "em andamento").
     */
    private suspend fun watchStalledConnection() {
        _connectionState.collectLatest { state ->
            if (state !in STALLABLE_STATES) return@collectLatest
            delay(STALLED_CONNECTION_MS)
            if (!isRunning || _connectionState.value != state) return@collectLatest
            if (currentPipe != null || connectClaimed.get() || reenumerating.get()) return@collectLatest
            val phoneOnBus = runCatching {
                usbManager.deviceList.values.any {
                    iphoneMatcher.matches(it.vendorId, it.productId) ||
                        UsbConstants.isAccessoryDevice(it.vendorId, it.productId) ||
                        UsbDevicePolicy.isKnownPhoneVendor(it.vendorId)
                }
            }.getOrDefault(true)
            if (phoneOnBus) return@collectLatest
            OalLog.i(TAG, "USB state $state stalled ${STALLED_CONNECTION_MS}ms with no phone on the cable — back to idle")
            pendingPermissionDevice.set(null)
            _connectionState.value = UsbConnectionState.IDLE
            _status.value = ""
            publishCandidates()
        }
    }

    /**
     * O aparelho do pedido de permissão saiu do cabo (o celular trocando de modo USB
     * faz isso): libera o pedido **e** a tela. Antes só o pedido era liberado e a tela
     * ficava em "Autorize o acesso USB na tela" sem diálogo nenhum, e a conexão
     * automática não rodava enquanto o estado fosse PERMISSION_REQUESTED (carro, 15/10).
     */
    private fun abandonPermissionRequest(key: String, reason: String) {
        if (!pendingPermissionDevice.compareAndSet(key, null)) return
        if (_connectionState.value == UsbConnectionState.PERMISSION_REQUESTED) {
            OalLog.i(TAG, "USB permission request for $key abandoned ($reason) — back to idle")
            _connectionState.value = UsbConnectionState.IDLE
            _status.value = ""
            scope.launch { autoConnectIfPossible() }
        }
    }

    private fun handleDeviceDetached(device: UsbDevice) {
        com.leaplink.app.session.AutoConnect.noteUsbPhoneActivity(device.vendorId)
        if (carlinkitEnabled && CarlinkitUsbGadget.isAdapter(device.vendorId, device.productId)) {
            com.leaplink.app.carlinkit.CarlinkitEntry.onDongleDetached(device)
        }
        // Replugar e o gesto universal de "tenta de novo".
        permissionDeniedDevices.remove(device.deviceName)
        retryNotBeforeMs.remove(device.deviceName)
        graceWaited.remove(device.deviceName)

        // Record the physical event before taking the publication lock. A connect
        // that has opened endpoints but not yet published ownership must see this
        // tombstone and refuse to deliver the now-detached pipe.
        detachedDeviceNames.add(device.deviceName)
        val retiredState = synchronized(transportStateLock) {
            val retired = transportOwnership.detach(device.deviceName)
                ?: return@synchronized null
            retirementPending.set(true)
            val detachedPipe = currentAasdkPipe
            currentAasdkPipe = null
            retired to detachedPipe
        }
        if (retiredState == null) {
            OalLog.i(TAG, "Ignoring detach for ${device.deviceName} — it does not own " +
                    "the active phone transport; any in-flight publication is tombstoned")
            abandonPermissionRequest(device.deviceName, "detached")
            publishCandidates()
            return
        }
        val (retired, detachedPipe) = retiredState

        closePipe()
        // closePipe clears ordinary ownership; retirement remains a separate
        // barrier until the native owner positively acknowledges its stop.
        pendingPermissionDevice.compareAndSet(device.deviceName, null)
        _connectionState.value = UsbConnectionState.IDLE
        _status.value = "USB device disconnected"
        if (detachedPipe != null) {
            OalLog.i(TAG, "Active USB transport detached: generation=${retired.generation} — " +
                    "retiring its native attempt before accepting re-enumeration")
            val acknowledgeRetired = {
                if (retirementPending.compareAndSet(true, false)) {
                    OalLog.i(TAG, "USB native retirement acknowledged — rescanning accessories")
                    if (isRunning) scope.launch(Dispatchers.IO) { scanExistingDevices() }
                }
                Unit
            }
            runCatching { onTransportDetached(detachedPipe, acknowledgeRetired) }
                .onFailure {
                    OalLog.e(TAG, "USB native retirement callback failed: ${it.message}; " +
                            "replacement remains blocked")
                }
        } else {
            retirementPending.set(false)
        }
        publishCandidates()
    }

    /**
     * Re-enumerates attached USB devices and publishes the user-visible
     * candidate list. Hubs and mass-storage devices are filtered out.
     */
    private fun publishCandidates() {
        // Deliberately NOT filtered by looksLikePhone(): a phone sitting in
        // "charging only" USB mode exposes no data interfaces, so a strict phone
        // filter would hide it and make it unreachable. Hiding the user's actual
        // phone is far worse than showing one extra entry. Instead we hide only
        // devices that are POSITIVELY not phones (hubs, storage, HID, audio...)
        // and sort the likely phones to the top.
        //
        // Exceção, desde 08/10/2026: quem já respondeu -1 ao GET_PROTOCOL é
        // positivamente não-celular e não aparece mais (ver UsbAoaProbeMemory).
        val probes = aoaProbes
        val everything = usbManager.deviceList.values
            .filterNot { isHubOrSystemDevice(it) }
            .filterNot { probes.isKnownSilent(it.vendorId, it.productId) }
            .map { d ->
                val accessory = UsbConstants.isAccessoryDevice(d.vendorId, d.productId)
                val gadget = UsbGadgetCatalog.find(d.vendorId, d.productId)
                UsbDeviceCandidate(
                    deviceName = d.deviceName,
                    vendorId = d.vendorId,
                    productId = d.productId,
                    friendlyName = friendlyNameFor(d),
                    isAccessoryMode = accessory,
                    isLikelyPhone = looksLikePhone(d),
                    respondsAoa = accessory || probes.respondsAoa(d.vendorId, d.productId),
                    isPhoneVendor = UsbDevicePolicy.isKnownPhoneVendor(d.vendorId),
                    protocol = gadget?.protocol
                        ?: com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO,
                )
            }
        // Uma lista só, com tudo que está no cabo — iPhones e adaptadores
        // incluídos. Eles ficam **junto** dos celulares porque é isso que o
        // cabo tem; o que os separa é o rótulo de protocolo em cada linha e o
        // fato de não entrarem na conexão automática (ver
        // [autoConnectIfPossible]), não a ausência da lista.
        //
        // Os de outro protocolo vão para o fim: quem está esperando o Android
        // Auto projetar precisa do celular no topo.
        val list = everything
            .sortedWith(compareBy<UsbDeviceCandidate> { it.protocol.ordinal }
                .thenByDescending { it.isAccessoryMode }
                .thenByDescending { it.isLikelyPhone }
                .thenBy { it.friendlyName.lowercase() })
        _availableDevices.value = list
        if (_connectionState.value == UsbConnectionState.IDLE && list.isNotEmpty()) {
            _connectionState.value = UsbConnectionState.AWAITING_USER_SELECTION
            _status.value = "Select a USB device to connect"
        } else if (list.isEmpty() && _connectionState.value == UsbConnectionState.AWAITING_USER_SELECTION) {
            _connectionState.value = UsbConnectionState.IDLE
            _status.value = "Waiting for USB device..."
        }
    }

    /**
     * Inicia a sondagem do CarPlay se há um iPhone no cabo.
     *
     * Uma vez por plugada ([carPlayProbeDone]), nunca duas ao mesmo tempo, e
     * nunca com uma sessão de Android Auto viva ou subindo: a sondagem mexe na
     * configuração USB do iPhone e não pode disputar o barramento com o AA.
     * [userRequested] (toque no iPhone na lista) repete a sondagem.
     */
    private fun maybeStartCarPlayProbe(userRequested: Boolean = false) {
        // Depois de "Encerrar projeção", só o toque no iPhone monta de novo.
        if (!userRequested && com.leaplink.app.session.ProjectionArbiter.stoppedByUser.value) return
        if (com.leaplink.app.FeatureFlags.PROTOCOL_CARPLAY) {
            maybeStartCarPlaySession(userRequested)
            return
        }
        if (!com.leaplink.app.FeatureFlags.CARPLAY_HANDSHAKE_PROBE || !isRunning) return
        val iphone = usbManager.deviceList.values
            .firstOrNull { iphoneMatcher.matches(it.vendorId, it.productId) }
        if (iphone == null) {
            carPlayProbeDone = false
            return
        }
        val probe = carPlayProbe
            ?: com.leaplink.app.transport.usb.carplay.CarPlayHandshakeProbe(
                context = context,
                usbManager = usbManager,
                implicitPermissionGraceMs = IMPLICIT_PERMISSION_GRACE_MS,
                onStatus = { _status.value = it },
            ).also { carPlayProbe = it }
        if (probe.isRunning) return
        if (carPlayProbeDone && !userRequested) return
        if (currentPipe != null || connectClaimed.get()) return
        carPlayProbeDone = true
        OalLog.i(TAG, "iPhone ${iphone.deviceName} on the cable — starting the CarPlay probe " +
            "(diagnostic only, no projection)")
        probe.start(iphone)
    }

    /**
     * Com [com.leaplink.app.FeatureFlags.PROTOCOL_CARPLAY], o iPhone no cabo vira
     * sessão CarPlay de verdade em vez de sondagem. Chamado a cada varredura: quem
     * decide se monta agora (uma por vez, tentativas limitadas, parada limpa
     * respeitada) é o [com.leaplink.app.transport.usb.carplay.CarPlayController].
     */
    private fun maybeStartCarPlaySession(userRequested: Boolean) {
        if (!isRunning) return
        val controller = com.leaplink.app.session.SessionManager.instanceOrNull()?.carPlay ?: return
        val iphone = usbManager.deviceList.values
            .firstOrNull { iphoneMatcher.matches(it.vendorId, it.productId) }
        if (iphone == null) {
            controller.onIphoneAbsent()
            return
        }
        if (currentPipe != null || connectClaimed.get()) return
        // Cabo chegou com o CarPlay sem fio ainda montando: o cabo assume. A parada
        // bloqueia, então roda fora da varredura; a próxima varredura monta o cabo.
        if (controller.isRunning && controller.isWirelessSession && !controller.wirelessProjecting) {
            if (wirelessYieldInFlight.compareAndSet(false, true)) {
                Thread({
                    try { controller.yieldWirelessForCable(WIRELESS_YIELD_TIMEOUT_MS) }
                    finally { wirelessYieldInFlight.set(false) }
                }, "leaplink-carplay-yield").apply { isDaemon = true }.start()
            }
            return
        }
        if (controller.onIphonePresent(iphone, userRequested) { _status.value = it }) {
            OalLog.i(TAG, "iPhone ${iphone.deviceName} on the cable — CarPlay session starting")
        }
    }

    /**
     * Avisa o pacote `carlinkit/` se há um dongle no barramento — e quando ele
     * sai. Daqui para dentro a decisão é do pacote; este gerenciador só
     * entrega o aparelho. Desligada a flag, o R8 descarta a chamada inteira.
     */
    private fun maybeNotifyCarlinkit() {
        if (!carlinkitEnabled || !isRunning) return
        val devices = usbManager.deviceList.values
        val dongle = devices.firstOrNull { CarlinkitUsbGadget.isAdapter(it.vendorId, it.productId) }
        // Celular no cabo da central: o dongle não começa sozinho por cima dele
        // (a sessão que já está de pé continua; ver CarlinkitEntry).
        val phoneOnCable = devices.any {
            !CarlinkitUsbGadget.isAdapter(it.vendorId, it.productId) &&
                (iphoneMatcher.matches(it.vendorId, it.productId) ||
                    UsbConstants.isAccessoryDevice(it.vendorId, it.productId) ||
                    UsbDevicePolicy.isKnownPhoneVendor(it.vendorId))
        }
        com.leaplink.app.carlinkit.CarlinkitEntry.onBusScan(context, dongle, phoneOnCable)
    }

    /** O pacote do dongle tem o que fazer: o protocolo ou a sondagem estão ligados. */
    private val carlinkitEnabled: Boolean
        get() = com.leaplink.app.FeatureFlags.PROTOCOL_CARLINKIT ||
            com.leaplink.app.FeatureFlags.CARLINKIT_PROBE

    /**
     * O dongle tem a projeção, ou o usuário o escolheu? Então o Android Auto
     * espera: um celular plugado não derruba a projeção de pé. A troca é um
     * toque do usuário (selectDevice), que põe o dongle em repouso.
     */
    private fun carlinkitHasProjection(): Boolean =
        com.leaplink.app.FeatureFlags.PROTOCOL_CARLINKIT && (
            com.leaplink.app.session.ProjectionArbiter.isHeldBy(
                com.leaplink.app.session.ProjectionArbiter.Owner.CARLINKIT,
            ) || com.leaplink.app.session.ProjectionArbiter.userChoice() ==
                com.leaplink.app.session.ProjectionArbiter.Owner.CARLINKIT
            )

    /**
     * O Android Auto sem fio está no ar? Então o celular no cabo espera, como
     * com o CarPlay e o dongle: a projeção de pé continua.
     */
    private fun androidAutoWirelessLive(): Boolean =
        com.leaplink.app.session.SessionManager.instanceOrNull()?.androidAutoWirelessLive == true

    /** Há sessão CarPlay montando ou montada? Então o Android Auto espera. */
    private fun carPlayRunning(): Boolean =
        com.leaplink.app.session.ProjectionArbiter.isHeldBy(com.leaplink.app.session.ProjectionArbiter.Owner.CARPLAY)

    private fun friendlyNameFor(device: UsbDevice): String {
        // O dongle se apresenta como "Magic Communication Tec. Auto Box", que o
        // usuário não reconhece; na tela ele é o Carlinkit.
        if (CarlinkitUsbGadget.isAdapter(device.vendorId, device.productId)) {
            return com.leaplink.app.protocol.ProtocolKind.CARLINKIT.label
        }
        val mfg = try { device.manufacturerName } catch (_: SecurityException) { null }
        val prod = try { device.productName } catch (_: SecurityException) { null }
        return UsbDeviceNaming.friendlyName(mfg, prod, device.vendorId, device.productId)
    }

    /**
     * Called when the user taps a device in the picker. Looks the device up
     * by its stable [UsbDevice.deviceName] and starts the permission/AOA flow.
     */
    /**
     * Toque numa linha da lista de aparelhos.
     *
     * @param protocol por qual protocolo conectar. Vem da memória do aparelho
     *        quando o toque foi na lista de memorizados. Nulo para um aparelho
     *        sem memória: aí o catálogo é o que há, e um aparelho que ele não conhece é
     *        tratado como Android Auto para seguir alcançável pela sondagem
     *        AOA.
     */
    private fun onUserSelectedDevice(
        deviceName: String,
        protocol: com.leaplink.app.protocol.ProtocolKind? = null,
    ) {
        if (!isRunning) return
        // Um toque num iPhone ou num adaptador não entra no handshake AOA: o
        // aparelho não fala AOA e a tentativa só terminaria em GET_PROTOCOL
        // -1 depois de alguns segundos de "Conectando…". Em vez de um toque
        // que parece funcionar e falha, o status diz o que falta.
        val listed = _availableDevices.value.firstOrNull { it.deviceName == deviceName }
        val effective = protocol
            ?: listed?.protocol
            ?: com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO
        if (effective == com.leaplink.app.protocol.ProtocolKind.CARPLAY &&
            (com.leaplink.app.FeatureFlags.CARPLAY_HANDSHAKE_PROBE || com.leaplink.app.FeatureFlags.PROTOCOL_CARPLAY) &&
            usbManager.deviceList[deviceName]?.let { iphoneMatcher.matches(it.vendorId, it.productId) } == true
        ) {
            OalLog.i(TAG, "User selected iPhone $deviceName — starting CarPlay again")
            maybeStartCarPlayProbe(userRequested = true)
            return
        }
        if (effective != com.leaplink.app.protocol.ProtocolKind.CARLINKIT &&
            com.leaplink.app.FeatureFlags.PROTOCOL_CARLINKIT
        ) {
            // Toque num celular: a escolha pelo dongle, se havia, acaba aqui.
            com.leaplink.app.carlinkit.CarlinkitEntry.onNativeChosen()
        }
        if (effective == com.leaplink.app.protocol.ProtocolKind.CARLINKIT && carlinkitEnabled) {
            val dongle = usbManager.deviceList[deviceName]
            if (dongle != null) {
                com.leaplink.app.carlinkit.CarlinkitEntry.onUserSelected(context, dongle)
                return
            }
        }
        if (effective != com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO) {
            OalLog.i(TAG, "User selected $deviceName (${effective.name}) — " +
                "no engine for it yet, not starting the AOA handshake")
            // CarPlay ligado mas o aparelho é um adaptador: o motor é só do iPhone direto.
            _status.value = "${effective.label}: " + effective.pendingReason.ifEmpty {
                "adaptador ainda não suportado — ligue o iPhone direto no cabo"
            }
            return
        }
        userInitiatedConnect = true
        // Um toque e um pedido novo: desfaz a recusa e a espera anteriores.
        permissionDeniedDevices.remove(deviceName)
        probeOnlyDevices.remove(deviceName)
        retryNotBeforeMs.remove(deviceName)
        val device = usbManager.deviceList[deviceName]
        if (device == null) {
            OalLog.w(TAG, "User selected device $deviceName but it is no longer attached")
            userInitiatedConnect = false
            publishCandidates()
            return
        }
        OalLog.i(TAG, "User selected USB device: ${device.deviceName} " +
                "VID=${String.format("%04X", device.vendorId)} " +
                "PID=${String.format("%04X", device.productId)}")
        if (restartAccessoryIfYielded(device)) return
        _connectionState.value = UsbConnectionState.DEVICE_DETECTED
        _status.value = "Requesting permission for ${friendlyNameFor(device)}..."
        requestPermissionOrConnect(device)
    }

    /**
     * Toque na linha de um celular memorizado na tela inicial.
     *
     * Antes essa linha não tinha ação nenhuma e o usuário precisava abrir
     * "vários dispositivos USB detectados" para chegar ao mesmo lugar.
     */
    private fun onUserSelectedSavedPhone(phoneId: String) {
        if (!isRunning) return
        val phone = knownPhones.firstOrNull { it.phoneId == phoneId }
        if (phone == null) {
            OalLog.w(TAG, "Saved phone $phoneId is no longer memorized")
            return
        }
        publishCandidates()
        val match = _availableDevices.value.firstOrNull {
            phone.matches(it.vendorId, it.productId, null)
        }
        if (match == null) {
            OalLog.i(TAG, "Saved phone ${phone.friendlyName} is not on the cable right now")
            _status.value = "Conecte ${phone.friendlyName} no cabo USB"
            return
        }
        permissionDeniedDevices.remove(match.deviceName)
        retryNotBeforeMs.remove(match.deviceName)
        // O protocolo vem da **memória**, não do catálogo USB: ela guarda por
        // qual protocolo aquele aparelho realmente projetou aqui.
        onUserSelectedDevice(match.deviceName, protocol = phone.protocol)
    }

    /**
     * Depois de o AA ceder ([restartAccessoryOnTap]) o celular segue no mesmo
     * acessório com a sessão encerrada; reabrir sem reenumerar dá AASDK Error 30
     * até desplugar. Vale para o toque e para a conexão automática — no carro em
     * 22/10 o "Encerrar" seguido de um toque no celular memorizado soltou a
     * trava e a conexão automática reabriu o acessório morto.
     */
    private fun restartAccessoryIfYielded(device: UsbDevice): Boolean {
        val restart = restartAccessoryOnTap
        restartAccessoryOnTap = false
        if (!restart || !UsbConstants.isAccessoryDevice(device.vendorId, device.productId) ||
            currentPipe != null || !reenumerating.compareAndSet(false, true)
        ) return false
        _connectionState.value = UsbConnectionState.SWITCHING_TO_ACCESSORY
        _status.value = "Restarting the phone's USB connection..."
        scope.launch(Dispatchers.IO) {
            try { reenumerateStaleAccessory(device) } finally { reenumerating.set(false) }
        }
        return true
    }

    private fun requestPermissionOrConnect(device: UsbDevice) {
        if (carPlayRunning()) {
            // Um cabo, um protocolo: o CarPlay usa o mesmo decoder e o mesmo áudio.
            OalLog.i(TAG, "Not starting Android Auto on ${device.deviceName} — a CarPlay session owns the projection")
            return
        }
        if (carlinkitHasProjection()) {
            // Sem isto o celular seria trocado para modo acessório só para o AA
            // recusar a reserva logo depois.
            OalLog.i(TAG, "Not starting Android Auto on ${device.deviceName} — the Carlinkit dongle owns the projection")
            return
        }
        if (retirementPending.get()) {
            OalLog.i(TAG, "Deferring ${device.deviceName} until the detached native attempt retires")
            return
        }
        // Idempotency gate — see [connectClaimed]. A session is already
        // established or being established; a second caller must not start
        // another native session on top of it.
        if (currentPipe != null || connectClaimed.get()) {
            OalLog.i(TAG, "Ignoring duplicate connect for ${device.deviceName} — " +
                    "a USB session is already claimed (state=${_connectionState.value})")
            return
        }
        if (usbManager.hasPermission(device)) {
            OalLog.i(TAG, "Permission already held for ${device.deviceName} — no dialog needed")
            onPermissionGranted(device)
            return
        }
        // Registrado sempre, porque e exatamente o dado que falta para
        // explicar por que o dialogo reaparece mesmo com "sempre abrir"
        // marcado: diz se o app chegou aqui sem a concessao implicita do
        // intent de attach, e com qual identidade do aparelho.
        OalLog.w(TAG, "No USB permission for ${device.deviceName} " +
                "(${"%04X:%04X".format(device.vendorId, device.productId)}) — " +
                "raising a dialog. accessoryMode=" +
                "${UsbConstants.isAccessoryDevice(device.vendorId, device.productId)} " +
                "userInitiated=$userInitiatedConnect")
        // DOUBLE-PROMPT GUARD (GM AAOS).
        //
        // One physical plug-in can reach this method twice for the SAME device:
        // scanExistingDevices() spots the accessory, and the ACTION_USB_DEVICE_ATTACHED
        // broadcast fires for the same re-enumeration. Separately, the manifest
        // intent-filter (usb_device_filter.xml) makes the OS raise its own dialog —
        // the one carrying the "use by default" checkbox.
        //
        // On GM head units that checkbox never persists (known GM AAOS bug), so every
        // redundant request is a dialog the user must physically dismiss. Collapse
        // repeat requests for the same device to a single in-flight prompt.
        val key = device.deviceName
        if (!pendingPermissionDevice.compareAndSet(null, key)) {
            OalLog.i(TAG, "Permission prompt already in flight for " +
                    "${pendingPermissionDevice.get()} — not raising a second dialog for $key")
            return
        }
        _connectionState.value = UsbConnectionState.PERMISSION_REQUESTED
        _status.value = "Requesting USB permission..."

        // Antes do dialogo, a carencia: ver [IMPLICIT_PERMISSION_GRACE_MS].
        // O slot de permissao ja esta reclamado acima, entao nenhum outro
        // caminho levanta dialogo enquanto esperamos.
        if (UsbConstants.isAccessoryDevice(device.vendorId, device.productId) &&
            graceWaited.add(key)
        ) {
            scope.launch(Dispatchers.IO) {
                var waited = 0L
                while (waited < IMPLICIT_PERMISSION_GRACE_MS) {
                    delay(IMPLICIT_PERMISSION_POLL_MS)
                    waited += IMPLICIT_PERMISSION_POLL_MS
                    if (!isRunning) return@launch
                    if (usbManager.deviceList[key] == null) {
                        OalLog.i(TAG, "$key left the bus during the permission grace period")
                        abandonPermissionRequest(key, "left during grace period")
                        return@launch
                    }
                    if (usbManager.hasPermission(device)) {
                        OalLog.i(TAG, "Implicit USB permission for $key arrived after " +
                                "${waited}ms — no dialog raised")
                        pendingPermissionDevice.compareAndSet(key, null)
                        onPermissionGranted(device)
                        return@launch
                    }
                }
                OalLog.w(TAG, "No implicit USB permission for $key after " +
                        "${IMPLICIT_PERMISSION_GRACE_MS}ms — raising the dialog")
                raisePermissionDialog(device, key)
            }
            return
        }
        raisePermissionDialog(device, key)
    }

    /**
     * Pede a permissao ao usuario. O slot [pendingPermissionDevice] ja esta
     * reclamado para [key] quando se chega aqui.
     */
    private fun raisePermissionDialog(device: UsbDevice, key: String) {
        val request = runCatching {
            val permissionIntent = PendingIntent.getBroadcast(
                context, 0,
                Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
                PendingIntent.FLAG_MUTABLE,
            )
            usbManager.requestPermission(device, permissionIntent)
        }
        request.onFailure { error ->
            pendingPermissionDevice.compareAndSet(key, null)
            _connectionState.value = UsbConnectionState.IDLE
            _status.value = "USB permission request failed"
            OalLog.e(TAG, "USB permission request failed for $key: ${error.message}")
        }
    }

    private fun onPermissionGranted(device: UsbDevice) {
        if (probeOnlyDevices.remove(device.deviceName)) {
            // Conexão automática desligada: só descobrir se responde AOA.
            scope.launch(Dispatchers.IO) {
                when (UsbAccessoryMode.probe(usbManager, device)) {
                    true -> recordAoaProbe(device, responded = true)
                    false -> recordAoaProbe(device, responded = false)
                    null -> retryNotBeforeMs[device.deviceName] =
                        System.currentTimeMillis() + FAILED_ATTEMPT_BACKOFF_MS
                }
                _connectionState.value = UsbConnectionState.IDLE
                publishCandidates()
                autoConnectIfPossible()
            }
            return
        }
        if (UsbConstants.isAccessoryDevice(device.vendorId, device.productId)) {
            // Already in accessory mode — open endpoints
            scope.launch(Dispatchers.IO) {
                connectToAccessory(device)
            }
        } else {
            // Need AOA switch first. Uma troca por vez: duas conexões automáticas no
            // mesmo instante (teste100, 09:20:45.889) iniciavam duas trocas, e a segunda
            // regravava o estado do cabo por cima da sessão já aberta.
            if (!aoaSwitchInFlight.compareAndSet(false, true)) {
                OalLog.i(TAG, "AOA switch already running — ignoring a second one for ${device.deviceName}")
                return
            }
            preSwitchIdentity = identityOf(device)
            _connectionState.value = UsbConnectionState.SWITCHING_TO_ACCESSORY
            _status.value = "Switching to accessory mode..."
            scope.launch(Dispatchers.IO) {
                try {
                    performAoaSwitch(device)
                } finally {
                    aoaSwitchInFlight.set(false)
                }
            }
        }
    }

    private suspend fun performAoaSwitch(device: UsbDevice) {
        // O acessorio que vai aparecer e nosso: nao e heranca a reenumerar.
        accessoryOwnedByThisProcess = true
        val result = UsbAccessoryMode.switchToAccessory(usbManager, device)
        if (result == UsbAccessoryMode.SwitchResult.NOT_AOA) {
            recordAoaProbe(device, responded = false)
            userInitiatedConnect = false
            _connectionState.value = UsbConnectionState.IDLE
            if (aoaProbes.isKnownSilent(device.vendorId, device.productId)) {
                // Não é celular: sem espera de 15 s, o próximo candidato é sondado já.
                _status.value = "Not an Android phone"
                publishCandidates()
                autoConnectIfPossible()
            } else {
                // Já respondeu AOA antes: é o handle velho de um celular que acabou
                // de trocar de modo. Sem a espera, a revarredura voltava a ele no
                // mesmo instante, em laço (emulador, 08/10/2026).
                OalLog.i(TAG, "${device.deviceName} answered AOA before — stale handle, backing off")
                retryNotBeforeMs[device.deviceName] =
                    System.currentTimeMillis() + FAILED_ATTEMPT_BACKOFF_MS
                _status.value = "AOA switch failed"
            }
            return
        }
        if (result != UsbAccessoryMode.SwitchResult.OPEN_FAILED) recordAoaProbe(device, responded = true)
        if (result != UsbAccessoryMode.SwitchResult.STARTED) {
            OalLog.e(TAG, "AOA switch failed — backing off ${FAILED_ATTEMPT_BACKOFF_MS}ms " +
                    "before auto-retrying ${device.deviceName}")
            retryNotBeforeMs[device.deviceName] =
                System.currentTimeMillis() + FAILED_ATTEMPT_BACKOFF_MS
            userInitiatedConnect = false
            _status.value = "AOA switch failed"
            _connectionState.value = UsbConnectionState.IDLE
            return
        }

        // Wait for the device to re-enumerate as a Google Accessory.
        //
        // Previously this slept AOA_SWITCH_SETTLE_MS (2s) unconditionally before
        // even looking. Measured on a real head unit the accessory appears ~2.0s
        // after "AOA switch initiated", so a blind 2s sleep plus a 500ms poll
        // interval meant we routinely noticed it up to half a second late, on
        // every single connect. Poll fast from the start instead: the settle
        // delay becomes a *budget*, not a floor.
        _status.value = "Waiting for accessory re-enumeration..."

        // Poll for the accessory device. Bail out early if another path (the
        // ACTION_USB_PERMISSION broadcast, which commonly lands first once the
        // accessory re-enumerates) has already claimed the connect slot —
        // otherwise this loop races it into a duplicate native session start.
        var attempts = 0
        while (isRunning && attempts < ACCESSORY_SCAN_MAX_ATTEMPTS) {
            if (currentPipe != null || connectClaimed.get()) {
                OalLog.i(TAG, "AOA re-enumeration poll stopping — connect already claimed")
                return
            }
            val devices = usbManager.deviceList
            for ((_, d) in devices) {
                if (UsbConstants.isAccessoryDevice(d.vendorId, d.productId)) {
                    OalLog.i(TAG, "Accessory device found after AOA switch: ${d.deviceName} " +
                            "(${attempts * ACCESSORY_SCAN_INTERVAL_MS}ms after switch)")
                    detachedDeviceNames.remove(d.deviceName)
                    // Outro caminho (o aviso de anexado) pode ter aberto a sessão depois da
                    // verificação do começo da volta: não regravar o estado por cima dela.
                    if (keepClaimedSession(d)) return
                    _connectionState.value = UsbConnectionState.ACCESSORY_DETECTED
                    requestPermissionOrConnect(d)
                    return
                }
            }
            attempts++
            delay(ACCESSORY_SCAN_INTERVAL_MS)
        }
        OalLog.e(TAG, "Accessory device not found after AOA switch ($attempts attempts)")
        _status.value = "Accessory not found after switch"
        _connectionState.value = UsbConnectionState.IDLE
    }

    private fun connectToAccessory(device: UsbDevice) {
        if (retirementPending.get()) {
            OalLog.i(TAG, "connectToAccessory deferred — previous native attempt is retiring")
            return
        }
        // Atomically claim the connect slot. If another path (permission
        // broadcast vs. AOA re-enumeration poll) beat us here, abort — a
        // duplicate onTransportReady() starts a second native aasdk session
        // on a live transport and deadlocks JniSession::stop().
        if (!connectClaimed.compareAndSet(false, true)) {
            OalLog.i(TAG, "connectToAccessory skipped — slot already claimed by another path")
            return
        }
        // A reserva de protocolo vem junto do slot, antes de abrir qualquer endpoint:
        // uma permissão concedida depois de o CarPlay começar a montar não abre o AA
        // por cima dele (R2-14).
        val reservation = com.leaplink.app.session.ProjectionArbiter.tryAcquire(
            com.leaplink.app.session.ProjectionArbiter.Owner.ANDROID_AUTO,
        )
        if (reservation == null) {
            OalLog.i(TAG, "connectToAccessory skipped — " +
                com.leaplink.app.session.ProjectionArbiter.refusalReason(
                    com.leaplink.app.session.ProjectionArbiter.Owner.ANDROID_AUTO,
                ))
            connectClaimed.set(false)
            return
        }
        aaReservation = reservation
        _connectionState.value = UsbConnectionState.CONNECTING
        _status.value = "Opening USB endpoints..."

        val connection = usbManager.openDevice(device)
        if (connection == null) {
            OalLog.e(TAG, "Failed to open accessory device")
            _status.value = "Failed to open device"
            _connectionState.value = UsbConnectionState.IDLE
            releaseConnectClaim()
            return
        }

        // Find the bulk interface and endpoints
        val (iface, epIn, epOut) = findBulkEndpoints(device)
        if (iface == null || epIn == null || epOut == null) {
            OalLog.e(TAG, "No bulk endpoints found on accessory device")
            connection.close()
            _status.value = "No bulk endpoints"
            _connectionState.value = UsbConnectionState.IDLE
            releaseConnectClaim()
            return
        }

        if (!connection.claimInterface(iface, true)) {
            OalLog.e(TAG, "Failed to claim USB interface")
            connection.close()
            _status.value = "Failed to claim interface"
            _connectionState.value = UsbConnectionState.IDLE
            releaseConnectClaim()
            return
        }

        OalLog.i(TAG, "USB endpoints opened — IN: ${epIn.address} OUT: ${epOut.address} " +
                "maxPacket: ${epIn.maxPacketSize}/${epOut.maxPacketSize}")

        val pipe = UsbTransportPipe(connection, epIn, epOut)
        val transportPipe = AasdkTransportPipe(pipe.toInputStream(), pipe.toOutputStream())
        val ownership = synchronized(transportStateLock) {
            if (!isRunning || retirementPending.get() ||
                detachedDeviceNames.contains(device.deviceName)
            ) {
                null
            } else {
                currentConnection = connection
                currentPipe = pipe
                val claimed = transportOwnership.claim(device.deviceName)
                currentAasdkPipe = transportPipe
                claimed
            }
        }
        if (ownership == null) {
            OalLog.i(TAG, "USB endpoint publication cancelled for ${device.deviceName} — " +
                    "device detached or previous native attempt is retiring")
            pipe.close()
            releaseConnectClaim()
            _connectionState.value = UsbConnectionState.IDLE
            _status.value = "Waiting for USB re-enumeration..."
            return
        }

        _connectionState.value = UsbConnectionState.CONNECTED
        _status.value = "Connected via USB"
        accessoryOwnedByThisProcess = true
        // O pedido do usuário foi atendido; a próxima conexão volta a seguir
        // a preferência de conexão automática.
        userInitiatedConnect = false
        rememberConnectedPhone(device)
        OalLog.i(TAG, "USB transport owner installed: generation=${ownership.generation} " +
                "device=${ownership.deviceName}")

        onTransportReady(transportPipe)
    }

    private fun identityOf(device: UsbDevice): UsbPhoneIdentity? {
        // Com permissão concedida, série e strings ficam legíveis (API 29+ exige).
        val serial = try { device.serialNumber } catch (_: SecurityException) { null }
        val mfg = try { device.manufacturerName } catch (_: SecurityException) { null }
        val prod = try { device.productName } catch (_: SecurityException) { null }
        val id = KnownUsbPhone.idFor(serial, mfg, prod) ?: return null
        return UsbPhoneIdentity(
            phoneId = id,
            friendlyName = friendlyNameFor(device),
            vendorId = device.vendorId,
            productId = device.productId,
        )
    }

    private fun rememberConnectedPhone(device: UsbDevice) {
        val before = preSwitchIdentity
        preSwitchIdentity = null
        val accessory = identityOf(device)
        val identity = when {
            accessory == null -> before
            before == null -> accessory
            // Mesmo aparelho: preferir o nome de antes da troca (o do acessório
            // pode ser genérico).
            accessory.phoneId == before.phoneId -> accessory.copy(friendlyName = before.friendlyName)
            accessory.phoneId.startsWith("usb:") -> accessory.copy(friendlyName = before.friendlyName)
            else -> before
        }?.let { merged ->
            // Guardar sempre o VID/PID do modo normal: o do acessório é o
            // 18D1:2D0x genérico do Google, igual em qualquer aparelho, e
            // reconheceria o celular errado na próxima plugada.
            val normalMode = before?.takeIf { it.vendorId != 0 }
            if (normalMode != null) {
                merged.copy(vendorId = normalMode.vendorId, productId = normalMode.productId)
            } else if (UsbConstants.isAccessoryDevice(merged.vendorId, merged.productId)) {
                merged.copy(vendorId = 0, productId = 0)
            } else {
                merged
            }
        }
        _connectedPhone.value = identity
        identity?.takeIf { it.vendorId != 0 }?.let {
            lastAaPhoneKey = "%04X:%04X".format(it.vendorId, it.productId)
        }
        if (identity == null) {
            OalLog.w(TAG, "Connected USB phone has no readable identity — not memorized")
            return
        }
        // Fica pendente ate o primeiro frame (ver confirmMemorizedPhone). O
        // aparelho ja aparece na tela como conectado — isso e sobre o cabo, e o
        // cabo esta la; memorizar e sobre confiar nele na proxima vez.
        pendingMemorize.set(identity)
        OalLog.i(TAG, "Phone identified (${identity.friendlyName}) — memorizing after first video frame")
    }

    /**
     * Grava o aparelho pendente: ele entregou imagem, entao serve.
     *
     * Idempotente — o primeiro frame e seguido de milhares, e todos chamam
     * aqui; o `getAndSet(null)` deixa passar um so.
     */
    /**
     * Reinicia o modo acessorio de todo aparelho que ja esta nele.
     *
     * So aparelhos em modo acessorio: um celular em modo normal nao precisa
     * disto — para ele o caminho comum ([UsbAccessoryMode.switchToAccessory])
     * ja reenumera por definicao.
     */
    /**
     * Faz o celular sair do barramento e voltar, como replugar o cabo.
     *
     * Degrau 1: ACC_REQ_START de novo (o mesmo do botao "Reconectar"). Degrau 2,
     * se em [REENUMERATION_WAIT_MS] ele nao saiu: reset de porta USB. Se nada
     * funcionar, conecta assim mesmo — o caminho antigo, que ao menos e
     * o que ja se fazia.
     */
    private suspend fun reenumerateStaleAccessory(device: UsbDevice) {
        val name = device.deviceName
        if (!usbManager.hasPermission(device)) {
            OalLog.i(TAG, "Stale accessory $name has no permission — connecting without re-enumeration")
            reenumerating.set(false)
            requestPermissionOrConnect(device)
            return
        }
        suspend fun leftBus(): Boolean {
            val deadline = SystemClock.elapsedRealtime() + REENUMERATION_WAIT_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                if (usbManager.deviceList[name] == null || name in detachedDeviceNames) return true
                delay(ACCESSORY_SCAN_INTERVAL_MS)
            }
            return false
        }
        OalLog.i(TAG, "Previous session died on accessory $name — forcing re-enumeration before reconnecting")
        if (UsbAccessoryMode.restartAccessory(usbManager, device) && leftBus()) {
            OalLog.i(TAG, "Phone re-enumerated after ACC_REQ_START")
            return
        }
        if (UsbAccessoryMode.resetPort(usbManager, device) && leftBus()) {
            OalLog.i(TAG, "Phone re-enumerated after USB port reset")
            return
        }
        // Num host real o reset de porta derruba a sessao velha no celular
        // mesmo sem trocar o endereco USB; no emulador o QEMU o engole.
        OalLog.w(TAG, "Phone stayed on the bus — reconnecting on the same accessory")
        reenumerating.set(false)
        _connectionState.value = UsbConnectionState.ACCESSORY_DETECTED
        requestPermissionOrConnect(device)
    }

    internal fun restartAccessoryDevices(): Boolean {
        val accessories = usbManager.deviceList.values.filter {
            UsbConstants.isAccessoryDevice(it.vendorId, it.productId)
        }
        if (accessories.isEmpty()) {
            OalLog.i(TAG, "Force re-enumeration: no device in accessory mode — nothing to restart")
            return false
        }
        // O START sozinho e ignorado quando o Android Auto ainda segura o
        // acessorio ("could not open /dev/usb_accessory" no log do A54,
        // 08/10/2026). O reset de porta e o que derruba a sessao velha.
        return accessories.count { device ->
            usbManager.hasPermission(device) &&
                (UsbAccessoryMode.restartAccessory(usbManager, device) or
                    UsbAccessoryMode.resetPort(usbManager, device))
        } > 0
    }

    internal fun applyReportedName(deviceName: String) {
        val current = _connectedPhone.value
        val label = com.leaplink.app.data.PhoneModelNames
            .modelLabel(deviceName, current?.friendlyName)
            ?: return
        OalLog.i(TAG, "Phone reports itself as \"$deviceName\" — shown as \"$label\"")
        pendingMemorize.updateAndGet { it?.copy(modelLabel = label) }
        if (current != null) _connectedPhone.value = current.copy(modelLabel = label)
    }

    internal fun confirmMemorizedPhone() {
        val phone = pendingMemorize.getAndSet(null) ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                com.leaplink.app.data.KnownUsbPhonesStore(AppPreferences.getInstance(context)).recordConnection(
                    phoneId = phone.phoneId,
                    friendlyName = phone.friendlyName,
                    vendorId = phone.vendorId,
                    productId = phone.productId,
                    modelLabel = phone.modelLabel,
                    protocol = com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO,
                )
            }.onFailure { OalLog.w(TAG, "Could not save USB phone: ${it.message}") }
        }
    }

    private data class BulkEndpoints(
        val iface: UsbInterface?,
        val endpointIn: UsbEndpoint?,
        val endpointOut: UsbEndpoint?,
    )

    private fun findBulkEndpoints(device: UsbDevice): BulkEndpoints {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null
            for (j in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(j)
                if (ep.type == android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == android.hardware.usb.UsbConstants.USB_DIR_IN) {
                        epIn = ep
                    } else {
                        epOut = ep
                    }
                }
            }
            if (epIn != null && epOut != null) {
                return BulkEndpoints(iface, epIn, epOut)
            }
        }
        return BulkEndpoints(null, null, null)
    }

    private fun closePipe() {
        val pipe = synchronized(transportStateLock) {
            val current = currentPipe
            currentPipe = null
            currentAasdkPipe = null
            currentConnection = null
            transportOwnership.clear()
            _connectedPhone.value = null
            // Aparelho que nao chegou a entregar frame nao fica pendente para a
            // proxima sessao: cada sessao prova a sua.
            pendingMemorize.set(null)
            // Release the connect slot so a genuine re-attach (cable replug,
            // detach broadcast, session restart) can establish a new session.
            releaseConnectClaim()
            current
        }
        pipe?.close()
    }

    /**
     * True when a device can never be an Android phone we could drive into AOA.
     *
     * Checking only [UsbDevice.deviceClass] is not enough: phones, hubs, card
     * readers and head-unit internals alike report class 0 (per-interface,
     * "see interface descriptors"), so the old `deviceClass == 8 || == 9` test
     * matched almost nothing. Observed on a real head unit: the picker listed
     * **9** devices and the user selected `0424:4911` (a Microchip USB2517 hub)
     * before finding the phone.
     *
     * A device is excluded when the device descriptor is a known non-phone class,
     * or when every interface it exposes is a known non-phone class.
     *
     * NOTE: a phone in "charging only" USB mode is deliberately NOT excluded. The
     * AOA v2 handshake ([UsbAccessoryMode]) is entirely endpoint-0 control
     * transfers — GET_PROTOCOL / SEND_STRING / START — and needs no interface at
     * all; the accessory interface is *created by* the switch. Charge-only is the
     * default USB state on modern Android, and is exactly the state an OEM head
     * unit drives into accessory mode every day. Excluding it would hide the one
     * device the user needs.
     */
    private fun isHubOrSystemDevice(device: UsbDevice): Boolean {
        if (UsbDevicePolicy.isKnownNonPhoneDevice(device.vendorId, device.productId)) return true
        if (device.deviceClass in EXCLUDED_USB_CLASSES) return true
        val ifaceCount = device.interfaceCount
        // No interfaces at all: cannot rule it out — a charge-only phone looks
        // like this and is still AOA-capable over endpoint 0.
        if (ifaceCount == 0) return false
        for (i in 0 until ifaceCount) {
            if (device.getInterface(i).interfaceClass !in EXCLUDED_USB_CLASSES) return false
        }
        return true
    }

    /**
     * True when a device is plausibly an Android phone we can drive into AOA.
     *
     * A phone in normal (non-accessory) mode exposes MTP/PTP, ADB, or a vendor
     * -specific interface. We deliberately keep this permissive — an unknown
     * phone that fails the heuristic would be unreachable, which is worse than
     * showing one extra entry — but it is enough to drop hubs, storage, HID and
     * audio peripherals from the picker.
     */
    private fun looksLikePhone(device: UsbDevice): Boolean {
        if (UsbConstants.isAccessoryDevice(device.vendorId, device.productId)) return true
        for (i in 0 until device.interfaceCount) {
            val cls = device.getInterface(i).interfaceClass
            // Vendor-specific (0xFF) covers ADB, MTP-over-vendor and most OEM modes.
            if (cls == AndroidUsbConstants.USB_CLASS_VENDOR_SPEC) return true
            // Still image / PTP — the classic phone-as-camera interface.
            if (cls == AndroidUsbConstants.USB_CLASS_STILL_IMAGE) return true
        }
        return false
    }
}
