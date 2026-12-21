package com.leaplink.app.cluster.panel

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import com.leaplink.app.diagnostics.cluster.ClusterAutoSdkLink
import com.leaplink.app.diagnostics.cluster.ClusterDisplaySelection
import com.leaplink.app.diagnostics.cluster.ClusterOemPackages
import com.leaplink.app.diagnostics.cluster.ClusterTestLog
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayClusterProbe
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayCodecRecords
import com.leaplink.app.transport.usb.carplay.airplay.VideoCodec
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * "Mapa no painel do motorista": o vídeo da segunda tela do CarPlay (fluxo 111,
 * `maps:/car/instrumentcluster/map`) decodificado numa janela própria no display 2,
 * no quadrado da direita que o painel do C10 mostra.
 *
 * Confirmado no carro (testes 52 e 53, 20/10/2026): o painel só mostra o display 2
 * depois de uma transação 6 `setDashboardMapLoadingVisibility(false)` ao AutoSDK, como
 * a navegação nativa faz; a `true` devolve a prévia original. Aqui: `false` no primeiro
 * quadro exibido e `true` ao parar, só se esta sessão liberou a área. Cada sessão é uma
 * tentativa no registro do diagnóstico ([ClusterTestLog]), com o mesmo log exportável.
 *
 * Se o app morrer com a área liberada, o painel fica com o último quadro; o próximo
 * início ([init]) devolve a prévia.
 */
object PanelMapController {
    private const val PREFS = "panel_map"
    private const val KEY_LOADING_HIDDEN = "loading_hidden"
    private const val QUEUE_CAPACITY = 60
    private const val STATS_EVERY_MS = 10_000L
    private const val KEYFRAME_WAIT_PREVIEW_MS = 6_000L
    private const val FULL_QUEUE_WAIT_MS = 1_000L
    /** Quanto esperar o alimentador sair antes de liberar o decodificador. */
    private const val FEEDER_JOIN_MS = 500L

    private val lock = Any()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var appContext: Context? = null

    // Sessão (uma por fluxo da segunda tela).
    private var attemptId: String? = null
    private var link: ClusterAutoSdkLink? = null
    private var displayId = -1
    private var codec: VideoCodec? = null
    private var csd: ByteArray? = null
    private var surface: Surface? = null
    private var activity: WeakReference<Activity>? = null

    /** De onde vem o vídeo: a segunda tela do CarPlay ou a do Android Auto (canal 3). */
    enum class Source { CARPLAY, ANDROID_AUTO }
    private var source = Source.CARPLAY

    /**
     * Tamanho do vídeo. O CarPlay manda o quadrado de 720; o Android Auto só tem
     * resoluções 16:9: 1280x720 com margens laterais (jni_session.cpp) e o conteúdo no
     * quadrado do meio, que a janela alinha com a área visível ([PanelMapActivity]).
     */
    @Volatile var videoWidth = CarPlayClusterProbe.MAP_SIZE
        private set
    @Volatile var videoHeight = CarPlayClusterProbe.MAP_SIZE
        private set

    // Decodificador.
    private var decoder: MediaCodec? = null
    private var feeder: Thread? = null
    // Deque: o alimentador aposentado devolve à frente o quadro que tirou (ver [feedLoop]).
    private val queue = LinkedBlockingDeque<Pair<ByteArray, Long>>(QUEUE_CAPACITY)
    @Volatile private var waitingKeyFrame = true
    @Volatile private var firstShown = false
    private var received = 0L
    private var rendered = 0L
    private var dropped = 0L
    private var lastStats = 0L

    private fun log(stage: String, detail: String) {
        val id = attemptId ?: return
        ClusterTestLog.event(id, stage, detail)
    }

