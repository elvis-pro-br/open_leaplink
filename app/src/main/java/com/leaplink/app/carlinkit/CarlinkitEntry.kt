package com.leaplink.app.carlinkit

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.view.Surface
import com.leaplink.app.FeatureFlags
import com.leaplink.app.carlinkit.session.CarlinkitAdapterEvent
import com.leaplink.app.carlinkit.session.CarlinkitSession
import com.leaplink.app.carlinkit.session.CarlinkitState
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.session.ProjectionArbiter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * A porta de entrada do pacote `carlinkit/`: o único lugar por onde o resto do
 * app fala com o dongle.
 *
 * O `UsbConnectionManager` só entrega o aparelho — "há um dongle no cabo", "ele
 * saiu", "o usuário tocou nele", "o usuário escolheu um celular" — e a
 * tela de projeção do app o usa pelo [CarlinkitProjection]. O que fazer com o dongle
 * é decidido aqui dentro.
 *
 * ## Prioridade
 *
 * Com um celular no cabo da central, a vez é do AA ou do CarPlay nativos: a
 * sessão do dongle não começa sozinha, e uma que esteja de pé encerra. O toque
 * no dongle inverte isso ([ProjectionArbiter.chooseByUser]) até o cabo do
 * dongle sair ou o usuário escolher um celular.
 *
 * Com [FeatureFlags.PROTOCOL_CARLINKIT] desligado e [FeatureFlags.CARLINKIT_PROBE]
 * ligado, roda a [CarlinkitProbe] (diagnóstico, sem imagem).
 */
object CarlinkitEntry {

    private const val TAG = "Carlinkit"

    /** Quanto a moldura medida fica parada antes de valer para o dongle. */
    private const val FRAME_SETTLE_MS = 400L


    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var probe: CarlinkitProbe? = null
    @Volatile private var session: CarlinkitSession? = null

    /** `deviceName` do dongle no barramento, ou `null`. */
    @Volatile private var presentDevice: String? = null

    private val plug = CarlinkitPlugTracker()

    /** Dongle esperando a moldura da tela para a sessão começar. */
    @Volatile private var pendingStart: UsbDevice? = null

    /** Celular escolhido para a sessão à espera (MAC), ou `null` para o automático. */
    @Volatile private var pendingTarget: String? = null

    /** O dongle no barramento agora, para conectar um celular escolhido na lista. */
    @Volatile private var currentDongle: UsbDevice? = null
    private val _donglePresent = MutableStateFlow(false)

    /** Há um dongle no cabo — a tela inicial mostra os pareados como conectáveis. */
    val donglePresent: StateFlow<Boolean> = _donglePresent.asStateFlow()
    private val _frame = MutableStateFlow<Pair<Int, Int>?>(null)

    /** O quadro de projeção medido pela tela; a sessão pede a imagem neste tamanho. */
    val frame: StateFlow<Pair<Int, Int>?> = _frame.asStateFlow()
    @Volatile private var failedAt = 0L

    /** Última vez em que um celular estava no cabo da central, ou foi escolhido. */
    @Volatile private var nativeSeenAt = 0L

    /** Já registrou que o celular no cabo está esperando a sessão do dongle. */
    @Volatile private var cableWaitLogged = false

    private val _state = MutableStateFlow<CarlinkitState>(CarlinkitState.Idle)

    /** Estado da projeção pelo dongle, para a tela. */
    val state: StateFlow<CarlinkitState> = _state.asStateFlow()

    private val _adapterEvent = MutableStateFlow<CarlinkitAdapterEvent?>(null)

    /** O último aviso do dongle sobre o celular, para a tela de conexão. */
    val adapterEvent: StateFlow<CarlinkitAdapterEvent?> = _adapterEvent.asStateFlow()

    private val _hostUiRequest = MutableStateFlow(0L)

    /** O celular pediu a interface da central (o ícone de saída do CarPlay). */
    val hostUiRequest: StateFlow<Long> = _hostUiRequest.asStateFlow()

    /**
     * Chamado a cada varredura do barramento.
     *
     * @param dongle o dongle encontrado, ou `null`.
     * @param phoneOnCable há um celular (Android ou iPhone) no cabo da central.
     */
    fun onBusScan(context: Context, dongle: UsbDevice?, phoneOnCable: Boolean) {
        val name = dongle?.deviceName
        currentDongle = dongle
        _donglePresent.value = dongle != null
        if (name != presentDevice) {
            presentDevice = name
            if (dongle != null) {
                plug.present()
                OalLog.i(TAG, "Dongle ${describe(dongle)} on the bus")
            } else {
                plug.absent()
                OalLog.i(TAG, "Dongle left the bus")
                probe?.cancel()
            }
        }
        if (FeatureFlags.PROTOCOL_CARLINKIT) {
            sessionOnScan(context, dongle, phoneOnCable)
        } else if (FeatureFlags.CARLINKIT_PROBE) {
            probeOnScan(context, dongle, phoneOnCable)
        }
    }

