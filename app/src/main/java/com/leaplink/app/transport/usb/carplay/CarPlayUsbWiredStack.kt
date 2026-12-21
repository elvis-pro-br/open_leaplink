package com.leaplink.app.transport.usb.carplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.IBinder
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Stage
import com.leaplink.app.input.TouchForwarder
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayMediaSession
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayMediaEvents
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayMediaOwnership
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayMediaSink
import com.leaplink.app.transport.usb.carplay.airplay.bufferedAudioOutputEnabled
import com.leaplink.app.transport.usb.carplay.iap2.Iap2MfiAuthenticationClient
import com.leaplink.app.transport.usb.carplay.iap2.Iap2Session
import com.leaplink.app.transport.usb.carplay.iap2.Iap2WiredCarPlayEndpoint
import com.leaplink.app.transport.usb.carplay.iap2.Iap2WiredControlClient
import com.leaplink.app.transport.usb.carplay.iap2.Iap2WiredControlStage
import com.leaplink.app.transport.usb.carplay.network.CarPlayVpnService
import com.leaplink.app.transport.usb.carplay.vmfi.VmfiInstaller
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * A pilha com fio de verdade: o que o [CarPlaySessionCoordinator] dirige.
 *
 * Monta, em ordem, o que as fases 1 a 5 construíram: permissão e configuração
 * ([IphoneCarPlayBringUp]) → USBMUX → NCM → lockdown → carkit → iAP2 → túnel e
 * listener AirPlay ([CarPlayVpnService]) → `0x4301` com a porta real.
 *
 * ## Por que o NCM é obrigatório aqui e opcional na sondagem
 *
 * A sondagem só registra que o link IP subiria; a sessão **precisa** dele, porque é
 * por ele que o vídeo chega. Sem NCM a montagem para em vez de seguir e falhar
 * depois, com o iPhone já reenumerado.
 *
 * ## Quem fecha o quê
 *
 * Cada degrau aberto entra numa pilha e é fechado na ordem inversa. A exceção é o
 * NCM depois de um `attach` bem-sucedido: ali a posse passa para o serviço de VPN
 * (é ele que o fecha no `detach`), e fechá-lo aqui também o fecharia duas vezes.
 *
 * Esta classe é Android e USB puros — não há teste de JVM para ela. O que **é**
 * testado é a ordem, no coordenador, contra a costura [CarPlayWiredStack].
 */