    /** No início do app: se a área ficou liberada por um processo morto, devolve a prévia. */
    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        ClusterTestLog.init(app)
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_LOADING_HIDDEN, false)) return
        // Com o painel do LeapLink ligado, a tela dele ocupa a área ao abrir o app; devolver a
        // prévia agora competiria com ela (a transação 6 é global).
        if (PanelScreenPreferences.enabled(app)) return
        val id = ClusterTestLog.begin(app)
        ClusterTestLog.event(id, "modo", "mapa do painel: limpeza; o app anterior fechou com a área liberada")
        ClusterAutoSdkLink(app, id, restoreOnConnect = true, onLoadingHidden = { rememberLoadingHidden(it) }).connect()
    }

    internal fun rememberLoadingHidden(hidden: Boolean) {
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putBoolean(KEY_LOADING_HIDDEN, hidden)?.apply()
    }

    // ---- Fluxo da segunda tela (thread do ScreenStream) ----

    /**
     * O fluxo do mapa que o celular está mandando, guardado além da sessão de exibição: o
     * painel do LeapLink desligado e religado com a projeção no ar fecha só a sessão, e o
     * celular segue mandando sem recomeçar o fluxo. Sem isto o mapa não voltava (teste89,
     * 13:35). Some quando o fluxo termina de verdade ([onStreamClosed]).
     */
    private var streamLive = false
    private var liveSource = Source.CARPLAY
    private var liveCodec: VideoCodec? = null
    private var liveCsd: ByteArray? = null
    private var liveWidth = CarPlayClusterProbe.MAP_SIZE
    private var liveHeight = CarPlayClusterProbe.MAP_SIZE

    fun onCodec(newCodec: VideoCodec) = synchronized(lock) {
        codec = newCodec
        streamLive = true
        liveSource = Source.CARPLAY
        liveCodec = newCodec
        liveWidth = CarPlayClusterProbe.MAP_SIZE
        liveHeight = CarPlayClusterProbe.MAP_SIZE
        if (attemptId == null) startSession(Source.CARPLAY, CarPlayClusterProbe.MAP_SIZE, CarPlayClusterProbe.MAP_SIZE)
        log("vídeo", "codec do painel=$newCodec")
    }

    fun onConfig(codecData: ByteArray): Unit = synchronized(lock) {
        if (attemptId == null) startSession(Source.CARPLAY, CarPlayClusterProbe.MAP_SIZE, CarPlayClusterProbe.MAP_SIZE)
        val current = codec ?: VideoCodec.H265
        applyCsdLocked(current, CarPlayCodecRecords.codecSpecificData(current, codecData), codecData.size)
    }

    /** Android Auto: o fluxo da segunda tela começou ([PanelMapAndroidAuto]). */
    fun beginAndroidAuto(newCodec: VideoCodec, width: Int, height: Int): Unit = synchronized(lock) {
        if (attemptId != null && source != Source.ANDROID_AUTO) stop("o Android Auto abriu a segunda tela")
        codec = newCodec
        streamLive = true
        liveSource = Source.ANDROID_AUTO
        liveCodec = newCodec
        liveCsd = null
        liveWidth = width
        liveHeight = height
        if (attemptId == null) startSession(Source.ANDROID_AUTO, width, height)
        log("vídeo", "codec do painel=$newCodec ${width}x$height")
    }

    /** Android Auto: VPS/SPS/PPS em Annex-B, já prontos para o csd-0. */
    fun onAnnexBConfig(parameterSets: ByteArray): Unit = synchronized(lock) {
        if (attemptId == null) return
        applyCsdLocked(codec ?: VideoCodec.H265, parameterSets, parameterSets.size)
    }

    private fun applyCsdLocked(current: VideoCodec, data: ByteArray, recordSize: Int) {
        if (data.isEmpty()) {
            log("vídeo", "config inválido codec=$current bytes=$recordSize")
            return
        }
        val changed = csd?.contentEquals(data) != true
        csd = data
        liveCsd = data
        if (!changed && source == Source.ANDROID_AUTO) return // o AA repete o config a cada quadro-chave
        log("vídeo", "config recebido codec=$current record=$recordSize csd=${data.size}${if (changed) "" else " (igual)"}")
        if (changed) restartDecoderLocked("config novo")
    }

    fun onFrame(annexB: ByteArray, arrivalNanos: Long) {
        val waitForRoom: Boolean
        synchronized(lock) {
            if (attemptId == null) return
            received++
            // O iPhone só manda quadro-chave no começo do vídeo do painel: esvaziar a fila
            // congelaria o mapa até o fim da sessão. Com o decodificador vivo, segura a
            // thread do fluxo até abrir espaço; o AA responde ao pedido de quadro-chave.
            waitForRoom = source == Source.CARPLAY && decoder != null
        }
        val item = annexB to arrivalNanos
        val queued = if (waitForRoom) queue.offer(item, FULL_QUEUE_WAIT_MS, TimeUnit.MILLISECONDS) else queue.offer(item)
        if (!queued) {
            // Fila cheia: descarta tudo e recomeça no próximo quadro-chave.
            queue.clear()
            waitingKeyFrame = true
            synchronized(lock) { dropped += QUEUE_CAPACITY }
        }
    }

    /** O fluxo da segunda tela acabou (fim da sessão CarPlay ou do fluxo). */
    fun onStreamClosed(reason: String) {
        synchronized(lock) {
            streamLive = false
            liveCodec = null
            liveCsd = null
        }
        stop(reason)
    }

    /**
     * O painel do LeapLink voltou com o fluxo do mapa ainda chegando: reabre a sessão com o
     * codec e o config guardados e pede um quadro-chave para a imagem voltar já.
     */
    fun resumeIfStreaming(reason: String): Unit = synchronized(lock) {
        if (attemptId != null || !streamLive) return
        val savedCodec = liveCodec ?: return
        codec = savedCodec
        startSession(liveSource, liveWidth, liveHeight)
        if (attemptId == null) return
        log("vídeo", "fluxo do mapa retomado ($reason) codec=$savedCodec")
        liveCsd?.let { saved ->
            csd = null
            applyCsdLocked(savedCodec, saved, saved.size)
        }
        waitingKeyFrame = true
        main.post { runCatching { keyFrameRequester?.invoke() } }
    }

    // ---- Sessão ----

    /** Esta sessão usa a janela e a ligação do [ClusterHost] (telas do LeapLink no painel). */
    @Volatile private var hostMode = false

    private fun startSession(from: Source, width: Int, height: Int) {
        val app = appContext ?: return
        // Com o painel do LeapLink a janela é dele e a opção vale na hora ([onMapWantedChanged]);
        // sem ele, o mini-mapa desligado não abre janela nenhuma.
        if (!ClusterHost.active && !PanelMapPreferences.show(app)) {
            com.leaplink.app.diagnostics.DiagnosticLog.i("cluster", "mapa do painel ($from) não mostrado: \"Mostrar mini-mapa no painel\" desligado")
            return
        }
        val id = ClusterTestLog.begin(app)
        attemptId = id
        source = from
        videoWidth = width
        videoHeight = height
        received = 0; rendered = 0; dropped = 0; lastStats = SystemClock.elapsedRealtime()
        queue.clear()
        firstShown = false
        waitingKeyFrame = true
        ClusterTestLog.event(id, "modo", when (from) {
            Source.CARPLAY -> "CarPlay: mapa do painel (segunda tela, fluxo 111) ${width}x$height"
            Source.ANDROID_AUTO -> "Android Auto: mapa do painel (segunda tela DISPLAY_TYPE_CLUSTER, canal 3) ${width}x$height"
        })
        ClusterTestLog.event(id, "pacotes", ClusterOemPackages.snapshot(app))
        val displays = runCatching { ClusterDisplaySelection.enumerate(app) }.getOrDefault(emptyList())
        ClusterTestLog.event(id, "displays", displays.joinToString("\n") { "  " + it.describe() })
        when (val chosen = ClusterDisplaySelection.select(displays, ClusterDisplaySelection.LAUNCHER_DISPLAY_ID)) {
            is ClusterDisplaySelection.Result.Chosen -> {
                displayId = chosen.id
                ClusterTestLog.summary(id) { it.copy(displayId = chosen.id, displayReason = "display do mapa do painel") }
            }
            else -> {
                displayId = -1
                ClusterTestLog.event(id, "falha", "display ${ClusterDisplaySelection.LAUNCHER_DISPLAY_ID} indisponível; o mapa não será mostrado")
                ClusterTestLog.summary(id) { it.copy(failure = "display do painel indisponível") }
                return
            }
        }
        // Com o painel do LeapLink aberto, a janela e a área já são dele: o mapa só entra
        // por baixo das telas, sem abrir outra janela nem devolver a prévia ao parar.
        val hostLink = ClusterHost.link.takeIf { ClusterHost.active }
        hostMode = hostLink != null
        val autoSdk = hostLink ?: ClusterAutoSdkLink(app, id, restoreLoading = true, onLoadingHidden = { rememberLoadingHidden(it) })
        link = autoSdk
        if (!hostMode) {
            ClusterTestLog.summary(id) { it.copy(autoSdk = "aguardando") }
            autoSdk.connect()
        } else {
            ClusterTestLog.event(id, "modo", "usando a janela do painel do LeapLink")
            ClusterHost.setMapGeometry(width, height)
            ClusterHost.setMapSource(from)
        }
        // Etapa 4: as manobras no cartão nativo, pela mesma ligação; com o painel do
        // LeapLink, só enquanto o mapa aparece (por cima das informações, atrapalhariam).
        maneuversOn = false
        if (!hostMode || ClusterHost.mapWanted(from)) startManeuversLocked(autoSdk)
        if (!hostMode) launchActivity(app, id)
    }

    private var maneuversOn = false

    private fun startManeuversLocked(autoSdk: ClusterAutoSdkLink) {
        when (source) {
            Source.CARPLAY -> PanelManeuvers.start(autoSdk)
            Source.ANDROID_AUTO -> PanelManeuvers.startAndroidAuto(autoSdk)
        }
        maneuversOn = true
    }

    /** A opção do mapa do protocolo mudou com o painel do LeapLink aberto: vale na hora. */
    fun onMapWantedChanged(): Unit = synchronized(lock) {
        if (!hostMode || attemptId == null) return
        val autoSdk = link ?: return
        val wanted = ClusterHost.mapWanted(source)
        log("opção", if (wanted) "mapa do painel mostrado" else "mapa do painel escondido; informações da conexão por cima")
        if (wanted && !maneuversOn) startManeuversLocked(autoSdk)
        if (!wanted && maneuversOn) {
            PanelManeuvers.stop()
            maneuversOn = false
        }
    }

    private fun launchActivity(app: Context, id: String) {
        val intent = Intent(app, PanelMapActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(PanelMapActivity.EXTRA_ATTEMPT, id)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val allowed = runCatching {
                app.getSystemService(ActivityManager::class.java).isActivityStartAllowedOnDisplay(app, displayId, intent)
            }.getOrElse { ClusterTestLog.error(id, "autorização", it); false }
            ClusterTestLog.event(id, "autorização", "isActivityStartAllowedOnDisplay(display=$displayId)=$allowed")
            if (!allowed) return
        }
        try {
            app.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle())
            ClusterTestLog.event(id, "lançamento", "janela do mapa solicitada no display $displayId")
            ClusterTestLog.summary(id) { it.copy(launchAccepted = true) }
        } catch (t: Throwable) {
            ClusterTestLog.error(id, "lançamento", t)
            ClusterTestLog.summary(id) { it.copy(launchAccepted = false, failure = "janela do mapa não abriu") }
        }
    }

    fun stop(reason: String): Unit = synchronized(lock) {
        val id = attemptId ?: return
        log("encerramento", "mapa do painel parado: $reason; recebidos=$received exibidos=$rendered descartados=$dropped")
        stopDecoderLocked()
        releasePlaceholderLocked()
        queue.clear()
        // Limpa o cartão antes de devolver a prévia (mesma fila da ligação).
        PanelManeuvers.stop()
        maneuversOn = false
        if (hostMode) {
            // A janela e a área continuam do painel do LeapLink: voltam as telas dele.
            ClusterHost.setMapVisible(false)
            ClusterHost.setMapSource(null)
        } else {
            activity?.get()?.let { owner -> main.post { runCatching { owner.finishAndRemoveTask() } } }
            link?.release(reason)
        }
        activity = null
        link = null
        hostMode = false
        attemptId = null
        codec = null
        csd = null
        ClusterTestLog.summary(id) { it.copy(closed = true) }
    }

    // ---- Janela (thread principal) ----

    fun onActivityCreated(owner: Activity, id: String?, actualDisplay: Int?): Unit = synchronized(lock) {
        if (id == null || id != attemptId || hostMode) {
            owner.finishAndRemoveTask()
            return
        }
        activity = WeakReference(owner)
        log("activity.onCreate", "displayEfetivo=$actualDisplay esperado=$displayId")
        ClusterTestLog.summary(id) { it.copy(openedDisplayId = actualDisplay) }
    }

    fun onSurfaceReady(newSurface: Surface, width: Int, height: Int): Unit = synchronized(lock) {
        // surfaceChanged repete com a mesma superfície: reiniciar perderia o quadro-chave.
        if (newSurface === surface && decoder != null) return
        val live = decoder
        if (live != null && surface == null) {
            // O decodificador ficou vivo na superfície reserva: troca e segue sem quadro-chave.
            val swapped = runCatching { live.setOutputSurface(newSurface) }
            if (swapped.isSuccess) {
                surface = newSurface
                showing = true
                log("superfície", "pronta ${width}x$height; decodificador mantido (troca de superfície, sem esperar quadro-chave)")
                return
            }
            log("superfície", "troca recusada (${swapped.exceptionOrNull()?.javaClass?.simpleName}); reiniciando o decodificador")
        }
        surface = newSurface
        log("superfície", "pronta ${width}x$height")
        restartDecoderLocked("superfície pronta")
    }

    /**
     * A superfície vai sumir (janela recriada, painel trocando de modo). O iPhone não
     * manda quadro-chave do vídeo do painel quando pedimos (teste55: 1 min de
     * forceKeyFrame sem resposta, tela preta ao engatar P), então o decodificador não
     * pode recomeçar: fica vivo numa superfície reserva, sem desenhar, até a próxima.
     */
    fun onSurfaceGone(): Unit = synchronized(lock) {
        surface = null
        showing = false
        val live = decoder ?: run {
            log("superfície", "destruída")
            return
        }
        val parked = runCatching { live.setOutputSurface(placeholderSurface()) }
        if (parked.isSuccess) {
            log("superfície", "destruída; decodificador mantido numa superfície reserva")
        } else {
            log("superfície", "destruída; troca recusada (${parked.exceptionOrNull()?.javaClass?.simpleName}), decodificador parado")
            stopDecoderLocked()
        }
    }

    private var placeholderTexture: android.graphics.SurfaceTexture? = null
    private var placeholder: Surface? = null
    @Volatile private var showing = false

    private fun placeholderSurface(): Surface = placeholder ?: run {
        val texture = android.graphics.SurfaceTexture(false).apply {
            setDefaultBufferSize(videoWidth, videoHeight)
        }
        placeholderTexture = texture
        Surface(texture).also { placeholder = it }
    }

    private fun releasePlaceholderLocked() {
        placeholder?.release()
        placeholder = null
        placeholderTexture?.release()
        placeholderTexture = null
    }

    /** Para o registro: a janela do mapa não deveria virar a atividade em foco. */
    fun onWindowFocusInfo(detail: String) = synchronized(lock) { log("janela", detail) }

    fun onActivityDestroyed(owner: Activity) = synchronized(lock) {
        if (activity?.get() === owner) {
            activity = null
            log("activity.onDestroy", "janela do mapa fechada")
        }
    }

    // ---- Decodificador ----

    private fun restartDecoderLocked(reason: String) {
        stopDecoderLocked()
        val out = surface ?: return
        val config = csd ?: return
        // Com o hardware travado, um segundo decodificador só piora: o painel fica com as
        // telas do LeapLink e o vídeo principal tenta o de software.
        if (com.leaplink.app.video.VideoCodecHealth.wedged.value) {
            log("decodificador", "não iniciado ($reason): decodificador de hardware travado; reinicie a central")
            return
        }
        val current = codec ?: VideoCodec.H265
        val mime = if (current == VideoCodec.H265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        var created: MediaCodec? = null
        val startedMs = SystemClock.elapsedRealtime()
        try {
            val format = MediaFormat.createVideoFormat(mime, videoWidth, videoHeight)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(config))
            created = MediaCodec.createDecoderByType(mime)
            created.configure(format, out, null, 0)
            created.start()
            decoder = created
            showing = true
            waitingKeyFrame = true
            waitingSince = SystemClock.elapsedRealtime()
            previewRestored = false
            log("decodificador", "iniciado ($reason) ${created.name} $mime")
            val thread = Thread({ feedLoop(created, current) }, "panel-map-decoder")
            feeder = thread
            thread.start()
        } catch (t: Throwable) {
            attemptId?.let { ClusterTestLog.error(it, "decodificador", t) }
            decoder = null
            val elapsedMs = SystemClock.elapsedRealtime() - startedMs
            if (elapsedMs >= com.leaplink.app.video.VideoCodecHealth.START_STALL_MS) {
                com.leaplink.app.video.VideoCodecHealth.markWedged("mapa do painel: início falhou depois de $elapsedMs ms")
            }
            // Liberado já: deixado para o coletor, o finalize de um decodificador travado
            // derruba o app (teste99, 08:33).
            created?.let { retire(it, null) }
        }
    }

    private fun stopDecoderLocked() {
        val current = decoder ?: return
        decoder = null
        val oldFeeder = feeder
        feeder = null
        retire(current, oldFeeder)
    }

    /**
     * Aposenta um decodificador fora do [lock]: espera o alimentador dele sair (ele ainda
     * pode estar em `dequeueInputBuffer`/`drain` neste decodificador, e usa o [lock] ao
     * desenhar) e só então libera, com prazo e sem `stop()` ([com.leaplink.app.video.VideoCodecHealth]).
     * Antes o `stop()` vinha de outra thread com o alimentador ainda dentro do decodificador,
     * e no teste99 (24/10/2026, 08:29:47) o Android abortou o app nessa parada.
     */
    private fun retire(old: MediaCodec, oldFeeder: Thread?) {
        oldFeeder?.interrupt()
        retirer.execute {
            oldFeeder?.let { runCatching { it.join(FEEDER_JOIN_MS) } }
            com.leaplink.app.video.VideoCodecHealth.release(old, "mapa do painel")
        }
    }

    private val retirer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "panel-map-retire").apply { isDaemon = true }
    }

    private fun feedLoop(target: MediaCodec, videoCodec: VideoCodec) {
        val info = MediaCodec.BufferInfo()
        var pending: Pair<ByteArray, Long>? = null
        try {
            while (!Thread.currentThread().isInterrupted && decoder === target) {
                val item = queue.poll(100, TimeUnit.MILLISECONDS)
                if (item == null) {
                    drain(target, info)
                    continue
                }
                // Aposentado depois de tirar o quadro: devolve para o alimentador novo, que
                // lê a mesma fila (o quadro pode ser o quadro-chave logo após o config).
                if (decoder !== target) {
                    queue.offerFirst(item)
                    return
                }
                val (frame, arrival) = item
                if (waitingKeyFrame) {
                    if (!CarPlayCodecRecords.isRandomAccess(videoCodec, frame)) {
                        maybeRequestKeyFrame()
                        continue
                    }
                    waitingKeyFrame = false
                }
                // Nunca descartar por falta de espaço: o iPhone só manda quadro-chave no
                // começo do vídeo do painel, e um quadro perdido congelava o mapa para
                // sempre (teste54: "descartados=1" em todas as sessões que travaram).
                // Esvazia a saída e espera o espaço, enquanto o decodificador for este.
                pending = item
                var index = target.dequeueInputBuffer(10_000)
                while (index < 0) {
                    if (Thread.currentThread().isInterrupted || decoder !== target) {
                        queue.offerFirst(item)
                        return
                    }
                    drain(target, info)
                    index = target.dequeueInputBuffer(10_000)
                }
                target.getInputBuffer(index)?.apply { clear(); put(frame) }
                target.queueInputBuffer(index, 0, frame.size, arrival / 1000, 0)
                pending = null
                drain(target, info)
            }
        } catch (_: InterruptedException) {
            pending?.let { if (decoder !== target) queue.offerFirst(it) }
        } catch (t: Throwable) {
            if (decoder === target) {
                attemptId?.let { ClusterTestLog.error(it, "decodificador", t) }
            } else {
                // Codec liberado no meio do quadro: ele volta para o decodificador novo.
                pending?.let { queue.offerFirst(it) }
            }
        }
    }

    /**
     * Pede um quadro-chave: no CarPlay o `forceKeyFrame` da sessão (não diz a tela, então
     * pode valer só para a principal); no Android Auto o foco PROJECTED de novo no canal
     * da segunda tela. No máximo a cada 2 s enquanto espera.
     */
    @Volatile var keyFrameRequester: (() -> Boolean)? = null

    /** Solta o pedido de quadro-chave só se ainda for deste dono (a sessão que acabou). */
    fun releaseKeyFrameRequester(owner: () -> Boolean) {
        if (keyFrameRequester === owner) keyFrameRequester = null
    }
    private var lastKeyFrameRequest = 0L

    @Volatile private var waitingSince = 0L
    @Volatile private var previewRestored = false

    private fun maybeRequestKeyFrame() {
        val now = SystemClock.elapsedRealtime()
        // Sem quadro-chave por muito tempo e com a área liberada, o painel ficaria preto:
        // volta à prévia; o primeiro quadro que vier libera de novo.
        if (firstShown && !previewRestored && now - waitingSince >= KEYFRAME_WAIT_PREVIEW_MS) {
            previewRestored = true
            firstShown = false
            // Com o painel do LeapLink, voltam as telas dele; sem, volta a prévia original.
            if (hostMode) ClusterHost.setMapVisible(false)
            else link?.showPreviewAgain("${KEYFRAME_WAIT_PREVIEW_MS / 1000} s sem quadro-chave do vídeo do painel")
        }
        if (now - lastKeyFrameRequest < 2_000) return
        lastKeyFrameRequest = now
        val sent = runCatching { keyFrameRequester?.invoke() }.getOrNull()
        log("vídeo", "aguardando quadro-chave; forceKeyFrame enviado=$sent")
    }

    private fun drain(target: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val index = target.dequeueOutputBuffer(info, 0)
            if (index < 0) break
            // Na superfície reserva só decodifica, sem desenhar.
            val render = showing
            target.releaseOutputBuffer(index, render)
            if (render) onRendered()
        }
    }

    private fun onRendered() {
        val first: Boolean
        synchronized(lock) {
            rendered++
            first = !firstShown
            firstShown = true
            val now = SystemClock.elapsedRealtime()
            if (now - lastStats >= STATS_EVERY_MS) {
                log("vídeo", "recebidos=$received exibidos=$rendered descartados=$dropped")
                lastStats = now
            }
        }
        if (first) {
            log("desenho", "primeiro quadro do mapa exibido na superfície do display $displayId " +
                "(evidência de desenho no Android, não de imagem no painel)")
            attemptId?.let { id -> ClusterTestLog.summary(id) { it.copy(drawn = true, lastConfirmedStage = "mapa exibido no Android") } }
            link?.onFrameDrawn()
            if (hostMode) ClusterHost.setMapVisible(true)
        }
    }
}