    /** O sistema avisou que o dongle saiu do cabo. */
    fun onDongleDetached(dongle: UsbDevice) {
        if (presentDevice != dongle.deviceName) return
        presentDevice = null
        currentDongle = null
        _donglePresent.value = false
        plug.absent()
        probe?.cancel()
        pendingStart = null
        session?.let { current ->
            // Com o cabo fora não há a quem avisar: desmonta sem despedida.
            if (current.isActive || current.isParked) current.stop("dongle desconectado", graceful = false)
        }
        // A escolha valia para este dongle; sem ele, o nativo volta a ter a vez.
        ProjectionArbiter.clearUserChoice(ProjectionArbiter.Owner.CARLINKIT)
        OalLog.i(TAG, "Dongle ${describe(dongle)} detached")
    }

    /** O usuário tocou no dongle na lista de aparelhos. */
    fun onUserSelected(context: Context, dongle: UsbDevice) {
        if (FeatureFlags.PROTOCOL_CARLINKIT) {
            OalLog.i(TAG, "User selected dongle ${describe(dongle)} — the dongle gets the projection")
            // Escolha do usuário: quem estiver projetando desmonta e o nativo não volta sozinho.
            ProjectionArbiter.chooseByUser(ProjectionArbiter.Owner.CARLINKIT)
            failedAt = 0
            val current = session
            if (current?.isActive == true && !current.hasPhone) {
                current.callPhoneNow()
                return
            }
            requestStart(context, dongle)
            return
        }
        if (!FeatureFlags.CARLINKIT_PROBE) {
            OalLog.i(TAG, "User selected dongle ${describe(dongle)} — no engine yet")
            return
        }
        if (probeFor(context).start(dongle)) {
            plug.probed = true
            OalLog.i(TAG, "User selected dongle ${describe(dongle)} — probing again")
        }
    }

    /**
     * Registra os pareados do dongle na lista da tela inicial. Chamado uma vez,
     * ao subir o app, para a lista aparecer mesmo com o dongle fora do cabo.
     */
    fun install(context: Context) {
        com.leaplink.app.devices.ExternalDeviceRegistry.register(CarlinkitDevices.get(context))
        com.leaplink.app.session.ExternalProjectionRegistry.register(CarlinkitProjection.get(context))
        // "Encerrar projeção" ou escolha de outro protocolo com o dongle projetando:
        // solta o celular e deixa o dongle em repouso (só o batimento, para ele
        // não reiniciar o USB em laço); a varredura não remonta enquanto a trava valer.
        ProjectionArbiter.onYieldRequested(ProjectionArbiter.Owner.CARLINKIT) {
            pendingStart = null
            session?.let { if (it.isActive) it.park("o usuário encerrou a projeção") }
        }
    }

    /** O usuário tocou num celular pareado com o dongle (na lista ou na tela). */
    fun connectTo(context: Context, mac: String) {
        val dongle = currentDongle
        if (dongle == null) {
            OalLog.i(TAG, "Connect to $mac requested with no dongle on the bus")
            return
        }
        ProjectionArbiter.chooseByUser(ProjectionArbiter.Owner.CARLINKIT)
        failedAt = 0
        val current = session
        if (current?.isActive == true) {
            // Já é ele: nada a pedir — a tela de projeção já o mostra.
            if (!current.connectedMac.equals(mac, ignoreCase = true)) {
                OalLog.i(TAG, "Asking the dongle to connect $mac")
                current.connectTo(mac)
            }
        } else {
            requestStart(context, dongle, target = mac)
        }
    }

    /** Esquece o celular [mac] no dongle (se aberto) e na lista. */
    fun forget(context: Context, mac: String) {
        val current = session
        if (current?.isActive == true) current.forget(mac) else CarlinkitDeviceStore.get(context).forget(mac)
    }

    /** "Reconectar" da tela do Carlinkit. */
    fun restart() {
        session?.restart("pedido do usuário")
    }

    /**
     * "Reiniciar o Carlinkit" da tela de conexão. Com a sessão aberta, o dongle
     * reinicia de verdade; sem ela, não há canal para pedir — abre uma sessão
     * nova, que já começa limpando a anterior.
     */
    fun resetAdapter(context: Context) {
        failedAt = 0
        if (session?.resetAdapter("pedido do usuário") == true) return
        val dongle = currentDongle ?: return
        OalLog.i(TAG, "Reset requested with no open session — starting one on ${describe(dongle)}")
        requestStart(context, dongle)
    }