class CarPlayUsbWiredStack(
    context: Context,
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val implicitPermissionGraceMs: Long,
    private val displayWidthPixels: Int,
    private val displayHeightPixels: Int,
    /** Densidade do painel, para declarar a largura física; 0 se desconhecida. */
    private val panelDpi: Int = 0,
    /**
     * A costura com o pipeline do LeapLink. Recebe como pedir um quadro-chave e a
     * quem avisar o primeiro quadro desenhado; se o sink for [java.io.Closeable], a
     * pilha o fecha no fim da sessão.
     */
    private val sinkFactory: (
        requestKeyFrame: () -> Boolean,
        onFirstFrameRendered: () -> Unit,
        onFatalVideoError: (Throwable) -> Unit,
    ) -> CarPlayMediaSink,
    private val androidAutoActive: () -> Boolean,
    private val onStatus: (String) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
    /** Onde a tela desenha o vídeo; ver [CarPlayTouchForwarder]. */
    private val touchRect: () -> TouchContentRect? = { null },
) : CarPlayWiredStack {

    /** A sessão montada agora, para a UI (toque) e o modo noturno. */
    @Volatile private var live: WiredSession? = null

    fun liveSession(): CarPlayWiredStack.Session? = live

    fun liveTouchForwarder(): TouchForwarder? = live?.touchForwarder()

    private val appContext = context.applicationContext
    private val host = IphoneUsbHost(appContext, usbManager, onDiagnostic = onDiagnostic)
    private val store = LockdownPairRecordStore(
        File(appContext.noBackupFilesDir, LockdownPairRecordStore.DIRECTORY),
    )

    /**
     * A identidade AirPlay do carro e os telefones já pareados, persistidos.
     *
     * O iPhone guarda a **nossa** chave pública para reconhecer este carro; uma
     * identidade nova a cada plugada faria pair-setup completo sempre e acumularia
     * pareamentos mortos do lado dele. A leitura é de arquivo, então acontece na
     * thread de trabalho do coordenador — nunca na principal.
     */
    private val airPlayStore = AirPlayIdentityStore(
        File(appContext.noBackupFilesDir, AirPlayIdentityStore.DIRECTORY),
    )

    override fun hasVpnConsent(): Boolean = CarPlayVpnService.prepare(appContext) == null

    override fun isAndroidAutoActive(): Boolean = androidAutoActive()

    override fun bringUp(
        isCancelled: () -> Boolean,
        onStage: (Stage, String?) -> Unit,
    ): CarPlayWiredStack.Session {
        val opened = ArrayDeque<AutoCloseable>()
        // Uma linha por etapa do cabo (29/10/2026): na 0.4.1h a falha saiu como "NCM_LINK_UP",
        // a última etapa marcada, quando o NCM tinha subido e quem parou foi o lockdown.
        val startNs = System.nanoTime()
        var step = "início"
        val reached: (String) -> Unit = { name ->
            step = name
            OalLog.i(TAG, "cabo etapa: $name +${(System.nanoTime() - startNs) / 1_000_000L} ms " +
                "io=${CarPlayUsbCompat.label()}")
        }
        reached("início")
        try {
            val bringUp = IphoneCarPlayBringUp(
                usbManager = usbManager,
                host = host,
                implicitPermissionGraceMs = implicitPermissionGraceMs,
                isCancelled = isCancelled,
                onStatus = onStatus,
            )
            onStage(Stage.ENUMERATED, "pid=%04X".format(device.productId))
            reached("pedindo permissão USB")
            if (!bringUp.ensurePermission(device)) {
                checkNotCancelled(isCancelled)
                throw CarPlayUsbException.PermissionDenied("sem permissão USB para o iPhone")
            }
            reached("permissão ok; esperando a configuração CarPlay")
            var refusal: String? = null
            val ready = bringUp.awaitCarPlayConfiguration(device, onStage) { _, detail -> refusal = detail }
                ?: run {
                    checkNotCancelled(isCancelled)
                    throw CarPlayUsbException.DeviceUnavailable(refusal ?: "sem configuração CarPlay")
                }
            checkNotCancelled(isCancelled)

            reached("configuração CarPlay pronta; abrindo o USBMUX")
            var pipeResult: IphoneUsbHost.PipeResult? = null
            host.openIap2UsbSessionAsync(ready.device, INLINE) { pipeResult = it }
            val pipe = when (val result = pipeResult) {
                is IphoneUsbHost.PipeResult.Connected -> result.pipe
                is IphoneUsbHost.PipeResult.Failed -> throw result.error
                null -> throw CarPlayUsbException.TimedOut("USBMUX sem resposta")
            }
            opened.addLast(pipe)
            onStage(Stage.USBMUX_CLAIMED, "config=${ready.configuration.id}")
            reached("USBMUX reivindicado; abrindo o NCM")
            checkNotCancelled(isCancelled)

            // O NCM é por onde o vídeo vai chegar: aqui ele não é opcional.
            val ncmFunction = NcmFunctionDiscovery.find(ready.configuration)
                ?: throw CarPlayUsbException.Protocol("função NCM indisponível")
            val ncmConnection = usbManager.openDevice(ready.device)
                ?: throw CarPlayUsbException.DeviceUnavailable("NCM não abriu")
            val ncm = NcmUsbBridge.open(ncmConnection, ncmFunction, onDiagnostic)
            opened.addLast(ncm)
            onStage(Stage.NCM_LINK_UP, "iface=${ncmFunction.data.id}")
            reached("NCM de pé; versão do USBMUX")

            val mux = UsbMuxHost.open(pipe, onDiagnostic = onDiagnostic)
            opened.addLast(mux)
            reached("USBMUX versão aceita; identificação pelo lockdown")

            val pairing = LockdownPairingClient(mux)
            val phone = pairing.readDeviceInfo(CarPlayAccessory.LABEL)
            OalLog.i(TAG, phone.logLine())
            if (!phone.isEmpty) onStatus("CarPlay: " + phone.uiLabel())
            // O nome do iPhone ("iPhone de Fernando") vai para a tela e o painel, nunca para o log.
            com.leaplink.app.session.ProjectionPhoneLabel.publish(phone.deviceName,
                com.leaplink.app.protocol.ProtocolKind.CARPLAY, wireless = false)

            reached(if (phone.isEmpty) "identificação falhou; abrindo o CarKit mesmo assim" else "identificado; abrindo o CarKit")
            val saved = store.load()
            var record = saved ?: pairNew(pairing, isCancelled)
            // TODO(escrow): VOLTAR com o EscrowBag no StartSession (store.loadEscrow()) depois
            // que o CarPlay projetar de novo no C10. Tirado em 10/10 à noite para alinhar ao
            // DiPlay, que não o manda ("EscrowBag is intentionally unavailable yet"): a manhã
            // que deu vídeo foi sem ele. O escrow continua sendo gravado no pareamento.
            val carKit = LockdownCarKitClient(mux)
            val carkitStream = try {
                carKit.open(record, CarPlayAccessory.LABEL, null)
            } catch (error: Exception) {
                // Outro iPhone, ou confiança revogada: apaga e emparelha de novo.
                if (saved == null || !isStalePairRecord(error)) throw error
                onDiagnostic("registro de emparelhamento recusado; emparelhando de novo")
                store.clear()
                record = pairNew(pairing, isCancelled)
                carKit.open(record, CarPlayAccessory.LABEL, null) // TODO(escrow): store.loadEscrow()
            }
            opened.addLast(carkitStream)
            onStage(Stage.LOCKDOWN_PAIRED, if (saved != null) "registro guardado" else "emparelhado agora")

            reached("lockdown pareado; abrindo o iAP2")
            checkNotCancelled(isCancelled)
            val iap2 = Iap2Session.open(carkitStream, onTrace = onDiagnostic, onArtwork = CarPlayNowPlaying.artworkSink(onDiagnostic))
            opened.addLast(iap2)
            reached("iAP2 aberto")
            return WiredSession(ncm, iap2, opened, isCancelled, phone.deviceName).also { live = it }
        } catch (error: Throwable) {
            OalLog.w(TAG, "cabo etapa: falhou em \"$step\" +${(System.nanoTime() - startNs) / 1_000_000L} ms: " +
                "${error.javaClass.name}: ${error.message}")
            closeAll(opened)
            throw error
        }
    }

    /** Pede o "Confiar neste computador?" e guarda o registro; lança se não vier. */
    private fun pairNew(client: LockdownPairingClient, isCancelled: () -> Boolean): LockdownPairRecord {
        onStatus("CarPlay: toque em \"Confiar\" no iPhone")
        val paired = client.pair(
            label = CarPlayAccessory.LABEL,
            hostId = UUID.randomUUID().toString().uppercase(),
            systemBuid = UUID.randomUUID().toString().uppercase(),
            totalTimeoutMillis = PAIR_TIMEOUT_MS,
            isCancelled = isCancelled,
        )
        store.save(paired.pairRecord)
        // O escrow só vem no pareamento; guardá-lo é o que evita o prompt na próxima vez.
        store.saveEscrow(paired.escrowBag)
        return paired.pairRecord
    }

    private fun checkNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CarPlaySessionCancelledException()
    }

    /**
     * Uma sessão com fio montada.
     *
     * ## Quem a encerra, e como a falha chega ao coordenador
     *
     * O `runControl` é o único leitor do iAP2 e bloqueia até o fim. Ele termina por
     * três caminhos, e só um deles é "fim em ordem":
     *
     * 1. o iPhone ou o cabo encerram o iAP2 → retorno normal;
     * 2. o [close] (do coordenador) fecha o iAP2 → retorno normal;
     * 3. **o transporte ou a mídia se perdem com o iAP2 vivo** — o serviço de VPN
     *    desconectou, o túnel ou o listener falharam, ou a mídia dona caiu e o iPhone
     *    não reabriu dentro da carência. Aí [fail] guarda a causa e fecha o iAP2, e o
     *    `runControl` **lança** a causa. Sem isso o coordenador manteria `Active`
     *    sobre um túnel que o serviço já desmontou.
     *
     * ## Fechamento
     *
     * [close] é atômico (uma vez, sob trava) e desmonta na ordem inversa: mídia e
     * toque, VPN (que fecha o NCM), depois a pilha USB. `attachAirPlay` confere a
     * mesma trava: nada é aberto depois de o fechamento começar.
     */
    private inner class WiredSession(
        private val ncm: NcmUsbBridge,
        private val iap2: Iap2Session,
        private val opened: ArrayDeque<AutoCloseable>,
        private val isCancelled: () -> Boolean,
        /** Nome do iPhone no lockdown: acha o aparelho no Bluetooth do carro. */
        private val phoneName: String?,
    ) : CarPlayWiredStack.Session {

        /** O iPhone fora do Bluetooth do carro: no cabo, música e chamadas vão pelo CarPlay. */
        @Volatile private var carBluetooth: CarPlayCarBluetooth? = null

        private val lifecycle = Any()
        private var closed = false // guardado por `lifecycle`
        private var vpnBound = false // guardado por `lifecycle`
        private var ncmOwnedByService = false // guardado por `lifecycle`
        /** A geração da ligação desta sessão no serviço de VPN; guardado por `lifecycle`. */
        private var attachedGeneration: Int? = null

        private val vpnService = AtomicReference<CarPlayVpnService?>()
        private val vpnLatch = CountDownLatch(1)
        private val failure = AtomicReference<Throwable?>()

        /** Quem é a sessão de mídia dona do sink; o toque e o keyframe passam por ela. */
        private val ownership = CarPlayMediaOwnership()
        @Volatile private var sink: CarPlayMediaSink? = null
        @Volatile private var touch: CarPlayTouchForwarder? = null
        @Volatile private var onMedia: (CarPlayMediaProgress) -> Unit = {}
        @Volatile private var onStage: (Stage, String?) -> Unit = { _, _ -> }

        /** A carência para o iPhone reabrir a mídia depois que a dona caiu. */
        private val mediaWatchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "leaplink-carplay-media-watchdog").apply { isDaemon = true }
        }
        @Volatile private var mediaLossCheck: java.util.concurrent.ScheduledFuture<*>? = null
        @Volatile private var airPlayOpenCheck: java.util.concurrent.ScheduledFuture<*>? = null
        @Volatile private var airPlayOpened = false

        /** A identidade e os pareamentos são lidos do disco uma vez por sessão. */
        private val identity = airPlayStore.loadOrCreate()
        private val pairings = airPlayStore.pairingStore()

        override fun touchForwarder(): TouchForwarder? = touch

        @Volatile private var nightMode: Boolean? = null

        override fun setNightMode(night: Boolean) {
            nightMode = night
            ownership.current?.setNightMode(night)
        }

        override fun updateViewArea(index: Int, count: Int) {
            ownership.current?.sendCommand(
                com.leaplink.app.transport.usb.carplay.airplay.AirPlayInfoPlist.viewAreaCommand(index, count))
        }

        override fun sendMediaKey(index: Int) {
            ownership.current?.sendMedia(index)
        }

        override fun invokeSiri() {
            ownership.current?.invokeSiri()
        }

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                vpnService.set((binder as? CarPlayVpnService.LocalBinder)?.service)
                vpnLatch.countDown()
            }

            // O processo do serviço morreu com o túnel de pé: o que corria por ele acabou.
            override fun onServiceDisconnected(name: ComponentName?) {
                vpnService.set(null)
                fail(CarPlayTransportLostException("serviço de VPN desconectou"))
            }

            override fun onBindingDied(name: ComponentName?) {
                vpnService.set(null)
                vpnLatch.countDown()
                fail(CarPlayTransportLostException("vínculo com o serviço de VPN morreu"))
            }

            override fun onNullBinding(name: ComponentName?) {
                vpnService.set(null)
                vpnLatch.countDown()
            }
        }

        /** O iPhone e o cabo continuam, mas o caminho da mídia acabou: encerra o controle. */
        /**
         * Espera o NCM aceitar um envio ou receber algo do iPhone, sondando com um
         * quadro descartável enquanto isso: sem tráfego nosso, "aceitou" nunca
         * aconteceria. Volta sempre — no teto, o `0x4301` sai mesmo assim.
         */
        private fun awaitNcmDataPath(ncm: NcmUsbBridge) {
            val started = System.nanoTime()
            fun elapsedMs() = (System.nanoTime() - started) / 1_000_000
            val probe = NcmDataPathProbe.frame(ncm.hostMac)
            var probes = 0
            while (true) {
                if (ncm.awaitDataPath(DATA_PATH_PROBE_MS)) {
                    onDiagnostic("ncm caminho de dados vivo em ${elapsedMs()} ms (sondas=$probes); enviando o 0x4301")
                    return
                }
                if (elapsedMs() >= DATA_PATH_WAIT_MS || failure.get() != null || isCancelled()) {
                    onDiagnostic("ncm sem caminho de dados após ${elapsedMs()} ms (sondas=$probes); enviando o 0x4301 mesmo assim")
                    return
                }
                if (runCatching { ncm.send(probe, DATA_PATH_PROBE_MS.toInt()) }.isFailure) {
                    onDiagnostic("ncm fechou durante a espera do caminho de dados")
                    return
                }
                probes++
            }
        }

        private fun fail(cause: Throwable) {
            synchronized(lifecycle) { if (closed) return }
            if (!failure.compareAndSet(null, cause)) return
            // A classe sozinha não dizia o que caiu (15/10): a mensagem e a causa de baixo vão junto.
            OalLog.w(TAG, "carplay session lost failureClass=${cause.javaClass.simpleName} " +
                "message=${cause.message} cause=${cause.cause?.let { "${it.javaClass.simpleName}: ${it.message}" }}")
            // Fechar o iAP2 é o que faz o runControl voltar; o resto é do close().
            runCatching { iap2.close() }
        }

        private val mediaEvents = object : CarPlayMediaEvents {
            override fun onRecord(session: AirPlayMediaSession) {
                if (session.isOwner) onMedia(CarPlayMediaProgress.MEDIA_NEGOTIATED)
            }

            override fun onPhoneCommand(session: AirPlayMediaSession, type: String, params: Map<String, Any?>) {
                // O modo noturno etc. ainda não têm ação na central: o log é o que mostra
                // quais o iPhone usa na prática. O requestUI abre as configurações.
                onDiagnostic("carplay phone command type=$type")
                if (session.isOwner && CarPlayHostUi.onPhoneCommand(type)) {
                    onDiagnostic("carplay requestUI: abrindo as configurações do LeapLink")
                }
            }

            override fun onClosed(session: AirPlayMediaSession, cause: Throwable?, wasOwner: Boolean) {
                if (!wasOwner) return
                onMedia(CarPlayMediaProgress.CONTROL_ONLY)
                synchronized(lifecycle) { if (closed) return }
                // A dona caiu. O iPhone às vezes reabre o AirPlay sozinho (nova conexão de
                // controle, nova SETUP): a carência espera por isso antes de desistir.
                onDiagnostic("carplay media owner closed cause=${cause?.javaClass?.simpleName ?: "orderly"}")
                mediaLossCheck?.cancel(false)
                mediaLossCheck = runCatching {
                    mediaWatchdog.schedule({
                        if (ownership.current == null) {
                            fail(cause ?: CarPlayMediaLostException("o iPhone não reabriu a mídia"))
                        }
                    }, MEDIA_REOPEN_GRACE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                }.getOrNull()
            }
        }

        override fun attachAirPlay(linkLocal: String): Int {
            val service = awaitService()
                ?: throw if (isCancelled()) CarPlaySessionCancelledException()
                else CarPlayUsbException.DeviceUnavailable("serviço de VPN não ligou")
            val hostMac = ncm.hostMac
                ?: throw CarPlayUsbException.Protocol("NCM sem MAC no descritor")
            val config = CarPlayAccessory.airPlayConfig(
                displayWidthPixels,
                displayHeightPixels,
                panelDpi,
                deviceId = CarPlayAccessory.deviceIdFor(identity),
                bluetoothAddress = CarPlayAccessory.localBluetoothAddress(appContext),
                audioCapabilities = CarPlayAudioCapabilities.read(appContext),
                disableAudioOutput = false, // Wired video/audio stay on NCM USB, regardless of WCP preferences.
                mainBufferedAudio = com.leaplink.app.transport.usb.carplay.wireless.CarPlayWirelessPreferences(appContext).mainBufferedAudio,
                hevc = CarPlayAccessory.sessionHevc(appContext, onDiagnostic),
                // Cabo: música sem perda (LPCM 44,1 kHz; ALAC se ligado e se o decoder carregou).
                wiredMediaLpcm44k = true,
                alacMedia = com.leaplink.app.transport.usb.carplay.wireless.CarPlayWirelessPreferences(appContext).alacMedia &&
                    AlacDecoderNative.available,
                clusterMap = com.leaplink.app.cluster.panel.PanelMapPreferences.request(appContext),
                icons = CarPlayOemIcon.icons(appContext),
                navigationOpusHigh = com.leaplink.app.transport.usb.carplay.wireless.CarPlayWirelessPreferences(appContext).navigationOpusHigh,
            )
            onDiagnostic("carplay navigation opus24/48=${config.navigationOpusHigh}")
            onDiagnostic("carplay cluster probe declared=${config.cluster != null} mapaNoPainel=${config.clusterRender}")
            onDiagnostic("carplay wired media audio lpcm44k=${config.wiredMediaLpcm44k} alac=${config.alacMedia}")
            onDiagnostic(
                "carplay info bluetoothIDs source=" +
                    if (config.btMac == config.deviceId) "derived" else "adapter",
            )
            onDiagnostic("carplay audio capabilities microphone=${config.microphone} opusOutput=${config.opusOutputSupported} opusInput=${config.microphoneOpus} mainBuffered=${config.bufferedAudioOutputEnabled}")
            val mediaSink = sinkFactory(
                { ownership.current?.requestKeyFrame() ?: false },
                {
                    onMedia(CarPlayMediaProgress.PROJECTING)
                    onStage(Stage.VIDEO_FIRST_FRAME, null)
                },
                // O decoder desistiu: a projeção acabou, e a sessão termina como perda
                // de mídia em vez de seguir "projetando" sem vídeo (R2-06).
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
            val result = service.attach(
                ncm = ncm,
                linkLocal = linkLocal,
                hostMac = hostMac,
                config = config,
                identity = identity,
                pairings = pairings,
                mfi = VmfiInstaller.provider(appContext).identity(),
                onDiagnostic = onDiagnostic,
                onPaired = {
                    airPlayOpened = true
                    airPlayOpenCheck?.cancel(false)
                    onDiagnostic("airplay paired")
                    onStage(Stage.AIRPLAY_PAIRED, null)
                    onMedia(CarPlayMediaProgress.AIRPLAY_PAIRED)
                },
                onAuthSetupSent = {
                    onDiagnostic("airplay auth-setup sent")
                    onStage(Stage.AUTH_SETUP_SENT, null)
                },
                onError = { error ->
                    fail(CarPlayTransportLostException("túnel/listener AirPlay falhou", error))
                },
                mediaFactory = { shared, peer ->
                    // Uma nova sessão de mídia cancela a carência de perda em curso.
                    mediaLossCheck?.cancel(false)
                    AirPlayMediaSession(config, shared, peer, mediaSink, onDiagnostic, mediaEvents, ownership)
                        .also { media -> nightMode?.let(media::setNightMode) }
                },
            )
            val lateAttach = synchronized(lifecycle) {
                // A posse do NCM é do serviço a partir daqui, inclusive em falha.
                ncmOwnedByService = true
                when (result) {
                    is CarPlayVpnService.AttachResult.Started -> {
                        if (closed) {
                            true
                        } else {
                            attachedGeneration = result.generation
                            return result.port
                        }
                    }
                    is CarPlayVpnService.AttachResult.Failed ->
                        throw CarPlayUsbException.Protocol("attach falhou: ${result.failureClass}")
                }
            }
            if (lateAttach) {
                // A sessão fechou enquanto o attach corria: o close() já passou e não vai
                // desmontar o que acabou de nascer. Desfaz-se aqui — só esta ligação,
                // pela geração, nunca uma mais nova (R2-13).
                val started = result as CarPlayVpnService.AttachResult.Started
                val undone = runCatching { service.detachIfGeneration(started.generation) }.getOrDefault(false)
                onDiagnostic("carplay attach tardio desfeito=$undone")
            }
            throw CarPlaySessionCancelledException()
        }

        override fun runControl(
            linkLocal: String,
            airPlayPort: Int,
            onStage: (Stage, String?) -> Unit,
            onMedia: (CarPlayMediaProgress) -> Unit,
        ) {
            this.onStage = onStage
            this.onMedia = onMedia
            val endpoint = Iap2WiredCarPlayEndpoint(
                ipv6Addresses = listOf(linkLocal),
                airPlayPort = airPlayPort,
                publicKey = identity.publicKeyHex,
                sourceVersion = CarPlayAccessory.SOURCE_VERSION,
                // O DiPlay manda o MAC do descritor NCM aqui; sem ele o iPhone recebe
                // um StartSession que não diz por qual link o receptor está (11/10).
                deviceIdentifier = ncm.hostMac?.let(CarPlayAccessory::macString),
            )
            val client = Iap2WiredControlClient(
                session = iap2,
                mfi = Iap2MfiAuthenticationClient(VmfiInstaller.provider(appContext).identity()),
            )
            val result = try {
                client.run(
                    identification = CarPlayAccessory.identification(store.accessorySerial(), hidMediaRemote = true),
                    endpoint = endpoint,
                    availableCurrentMilliAmps = AVAILABLE_CURRENT_MA,
                    timeoutMillis = Iap2WiredControlClient.NO_TIMEOUT_MILLIS,
                    onProgress = onDiagnostic,
                    // O `0x4301` espera o caminho de dados do NCM (com teto). A 0.3.9p o
                    // mandava na hora, como no DiPlay, supondo que o iPhone só libera o
                    // NCM depois do StartSession. No C10 em 15/10 (iOS 27.0.1) foram cinco
                    // tentativas iguais: 0x4301 0,7–1,6 s depois do NCM, link sem nenhum
                    // byte recebido e todo envio em NAK, túnel AirPlay caindo 0,2–1 s
                    // depois. Na única em que o link ficou alguns segundos de pé (o
                    // "Confiar"), ele aceitou o envio antes de qualquer 0x4301. Se o
                    // iPhone de fato só liberar depois, o teto devolve o comportamento
                    // antigo com atraso.
                    beforeCarPlayStart = { awaitNcmDataPath(ncm) },
                    onStage = { stage ->
                        when (stage) {
                            Iap2WiredControlStage.IDENTIFIED -> onStage(Stage.IAP2_IDENTIFIED, null)
                            Iap2WiredControlStage.AUTHENTICATED -> onStage(Stage.IAP2_AUTH_ACCEPTED, null)
                            Iap2WiredControlStage.SUBSCRIBED -> Unit
                            Iap2WiredControlStage.CARPLAY_START_SENT -> {
                                onStage(Stage.CARPLAY_START_SENT, "port=$airPlayPort")
                                armAirPlayOpenCheck()
                                // Sob a trava do fechamento: um close() no meio não deixa o Bluetooth preso.
                                synchronized(lifecycle) {
                                    if (!closed && carBluetooth == null) {
                                        carBluetooth = CarPlayCarBluetooth.hold(appContext, "carplay com fio",
                                            phoneMac = null, phoneName = phoneName, log = onDiagnostic)
                                    }
                                }
                            }
                        }
                    },
                )
            } catch (error: Exception) {
                // Fechar o iAP2 por perda de transporte pode fazer o cliente lançar
                // "socket fechado": a causa que importa é a registrada, não essa.
                throw failure.get() ?: error
            }
            onDiagnostic("iap2 control ended terminal=${result.terminal} stage=${result.stage} " +
                "carPlayStarts=${result.carPlayStartSessionsSent}")
            // O controle acabou porque o caminho da mídia caiu: isso é falha, não fim.
            failure.get()?.let { throw it }
        }

        /** O iPhone recebeu o `0x4301` mas não abre o AirPlay: falha (e retenta), não fica parado. */
        private fun armAirPlayOpenCheck() {
            if (airPlayOpened) return
            airPlayOpenCheck?.cancel(false)
            airPlayOpenCheck = runCatching {
                mediaWatchdog.schedule({
                    if (!airPlayOpened) {
                        fail(CarPlayMediaLostException(
                            "o iPhone não abriu o AirPlay em ${AIRPLAY_OPEN_TIMEOUT_MS} ms após o 0x4301",
                        ))
                    }
                }, AIRPLAY_OPEN_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            }.getOrNull()
        }

        override fun close() {
            val bound: Boolean
            synchronized(lifecycle) {
                if (closed) return
                closed = true
                bound = vpnBound
                vpnBound = false
            }
            if (live === this) live = null
            mediaLossCheck?.cancel(false)
            airPlayOpenCheck?.cancel(false)
            mediaWatchdog.shutdownNow()
            synchronized(lifecycle) { carBluetooth.also { carBluetooth = null } }?.let { runCatching { it.close() } }
            // 1. Quem produz e consome mídia: toque, sessão de mídia dona e o sink.
            touch?.close()
            ownership.current?.let { runCatching { it.close() } }
            (sink as? java.io.Closeable)?.let { runCatching { it.close() } }
            // 2. O túnel: o detach fecha listener, ponte IPv6 e o NCM.
            if (bound) {
                // Só a ligação desta sessão: uma mais nova não é dela para desmontar.
                val generation = synchronized(lifecycle) { attachedGeneration }
                runCatching {
                    val service = vpnService.get()
                    if (generation != null) service?.detachIfGeneration(generation) else service?.detach()
                }
                runCatching { appContext.unbindService(connection) }
                vpnService.set(null)
            }
            // 3. A pilha USB, na ordem inversa da montagem. O NCM saiu dela se o
            // serviço o assumiu: fechá-lo de novo seria fecho duplo.
            if (synchronized(lifecycle) { ncmOwnedByService }) opened.remove(ncm)
            closeAll(opened)
        }

        /** Espera o serviço ligar, desistindo se a montagem for cancelada no meio. */
        private fun awaitService(): CarPlayVpnService? {
            vpnService.get()?.let { return it }
            synchronized(lifecycle) {
                if (closed) return null
                if (!vpnBound) {
                    vpnBound = try {
                        appContext.bindService(
                            Intent(appContext, CarPlayVpnService::class.java),
                            connection,
                            Context.BIND_AUTO_CREATE,
                        )
                    } catch (error: Exception) {
                        OalLog.w(TAG, "bindService falhou failureClass=${error.javaClass.simpleName}")
                        false
                    }
                    if (!vpnBound) return null
                }
            }
            var waited = 0L
            try {
                while (waited < BIND_TIMEOUT_MS) {
                    if (isCancelled()) return null
                    if (vpnLatch.await(BIND_POLL_MS, TimeUnit.MILLISECONDS)) return vpnService.get()
                    waited += BIND_POLL_MS
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return null
        }
    }

    private fun closeAll(opened: ArrayDeque<AutoCloseable>) {
        while (opened.isNotEmpty()) {
            val resource = opened.removeLast()
            runCatching { resource.close() }
        }
    }

    private companion object {
        const val TAG = "CarPlayStack"
        const val PAIR_TIMEOUT_MS = 90_000L
        const val BIND_TIMEOUT_MS = 5_000L
        const val BIND_POLL_MS = 100L

        /**
         * Quanto o iPhone tem para reabrir a mídia depois que a sessão dona caiu, antes
         * de a sessão inteira ser dada como perdida. Cobre a reconexão de controle que
         * o iOS faz sozinho; mais que isso é tela preta com estado "ativo".
         */
        const val MEDIA_REOPEN_GRACE_MS = 8_000L

        /**
         * Prazo para o iPhone abrir o AirPlay depois do `0x4301`; vencido, a sessão
         * inteira cai e é refeita do zero (retentável). Nas sessões boas levou 0,5–0,7 s,
         * mas na bancada o primeiro tráfego do iPhone veio a ~15,3 s — 15 s cortava bem
         * ali. 60 s dá folga e ainda evita ficar parado (11:15 de 10/10: 17 min).
         */
        const val AIRPLAY_OPEN_TIMEOUT_MS = 60_000L

        /**
         * Corrente que a central declara oferecer ao iPhone. O upstream anuncia 1500 mA;
         * declarar mais do que a porta entrega faz o telefone descarregar carregando.
         */
        const val AVAILABLE_CURRENT_MA = 1_500

        /** Teto da espera pelo caminho de dados do NCM antes do `0x4301`. */
        const val DATA_PATH_WAIT_MS = 15_000L

        /** Intervalo entre sondas do NCM durante essa espera. */
        const val DATA_PATH_PROBE_MS = 250L

        /** Executor que roda na hora: já estamos na thread de trabalho do coordenador. */
        val INLINE = Executor { it.run() }
    }
}

/** A montagem foi cancelada (stop, cabo fora) entre dois degraus. Não é defeito. */
class CarPlaySessionCancelledException : java.io.IOException("montagem cancelada")

/** O túnel, o listener ou o serviço de VPN caíram com o iAP2 ainda vivo. */
class CarPlayTransportLostException(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)

/** A mídia dona caiu e o iPhone não a reabriu dentro da carência. */
class CarPlayMediaLostException(message: String) : java.io.IOException(message)