    /** Uma escolha mudou nas configurações; o que dá vai ao dongle na hora. */
    fun updateOptions(context: Context, change: (CarlinkitOptions) -> CarlinkitOptions) {
        val settings = CarlinkitSettings.get(context)
        settings.update(change)
        session?.takeIf { it.isActive }?.apply(settings.options.value)
    }

    /**
     * Uma tecla da central (volante, painel). Consome só quando o dongle tem um
     * celular projetando; senão a tecla segue para o Android Auto ou o CarPlay.
     */
    fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        val current = activePhoneSession() ?: return false
        val commands = com.leaplink.app.carlinkit.car.CarlinkitKeys
            .commands(event.keyCode, event.action, event.repeatCount) ?: return false
        commands.forEach(current::sendCommand)
        return true
    }

    /** Comando de mídia da `MediaSession` do sistema, pelo código de tecla. */
    fun sendKeyCode(keyCode: Int): Boolean {
        val current = activePhoneSession() ?: return false
        val command = com.leaplink.app.carlinkit.car.CarlinkitKeys.mediaCommand(keyCode) ?: return false
        current.sendCommand(command)
        return true
    }

    /** A central mudou para noite ou dia. */
    fun setNightMode(night: Boolean) {
        lastNight = night
        session?.setNightMode(night)
    }

    @Volatile private var lastNight: Boolean? = null

    /** A sessão do dongle, se ela tem a projeção e um celular conectado. */
    private fun activePhoneSession(): CarlinkitSession? =
        session?.takeIf {
            it.isActive && it.hasPhone && ProjectionArbiter.isHeldBy(ProjectionArbiter.Owner.CARLINKIT)
        }

    /** Nome Bluetooth do dongle, quando ele já disse. */
    fun dongleName(): String? = session?.dongleName

    /** O usuário escolheu um celular no cabo da central: o dongle sai da frente. */
    fun onNativeChosen() {
        nativeSeenAt = System.currentTimeMillis()
        ProjectionArbiter.clearUserChoice(ProjectionArbiter.Owner.CARLINKIT)
        pendingStart = null
        session?.let { if (it.isActive) it.park("o usuário escolheu um celular no cabo") }
    }

    // ── Para a tela ───────────────────────────────────────────────────────

    /** A tela mediu a moldura de projeção. Uma sessão à espera começa aqui. */
    fun onFrameMeasured(context: Context, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        _frame.value = width to height
        settleFrame(context)
    }

    /** A superfície da tela, guardada para a sessão que ainda vai nascer. */
    @Volatile private var surface: Triple<Surface, Int, Int>? = null

    fun attachSurface(surface: Surface, width: Int, height: Int) {
        this.surface = Triple(surface, width, height)
        session?.video?.attach(surface, width, height)
    }

    fun detachSurface() {
        surface = null
        session?.video?.detach()
    }

    /** A sessão do dongle tem um celular Android Auto agora. */
    fun androidAutoConnected(): Boolean = _state.value.connectedPhone == com.leaplink.app.carlinkit.protocol.PhoneType.ANDROID_AUTO

    /** Cabeçalho do quadro de vídeo atual (tamanho do vídeo decodificado). */
    fun videoSize(): Pair<Int, Int>? = session?.video?.lastHeader?.let { it.width to it.height }

    /** Toque já montado pela tela. */
    fun sendTouch(message: ByteArray) {
        session?.sendTouch(message)
    }

    /** Estado do codificador do quadro atual, que o toque do AA devolve ao dongle. */
    fun encoderState(): Pair<Int, Int> {
        val header = session?.video?.lastHeader ?: return 2 to 0
        return header.encoderType to header.offScreen
    }

    // ── Sessão ────────────────────────────────────────────────────────────

    private fun sessionOnScan(context: Context, dongle: UsbDevice?, phoneOnCable: Boolean) {
        val current = session
        if (dongle == null) {
            pendingStart = null
            if (current?.isActive == true || current?.isParked == true) {
                current.stop("dongle saiu do barramento", graceful = false)
            }
            return
        }
        val chosen = ProjectionArbiter.userChoice() == ProjectionArbiter.Owner.CARLINKIT
        if (phoneOnCable) nativeSeenAt = System.currentTimeMillis()
        if (phoneOnCable && !chosen) {
            pendingStart = null
            // A projeção de pé continua: quem pluga um celular com o dongle
            // projetando quase sempre só quer carregá-lo. A troca é do usuário,
            // pelo aviso na tela ou pelas configurações (ver onNativeChosen).
            // Antes o dongle ia para o repouso e o cabo assumia sozinho.
            if (current?.isActive == true && !cableWaitLogged) {
                cableWaitLogged = true
                OalLog.i(TAG, "Phone on the head unit cable — the dongle keeps the projection")
            }
            return
        }
        cableWaitLogged = false
        if (current?.isActive == true || pendingStart != null) return
        // Depois de "Encerrar projeção", só um toque no dongle ou num pareado volta.
        if (ProjectionArbiter.stoppedByUser.value) return
        val allowed = CarlinkitAutoStart.allowed(
            now = System.currentTimeMillis(),
            chosenByUser = chosen,
            failedAt = failedAt,
            nativeSeenAt = nativeSeenAt,
            holder = ProjectionArbiter.heldBy(),
        )
        if (!allowed) return
        requestStart(context, dongle)
    }

    /** Pede a tela e começa assim que a moldura for conhecida. */
    private fun requestStart(context: Context, dongle: UsbDevice, target: String? = null) {
        pendingStart = dongle
        pendingTarget = target
        if (_frame.value != null) settleFrame(context)
    }

    private var settleJob: Job? = null

    /**
     * Espera a moldura parar de mudar e então começa a sessão pendente, ou
     * reabre a de pé se o tamanho mudou.
     *
     * Quando o dongle abre o app a frio, a primeira medida da tela chega
     * antes das barras do sistema serem descontadas (2560x1440 no lugar de
     * 2560x1182), e a sessão começava com ela: a imagem vinha maior que o
     * quadro e aparecia encolhida, com tarjas.
     */
    @Synchronized
    private fun settleFrame(context: Context) {
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(FRAME_SETTLE_MS)
            val (width, height) = _frame.value ?: return@launch
            val waiting = pendingStart
            if (waiting != null) {
                startNow(context, waiting)
                return@launch
            }
            val current = session ?: return@launch
            if (current.isActive && !current.isParked) current.resize(width, height, "o quadro mudou")
        }
    }

    @Synchronized
    private fun startNow(context: Context, dongle: UsbDevice) {
        if (pendingStart == null) return
        val (width, height) = _frame.value ?: return
        val current = sessionFor(context)
        if (current.isActive) return
        pendingStart = null
        val target = pendingTarget.also { pendingTarget = null }
        val dpi = context.resources.displayMetrics.densityDpi
        if (current.start(dongle, width, height, dpi, target)) {
            OalLog.i(TAG, "Starting dongle session on ${describe(dongle)} frame=${width}x$height dpi=$dpi" +
                (target?.let { " target=$it" } ?: ""))
        }
    }

    private fun sessionFor(context: Context): CarlinkitSession =
        session ?: synchronized(this) {
            session ?: CarlinkitSession(
                context = context,
                usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager,
            ).also { created ->
                session = created
                surface?.let { (s, w, h) -> created.video.attach(s, w, h) }
                lastNight?.let(created::setNightMode)
                // Espelha o estado para a tela e marca quedas para a próxima tentativa.
                scope.launch {
                    created.hostUiRequest.collect { if (it > 0) _hostUiRequest.value = _hostUiRequest.value + 1 }
                }
                scope.launch { created.adapterEvent.collect { _adapterEvent.value = it } }
                scope.launch {
                    created.state.collect { now ->
                        _state.value = now
                        if (now is CarlinkitState.Failed) failedAt = System.currentTimeMillis()
                        if (now is CarlinkitState.Streaming) failedAt = 0
                    }
                }
            }
        }

    // ── Sondagem ──────────────────────────────────────────────────────────

    private fun probeOnScan(context: Context, dongle: UsbDevice?, phoneOnCable: Boolean) {
        if (dongle == null) return
        val current = probe
        if (phoneOnCable) {
            if (current?.isRunning == true) {
                OalLog.i(TAG, "Phone on the head unit cable — native projection first, cancelling the probe")
                current.cancel()
            }
            return
        }
        if (plug.probed || current?.isRunning == true) return
        if (probeFor(context).start(dongle)) {
            plug.probed = true
            OalLog.i(TAG, "Probing dongle ${describe(dongle)} (diagnostic only, no projection)")
        }
    }

    private fun probeFor(context: Context): CarlinkitProbe =
        probe ?: synchronized(this) {
            probe ?: CarlinkitProbe(
                context = context,
                usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager,
            ).also { probe = it }
        }

    private fun describe(device: UsbDevice): String =
        "${device.deviceName} (${"%04X:%04X".format(device.vendorId, device.productId)})"
}
