package com.leaplink.app.session

import android.content.res.Configuration
import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.audio.AudioPlayer
import com.leaplink.app.audio.AudioPlayerImpl
import com.leaplink.app.audio.AudioStats
import com.leaplink.app.audio.CallState
import com.leaplink.app.audio.MicCaptureManager
import com.leaplink.app.cluster.ClusterNavigationState
import com.leaplink.app.data.AppPreferences
import com.leaplink.app.data.EvLearnedRateEstimator
import com.leaplink.app.data.EvLearningActivationPolicy
import com.leaplink.app.data.EvProfilesRepository
import com.leaplink.app.diagnostics.DiagnosticLevel
import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.diagnostics.RemoteDiagnostics
import com.leaplink.app.diagnostics.RemoteDiagnosticsImpl
import com.leaplink.app.input.IgnitionMonitor
import com.leaplink.app.input.ImuForwarder
import com.leaplink.app.input.VehicleDataForwarder
import com.leaplink.app.input.ProcessVehicleDataRuntime
import com.leaplink.app.media.GmMediaControlPolicy
import com.leaplink.app.media.OalMediaBrowserService
import com.leaplink.app.media.OalMediaSessionManager
import com.leaplink.app.navigation.ManeuverState
import com.leaplink.app.navigation.NavigationDisplay
import com.leaplink.app.navigation.NavigationDisplayImpl
import com.leaplink.app.navigation.VehicleEnergyForecast
import com.leaplink.app.navigation.VehicleEnergyForecastPolicy
import com.leaplink.app.transport.AudioPurpose
import com.leaplink.app.transport.ConnectionState
import com.leaplink.app.transport.ControlMessage
import com.leaplink.app.transport.aasdk.AasdkSession
import com.leaplink.app.transport.aasdk.AasdkSdrConfig
import com.leaplink.app.transport.bluetooth.AaWirelessBtControl
import com.leaplink.app.transport.usb.UsbConnectionManager
import com.leaplink.app.video.DecoderState
import com.leaplink.app.video.AutoDpiPolicy
import com.leaplink.app.video.AutoVideoTouchPolicy
import com.leaplink.app.video.MediaCodecDecoder
import com.leaplink.app.video.SeedIdrThresholds
import com.leaplink.app.video.VideoDecoder
import com.leaplink.app.video.VideoStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch

/**
 * Session orchestrator -- connects component islands, manages lifecycle.
 * aasdk JNI mode -- native aasdk C++ handles AA protocol over TCP transport.
 */
class SessionManager(
    externalScope: CoroutineScope,
    private val context: Context? = null,
    private val audioManager: AudioManager? = null
) {

    companion object {
        private const val TAG = "SessionManager"

        /**
         * Negociar o vídeo do Android Auto para o painel inteiro e esconder a
         * parte coberta pelas barras com content_insets ao vivo. Se o celular
         * não honrar o UpdateUiConfigRequest, voltar para false devolve a conta
         * antiga (margem para o quadro do momento em que a sessão abriu).
         */
        internal const val AA_NEGOTIATE_FULL_PANEL = true

        /** Quanto o quadro medido fica parado antes de valer para a negociação do vídeo. */

        /**
         * How long to let a ByeBye flush before tearing the session down anyway.
         *
         * A single encrypted control frame on an already-open socket needs only
         * milliseconds, so this is generous. It must stay short: on ignition-off
         * the head unit may be seconds away from losing power, and a graceful
         * goodbye is never worth delaying shutdown for.
         */
        private const val BYEBYE_TIMEOUT_MS = 400

        /** Quanto o encerramento global espera o CarPlay desmontar antes de soltar a mídia. */
        private const val CARPLAY_STOP_TIMEOUT_MS = 5_000L

        /** Teto para soltar a mídia aposentada quando o CarPlay demora a parar. */
        private const val RETIRED_RELEASE_TIMEOUT_MS = 30_000L
        private const val MASTER_MUTE_CHANGED_ACTION = "android.media.MASTER_MUTE_CHANGED_ACTION"
        private const val STREAM_MUTE_CHANGED_ACTION = "android.media.STREAM_MUTE_CHANGED_ACTION"
        private const val EXTRA_MASTER_VOLUME_MUTED = "android.media.EXTRA_MASTER_VOLUME_MUTED"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"

        // aasdk SensorType ordinals (app/src/main/proto/oal/sensors.proto).
        // Used to answer the phone's SensorStartRequest with current state.
        private const val SENSOR_TYPE_SPEED = 3
        private const val SENSOR_TYPE_PARKING_BRAKE = 7
        private const val SENSOR_TYPE_GEAR = 8
        private const val SENSOR_TYPE_NIGHT_MODE = 10
        private const val SENSOR_TYPE_DRIVING_STATUS = 13
        private const val SENSOR_TYPE_VEHICLE_ENERGY_MODEL = 23

        // Activity-sourced UI-mode snapshot that can be published before
        // SessionManager exists (ViewModel lazy creation path).
        @Volatile
        private var bootUiNightModeSnapshot: Boolean? = null

        @Volatile
        private var instance: SessionManager? = null

        @Volatile
        private var processEvLearnedEstimator: EvLearnedRateEstimator? = null

        fun installEvLearnedEstimator(estimator: EvLearnedRateEstimator) {
            processEvLearnedEstimator = estimator
            instance?.evLearnedEstimator = estimator
        }

        fun getInstance(scope: CoroutineScope, context: Context, audioManager: AudioManager): SessionManager {
            return instance ?: synchronized(this) {
                instance ?: SessionManager(scope, context, audioManager).also { instance = it }
            }
        }

        fun instanceOrNull(): SessionManager? = instance

        fun noteUiNightMode(night: Boolean) {
            bootUiNightModeSnapshot = night
            instance?.lastKnownUiNightMode = night
        }
    }

    /**
     * Session work runs OFF the main thread.
     *
     * This scope drives the aasdk session, and much of that work enters JNI —
     * nativeStopSession, nativeShutdownGracefully, nativeRequestKeyframe — which
     * blocks until the native side releases its lock. On Dispatchers.Main that
     * parks the UI thread and Android kills the app. The archive holds 18 ANRs
     * back to 2026-06-26, and their last main-thread lines name this scope's
     * work: "JniTransport stopping" (5), "Reconnecting AA session" (3),
     * "Video stall — forcing reconnect" (4).
     *
     * Nothing here needs the main thread. The state it publishes is
     * MutableStateFlow, which is thread-safe; WindowManager metrics are readable
     * from any thread. Compose collects the flows on its own dispatcher regardless.
     */
    private val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    // aasdk JNI session -- native C++ handles AA protocol
    private var aasdkSession: AasdkSession? = null
    private var retiringAasdkSession: AasdkSession? = null
    private val wirelessAdmissionLock = Any()
    private var wirelessSessionAdmission:
        com.leaplink.app.transport.bluetooth.WppSessionAdmission.Token? = null
    /** Serializes lifecycle interruption with the final WPP admission decision. */
    private val transportStartInterruptLock = Any()
    private var transportStartInterruptGeneration = 0L

    private fun currentTransportStartGeneration(): Long =
        synchronized(transportStartInterruptLock) { transportStartInterruptGeneration }

    private fun interruptPendingTransportStart(reason: String) {
        synchronized(transportStartInterruptLock) { transportStartInterruptGeneration += 1L }
        aasdkSession?.cancelPendingWppTransportStart(reason)
    }

    private fun installWirelessSessionAdmissionIfCurrent(
        transportMode: String,
        wppInterfaceName: String,
        expectedGeneration: Long,
    ): com.leaplink.app.transport.bluetooth.WppSessionAdmission.Token? =
        synchronized(transportStartInterruptLock) {
            if (transportStartInterruptGeneration != expectedGeneration) null
            else installWirelessSessionAdmission(transportMode, wppInterfaceName)
        }

    private fun installWirelessSessionAdmission(
        transportMode: String,
        wppInterfaceName: String,
    ): com.leaplink.app.transport.bluetooth.WppSessionAdmission.Token =
        synchronized(wirelessAdmissionLock) {
            wirelessSessionAdmission?.let {
                AaWirelessBtControl.clearSessionOwner(it)
            }
            AaWirelessBtControl.installSessionOwner(
                transportMode,
                wppInterfaceName.takeIf { transportMode == AppPreferences.DIRECT_TRANSPORT_WPP },
            ).also { token ->
                wirelessSessionAdmission = token
            }
        }

    private fun clearWirelessSessionAdmission() {
        synchronized(wirelessAdmissionLock) {
            val token = wirelessSessionAdmission ?: return
            wirelessSessionAdmission = null
            com.leaplink.app.transport.bluetooth.AaWirelessBtControl.clearSessionOwner(token)
        }
    }

    /** Rate-limit for the "no session, dropping input" warning. */
    @Volatile
    private var lastNoSessionWarnAt = 0L

    private val NO_SESSION_WARN_INTERVAL_MS = 5_000L

    // Dedicated single-threaded dispatcher for video decode
    private val videoDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "VideoDecodeInput").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    // Dedicated dispatcher for audio
    private val audioDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "AudioFrameInput").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }
    }.asCoroutineDispatcher()

    private val sessionStateLock = Any()

    /** O LeapLink está na tela (MainActivity entre onResume e onPause). */
    @Volatile private var uiForeground = false

    /** Chamado pela MainActivity: a prioridade da música só vale com o app na tela. */
    fun setUiForeground(foreground: Boolean) {
        uiForeground = foreground
    }

    /**
     * Onde a prioridade da música da projeção vale: o som passa pelo app. Fica de fora o
     * CarPlay sem fio com o som pelo Bluetooth e o Android Auto sem fio (ele usa o BT).
     */
    private fun mediaPriorityTransport(): String? {
        val carPlay = _carPlay
        if (carPlay != null && com.leaplink.app.transport.usb.carplay.CarPlayUiState.isProjecting(carPlay.state.value)) {
            return when {
                !carPlay.isWirelessSession -> "carplay-cabo"
                carPlay.usesBluetoothAudio -> null
                else -> "carplay-wifi"
            }
        }
        val aaLive = _sessionState.value == SessionState.CONNECTED || _sessionState.value == SessionState.STREAMING
        return if (aaLive && _transportMode.value == "usb") "aa-cabo" else null
    }

    private val projectionMediaPriority = object : com.leaplink.app.audio.MediaPriority {
        override fun applies(): Boolean = uiForeground && mediaPriorityTransport() != null

        override fun pausePhone(): Boolean = when (mediaPriorityTransport()) {
            "carplay-cabo", "carplay-wifi" -> _carPlay?.pauseMedia("prioridade") == true
            "aa-cabo" -> pauseAndroidAutoMedia()
            else -> false
        }

        override fun describe(): String =
            "transporte=${mediaPriorityTransport() ?: "fora"} naTela=$uiForeground"
    }

    /** Pausa (não alterna) a música do telefone no Android Auto. */
    private fun pauseAndroidAutoMedia(): Boolean {
        val target = synchronized(sessionStateLock) {
            aasdkSession?.let { it to it.currentNativeSessionGeneration() }
        } ?: return false
        if (target.second == 0L) return false
        scope.launch {
            val queued = runCatching {
                target.first.sendKeyPress(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, target.second)
            }.getOrDefault(false)
            OalLog.i(TAG, "Prioridade: pausa da música do Android Auto queued=$queued")
        }
        return true
    }

    private fun newAudioPlayer(manager: AudioManager): AudioPlayerImpl =
        AudioPlayerImpl(manager).also { it.setMediaPriority(projectionMediaPriority) }

    @Volatile private var lastAudioFailureLogAt = 0L

    /** Falha de áudio que não pode derrubar o app; registrada no máximo a cada 2 s. */
    private fun logAudioFailure(where: String, error: RuntimeException) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAudioFailureLogAt < 2_000) return
        lastAudioFailureLogAt = now
        OalLog.w(TAG, "Audio failure contained at $where: ${error.javaClass.simpleName}: ${error.message?.take(160)}")
    }

    private fun adoptSessionOwnership(session: AasdkSession) {
        synchronized(sessionStateLock) { aasdkSession = session }
    }

    /** Caller must hold [sessionStateLock]. */
    private fun revokeSessionOwnershipLocked(): AasdkSession? {
        val current = aasdkSession
        aasdkSession = null
        if (current != null) retiringAasdkSession = current
        return current
    }

    private fun completeSessionRetirement(session: AasdkSession?) {
        synchronized(sessionStateLock) {
            if (retiringAasdkSession === session) retiringAasdkSession = null
        }
    }

    private fun stopRetiringSession(session: AasdkSession?) {
        try {
            session?.stop()
        } finally {
            completeSessionRetirement(session)
        }
    }

    private val _sessionState = MutableStateFlow(SessionState.IDLE)
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    private val _statusMessage = MutableStateFlow("Ready")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    /**
     * Mirror of [AasdkSession.reconnectAttempt] hoisted to SessionManager so
     * observers (UI controller, status banner) don't have to track which
     * AasdkSession instance is current. Updated by the per-session collector
     * in [startSession] and reset to 0 whenever a new session is wired up.
     * 0 = no failures yet (or a session is healthy); N > 0 = currently in
     * the Nth consecutive reconnect attempt.
     */
    private val _reconnectAttempt = MutableStateFlow(0)
    val reconnectAttempt: StateFlow<Int> = _reconnectAttempt.asStateFlow()

    // Video decoder
    /**
     * Invoked right after a new video decoder is created.
     *
     * Lets the UI attach a surface that already exists. Attaching only on a
     * session-state change misses the case where the surface was recreated
     * before the session started, which leaves a healthy stream decoding to
     * nothing.
     */
    @Volatile
    var onDecoderCreated: (() -> Unit)? = null

    /**
     * The surface the UI last published, kept across decoder recreations.
     *
     * The decoder lives in this singleton; the surface belongs to an
     * activity-scoped ViewModel. Their lifecycles are independent, so a callback
     * from one into the other loses the surface whenever the ordering flips.
     */
    @Volatile
    private var lastKnownSurface: Triple<android.view.Surface, Int, Int>? = null

    /** Ownership token for callbacks emitted by replaceable decoder instances. */
    private val videoDecoderGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Decoder settings from the last full session setup, for rebuilding one.
     *
     * Seeded from AppPreferences' own defaults, not MediaCodecDecoder's
     * constructor defaults — those disagree on scaling mode (the decoder
     * defaults to letterbox, the app to crop), and the app's value is the one
     * the user is actually running.
     */
    @Volatile
    private var lastCodecPreference: String = AppPreferences.DEFAULT_VIDEO_CODEC

    @Volatile
    private var lastScalingMode: String = AppPreferences.DEFAULT_VIDEO_SCALING_MODE

    @Volatile
    private var lastSeedIdrThresholds = SeedIdrThresholds()

    @Volatile
    private var lastVolumeOffsetMedia: Int = 0

    @Volatile
    private var lastVolumeOffsetNavigation: Int = 0

    @Volatile
    private var lastVolumeOffsetAssistant: Int = 0

    /**
     * Reject dead/stale Surface objects before they become the singleton's cached
     * output target. A stale target must not provoke a destructive session restart.
     */
    fun publishSurface(surface: android.view.Surface?, width: Int, height: Int) {
        val validSurface = surface?.takeIf { it.isValid && width > 0 && height > 0 }
        lastKnownSurface = validSurface?.let { Triple(it, width, height) }
        if (surface != null && validSurface == null) {
            OalLog.w(TAG, "Ignoring invalid video surface ${width}x${height}")
            return
        }
        if (validSurface != null) {
            com.leaplink.app.wake.PreWakeMonitor.reportSurfaceReady(width, height)
        }
        // attach() configures or swaps the MediaCodec output surface, which
        // blocks on the codec — and this is called from SurfaceView callbacks on
        // the main thread. One archived ANR's last main-thread line is exactly
        // "Surface attached", immediately after a forced reconnect began tearing
        // the session down on another thread.
        if (validSurface != null) {
            scope.launch { _videoDecoder?.attach(validSurface, width, height) }
        }
    }

    /**
     * Guarantee a video decoder exists before a native session starts.
     *
     * stop() releases the decoder and nulls it (ignition off does exactly that),
     * but the Bluetooth-handshake dial reaches the transport directly through
     * AasdkSession.startTcp() and never re-runs the full session setup where the
     * decoder is built. The result was a native session with no decoder at all:
     *
     *     15:36:44  Starting native aasdk session
     *     15:36:44  Cannot attach surface: pendingSurface=true decoder=false
     *
     * Every frame arrived and was discarded — a black screen behind a healthy
     * stream. Save & Reconnect appeared to "fix" it only because that path does
     * go through the full setup and therefore built a decoder.
     */
    /**
     * Guarantee an audio player exists before a session starts.
     *
     * stop() releases and nulls it, and the recovery path never re-runs the full
     * setup that creates one — the same asymmetry that left the video decoder
     * null. Frames would then arrive and be dropped by `_audioPlayer?.` with no
     * trace, and audioStats (which reads from the player) would show nothing,
     * making it look as though no audio was ever sent.
     */
    private fun ensureAudioPlayer() {
        if (_audioPlayer != null) return
        OalLog.i(TAG, "No audio player for this session — creating one")
        _audioPlayer = audioManager?.let { newAudioPlayer(it) }
        _audioPlayer?.initialize()
        (_audioPlayer as? AudioPlayerImpl)?.coordinator?.let { coord ->
            coord.volumeOffsetMedia = lastVolumeOffsetMedia
            coord.volumeOffsetNavigation = lastVolumeOffsetNavigation
            coord.volumeOffsetAssistant = lastVolumeOffsetAssistant
        }
    }

    /** Collectors bound to one AasdkSession, cancelled when it is replaced. */
    private var sessionCollectors: kotlinx.coroutines.Job? = null
    private var forecastExpiryJob: kotlinx.coroutines.Job? = null

    /**
     * Subscribe to everything a session produces: frames, control messages,
     * codec negotiation, reconnect counters.
     *
     * These used to be launched inline in the full session setup, which meant
     * they bound to whichever AasdkSession existed at that moment. A transport
     * restart creates a new native session without re-running that setup, so the
     * collectors stayed attached to the old one and the new session's output went
     * nowhere. Audio was the visible symptom — channels negotiated, codec agreed,
     * "Audio start" received, and not one frame reaching the player — but it is
     * the same fault that produced a black screen (no decoder), a blank screen
     * (no surface), and dead touch (no session reference) in earlier releases.
     *
     * Four instances of one pattern. Rebinding in a single place means the next
     * thing added to a session cannot silently miss a restart.
     */
    private fun bindSessionCollectors(session: AasdkSession) {
        sessionCollectors?.cancel()
        sessionCollectors = scope.launch {
            // Mirror per-session reconnect-attempt counter so observers (UI
            // banner, 3-failure picker escalation) don't have to track
            // AasdkSession identity.
            launch {
                session.reconnectAttempt.collect { attempt ->
                    _reconnectAttempt.value = attempt
                    // Also refresh the status message so the banner updates when
                    // the attempt counter advances without an accompanying state
                    // change.
                    if (attempt > 0 && _sessionState.value != SessionState.STREAMING) {
                        _statusMessage.value = "Reconnecting (attempt $attempt)…"
                    }
                }
            }
            launch {
                session.controlMessages.collect { message ->
                    lastActiveTimestamp = SystemClock.elapsedRealtime()
                    handleControlMessage(session, message)
                }
            }
            launch {
                session.vehicleEnergyForecast.collect { forecast ->
                    forecastExpiryJob?.cancel()
                    _vehicleEnergyForecast.value = forecast
                    ClusterNavigationState.vehicleEnergyForecast.value = forecast
                    forecastExpiryJob = if (forecast != null) {
                        scope.launch {
                            delay(VehicleEnergyForecastPolicy.MAX_AGE_MS)
                            if (_vehicleEnergyForecast.value === forecast) {
                                DiagnosticLog.i("vem", "Maps forecast expired after 120s")
                                _vehicleEnergyForecast.value = null
                                ClusterNavigationState.vehicleEnergyForecast.value = null
                            }
                        }
                    } else null
                }
            }
            launch(videoDispatcher) {
                session.videoFrames.collect { frame ->
                    lastVideoFrameArrivedMs = SystemClock.elapsedRealtime()
                    lastRealVideoFrameMs = lastVideoFrameArrivedMs
                    videoFramesThisSession++
                    // Prova de que este aparelho projeta: so agora ele entra na
                    // lista de memorizados (ver UsbConnectionManager).
                    com.leaplink.app.transport.usb.UsbConnectionManager.onVideoDelivered()
                    _videoDecoder?.onFrame(frame)
                }
            }
            launch {
                session.negotiatedCodecType.collect { codecType ->
                    if (codecType > 0) {
                        (_videoDecoder as? com.leaplink.app.video.MediaCodecDecoder)
                            ?.setNegotiatedCodec(codecType)
                    }
                }
            }
            launch(audioDispatcher) {
                session.audioFrames.collect { frame ->
                    // O audioserver da LeapOS pode morrer e reiniciar no meio da
                    // sessão (C10, 15/10/2026: nove vezes em sete minutos). Criar ou
                    // escrever num AudioTrack nessa hora lança exceção; antes ela
                    // escapava desta thread e fechava o app. Agora o quadro se perde
                    // e o próximo tenta de novo, com o servidor já de volta.
                    try {
                        _audioPlayer?.onAudioFrame(frame)
                    } catch (error: RuntimeException) {
                        logAudioFailure("frame purpose=${frame.purpose}", error)
                    }
                }
            }
        }
    }

    private fun createVideoDecoder(
        codecPreference: String,
        scalingMode: String,
        seedIdrThresholds: SeedIdrThresholds,
    ): MediaCodecDecoder {
        val decoderGeneration = videoDecoderGeneration.incrementAndGet()
        return MediaCodecDecoder(
            codecPreference = codecPreference,
            scalingMode = scalingMode,
            seedIdrThresholds = seedIdrThresholds,
            onSessionRestartNeeded = { reason ->
                val targetSession = aasdkSession
                OalLog.w(TAG, "Decoder cannot recover the output surface in-place — $reason")
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    if (decoderGeneration != videoDecoderGeneration.get()) {
                        OalLog.i(TAG, "Ignoring surface recovery from stale decoder generation $decoderGeneration")
                        return@launch
                    }
                    if (targetSession == null || aasdkSession !== targetSession) {
                        OalLog.i(TAG, "Ignoring surface recovery from a replaced session")
                        return@launch
                    }
                    targetSession.forceReconnect(reason)
                }
            },
            onReferenceChainLost = {
                // A tela do LeapLink voltou (ré, outro app, tela da central) e os
                // quadros da ausência foram descartados. O decoder já esconde o
                // verde; o pulso faz o celular mandar o IDR sem esperar o GOP dele.
                val targetSession = aasdkSession
                val now = SystemClock.elapsedRealtime()
                val sinceLast = now - lastKeyframePulseMs
                when {
                    decoderGeneration != videoDecoderGeneration.get() || targetSession == null -> Unit
                    sinceLast < KEYFRAME_PULSE_MIN_INTERVAL_MS ->
                        DiagnosticLog.i("video", "Keyframe pulse skipped: last one ${sinceLast}ms ago")
                    else -> {
                        lastKeyframePulseMs = now
                        DiagnosticLog.i("video", "Window back with a broken reference chain — keyframe pulse")
                        targetSession.pulseVideoFocusForKeyframe()
                    }
                }
            },
        )
    }

    /**
     * Solta o decodificador do vídeo do Android Auto, mantendo a superfície. Nunca com o
     * CarPlay usando o mesmo decodificador: um fim de sessão do AA atrasado não pode
     * derrubar o vídeo dele.
     */
    private fun endAndroidAutoVideo(reason: String) {
        val decoder = _videoDecoder as? com.leaplink.app.video.MediaCodecDecoder ?: return
        if (decoder.carPlayVideoActive) return
        decoder.endStream(reason)
    }

    /** Último pulso de foco pedindo IDR; ver [createVideoDecoder]. */
    @Volatile private var lastKeyframePulseMs = 0L
    private val KEYFRAME_PULSE_MIN_INTERVAL_MS = 2_000L

    fun ensureVideoDecoder() {
        if (_videoDecoder != null) {
            // Say the decoder is fine AND whether it can draw. A decoder with no
            // surface produced a black screen behind a perfectly healthy stream,
            // and nothing in the log said so.
            val hasSurface = lastKnownSurface != null
            if (!hasSurface) {
                OalLog.w(TAG, "CONNECT SUMMARY: decoder exists but has NO SURFACE — " +
                        "video will decode to nothing (black screen)")
            }
            return
        }
        OalLog.i(TAG, "No video decoder for this session — creating one")
        _videoDecoder = createVideoDecoder(
            lastCodecPreference,
            lastScalingMode,
            seedIdrThresholds = lastSeedIdrThresholds,
        )
        lastKnownSurface?.let { (surface, w, h) ->
            if (surface.isValid) {
                OalLog.i(TAG, "Attaching the last known surface to the new decoder")
                _videoDecoder?.attach(surface, w, h)
            }
        }
        onDecoderCreated?.invoke()
    }

    private var _videoDecoder: VideoDecoder? = null
    val videoDecoder: VideoDecoder? get() = _videoDecoder
    val videoStats: StateFlow<VideoStats>? get() = _videoDecoder?.stats
    val decoderState: StateFlow<DecoderState>? get() = _videoDecoder?.decoderState

    // Touch coordinate space — matches the SDR input channel touchscreen dimensions.
    // NOT the video codec output dimensions (which may differ due to phone auto-negotiation).
    private val _touchWidth = MutableStateFlow(1920)
    private val _touchHeight = MutableStateFlow(1080)
    val touchWidth: StateFlow<Int> = _touchWidth.asStateFlow()
    val touchHeight: StateFlow<Int> = _touchHeight.asStateFlow()

    // Base density calculated from the saved resolution. In auto negotiation,
    // native derives the actual value per advertised tier. Diagnostic-only;
    // 0 until the first session has built its SDR.
    private val _effectiveDpi = MutableStateFlow(0)
    val effectiveDpi: StateFlow<Int> = _effectiveDpi.asStateFlow()

    // Last-known OS-reported safe area (system bars + display cutouts) in
    // pixels. Fed by ProjectionScreen via [setSystemInsets] whenever the
    // composition picks up new WindowInsets. Used as fallback for AA
    // content_insets when the user hasn't manually overridden them in
    // settings — so a vehicle with a curved screen reports its rounded
    // corners to AA out of the box, and the user only has to tweak if
    // they want extra margin beyond what AAOS reports.
    @Volatile private var sysInsetTop: Int = 0
    @Volatile private var sysInsetBottom: Int = 0
    @Volatile private var sysInsetLeft: Int = 0
    @Volatile private var sysInsetRight: Int = 0
    fun setSystemInsets(top: Int, bottom: Int, left: Int, right: Int) {
        sysInsetTop = top.coerceAtLeast(0)
        sysInsetBottom = bottom.coerceAtLeast(0)
        sysInsetLeft = left.coerceAtLeast(0)
        sysInsetRight = right.coerceAtLeast(0)
    }

    // Last-known live render-rect dimensions in pixels — the actual size
    // of the projection Box AFTER displayMode padding. In
    // fullscreen_immersive this is the full panel; in system_ui_visible
    // it's the panel minus AAOS chrome. Fed by ProjectionScreen via
    // [setRenderRect]. Used by auto-DPI to compute density that produces
    // the same physical size as native AAOS apps regardless of mode.
    @Volatile private var renderRectWPx: Int = 0
    @Volatile private var renderRectHPx: Int = 0
    @Volatile private var panelDensityDpi: Int = 0
    @Volatile private var lastDisplayMode: String = AppPreferences.DEFAULT_DISPLAY_MODE
    /** True once the renderer has measured, so auto-DPI can be computed. */
    val hasRenderRect: Boolean get() = renderRectWPx > 0 && renderRectHPx > 0
    /** Last measured render size, or null before the first measurement. */
    internal val renderRect: Pair<Int, Int>? get() = if (hasRenderRect) renderRectWPx to renderRectHPx else null

    // fmuniz PR #12: the first positive measure can still include the system bars.
    private val renderRectStability = RenderRectStability()

    /**
     * Wait for measured geometry to remain stable for [settleMs], including insets.
     *
     * Auto-DPI needs the render rect, which Compose measures. Starting a session
     * before that ships the user's MANUAL dpi to the phone instead, and the whole
     * projected UI comes up at the wrong scale until something forces a rebuild.
     * Manual DPI still needs the final area between the bars. A timeout returns
     * false so the caller can log that it is using geometry which may be unsettled.
     */
    suspend fun awaitRenderRect(timeoutMs: Long = 3_000, settleMs: Long = 300): Boolean {
        val started = SystemClock.elapsedRealtime()
        while (true) {
            val now = SystemClock.elapsedRealtime()
            if (renderRectStability.settled(now, settleMs)) return true
            if (now - started >= timeoutMs.coerceAtLeast(0L)) return false
            kotlinx.coroutines.delay(50)
        }
    }

    fun setRenderRect(widthPx: Int, heightPx: Int, panelDpi: Int, displayMode: String? = null) {
        renderRectStability.update(widthPx, heightPx, panelDpi, displayMode, SystemClock.elapsedRealtime())
        renderRectWPx = widthPx.coerceAtLeast(0)
        renderRectHPx = heightPx.coerceAtLeast(0)
        panelDensityDpi = panelDpi.coerceAtLeast(0)
        if (!displayMode.isNullOrBlank()) lastDisplayMode = displayMode
    }

    // Preferencia de area segura do usuario (curvas do painel), guardada na
    // abertura da sessao para as atualizacoes de content_insets ao vivo.
    @Volatile private var userSafeArea = intArrayOf(0, 0, 0, 0)
    private val uiConfigLock = Any()
    private var sentUiConfig: Triple<AasdkSession, Int, List<Int>>? = null

    /** As últimas margens pedidas pela tela, para reenviar a cada sessão nativa nova. */
    @Volatile private var lastHiddenInsets: Pair<IntArray, String>? = null

    /**
     * A parte do quadro do Android Auto que a tela nao mostra, em pixels do
     * codec, medida pelo [com.leaplink.app.ui.projection.ProjectionScreen].
     *
     * Vira `content_insets` por UpdateUiConfigRequest, com a sessao aberta: o
     * celular tira a UI de baixo das barras da central sem renegociar o video.
     * Teste de campo de 15/10/2026: com a sessao aberta em tela cheia e as
     * barras voltando, o Assistente e o rodape do Android Auto ficavam atras
     * da barra inferior da LeapOS. Em tela cheia a medida vem zerada e so a
     * area segura do usuario vale (a mesma regra da abertura da sessao).
     */
    fun setAaHiddenInsets(top: Int, bottom: Int, left: Int, right: Int, displayMode: String) {
        lastHiddenInsets = intArrayOf(top, bottom, left, right) to displayMode
        val session = aasdkSession ?: return
        val user = if (displayMode != "system_ui_visible") userSafeArea else intArrayOf(0, 0, 0, 0)
        val insets = listOf(
            maxOf(top, user[0], 0), maxOf(bottom, user[1], 0),
            maxOf(left, user[2], 0), maxOf(right, user[3], 0),
        )
        synchronized(uiConfigLock) {
            val sent = sentUiConfig
            val generation = session.nativeGeneration
            if (sent != null && sent.first === session && sent.second == generation && sent.third == insets) return
            sentUiConfig = Triple(session, generation, insets)
        }
        OalLog.i(TAG, "AA visible area: hidden=$top/$bottom/$left/$right mode=$displayMode -> " +
            "content_insets top=${insets[0]} bottom=${insets[1]} left=${insets[2]} right=${insets[3]}")
        session.updateUiConfig(insets[0], insets[1], insets[2], insets[3])
    }

    /**
     * Espera a tela informar o quadro medido em [displayMode].
     *
     * Trocar "Tela cheia" mostra ou esconde as barras, e o quadro novo só
     * chega por [setRenderRect] depois de a tela recompor. Reconectar antes
     * disso negociaria o vídeo com o tamanho do modo anterior. O AutoPlay
     * resolve o mesmo problema com uma espera fixa de 200 ms; aqui espera-se
     * o próprio quadro, com teto para nunca travar a reconexão.
     *
     * By fmuniz.
     */
    suspend fun awaitRenderRectFor(displayMode: String, timeoutMs: Long = 1_000) {
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            while (lastDisplayMode != displayMode || !renderRectStability.settled(SystemClock.elapsedRealtime(), 300)) {
                kotlinx.coroutines.delay(50)
            }
        }
    }

    /**
     * O CarPlay com fio. Usa o mesmo decoder e o mesmo `AudioPlayer` do Android
     * Auto — por isso os dois nunca rodam juntos: ele não entra com o AA em sessão,
     * e o `UsbConnectionManager` não abre o AA com ele rodando. Criado na primeira
     * vez que um iPhone aparece com `FeatureFlags.PROTOCOL_CARPLAY` ligado.
     */
    @Volatile private var _carPlay: com.leaplink.app.transport.usb.carplay.CarPlayController? = null

    val carPlay: com.leaplink.app.transport.usb.carplay.CarPlayController?
        get() = _carPlay ?: synchronized(this) { _carPlay ?: createCarPlay()?.also { _carPlay = it } }

    private fun createCarPlay(): com.leaplink.app.transport.usb.carplay.CarPlayController? {
        val ctx = context ?: return null
        // CarPlay can be used before AA ever calls start(): install the process MediaSession
        // callback and OEM input routes here as well as in the AA initialization path.
        installGmMediaControls()
        return com.leaplink.app.transport.usb.carplay.CarPlayController(
            context = ctx,
            decoder = {
                ensureVideoDecoder()
                _videoDecoder
            },
            audio = {
                ensureAudioPlayer()
                _audioPlayer
            },
            androidAutoActive = { _sessionState.value != SessionState.IDLE },
            renderSize = { Triple(renderRectWPx, renderRectHPx, panelDensityDpi) },
        ).also { controller ->
            lastKnownUiNightMode?.let(controller::setNightMode)
            scope.launch {
                controller.state.collect {
                    val wirelessNegotiating = controller.isWirelessSession &&
                        it == com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Starting
                    val active = it is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Active
                    leapOsCarPlayActive.value = it is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Active
                    leapOsCarPlayProjecting.value = com.leaplink.app.transport.usb.carplay.CarPlayUiState.isProjecting(it)
                    leapOsWheel?.setWirelessTrackKeysOwned(controller.wirelessProjecting && !controller.usesBluetoothAudio)
                    leapOsCarPlayMedia?.setProjection(
                        active || wirelessNegotiating,
                        controller.mediaPath)
                }
            }
            publishCarPlayNowPlaying(controller)
            // A prioridade da música precisa saber quando o usuário dá play no iPhone.
            scope.launch {
                com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying.current.collect { snapshot ->
                    if (snapshot != null) _audioPlayer?.onPhoneMediaPlaying(snapshot.playing)
                }
            }
        }
    }

    /** O painel mostra a música do CarPlay; ver [publishCarPlayNowPlaying]. */
    @Volatile private var carPlayOwnsMediaTile = false
    /** O texto e a capa do CarPlay que o painel mostra; ver [publishCarPlayNowPlaying]. */
    @Volatile private var carPlayPanelKey: List<Any?>? = null
    /** Música no painel na hora e, se mudar logo depois, de novo 600 ms depois; ver [PanelThrottle]. */
    private val carPlayPanelThrottle = com.leaplink.app.media.PanelThrottle(SystemClock::elapsedRealtime)
    private val aaPanelThrottle = com.leaplink.app.media.PanelThrottle(SystemClock::elapsedRealtime)
    private var aaPanelRefresh: kotlinx.coroutines.Job? = null

    /**
     * Leva a música do CarPlay direto ao painel do carro, como o Android Auto e o
     * Carlinkit já faziam: sem isto o painel ficava em "LeapLink · Desconectado"
     * com o CarPlay tocando. Publica só com o CarPlay de pé e volta o painel ao
     * padrão quando ele termina, para não sobrar a última música.
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun publishCarPlayNowPlaying(
        // Recebido, não lido de _carPlay: quem chama está dentro de createCarPlay(),
        // antes de _carPlay ser atribuído — lido de lá, saía na hora e o painel nunca
        // recebia a música do CarPlay (teste no carro de 15/10).
        controller: com.leaplink.app.transport.usb.carplay.CarPlayController,
    ) {
        scope.launch {
            kotlinx.coroutines.flow.combine(
                controller.state,
                com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying.current,
                com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying.artwork,
            ) { state, now, artwork -> Triple(state, now, artwork) }
                // Na troca de música o iPhone manda estados intermediários em menos de
                // 0,6 s: o álbum seguinte com uma capa provisória, depois título e artista,
                // depois a capa certa. O primeiro vai ao painel na hora e o resto entra
                // numa atualização só, 600 ms depois ([PanelThrottle]); play/pausa sai na
                // hora. A capa que ainda não chegou não troca a anterior por nenhuma.
                .debounce { (state, now, artwork) ->
                    val projecting = state is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Active &&
                        com.leaplink.app.transport.usb.carplay.CarPlayUiState.isProjecting(state)
                    val key = now?.let { com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying.panelKey(it, artwork) }
                    if (projecting && key != null && key != carPlayPanelKey) carPlayPanelThrottle.delayFor() else 0L
                }
                .collect { (state, now, artwork) ->
                val active = state is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Active
                val media = _mediaSessionManager ?: context?.let { OalMediaSessionManager.getInstance(it) }
                if (!active) {
                    carPlayPanelKey = null
                    com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying.clear()
                    com.leaplink.app.transport.usb.carplay.CarPlayRouteGuidance.clear() // REVERSIVEL(cartao-navegacao-painel)
                    if (carPlayOwnsMediaTile) {
                        carPlayOwnsMediaTile = false
                        media?.resetToIdle()
                    }
                    return@collect
                }
                // Só com imagem na tela: em CONTROL_ONLY ("aguardando o iPhone abrir o
                // CarPlay") o iPhone já manda a música, e o painel mostrava uma
                // projeção que não existia (carro, 15/10).
                if (!com.leaplink.app.transport.usb.carplay.CarPlayUiState.isProjecting(state)) return@collect
                if (now == null || media == null) return@collect
                // WCP com áudio pelo Bluetooth: quem toca é o player de BT da central, que já
                // mostra a música pelo AVRCP. Publicar "tocando" aqui fazia a LeapOS trocar a
                // fonte de BT (2) para o app (29) e pausar o BT logo depois do play (carro, 17/10).
                if (controller.usesBluetoothAudio) {
                    if (carPlayOwnsMediaTile) {
                        carPlayOwnsMediaTile = false
                        carPlayPanelKey = null
                        media.resetToIdle()
                    }
                    return@collect
                }
                if (!carPlayOwnsMediaTile) OalLog.i(TAG, "painel: música do CarPlay publicada (playing=${now.playing})")
                carPlayOwnsMediaTile = true
                carPlayPanelKey = com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying.panelKey(now, artwork)
                // A capa chega pela transferência de arquivo do iAP2, depois do texto. Enquanto
                // ela não chega, fica a anterior: a genérica do painel no meio é pior.
                val pending = com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying.artworkPending(now, artwork)
                media.updateMetadata(
                    title = now.title, artist = now.artist, album = now.album,
                    durationMs = now.durationMs, albumArtBase64 = null,
                    albumArtBytes = com.leaplink.app.transport.usb.carplay.CarPlayNowPlaying.artworkFor(now, artwork),
                    keepPreviousArt = pending,
                    source = "carplay",
                )
                media.updatePlaybackState(now.playing, now.positionMs)
            }
        }
    }

    /** A última música do Android Auto no painel; ver [PanelThrottle]. */
    private fun publishAaMetadata() {
        val message = lastMediaMetadata ?: return
        _mediaSessionManager?.updateMetadata(
            title = message.title, artist = message.artist, album = message.album,
            durationMs = message.durationMs, albumArtBase64 = message.albumArtBase64,
            // Cada mensagem do Android Auto é a música inteira: sem capa, ela não tem.
            keepPreviousArt = false, source = "aa",
        )
    }

    /**
     * O CarPlay usa o mesmo decoder e o mesmo áudio: antes de soltá-los, ele tem de
     * ter parado **e** terminado o desmonte (R2-02). `true` se é seguro soltar.
     */
    private suspend fun stopCarPlayBeforeReleasingMedia(): Boolean {
        val controller = _carPlay ?: return true
        if (!controller.isRunning) return true
        OalLog.i(TAG, "Global stop: stopping CarPlay before releasing the shared decoder/audio")
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            controller.stopAndAwait(CARPLAY_STOP_TIMEOUT_MS)
        }
    }

    /**
     * O decoder e o áudio aposentados sem release (o CarPlay não parou no prazo) são
     * soltos assim que ele termina, ou no máximo em [RETIRED_RELEASE_TIMEOUT_MS].
     *
     * Aposentado mas vivo, o decoder seguia recebendo a superfície: ao voltar à tela
     * ele se reconfigurava com o config da sessão encerrada e prendia a superfície, e
     * o decoder da sessão seguinte falhava ao configurar em todos os codecs
     * (IllegalArgumentException) — o CarPlay caía sem imagem até fechar o app
     * (testes 54 e 55, 20/10: a parada do CarPlay levou 11 s).
     */
    private fun releaseRetiredMediaLater(decoder: VideoDecoder?, audio: AudioPlayer?) {
        if (decoder == null && audio == null) return
        val controller = _carPlay
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val deadline = android.os.SystemClock.elapsedRealtime() + RETIRED_RELEASE_TIMEOUT_MS
            while (controller?.isRunning == true && android.os.SystemClock.elapsedRealtime() < deadline) {
                kotlinx.coroutines.delay(250)
            }
            OalLog.i(TAG, "Global stop: releasing the retired decoder/audio " +
                "(CarPlay finished=${controller?.isRunning != true})")
            runCatching { decoder?.release() }.onFailure { OalLog.w(TAG, "retired decoder release failed: ${it.message}") }
            runCatching { audio?.release() }.onFailure { OalLog.w(TAG, "retired audio release failed: ${it.message}") }
        }
    }

    // Audio player
    private var _audioPlayer: AudioPlayer? = null
    val audioPlayer: AudioPlayer? get() = _audioPlayer
    val audioStats: StateFlow<AudioStats>? get() = _audioPlayer?.stats

    // Mic capture
    private var _micCaptureManager: MicCaptureManager? = null
    private var micSource: String = "car"

    // HFP RFCOMM "presence" advertiser — mirrors headunit-revived's trick of
    // listening on the Hands-Free Profile UUID so the phone sees an
    // HFP-advertising device during BT scan. We never speak HFP AT commands
    // and never accept SCO; this is purely for discovery/handshake. See
    // [com.leaplink.app.transport.bluetooth.HfpPresenceServer].
    private var _hfpPresence: com.leaplink.app.transport.bluetooth.HfpPresenceServer? = null


    val callState: StateFlow<CallState>? get() = _audioPlayer?.callState

    // Vehicle data forwarder
    private var _vehicleDataForwarder: VehicleDataForwarder? = null
    private var processVehicleAttachment: com.leaplink.app.input.ProcessVehicleDataCoordinator.SessionAttachment? = null
    val vehicleData: StateFlow<ControlMessage.VehicleData>?
        get() = ProcessVehicleDataRuntime.latestVehicleData()

    /**
     * Throttle state for [DiagnosticLog] energy-model spam. The vehicle
     * data forwarder fires whenever any tracked VHAL property changes —
     * with EV charging that can be many times per second per Wh tick.
     * We only log when one of the headline numbers actually moved or at
     * least [VEM_LOG_MIN_GAP_MS] elapsed.
     */
    private var lastVemLogMs: Long = 0L
    private var lastVemBatteryWh: Int = Int.MIN_VALUE
    private var lastVemRangeM: Int = Int.MIN_VALUE
    private var lastVemChargeW: Int = Int.MIN_VALUE
    private val VEM_LOG_MIN_GAP_MS: Long = 30_000L

    /**
     * EV energy-model tuning snapshot — see docs/ev-energy-model-tuning-plan.md.
     * Updated by a coroutine that observes [AppPreferences] flows; read on the
     * VHAL hot path with no locking. When [evTuningEnabled] is false, all
     * `evXxx` overrides are ignored and we send today's hardcoded VEM values
     * (mirrors plan acceptance test #2).
     */
    @Volatile private var evTuningEnabled: Boolean = false
    @Volatile private var evDrivingMode: String = AppPreferences.DEFAULT_EV_DRIVING_MODE
    @Volatile private var evDrivingWhPerKm: Int = AppPreferences.DEFAULT_EV_DRIVING_WH_PER_KM
    @Volatile private var evDrivingMultiplierPct: Int = AppPreferences.DEFAULT_EV_DRIVING_MULTIPLIER_PCT
    @Volatile private var evAuxWhPerKmX10: Int = AppPreferences.DEFAULT_EV_AUX_WH_PER_KM_X10
    @Volatile private var evAeroCoefX100: Int = AppPreferences.DEFAULT_EV_AERO_COEF_X100
    @Volatile private var evReservePct: Int = AppPreferences.DEFAULT_EV_RESERVE_PCT
    @Volatile private var evMaxChargeKw: Int = AppPreferences.DEFAULT_EV_MAX_CHARGE_KW
    @Volatile private var evMaxDischargeKw: Int = AppPreferences.DEFAULT_EV_MAX_DISCHARGE_KW

    /** EPA / curated baseline (Phase 2). When non-null AND used (see flag),
     *  the C++ side gets these values when the user-tunable override would
     *  otherwise have been "derive on the C++ side". */
    @Volatile private var evUseEpaBaseline: Boolean = AppPreferences.DEFAULT_EV_USE_EPA_BASELINE
    @Volatile private var epaDrivingWhPerKm: Int? = null
    @Volatile private var epaMaxChargeKw: Int? = null

    /** Phase 3' — learned-rate estimator. Lazily initialized once context
     *  is available; null on the (rare) early ticks before that. The UI
     *  reads the same singleton directly via [EvLearnedRateEstimator.getInstance]
     *  so the EV screen works even when no session has started. */
    private var evLearnedEstimator: EvLearnedRateEstimator? = processEvLearnedEstimator
    val evLearnedSnapshot: StateFlow<EvLearnedRateEstimator.Snapshot>?
        get() = evLearnedEstimator?.activeSnapshot

    fun resetEvLearnedRate() {
        val snapshot = evLearnedEstimator?.activeSnapshot?.value
        scope.launch {
            val result = evLearnedEstimator?.reset(snapshot?.key) ?: return@launch
            DiagnosticLog.i("ev_learned", "session reset outcome=$result")
        }
    }

    // IMU forwarder
    private var _imuForwarder: ImuForwarder? = null

    // Navigation display
    private val _navigationDisplay: NavigationDisplay = NavigationDisplayImpl()
    val navigationDisplay: NavigationDisplay get() = _navigationDisplay

    private val _vehicleEnergyForecast = MutableStateFlow<VehicleEnergyForecast?>(null)
    val vehicleEnergyForecast: StateFlow<VehicleEnergyForecast?> =
        _vehicleEnergyForecast.asStateFlow()
    private val _vehicleBatteryCapacityWh = MutableStateFlow(0)
    val vehicleBatteryCapacityWh: StateFlow<Int> = _vehicleBatteryCapacityWh.asStateFlow()

    // Diagnostics
    private var _remoteDiagnostics: RemoteDiagnosticsImpl? = null
    val remoteDiagnostics: RemoteDiagnostics? get() = _remoteDiagnostics

    val currentManeuver: StateFlow<ManeuverState?>
        get() = _navigationDisplay.currentManeuver

    // Phone battery
    private val _phoneBatteryLevel = MutableStateFlow<Int?>(null)
    val phoneBatteryLevel: StateFlow<Int?> = _phoneBatteryLevel.asStateFlow()
    private val _phoneBatteryCritical = MutableStateFlow(false)
    val phoneBatteryCritical: StateFlow<Boolean> = _phoneBatteryCritical.asStateFlow()

    // Voice session
    private val _voiceSessionActive = MutableStateFlow(false)
    val voiceSessionActive: StateFlow<Boolean> = _voiceSessionActive.asStateFlow()

    // Phone signal
    private val _phoneSignalStrength = MutableStateFlow<Int?>(null)
    val phoneSignalStrength: StateFlow<Int?> = _phoneSignalStrength.asStateFlow()

    // WiFi frequency. Reserved for future use — the TCP hotspot path doesn't
    // currently report this. Kept as a flow so the stats overlay can keep its
    // existing wiring; reports 0 (unknown) until a producer is added.
    private val _wifiFrequencyMhz = MutableStateFlow(0)
    val wifiFrequencyMhz: StateFlow<Int> = _wifiFrequencyMhz.asStateFlow()

    /**
     * O Android Auto sem fio está conectado ou projetando. Ele não passa pelo
     * [ProjectionArbiter] (só o cabo reserva), então quem precisa saber se há
     * projeção no ar pergunta aqui também.
     */
    val androidAutoWirelessLive: Boolean
        get() = _transportMode.value != "usb" &&
            (_sessionState.value == SessionState.CONNECTED || _sessionState.value == SessionState.STREAMING)

    // Current transport mode. Today only "hotspot" and "usb" are wired.
    private val _transportMode = MutableStateFlow("hotspot")
    val transportMode: StateFlow<String> = _transportMode.asStateFlow()

    // Multi-phone default. The currently-connected phone's friendly name is
    // resolved by ProjectionViewModel from PhoneDiscovery + knownPhonesStore.
    @Volatile private var _defaultPhoneName: String = ""

    /**
     * Last manualIpAddress used by start()/reconnect() for the current/most
     * recent session. Cached so that "Save & Reconnect" — which doesn't know
     * the resolved Car Hotspot IP — can keep dialing the same phone instead
     * of dropping to mDNS-only resolution (which times out without an IP).
     * Cleared by clearDefaultPhone().
     */
    @Volatile private var _lastManualIpAddress: String? = null

    /** Set the default phone name from preferences (called at session start). */
    fun setDefaultPhoneName(name: String) { _defaultPhoneName = name }

    /** Get the current default phone name. */
    fun getDefaultPhoneName(): String = _defaultPhoneName

    /** True while an exact WPP session token owns the process-scoped advertiser. */
    fun hasCurrentWppOwner(): Boolean = AaWirelessBtControl.hasCurrentWppOwner()
    internal val currentWirelessAdmission: com.leaplink.app.transport.bluetooth.WppSessionAdmission.Token?
        get() = synchronized(wirelessAdmissionLock) { wirelessSessionAdmission?.takeIf { it.transportMode == "wpp" } }

    internal suspend fun stopWirelessIfOwned(token: com.leaplink.app.transport.bluetooth.WppSessionAdmission.Token): Boolean {
        startMutex.lock()
        try {
            if (currentWirelessAdmission != token || !AaWirelessBtControl.isCurrentSessionOwner(token)) return false
            interruptPendingTransportStart("wireless-attempt-ended")
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                lifecycleGeneration += 1L
                stopWhileLifecycleLocked()
            }
            return true
        } finally { startMutex.unlock() }
    }

    /**
     * Re-check wake admission inside the lifecycle owner instead of transporting
     * a suspend callback across coroutine/default-argument state machines. The
     * 0.1.465 carried source=ignition into this owner while the compiled
     * callback argument was null, so no WPP owner was created.
     */
    private suspend fun currentWppRearmRejection(
        wppRearmSource: String?,
        stage: String,
    ): String? {
        if (wppRearmSource == null) return null
        val ctx = context
        val rejection = if (ctx == null) {
            "context-missing"
        } else {
            val currentTransport = AppPreferences.getInstance(ctx).directTransport.first()
            when {
                currentTransport != AppPreferences.DIRECT_TRANSPORT_WPP -> "transport-changed"
                IgnitionMonitor.isOffOrLocked() -> "ignition-off"
                sessionState.value != SessionState.IDLE -> "session-not-idle"
                AaWirelessBtControl.hasCurrentWppOwner() -> "session-owner-active"
                else -> null
            }
        }
        OalLog.i(
            TAG,
            "WPP rearm admission checked locally: source=$wppRearmSource stage=$stage result=${rejection ?: "accepted"}",
        )
        return rejection
    }

    /** Clear the default phone — next connection will pick any phone. */
    fun clearDefaultPhone() {
        _defaultPhoneName = ""
        _lastManualIpAddress = null
        scope.launch {
            context?.let { AppPreferences.getInstance(it).setDefaultPhoneName("") }
        }
    }

    /** Switch phone: disconnect, restart discovery in chooser mode. */
    fun switchPhone() {
        scope.launch { stop() }
    }

    // Media session. Holds a reference to the process-wide singleton (created
    // in OalApplication, not here). SessionManager only pushes metadata /
    // playback updates and resets the tile to idle on teardown — it never
    // creates or releases the session, so the cluster's token binding survives
    // across connects, sleep/wake, and phone switches.
    private var _mediaSessionManager: OalMediaSessionManager? = null
    /** Cache of the most recently observed [ControlMessage.MediaMetadata] so
     *  we can replay it to the cluster on reconnect. The phone sends metadata
     *  only on track change, so after an unrelated reconnect (sleep/wake,
     *  Error 30, etc.) the cluster would otherwise see no update and could
     *  stay stuck on stale data. */
    @Volatile private var lastMediaMetadata: ControlMessage.MediaMetadata? = null
    @Volatile private var lastMediaPlaybackState: ControlMessage.MediaPlaybackState? = null

    // Edge-trigger memory for low-cadence VHAL booleans + gear. The VHAL
    // forwarder sends a full bundle every ~100ms while connected, but the
    // phone only cares when these actually transition. Spamming them every
    // tick is wasted IPC at best, and at worst it might cause the phone to
    // re-render UI (e.g. NIGHT_MODE → AA theme change) too frequently. We
    // only forward to native when the value differs from the last sent.
    // Reset to null on every new phone session so the very first tick always fires.
    @Volatile private var lastKnownUiNightMode: Boolean? = bootUiNightModeSnapshot
    @Volatile private var lastSentNightMode: Boolean? = null
    @Volatile private var lastSentParkingBrake: Boolean? = null
    @Volatile private var lastSentDriving: Boolean? = null
    /**
     * When true, the phone is always told the car is parked, regardless of the
     * real VHAL gear. Off by default (real state is forwarded). Issue #61.
     */
    @Volatile private var alwaysInPark: Boolean = AppPreferences.DEFAULT_ALWAYS_IN_PARK
    @Volatile private var alwaysInParkObserverStarted = false
    @Volatile private var lastSentGearRaw: Int? = null

    // Cluster manager
    private var _clusterManager: com.leaplink.app.cluster.ClusterManager? = null

    private val startMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile private var lifecycleGeneration = 0L

    /** Caller must already hold [startMutex]. */
    private suspend fun rollbackLifecycleFailure(
        phase: String,
        error: Throwable,
        cancelObserveJob: Boolean = true,
    ) {
        OalLog.e(TAG, "$phase lifecycle failed: ${error.message} — rolling back")
        try {
            stopWhileLifecycleLocked(cancelObserveJob = cancelObserveJob)
        } catch (cleanupError: Exception) {
            error.addSuppressed(cleanupError)
            OalLog.e(TAG, "$phase rollback failed: ${cleanupError.message}")
        }
    }

    private var observeJob: Job? = null
    private var decoderWatchJob: Job? = null
    private var keyframeWatchJob: Job? = null
    private var callStateJob: Job? = null
    private var videoStallWatchJob: Job? = null

    // -- Video-stall watchdog state --
    // Wall-clock (elapsedRealtime) of the last video frame that ARRIVED from the
    // phone (bumped in the videoFrames collector). Distinct from decode success:
    // catches the "frames simply stop arriving" freeze (half-open TCP / phone
    // AA video-flow wedge) that watchKeyframeNeeds cannot — that only fires on a
    // decode FAILURE. See report 2026-06-23_1700 + 0.1.364 log 2026-07-20
    // (great drive → froze, phone showed disconnected while still on car WiFi,
    // caught only by the native 9s ping timeout with no recovery).
    @Volatile private var lastVideoFrameArrivedMs = 0L
    // Set true while the user has navigated away / screen is off, so the
    // watchdog does not false-fire on a legitimate pause (cf. #43).
    @Volatile private var isGoingIdle = false
    private val VIDEO_STALL_KEYFRAME_MS = 4_000L    // no frame this long → nudge keyframe
    private val VIDEO_STALL_RECONNECT_MS = 7_000L   // still no frame → force reconnect
    private val VIDEO_STALL_WARMUP_MS = 6_000L      // grace after STREAMING before arming

    /**
     * Sessao aberta, mas o celular mandou no maximo [APPROVAL_MAX_FRAMES]
     * quadros (menos de um segundo de video) e parou. E o desenho do Android Auto esperando o usuario aceitar
     * algo no proprio celular (carro novo, permissoes): a tela projetada fica
     * estatica e o encoder nao gera quadro novo. Visto no emulador com o
     * Galaxy A54 em 08/10/2026 — um IDR de 8 KB e silencio.
     */
    private val _awaitingPhoneApproval = MutableStateFlow(false)
    val awaitingPhoneApproval: StateFlow<Boolean> = _awaitingPhoneApproval.asStateFlow()
    @Volatile private var videoFramesThisSession = 0
    @Volatile private var lastRealVideoFrameMs = 0L
    @Volatile private var streamingSinceMs = 0L
    // Tela estatica ainda manda alguns quadros pequenos (43 kbps no primeiro
    // segundo, emulador 08/10/2026); 3 nao bastava. 30 e no maximo um segundo
    // de video — uma sessao que projetou de verdade passa disso em instantes.
    private val APPROVAL_MAX_FRAMES = 30
    private val APPROVAL_SILENCE_MS = 3_000L
    /** USB: cutucada de keyframe durante um silencio longo, sem derrubar nada. */
    private val USB_STALL_NUDGE_INTERVAL_MS = 5_000L

    // Track last known active time for sleep/wake detection.
    // Single source of truth, updated on:
    //   - every incoming control message (proves we're running)
    //   - Activity.onPause / SCREEN_OFF via markGoingIdle ("freeze" the timestamp before suspend)
    //   - markWake itself (so a second wake signal within a few seconds doesn't recompute the same gap)
    private var lastActiveTimestamp = SystemClock.elapsedRealtime()

    /**
     * Wake-event flow. Emits whenever the system or activity transitions back
     * to running after a (possibly long) idle period. Fed from two redundant
     * sources — Activity.onResume and the SCREEN_ON broadcast — with dedupe in
     * [markWake] so observers see exactly one event per real wake.
     */
    data class WakeEvent(val reason: String, val gapMs: Long)
    private val _wakeEvents = MutableSharedFlow<WakeEvent>(extraBufferCapacity = 4)
    val wakeEvents: SharedFlow<WakeEvent> = _wakeEvents.asSharedFlow()

    /**
     * Emitted when the user taps the Exit button in the AA app launcher on
     * the phone (ByeByeReason.USER_SELECTION). MainActivity observes this and
     * backgrounds the entire app — user re-enters by tapping our icon in the
     * AAOS launcher, which starts a fresh session.
     */
    /**
     * A imagem do celular esta na tela, ou a central esta mostrando a dela.
     *
     * Pausada, a sessao segue viva: o som e a navegacao continuam, e e por
     * isso que isto nao e um [SessionState]. Quem le: a tela, para trocar a
     * projecao pelo botao de retomar, e o relogio de stall, que para de
     * contar enquanto nao ha imagem por combinacao.
     */
    private val _projectionFocused = MutableStateFlow(true)
    val projectionFocused: StateFlow<Boolean> = _projectionFocused.asStateFlow()

    /** Pausa ou retoma a projecao a pedido da tela da central. */
    fun setProjectionFocus(projected: Boolean) {
        aasdkSession?.setProjectionFocus(projected)
    }

    /** Dedupe window for wake signals from multiple sources firing in quick succession. */
    private val WAKE_DEDUPE_MS = 2_000L
    /** Wake gap beyond which the current TCP socket is presumed dead and we force a reconnect. */
    private val LONG_WAKE_FORCE_RECONNECT_MS = 30_000L

    /**
     * Video newer than this proves the transport survived the gap.
     *
     * Generous, because the phone throttles encoding hard on a static screen —
     * measured windows of 2s at ~75kbps — so a short threshold would read a
     * healthy-but-idle stream as dead.
     */
    private val TRANSPORT_ALIVE_FRAME_WINDOW_MS = 10_000L
    /** Last elapsedRealtime we ran the full wake handler for. Used for dedupe. */
    @Volatile private var lastWakeHandledAtMs = 0L

    /** Reentrancy guard for reconnect() so rapid Save&Reconnect taps coalesce. */
    @Volatile private var reconnectInProgress = false

    /** When the current reconnect began, so the guard above cannot latch. */
    @Volatile private var reconnectStartedAt = 0L

    /** Longest a reconnect can plausibly take before it is presumed dead. */
    private val RECONNECT_MAX_MS = 60_000L

    /** SCREEN_OFF/_ON receiver registration tracker. */
    private var screenReceiver: android.content.BroadcastReceiver? = null
    /** Process-scope state for built-in GM media controls and mute synchronization. */
    private val gmMediaControlLock = Any()
    private var muteStateReceiver: android.content.BroadcastReceiver? = null
    @Volatile private var lastKnownMasterMuted = false
    @Volatile private var lastDeliveredHuMuted: Boolean? = null

    private fun currentUiNightMode(): Boolean? {
        val nightMask = context?.resources?.configuration?.uiMode?.and(Configuration.UI_MODE_NIGHT_MASK)
            ?: return null
        return when (nightMask) {
            Configuration.UI_MODE_NIGHT_YES -> true
            Configuration.UI_MODE_NIGHT_NO -> false
            else -> null
        }
    }

    private fun resetLatchedVehicleSensorState(reason: String) {
        lastSentNightMode = null
        lastSentParkingBrake = null
        lastSentDriving = null
        lastSentGearRaw = null
        OalLog.d(TAG, "Reset latched vehicle sensor state: $reason")
    }

    /**
     * Observe the "always in park" override. Started from [start] so it is live
     * for the whole session; toggling mid-session re-pushes driving status so
     * the phone reacts without a reconnect. Issue #61.
     */
    private fun observeAlwaysInPark() {
        if (alwaysInParkObserverStarted) return
        val ctx = context ?: return
        alwaysInParkObserverStarted = true
        val prefs = AppPreferences.getInstance(ctx)
        scope.launch {
            prefs.alwaysInPark.collect { enabled ->
                val changed = alwaysInPark != enabled
                alwaysInPark = enabled
                if (changed) {
                    val real = _vehicleDataForwarder?.latestVehicleData?.value?.driving ?: false
                    val driving = if (enabled) false else real
                    lastSentDriving = driving
                    aasdkSession?.sendDrivingStatus(driving)
                    DiagnosticLog.i("vhal", "alwaysInPark=$enabled — re-pushed driving=$driving (real=$real)")
                }
            }
        }
    }

    @Synchronized
    private fun ensureVehicleDataForwarder(): VehicleDataForwarder? {
        processVehicleAttachment = ProcessVehicleDataRuntime.attachSessionConsumer(::forwardVehicleData)
        return ProcessVehicleDataRuntime.forwarderOrNull()?.also { _vehicleDataForwarder = it }
    }

    private fun detachProcessVehicleSession() {
        val attachment = synchronized(this) {
            processVehicleAttachment.also { processVehicleAttachment = null }
        }
        if (attachment != null) ProcessVehicleDataRuntime.onSessionLifecycleBoundary(attachment)
    }

    private fun forwardVehicleData(vd: ControlMessage.VehicleData) {
        val now = SystemClock.elapsedRealtime()
        val session = aasdkSession ?: return
        vd.speedKmh?.let { session.sendSpeed((it / 3.6f * 1000).toInt()) }
        // Edge-trigger low-cadence properties so each transition fires once.
        vd.gearRaw?.let {
            if (lastSentGearRaw != it) { lastSentGearRaw = it; session.sendGear(it) }
        }
        vd.parkingBrake?.let {
            if (lastSentParkingBrake != it) { lastSentParkingBrake = it; session.sendParkingBrake(it) }
        }
        // NIGHT_MODE do VHAL fica de fora: no C10 ele vem sempre "dia" (logs de 07h às 23h
        // de 20/10), e reenviá-lo desfazia o tema da central que [onUiNightModeChanged]
        // acabou de mandar — o Android Auto alternava entre claro e escuro.
        vd.driving?.let {
            val driving = if (alwaysInPark) false else it
            if (lastSentDriving != driving) {
                lastSentDriving = driving
                session.sendDrivingStatus(driving)
            }
        }
        if (vd.fuelLevelPct != null || vd.rangeKm != null) {
            session.sendFuel(
                vd.fuelLevelPct ?: 0,
                ((vd.rangeKm ?: 0f) * 1000).toInt(),
                vd.lowFuel ?: false,
            )
        }
        vd.rpmE3?.let { session.sendRpm(it) }
        if (vd.evBatteryLevelWh != null || vd.evBatteryCapacityWh != null) {
            val batteryWh = vd.evBatteryLevelWh?.toInt() ?: 0
            val capacityWh = vd.evBatteryCapacityWh?.toInt() ?: 0
            val rangeM = ((vd.rangeKm ?: 0f) * 1000).toInt()
            val chargeW = vd.evChargeRateW?.toInt() ?: 0
            if (capacityWh > 0) {
                _vehicleBatteryCapacityWh.value = capacityWh
                ClusterNavigationState.batteryCapacityWh = capacityWh
            }
            refreshEvProfileLookup(vd)
            val movedBattery = kotlin.math.abs(batteryWh - lastVemBatteryWh) >= 100
            val movedRange = kotlin.math.abs(rangeM - lastVemRangeM) >= 500
            val movedCharge = kotlin.math.abs(chargeW - lastVemChargeW) >= 100
            val firstEmit = lastVemLogMs == 0L
            val staleEnough = (now - lastVemLogMs) >= VEM_LOG_MIN_GAP_MS
            val logVemInfo = firstEmit || movedBattery || movedRange || movedCharge || staleEnough
            if (logVemInfo) {
                DiagnosticLog.i(
                    "vem",
                    "sendEnergyModel: level=${batteryWh}Wh cap=${capacityWh}Wh range=${rangeM}m charge=${chargeW}W${evTuningSummary(batteryWh, rangeM)}",
                )
                lastVemLogMs = now
                lastVemBatteryWh = batteryWh
                lastVemRangeM = rangeM
                lastVemChargeW = chargeW
            }
            sendEnergyModelWithTuning(session, batteryWh, capacityWh, rangeM, chargeW, logVemInfo)
        }
    }

    /**
     * The phone subscribed to a sensor type. Push current vehicle state now.
     *
     * Gearhead defaults driving status to FULLY_RESTRICTED(31) and only leaves
     * that state on a real sample; a parked car emits no VHAL change events, so
     * a change-driven pipeline never answers and Maps blocks the keyboard for
     * the whole session. The latches are cleared first because the initial
     * VHAL burst fires ~130ms BEFORE the sensor channel opens — those sends are
     * dropped by the native `!streaming_ || !sensorChannel_` guard, yet still
     * recorded as sent, which would otherwise suppress this re-push. Issue #61.
     */
    private fun onPhoneSubscribedSensor(sensorType: Int) {
        if (sensorType == SENSOR_TYPE_VEHICLE_ENERGY_MODEL) {
            sendCurrentEnergyModel("sensor-subscribe")
            return
        }
        val session = aasdkSession ?: return
        val vd = _vehicleDataForwarder?.latestVehicleData?.value
        resetLatchedVehicleSensorState("sensor_subscribe_$sensorType")
        when (sensorType) {
            SENSOR_TYPE_DRIVING_STATUS -> {
                // Default to "parked" when VHAL has not reported a gear yet.
                // Being wrong here is strictly safer than silence: silence is
                // read by the phone as fully restricted, and a real gear change
                // corrects it within one VHAL event.
                val driving = if (alwaysInPark) false else (vd?.driving ?: false)
                lastSentDriving = driving
                session.sendDrivingStatus(driving)
                DiagnosticLog.i("vhal", "pushed driving=$driving on subscribe (gear=${vd?.gearRaw})")
            }
            SENSOR_TYPE_GEAR -> vd?.gearRaw?.let {
                lastSentGearRaw = it; session.sendGear(it)
            }
            SENSOR_TYPE_PARKING_BRAKE -> vd?.parkingBrake?.let {
                lastSentParkingBrake = it; session.sendParkingBrake(it)
            }
            SENSOR_TYPE_NIGHT_MODE -> {
                val night = lastKnownUiNightMode ?: currentUiNightMode()
                night?.let { lastSentNightMode = it; session.sendNightMode(it) }
            }
            SENSOR_TYPE_SPEED -> vd?.speedKmh?.let {
                session.sendSpeed((it / 3.6f * 1000).toInt())
            }
        }
    }

    private fun seedCurrentUiNightMode(reason: String) {
        // Prefer Activity-reported state. Application-context config can be
        // stale on AAOS and default to day mode until a config callback fires.
        val night = lastKnownUiNightMode ?: currentUiNightMode()
        if (night == null) {
            OalLog.d(TAG, "UI night mode unknown — skipping seed ($reason)")
            return
        }
        lastKnownUiNightMode = night
        val session = aasdkSession ?: return
        lastSentNightMode = night
        OalLog.i(TAG, "UI night mode → $night (reason=$reason)")
        session.sendNightMode(night)
    }

    suspend fun start(
        codecPreference: String = "h264",
        micSourcePreference: String = "car",
        scalingMode: String = "letterbox",
        directTransport: String = "hotspot",
        wppInterfaceName: String = AppPreferences.DEFAULT_WPP_AP_INTERFACE,
        hotspotSsid: String = "",
        hotspotPassword: String = "",
        videoAutoNegotiate: Boolean = true,
        aaResolution: String = "1080p",
        aaDpi: Int = 160,
        aaAutoDpi: Boolean = true,
        aaWidthMargin: Int = 0,
        aaHeightMargin: Int = 0,
        aaPixelAspect: Int = -1,
        aaTargetLayoutWidthDp: Int = 0,
        aaViewingDistanceMm: Int = 0,
        aaDecoderAdditionalDepth: Int = 0,
        aaAutoMargins: Boolean = true,
        videoFps: Int = 60,
        driveSide: String = "left",
        hideClock: Boolean = false,
        hideSignal: Boolean = false,
        hideBattery: Boolean = false,
        volumeOffsetMedia: Int = 0,
        volumeOffsetNavigation: Int = 0,
        volumeOffsetAssistant: Int = 0,
        manualIpAddress: String? = null,
        safeAreaTop: Int = 0,
        safeAreaBottom: Int = 0,
        safeAreaLeft: Int = 0,
        safeAreaRight: Int = 0,
        galVersion: String = AppPreferences.DEFAULT_GAL_VERSION,
        wppRearmSource: String? = null,
        seedIdrThresholds: SeedIdrThresholds = SeedIdrThresholds(),
    ) {
        if (context != null && !com.leaplink.app.access.VinAccess.allowed) {
            OalLog.w(TAG, "AA start blocked: VIN not authorized")
            return
        }
        val requestGeneration = lifecycleGeneration
        val transportStartGeneration = currentTransportStartGeneration()
        startMutex.lock()
        try {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        if (requestGeneration != lifecycleGeneration) {
            OalLog.i(TAG, "Start request rejected — lifecycle stop completed while waiting")
            return@withContext
        }
        val initialWppRejection = currentWppRearmRejection(wppRearmSource, stage = "initial")
        if (initialWppRejection != null) {
            OalLog.i(TAG, "WPP rearm rejected: source=$wppRearmSource " +
                "reason=$initialWppRejection")
            return@withContext
        }
        // Everything below mutates lifecycle-owned components. Any failure must
        // roll the whole replacement back before releasing the lifecycle mutex.
        try {
        // Cache for later reconnects that don't know the resolved IP (e.g.
        // Settings "Save & Reconnect" in Car Hotspot mode).
        if (!manualIpAddress.isNullOrBlank()) _lastManualIpAddress = manualIpAddress
        micSource = micSourcePreference
        observeJob?.cancelAndJoin()

        // Create video decoder
        _videoDecoder?.release()
        // Remember these so a decoder can be rebuilt if a later transport restart
        // needs one without re-running this setup.
        lastCodecPreference = codecPreference
        lastScalingMode = scalingMode
        lastSeedIdrThresholds = seedIdrThresholds
        // Remembered for the same reason: an audio player rebuilt on a transport
        // restart must keep the user's volume offsets.
        lastVolumeOffsetMedia = volumeOffsetMedia
        lastVolumeOffsetNavigation = volumeOffsetNavigation
        lastVolumeOffsetAssistant = volumeOffsetAssistant
        _videoDecoder = createVideoDecoder(
            codecPreference,
            scalingMode,
            seedIdrThresholds = seedIdrThresholds,
        )
        // Re-attach the surface the UI last reported, if there is one.
        //
        // Holding it here rather than only in the ViewModel removes the ordering
        // problem entirely: the decoder is created in this singleton, the
        // surface belongs to an activity-scoped ViewModel, and the two lifecycles
        // do not line up. After an ignition cycle the surface was recreated a
        // minute before the decoder and nothing joined them, so video ran into a
        // decoder with nothing to render to.
        lastKnownSurface?.let { (surface, w, h) ->
            if (surface.isValid) {
                OalLog.i(TAG, "Re-attaching the last known surface to the new decoder")
                _videoDecoder?.attach(surface, w, h)
            } else {
                OalLog.i(TAG, "Last known surface is no longer valid — waiting for a new one")
                lastKnownSurface = null
            }
        }
        // Hand the new decoder whatever surface already exists.
        //
        // The surface can be ready long before the session: after an ignition
        // cycle it was recreated 42s ahead of the decoder, so
        // `videoDecoder?.attach(...)` in onSurfaceAvailable was a silent no-op on
        // a null decoder, and the state-change collector that normally attaches
        // saw no transition. Video then streamed at 41fps into a decoder that had
        // no surface and was never configured — a black screen with a perfectly
        // healthy stream behind it.
        onDecoderCreated?.invoke()

        // Create audio player
        _audioPlayer?.release()
        _audioPlayer = audioManager?.let { newAudioPlayer(it) }
        _audioPlayer?.initialize()
        // Apply volume offsets to the audio coordinator
        (_audioPlayer as? AudioPlayerImpl)?.coordinator?.let { coord ->
            coord.volumeOffsetMedia = volumeOffsetMedia
            coord.volumeOffsetNavigation = volumeOffsetNavigation
            coord.volumeOffsetAssistant = volumeOffsetAssistant
        }

        // Create mic capture -- sends frames via AasdkSession
        _micCaptureManager?.release()
        _micCaptureManager = MicCaptureManager(context) { frame ->
            aasdkSession?.let { session ->
                val generation = session.currentNativeSessionGeneration()
                scope.launch {
                    if (aasdkSession === session && generation != 0L &&
                        session.currentNativeSessionGeneration() == generation) session.sendMicAudio(frame.data)
                }
            }
        }

        // Start HFP RFCOMM presence advertiser (no-op call audio path, just a
        // discovery hint for the phone). Recreated per-start so it survives
        // BT adapter cycles across sleep/wake.
        _hfpPresence?.stop()
        _hfpPresence = context?.takeIf { com.leaplink.app.FeatureFlags.WIRELESS &&
            !com.leaplink.app.FeatureFlags.WAA_DIRECT }?.let { ctx ->
            com.leaplink.app.transport.bluetooth.HfpPresenceServer(ctx, scope)
                .also { it.start() }
        }

        // Borrow the process-owned VHAL source; never recreate its subscriptions.
        // Reset edge-trigger memory so the first tick of the new session
        // unconditionally publishes nightMode / parking / driving / gear to
        // the phone — the phone has no prior state from us.
        resetLatchedVehicleSensorState("start_session")
        observeAlwaysInPark()
        ensureVehicleDataForwarder()

        // Create IMU forwarder -- sends via AasdkSession
        _imuForwarder?.stop()
        _imuForwarder = context?.let { ctx ->
            ImuForwarder(ctx) { imuData ->
                val session = aasdkSession ?: return@ImuForwarder
                imuData.accelXe3?.let { x ->
                    session.sendAccelerometer(x, imuData.accelYe3 ?: 0, imuData.accelZe3 ?: 0)
                }
                imuData.gyroRxe3?.let { rx ->
                    session.sendGyroscope(rx, imuData.gyroRye3 ?: 0, imuData.gyroRze3 ?: 0)
                }
                imuData.compassBearingE6?.let { b ->
                    session.sendCompass(b, imuData.compassPitchE6 ?: 0, imuData.compassRollE6 ?: 0)
                }
            }
        }

        // Bind to the process-wide MediaSession (created in OalApplication).
        // We never create or release it here — the GM cluster's MediaController
        // binds to the token published once at process start, and recreating
        // the session would orphan that binding (the "music cluster frozen
        // after switching phones" bug). getInstance() is idempotent; the
        // initialize()/token-publish below are defensive no-ops that also cover
        // the rare path where a session starts before OalApplication finished.
        _mediaSessionManager = context?.let { OalMediaSessionManager.getInstance(it) }
        _mediaSessionManager?.let { media ->
            media.initialize()
            media.getSessionToken()?.let { token ->
                OalMediaBrowserService.updateSessionToken(token)
            }
            // Replay the most-recent metadata + playback state so the cluster
            // tile reflects the current (or freshly reconnected/switched) phone
            // rather than the idle placeholder or a previous phone's track.
            lastMediaMetadata?.let { m ->
                media.updateMetadata(
                    title = m.title, artist = m.artist, album = m.album,
                    durationMs = m.durationMs, albumArtBase64 = m.albumArtBase64,
                    keepPreviousArt = false, source = "aa",
                )
            }
            lastMediaPlaybackState?.let { p ->
                media.updatePlaybackState(p.playing, p.positionMs)
            }
        }
        installGmMediaControls()

        // Cluster service is gated by user preference (default ON). When disabled,
        // the CarAppService component is disabled so Templates Host won't bind it.
        _clusterManager?.release()
        _clusterManager = null
        val clusterEnabled = context?.let { ctx ->
            try {
                kotlinx.coroutines.runBlocking {
                    AppPreferences.getInstance(ctx).clusterNavigation.first()
                }
            } catch (e: Exception) {
                OalLog.w(TAG, "Failed to read clusterNavigation pref: ${e.message}")
                AppPreferences.DEFAULT_CLUSTER_NAVIGATION
            }
        } ?: false
        if (clusterEnabled) {
            _clusterManager = context?.let { com.leaplink.app.cluster.ClusterManager(it) }
            _clusterManager?.setClusterEnabled(true)
            // Proactively launch cluster binding — Templates Host on GM doesn't auto-discover
            // the service via intent filter; it requires CarAppActivity to be launched first.
            _clusterManager?.launchClusterBinding()
            OalLog.i(TAG, "Cluster manager initialized and binding launched")
        } else {
            // Disable the component so Templates Host won't try to bind it on next boot.
            context?.let { ctx ->
                try {
                    com.leaplink.app.cluster.ClusterManager(ctx).setClusterEnabled(false)
                } catch (e: Exception) {
                    OalLog.w(TAG, "Failed to disable cluster component: ${e.message}")
                }
            }
            OalLog.i(TAG, "Cluster service disabled by user preference")
        }

        // Create diagnostics (local-only)
        _remoteDiagnostics = RemoteDiagnosticsImpl()
        DiagnosticLog.instance = _remoteDiagnostics

        val startupOutcome = kotlinx.coroutines.CompletableDeferred<Unit>()
        val newObserveJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            // Watch for decoder errors
            decoderWatchJob?.cancel()
            decoderWatchJob = launch { watchDecoderState() }

            // Watch for IDR starvation
            keyframeWatchJob?.cancel()
            keyframeWatchJob = launch { watchKeyframeNeeds() }

            // Watch for video-arrival stall (frames stop coming entirely)
            videoStallWatchJob?.cancel()
            // IO, not Main. This watchdog calls into the native session
            // (requestKeyframe -> nativeRequestKeyframe), and SessionManager's
            // scope is Dispatchers.Main. Measured 2026-08-11 09:13:44: the
            // watchdog escalated to forceReconnect, which began tearing the
            // native session down on IO, and the main thread's next native call
            // blocked behind that teardown for 16.4 seconds — ANR, tombstone,
            // app restart. Nothing on the main thread should enter JNI.
            videoStallWatchJob = launch(kotlinx.coroutines.Dispatchers.IO) { watchVideoStall() }

            // Watch call state for mic purpose routing
            callStateJob?.cancel()
            callStateJob = launch { watchCallState() }

            // Start direct mode session. Re-run WPP admission on this exact
            // serialized coroutine immediately before the destructive owner
            // transition; the caller may have suspended while reading settings
            // or waiting for its render rectangle.
            try {
                // Register before final admission so the same rollback block
                // owns both registration and unregistration.
                registerScreenReceiver()
                if (isDebuggableBuild()) registerDebugReceiver()
                val finalWppRejection = currentWppRearmRejection(wppRearmSource, stage = "final")
            if (finalWppRejection != null) {
                OalLog.i(TAG, "WPP rearm rejected: source=$wppRearmSource " +
                    "reason=$finalWppRejection")
                stopWhileLifecycleLocked(cancelObserveJob = false)
                startupOutcome.complete(Unit)
                return@launch
            }
                startSession(directTransport, wppInterfaceName, hotspotSsid, hotspotPassword,
                    videoAutoNegotiate, codecPreference, aaResolution, aaDpi, aaAutoDpi,
                    aaWidthMargin, aaHeightMargin, aaPixelAspect, aaTargetLayoutWidthDp,
                    aaViewingDistanceMm, aaDecoderAdditionalDepth, aaAutoMargins,
                    videoFps,
                    driveSide, hideClock, hideSignal, hideBattery, scalingMode,
                    manualIpAddress,
                    safeAreaTop, safeAreaBottom, safeAreaLeft, safeAreaRight,
                    galVersion, wppRearmSource, transportStartGeneration)
                startupOutcome.complete(Unit)
            } catch (e: Exception) {
                wppRearmSource?.let { source ->
                    OalLog.e(TAG, "WPP rearm outcome: source=$source " +
                        "ownerInstalled=false error=${e.message}")
                }
                startupOutcome.completeExceptionally(e)
            }
        }
        newObserveJob.invokeOnCompletion { cause ->
            if (!startupOutcome.isCompleted) {
                startupOutcome.completeExceptionally(
                    cause ?: IllegalStateException("session start ended before reporting outcome"),
                )
            }
        }
        observeJob = newObserveJob
        newObserveJob.start()

        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            startupOutcome.await()
        }
        } catch (e: Exception) {
            rollbackLifecycleFailure("start", e)
            throw e
        }
        }
        } finally {
            startMutex.unlock()
        }
    }

    private suspend fun startSession(
        directTransport: String, wppInterfaceName: String,
        hotspotSsid: String, hotspotPassword: String,
        videoAutoNegotiate: Boolean = true, codec: String = "h264",
        aaResolution: String = "1080p", aaDpi: Int = 160, aaAutoDpi: Boolean = true,
        aaWidthMargin: Int = 0, aaHeightMargin: Int = 0, aaPixelAspect: Int = -1,
        aaTargetLayoutWidthDp: Int = 0,
        aaViewingDistanceMm: Int = 0, aaDecoderAdditionalDepth: Int = 0,
        aaAutoMargins: Boolean = true,
        videoFps: Int = 60,
        driveSide: String = "left",
        hideClock: Boolean = false, hideSignal: Boolean = false, hideBattery: Boolean = false,
        scalingMode: String = "letterbox",
        manualIpAddress: String? = null,
        safeAreaTop: Int = 0, safeAreaBottom: Int = 0, safeAreaLeft: Int = 0, safeAreaRight: Int = 0,
        galVersion: String = AppPreferences.DEFAULT_GAL_VERSION,
        wppRearmSource: String? = null,
        transportStartGeneration: Long,
    ) {
        if (context != null && !com.leaplink.app.access.VinAccess.allowed) {
            OalLog.w(TAG, "AA session blocked: VIN not authorized")
            return
        }
        aasdkSession?.stop()
        _transportMode.value = directTransport
        val ctx = context
        if (ctx == null) {
            wppRearmSource?.let { source ->
                OalLog.e(TAG, "WPP rearm outcome: source=$source " +
                    "ownerInstalled=false error=context-missing")
            }
            return
        }
        // As margens e o DPI saem do quadro medido. Na abertura a frio a primeira
        // medida chega antes das barras do sistema serem descontadas; esperar o
        // quadro assentar evita pedir ao celular a tela inteira (ver
        // renderRectChangedAtMs). Parado há tempo, volta na hora.
        if (!awaitRenderRect(timeoutMs = 1_500)) {
            OalLog.w(TAG, "Render rect not settled — negotiating with the window size")
        }
        // Discovery policy belongs to this immutable session settings snapshot,
        // not to live DataStore edits made while an older session is still active.
        com.leaplink.app.transport.PhoneDiscovery.getInstance(ctx)
            .setInterfaceConstraint(
                wppInterfaceName.takeIf { directTransport == AppPreferences.DIRECT_TRANSPORT_WPP },
            )

        // Map resolution string to pixel dimensions. Strings are the AA
        // VideoCodecResolutionType enum values; portrait variants use the
        // `_p` suffix to distinguish from the same-pixel-count landscape
        // tier (e.g. 1080p = 1920×1080 vs 1080p_p = 1080×1920).
        val (resW, resH) = when (aaResolution) {
            "480p" -> 800 to 480
            "720p" -> 1280 to 720
            "1440p" -> 2560 to 1440
            "4k" -> 3840 to 2160
            "720p_p" -> 720 to 1280
            "1080p_p" -> 1080 to 1920
            "1440p_p" -> 1440 to 2560
            "4k_p" -> 2160 to 3840
            else -> 1920 to 1080 // "1080p" default
        }

        // Get BT MAC — BluetoothAdapter.getAddress() returns 02:00:00:00:00:00
        // on Android 8+ due to privacy. Try Settings.Secure first, then adapter.
        // GM AAOS returns literal "None" for missing properties. Some builds
        // refuse both: in that case the user can paste a real MAC into the
        // BT MAC override setting, which takes precedence over auto-detect.
        var btMac = ""
        try {
            val override = kotlinx.coroutines.runBlocking {
                AppPreferences.getInstance(ctx).btMacOverride.first().trim()
            }
            if (override.isNotEmpty()
                && override != "02:00:00:00:00:00"
                && !override.equals("none", ignoreCase = true)) {
                btMac = override.uppercase().replace('-', ':')
                OalLog.i(TAG, "BT MAC override in use: $btMac")
            }
        } catch (_: Exception) {}
        if (btMac.isEmpty()) {
            try {
                btMac = android.provider.Settings.Secure.getString(
                    ctx.contentResolver, "bluetooth_address") ?: ""
            } catch (_: Exception) {}
        }
        if (btMac.isEmpty() || btMac == "02:00:00:00:00:00"
            || btMac.equals("none", ignoreCase = true)) {
            btMac = ""
            try {
                @Suppress("MissingPermission")
                val btAdapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                // LOCAL_MAC_ADDRESS is optional on OEM builds; the catch below
                // preserves the empty-address fallback when access is denied.
                @android.annotation.SuppressLint("MissingPermission")
                val addr = btAdapter?.address ?: ""
                if (addr != "02:00:00:00:00:00"
                    && !addr.equals("none", ignoreCase = true)) btMac = addr
            } catch (_: Exception) {}
        }
        OalLog.i(TAG, "BT MAC for SDR: ${if (btMac.isNotEmpty()) btMac else "(none)"}")

        // One-line capability probe for picture-in-picture.
        //
        // PiP would be a better answer to "I switched apps and came back" than
        // any reconnect logic: the session would never be torn down at all. But
        // it is an OPTIONAL platform feature and automotive builds have
        // historically not shipped it. Rather than infer it from the Android
        // version, ask this head unit and record the answer in the log we already
        // collect, so the decision is made on evidence from the actual vehicle.
        runCatching {
            val pm = context?.packageManager ?: return@runCatching
            val pip = pm.hasSystemFeature(
                android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)
            val freeform = pm.hasSystemFeature(
                android.content.pm.PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT)
            OalLog.i(TAG, "Windowing support: pictureInPicture=$pip " +
                    "freeform=$freeform sdk=${android.os.Build.VERSION.SDK_INT}")
        }.onFailure { OalLog.w(TAG, "Windowing probe failed: ${it.message}") }

        // Vehicle identity from VHAL.
        val vd = _vehicleDataForwarder?.latestVehicleData?.value
        val driverPos = if (driveSide == "right") 1 else 0

        // Fuel types and EV connector types from VHAL — needed for phone to
        // recognize this as an EV and request sensor type 23 (VehicleEnergyModel)
        val fuelTypes = vd?.fuelTypes ?: emptyList()
        val evConnectorTypes = vd?.evConnectorTypes ?: emptyList()
        OalLog.i(TAG, "SDR fuel=$fuelTypes ev_conn=$evConnectorTypes")

        // Auto-compute pixel_aspect_ratio for non-16:9 displays (crop mode).
        //
        // HISTORICAL NOTE: We used to compute pixel_aspect from display vs
        // video AR, hoping the phone would pre-shrink its UI horizontally so
        // a downstream non-uniform stretch would round circles back out. This
        // does not work — the phone ignores pixel_aspect_ratio_e4. GM's own
        // implementation hardcodes 10000 (= 1.0) on every config and instead
        // reserves UI chrome via width_margin/height_margin and lets the
        // car compositor scale the codec frame uniformly into the panel rect.
        //
        // We now mirror GM:
        //   - Default pixel_aspect = 10000 (1.0, square pixels).
        //   - User can manually override via the Pixel Aspect setting if a
        //     specific phone version actually responds to non-1.0 values.
        //   - The actual aspect-ratio fix is the Crop-mode margin-zoom render
        //     in ProjectionScreen: SurfaceView is inflated past the parent
        //     so codec margin pixels clip off-screen and the inner content
        //     rect lands on the panel with uniform square-pixel scaling.
        //
        // Manual margin and pixel_aspect overrides are still respected.
        val computedWidthMargin: Int = aaWidthMargin
        val computedHeightMargin: Int = aaHeightMargin
        val computedPixelAspect: Int = when {
            aaPixelAspect > 0 -> aaPixelAspect    // explicit manual override
            aaPixelAspect == 0 -> 0               // explicit "off" (omit field)
            else -> 10000                         // -1 (auto) → GM-default 1.0
        }

        // Per-tier DPI: in manual mode (single tier), compute DPI from target dp width
        // so the user doesn't have to do the math. In auto-negotiate, C++ handles it.
        val computedTargetLayoutWidthDp: Int
        val effectiveDpi: Int
        if (aaTargetLayoutWidthDp > 0 && !videoAutoNegotiate) {
            // Manual mode with target: compute DPI for the selected tier
            effectiveDpi = maxOf((resW * 160) / aaTargetLayoutWidthDp, 80)
            computedTargetLayoutWidthDp = 0 // C++ doesn't need it — single tier
            OalLog.i(TAG, "Per-tier DPI (manual): ${resW}px / ${aaTargetLayoutWidthDp}dp → DPI $effectiveDpi")
        } else if (aaAutoDpi) {
            // Mirror GM's GALDisplayManager.getScaledDensity:
            //   fWidth = renderRectWidthPx / (codecW - widthMargin)
            //   density = round(panelDpi / fWidth)
            // This makes AA UI elements come out the same physical size as
            // native AAOS apps on the same panel, regardless of:
            //   - panel aspect ratio (margins absorb the AR difference),
            //   - displayMode (renderRect shrinks for system_ui_visible),
            //   - chosen codec resolution (math uses the live codec dims).
            // Falls back to user's [aaDpi] when the renderer hasn't yet
            // reported a render rect (first connect before composition).
            val rrW = renderRectWPx
            val rrH = renderRectHPx
            val pDpi = if (panelDensityDpi > 0) panelDensityDpi else
                ctx.resources.displayMetrics.densityDpi
            // Auto negotiation advertises several codec widths. A single DPI
            // for all of them changes AA's logical width when Gearhead picks a
            // different tier (for example 1440p -> 4K). Preserve the measured
            // panel layout width and let native service discovery derive one
            // density per advertised tier.
            val autoLayoutWidthDp = when {
                aaTargetLayoutWidthDp > 0 -> aaTargetLayoutWidthDp
                videoAutoNegotiate -> AutoDpiPolicy.layoutWidthDp(rrW, pDpi)
                else -> 0
            }
            // Use the inner rect at the picked codec tier so margins are
            // accounted for. Same formula as MarginAutoCalc / C++ side.
            val (autoWm, autoHm) = if (rrW > 0 && rrH > 0) {
                // Use the actual render rect, not the panel rect, so
                // system_ui_visible mode (where the rect is smaller) gives
                // a different DPI than fullscreen.
                com.leaplink.app.video.MarginAutoCalc.compute(resW, resH, rrW, rrH)
            } else 0 to 0
            val innerW = (resW - (if (computedWidthMargin > 0) computedWidthMargin else autoWm)).coerceAtLeast(1)
            val auto = if (rrW > 0 && innerW > 0 && pDpi > 0) {
                val fWidth = rrW.toFloat() / innerW.toFloat()
                if (fWidth > 0f) (pDpi / fWidth).toInt().coerceAtLeast(96) else aaDpi
            } else aaDpi
            effectiveDpi = auto
            computedTargetLayoutWidthDp = if (videoAutoNegotiate && autoLayoutWidthDp > 0) {
                autoLayoutWidthDp
            } else {
                aaTargetLayoutWidthDp
            }
            if (rrW <= 0) {
                // Say so, loudly. Auto-DPI is on but the renderer has not
                // measured yet, so this silently shipped the MANUAL value to the
                // phone and the whole UI came up at the wrong scale. Measured
                // 2026-08-11: the first two sessions after launch sent dpi=175,
                // every later one sent the correct auto value of 131 — and the
                // only difference was whether Compose had run by then.
                OalLog.w(TAG, "Auto-DPI requested but the render rect is not " +
                        "measured yet — falling back to manual $aaDpi. Will " +
                        "re-apply once the renderer reports.")
            } else {
                OalLog.i(TAG, "Auto-DPI: renderRect=${rrW}x${rrH} panelDpi=$pDpi " +
                        "innerW=$innerW → baseDpi=$effectiveDpi " +
                        "perTierLayoutDp=$computedTargetLayoutWidthDp " +
                        "(user manual=$aaDpi ignored)")
            }
        } else {
            // Manual: user picked the DPI; honour exactly.
            effectiveDpi = aaDpi
            // O DPI escolhido vale para a resolução configurada; se o celular escolher
            // outra (o sem fio escolhe 1280×720), o DPI acompanha a resolução, com a
            // mesma largura em dp. DPI alto em resolução baixa dobrava o tamanho de tudo
            // (Fabio, 26/10/2026: 300 em 720p). Voltou depois do e3679a7 (24/10).
            computedTargetLayoutWidthDp = if (aaTargetLayoutWidthDp <= 0 && videoAutoNegotiate && aaDpi > 0) {
                (resW * 160) / aaDpi
            } else {
                aaTargetLayoutWidthDp
            }
            OalLog.i(TAG, "Manual DPI: $effectiveDpi layoutDp=$computedTargetLayoutWidthDp")
        }
        com.leaplink.app.video.ProjectionDensity.publish(effectiveDpi, computedTargetLayoutWidthDp)

        OalLog.i(TAG, "SDR AR config: scalingMode=$scalingMode marginW=$computedWidthMargin marginH=$computedHeightMargin pixelAspectE4=$computedPixelAspect")

        // Panel dims sent to C++ — these drive (a) landscape-vs-portrait
        // codec tier selection in auto-negotiate, and (b) per-tier
        // auto-margin calc.
        //
        // We send the LIVE RENDER RECT here, not the full panel. The
        // renderer (ProjectionScreen Crop mode) uses the same render rect
        // to compute its zoom factor; so by feeding both ends the same
        // rectangle, the codec margin AA bakes in matches what the
        // renderer crops away. In `system_ui_visible` mode this means the
        // C++ side computes margins for the chrome-free rect (e.g.
        // 2914×919), giving AA the right amount of unusable area at the
        // bottom of the codec frame so its dock/status stays visible. In
        // `fullscreen_immersive` mode renderRect equals the panel.
        //
        // Falls back to WindowManager when the renderer hasn't reported
        // yet (first connect before composition); mostly harmless because
        // a reconnect happens on first user action and the render rect is
        // populated by then.
        // Desde 15/10/2026 o Android Auto negocia para o PAINEL INTEIRO, nao
        // para o quadro entre as barras: o celular desenha a tela cheia e,
        // com as barras visiveis, a parte escondida vira content_insets ao
        // vivo ([setAaHiddenInsets]). Assim alternar a tela cheia nao exige
        // renegociar o video — antes a margem ficava presa ao modo em que a
        // sessao abriu, e a outra metade mostrava faixa preta ou UI cortada.
        // Display 0 explicito: o contexto da aplicacao segue o painel do
        // motorista (display 2) quando ele esta aberto.
        val fullPanel = if (AA_NEGOTIATE_FULL_PANEL) {
            com.leaplink.app.video.MainDisplay.size(ctx)
        } else null
        val (panelW, panelH) = if (fullPanel != null) {
            fullPanel
        } else if (renderRectWPx > 0 && renderRectHPx > 0) {
            renderRectWPx to renderRectHPx
        } else try {
            com.leaplink.app.video.MainDisplay.size(ctx) ?: (0 to 0)
        } catch (_: Exception) {
            0 to 0
        }
        OalLog.i(TAG, "Panel dims: ${panelW}x${panelH} (mode=$lastDisplayMode)")
        val (protocolTouchW, protocolTouchH) = AutoVideoTouchPolicy.resolve(
            autoNegotiate = videoAutoNegotiate,
            codec = codec,
            panelWidth = panelW,
            panelHeight = panelH,
            selectedWidth = resW,
            selectedHeight = resH,
        )
        OalLog.i(
            TAG,
            "Protocol touchscreen: ${protocolTouchW}x${protocolTouchH} " +
                "autoNeg=$videoAutoNegotiate selected=${resW}x${resH}",
        )

        val session = AasdkSession(scope, ctx)
        // Cada sessão nativa nova recebe as margens de novo (o celular de agora não as viu).
        // Espera o vídeo começar, como no envio normal, que vinha ~1 s depois do início.
        session.onNativeSessionStarted = {
            // Decodificador novo para o vídeo desta sessão (ver MediaCodecDecoder.endStream).
            if (aasdkSession === session) endAndroidAutoVideo("sessão nova do Android Auto")
            scope.launch {
                kotlinx.coroutines.delay(1_500)
                lastHiddenInsets?.let { (hidden, mode) ->
                    if (aasdkSession === session) setAaHiddenInsets(hidden[0], hidden[1], hidden[2], hidden[3], mode)
                }
            }
        }
        // A sessão acabou (o cabo saiu, o celular encerrou): o decodificador dela não fica
        // aberto esperando uma reconexão que pode ser de outro protocolo.
        session.onNativeSessionStopped = {
            if (aasdkSession === session) endAndroidAutoVideo("sessão do Android Auto terminou")
        }
        val streamMuted = runCatching {
            audioManager?.isStreamMute(AudioManager.STREAM_MUSIC) ?: false
        }.getOrDefault(false)
        session.primeHeadUnitMuted(
            GmMediaControlPolicy.effectiveMuted(
                masterMuted = lastKnownMasterMuted,
                streamMuted = streamMuted,
            ),
        )
        session.transportMode = directTransport
        session.wppInterfaceName = wppInterfaceName
        // Effective AA content_insets:
        //  - In `system_ui_visible` mode, the SurfaceView is already inside
        //    the chrome-free area (Compose padding handles it), so AA's
        //    content_insets must be 0 — pushing values would double-shrink
        //    the UI inside an already-shrunk surface. The user's safe-area
        //    pref is preserved in DataStore but ignored in this mode.
        //  - In `fullscreen_immersive` mode the user's pref applies (this
        //    is where curved-corner padding lives, since AAOS doesn't
        //    surface curves through WindowInsets).
        userSafeArea = intArrayOf(safeAreaTop, safeAreaBottom, safeAreaLeft, safeAreaRight)
        val applyUserSafeArea = lastDisplayMode != "system_ui_visible"
        val effSafeTop = if (applyUserSafeArea) safeAreaTop else 0
        val effSafeBottom = if (applyUserSafeArea) safeAreaBottom else 0
        val effSafeLeft = if (applyUserSafeArea) safeAreaLeft else 0
        val effSafeRight = if (applyUserSafeArea) safeAreaRight else 0
        OalLog.i(TAG, "Effective AA content_insets: top=$effSafeTop bottom=$effSafeBottom " +
                "left=$effSafeLeft right=$effSafeRight (mode=$lastDisplayMode, " +
                "userPref=$safeAreaTop/$safeAreaBottom/$safeAreaLeft/$safeAreaRight)")

        session.manualIpAddress = manualIpAddress
        session.sdrConfig = AasdkSdrConfig(
            videoWidth = resW,
            videoHeight = resH,
            videoFps = com.leaplink.app.video.ProjectionFrameRate.capAndroidAuto(videoFps),
            videoDpi = effectiveDpi,
            marginWidth = computedWidthMargin,
            marginHeight = computedHeightMargin,
            pixelAspectE4 = computedPixelAspect,
            btMacAddress = btMac,
            vehicleMake = vd?.carMake ?: AasdkSdrConfig.DEFAULT_VEHICLE_MAKE,
            vehicleModel = vd?.carModel ?: AasdkSdrConfig.DEFAULT_VEHICLE_MODEL,
            vehicleYear = vd?.carYear ?: "2024",
            driverPosition = driverPos,
            hideClock = hideClock,
            hideSignal = hideSignal,
            hideBattery = hideBattery,
            headUnitMicrophone = micSource == "car",
            autoNegotiate = videoAutoNegotiate,
            videoCodec = codec,
            galVersion = galVersion,
            // realDensity removed — interferes with pixel_aspect_ratio_e4 on some AA versions
            safeAreaTop = effSafeTop,
            safeAreaBottom = effSafeBottom,
            safeAreaLeft = effSafeLeft,
            safeAreaRight = effSafeRight,
            targetLayoutWidthDp = computedTargetLayoutWidthDp,
            fuelTypes = fuelTypes.map { it }.toIntArray(),
            evConnectorTypes = evConnectorTypes.map { it }.toIntArray(),
            viewingDistanceMm = aaViewingDistanceMm,
            decoderAdditionalDepth = aaDecoderAdditionalDepth,
            panelWidth = panelW,
            panelHeight = panelH,
            autoMargins = aaAutoMargins,
            clusterVideo = context?.let { com.leaplink.app.cluster.panel.PanelMapAndroidAuto.shouldAnnounce(it) } == true,
        )
        _touchWidth.value = protocolTouchW
        _touchHeight.value = protocolTouchH
        _effectiveDpi.value = effectiveDpi

        adoptSessionOwnership(session)
        // Same surface guarantee for transport restarts, which reuse the decoder
        // and so never trigger onDecoderCreated.
        // A transport restart can begin a native session without re-running the
        // full setup, so make sure a decoder exists rather than assuming one does.
        // Surface slow wireless startup phases on the projection screen.
        com.leaplink.app.transport.bluetooth.AaWirelessBtControl.onStatus = { msg ->
            if (_sessionState.value != SessionState.STREAMING) {
                _statusMessage.value = msg
            }
        }
        session.onNativeSessionStarting = {
            prepareNativeSessionStart(session)
        }
        com.leaplink.app.transport.bluetooth.AaWirelessBtControl.sessionIsStreaming = {
            sessionState.value == SessionState.STREAMING
        }

        // Let the Bluetooth handshake dial the companion the instant it selects
        // the loopback endpoint. Waiting until session start is too early — the
        // companion's address is not known yet — and any later is too late, since
        // Android Auto connects to the proxy within about two seconds of the
        // handshake completing.
        com.leaplink.app.transport.bluetooth.AaWirelessBtControl.onCompanionSelected =
            if (com.leaplink.app.FeatureFlags.WAA_DIRECT) null
            else { ip -> if (ip.isNotBlank()) session.dialCompanion(ip) }
        // Answer the phone's SensorStartRequest with current vehicle state.
        // Without this, a parked car never sends driving status and the phone
        // stays FULLY_RESTRICTED (no Maps keyboard). Issue #61.
        session.onSensorSubscribedListener = { type -> onPhoneSubscribedSensor(type) }
        // Reset the mirrored reconnect counter at session boundary. The
        // per-session collector below will republish updates as they fire.
        _reconnectAttempt.value = 0

        // Observe session state
        scope.launch {
            session.connectionState.collect { connState ->
                val reportedState = connState.toSessionState()
                val attempt = _reconnectAttempt.value
                val isCurrent = synchronized(sessionStateLock) {
                    if (aasdkSession !== session) {
                        false
                    } else {
                        val currentState = _sessionState.value
                        val startStreamingServices = shouldStartStreamingServices(
                            currentState,
                            reportedState,
                        )
                        reconcileTransportSessionState(currentState, reportedState).also {
                            _sessionState.value = it
                            // Sessao que caiu ou esta subindo nunca esta pausada:
                            // a nativa manda VIDEO_FOCUS_PROJECTED logo depois do
                            // setup, sem avisar a tela. Sem isto a "Projecao
                            // pausada" sobrevivia a um Reconectar e escondia a
                            // sessao nova. By fmuniz.
                            if (it == SessionState.IDLE || it == SessionState.CONNECTING) {
                                _projectionFocused.value = true
                            }
                            _statusMessage.value = when (it) {
                                SessionState.IDLE ->
                                    if (attempt > 0) "Reconnecting (attempt $attempt)…"
                                    else when (directTransport) {
                                        "usb" -> "USB: ${UsbConnectionManager.status.value}"
                                        else -> "Searching for phone…"
                                    }
                                SessionState.CONNECTING ->
                                    if (attempt > 0) "Reconnecting (attempt $attempt)…"
                                    else "Phone connecting..."
                                SessionState.CONNECTED -> "Handshake..."
                                SessionState.STREAMING -> "Streaming"
                                SessionState.ERROR ->
                                    if (attempt > 0) "Reconnecting (attempt $attempt)…"
                                    else "Error"
                            }
                        }
                        if (startStreamingServices) startStreamingServicesLocked(session)
                        true
                    }
                }
            }
        }

        bindSessionCollectors(session)

        // Observe USB status (only in usb mode)
        if (directTransport == "usb") {
            scope.launch {
                UsbConnectionManager.status.collect { usbStatus ->
                    if (_sessionState.value == SessionState.IDLE) {
                        _statusMessage.value = "USB: $usbStatus"
                    }
                }
            }
        }

        if (currentTransportStartGeneration() != transportStartGeneration) {
            throw IllegalStateException("Session start interrupted before transport creation")
        }
        session.start()
        if (currentTransportStartGeneration() != transportStartGeneration) {
            session.cancelPendingWppTransportStart("lifecycle interrupt")
            throw IllegalStateException("Session start interrupted during transport creation")
        }
        if (directTransport == AppPreferences.DIRECT_TRANSPORT_WPP &&
            !session.awaitWppTransportReady()
        ) {
            throw IllegalStateException(
                "Selected WPP interface '$wppInterfaceName' did not bind; admission withheld",
            )
        }
        // Publish SDP only after this exact protocol owner has installed all
        // callbacks and bound its transport. This closes the cold-start and
        // USB→WPP preference races without delaying native negotiation itself.
        val ownerToken = installWirelessSessionAdmissionIfCurrent(
            directTransport,
            wppInterfaceName,
            transportStartGeneration,
        ) ?: throw IllegalStateException("Session start interrupted before admission")
        wppRearmSource?.let { source ->
            val ownerInstalled = AaWirelessBtControl.isCurrentSessionOwner(ownerToken)
            val message = "WPP rearm outcome: source=$source " +
                "ownerInstalled=$ownerInstalled"
            if (ownerInstalled) OalLog.i(TAG, message) else OalLog.e(TAG, message)
        }
        com.leaplink.app.wake.PreWakeMonitor.reportSessionReady("admission-ready")
        OalLog.i(TAG, "aasdk JNI session started ($directTransport transport)")
    }

    private fun prepareNativeSessionStart(session: AasdkSession): Boolean {
        val admitted = synchronized(sessionStateLock) {
            if (retiringAasdkSession === session) {
                false
            } else {
                if (aasdkSession !== session) {
                    OalLog.i(TAG, "Re-adopting the session after a transport restart — " +
                            "without this, touch input and sensor data are silently dropped")
                }
                adoptSessionOwnership(session)
                true
            }
        }
        if (!admitted) {
            OalLog.i(TAG, "Rejecting native start while this session is retiring")
            return false
        }

        // A replacement native generation must receive a fresh effective mute
        // state after its control and input channels reach STREAMING.
        synchronized(gmMediaControlLock) { lastDeliveredHuMuted = null }

        ensureVideoDecoder()
        ensureAudioPlayer()
        // This admission is Android Auto only: do not retain a prior WCP reserve.
        // Reserva limitada nos dois: cabo com o alvo do AA por cabo e o perfil de cabo;
        // sem fio com o alvo do AA sem fio e o teto do WCP.
        runCatching {
            if (session.transportMode == "usb") _audioPlayer?.setWiredMedia(
                com.leaplink.app.audio.AndroidAutoWiredAudioSettings.targetMs)
            else _audioPlayer?.setWirelessAndroidAutoMedia(
                com.leaplink.app.audio.AndroidAutoWirelessAudioSettings.targetMs)
        }.onFailure { OalLog.w(TAG, "AA media buffer policy kept from the previous session: ${it.message}") }
        session.beginSessionGeneration()
        bindSessionCollectors(session)
        OalLog.i(TAG, "Native session dependencies ready: " +
                "decoder=${_videoDecoder != null} surface=${lastKnownSurface != null} " +
                "audio=${_audioPlayer != null} session=current collectors=bound")
        return true
    }

    /** Must be called while holding [sessionStateLock] for the exact current session. */
    private fun startStreamingServicesLocked(session: AasdkSession) {
        ensureVehicleDataForwarder()
        _imuForwarder?.start()
    }

    /**
     * Tell the phone we are going away, then stop.
     *
     * Sends the Android Auto protocol ByeBye so the phone treats this as a clean,
     * expected teardown instead of waiting out its ~9s ping timeout and then
     * assuming it drove out of range. Use for EXPECTED disconnects — ignition
     * off, user exit — never for error paths, where the link is already gone.
     *
     * The native call returns immediately and completes the transport teardown on
     * its own worker once the ByeBye is acknowledged (or [timeoutMs] elapses), so
     * we must NOT call [stop] synchronously here — that would close the socket out
     * from under the frame we just queued and defeat the whole point. Instead we
     * let the ByeBye settle, then run the Kotlin-side cleanup (decoders, audio,
     * forwarders), which is safe to do after the native session has gone.
     */
    fun shutdownGracefully(reason: String, timeoutMs: Int = BYEBYE_TIMEOUT_MS) {
        val dispatched = runCatching {
            aasdkSession?.shutdownGracefully(reason, timeoutMs) ?: error("no active session")
        }.onFailure {
            OalLog.w(TAG, "ByeBye dispatch failed (${it.message}) — stopping immediately")
        }.isSuccess

        if (!dispatched) {
            scope.launch { stop() }
            return
        }

        scope.launch {
            // Give the ByeBye its bounded window to flush and be acknowledged.
            // The native watchdog uses the same budget, so by the time this
            // returns the native session has already torn itself down.
            delay(timeoutMs.toLong())
            stop()
        }
    }

    /**
     * Dial a companion at [ip] on the live session, without restarting it.
     *
     * Used by the phone picker in WPP mode: the user tapping a phone must be able
     * to recover a stuck session, and restarting would destroy the socket the
     * phone is about to connect to.
     */
    fun dialCompanionNow(ip: String) {
        val session = aasdkSession
        if (session == null) {
            OalLog.w(TAG, "No active session — cannot dial $ip")
            return
        }
        session.dialCompanion(ip)
    }

    /**
     * "Encerrar projeção" das configurações. Com o Android Auto projetando, o
     * celular recebe o ByeBye antes de o cano fechar — o mesmo fim do "Sair" no
     * app do AA: a sessão termina como intencional, sem esperar o ping morrer
     * (~10 s) nem armar a reconexão automática. Depois o árbitro trava e quem
     * projeta desmonta.
     */
    fun endProjectionByUser() {
        val aa = aasdkSession?.takeIf {
            ProjectionArbiter.isHeldBy(ProjectionArbiter.Owner.ANDROID_AUTO) || androidAutoWirelessLive
        }
        if (aa == null) {
            ProjectionArbiter.stopByUser()
            return
        }
        ProjectionArbiter.beginUserStop()
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            OalLog.i(TAG, "User ended the projection — saying goodbye to the phone first")
            runCatching { aa.endByUser(BYEBYE_TIMEOUT_MS) }
                .onFailure { OalLog.w(TAG, "ByeBye before user stop failed: ${it.message}") }
            kotlinx.coroutines.delay(BYEBYE_TIMEOUT_MS.toLong())
            ProjectionArbiter.stopByUser()
        }
    }

    suspend fun stop() {
        interruptPendingTransportStart("stop")
        startMutex.lock()
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                lifecycleGeneration += 1L
                stopWhileLifecycleLocked()
            }
        } finally {
            startMutex.unlock()
        }
    }

    private suspend fun stopWhileLifecycleLocked(cancelObserveJob: Boolean = true) {
        detachProcessVehicleSession()
        clearWirelessSessionAdmission()
        // Let another phone claim the session. Without this the first phone to
        // dial holds it until the app restarts, so a second phone in the car can
        // never connect even after the first one leaves.
        com.leaplink.app.transport.bluetooth.AaWirelessBtControl.releaseActivePhone()

        unregisterScreenReceiver()
        unregisterDebugReceiver()
        if (cancelObserveJob) observeJob?.cancelAndJoin()
        observeJob = null
        decoderWatchJob?.cancelAndJoin()
        decoderWatchJob = null
        keyframeWatchJob?.cancelAndJoin()
        keyframeWatchJob = null
        videoStallWatchJob?.cancelAndJoin()
        videoStallWatchJob = null
        callStateJob?.cancelAndJoin()
        callStateJob = null
        // Revoke ownership before cancelling collectors or stopping retained
        // producers. A PhoneConnected callback already executing cannot be
        // cancelled mid-body; the shared lock makes it either finish its starts
        // before this teardown (which then stops them), or observe a stale owner
        // and do nothing afterward.
        val retiringSession = synchronized(sessionStateLock) {
            val current = revokeSessionOwnershipLocked()
            _sessionState.value = SessionState.IDLE
            _projectionFocused.value = true
            _statusMessage.value = "Disconnected"
            current
        }
        sessionCollectors?.cancel()
        sessionCollectors = null
        stopRetiringSession(retiringSession)
        if (stopCarPlayBeforeReleasingMedia()) {
            _videoDecoder?.release()
            _audioPlayer?.release()
        } else {
            // O CarPlay não terminou no prazo: soltar agora seria liberar o codec e o
            // AudioTrack debaixo de quem ainda os usa. Ficam aposentados (sem release)
            // e a próxima sessão cria outros.
            OalLog.w(TAG, "Global stop: CarPlay did not finish within ${CARPLAY_STOP_TIMEOUT_MS}ms — " +
                "retiring the shared decoder/audio without releasing them")
            releaseRetiredMediaLater(_videoDecoder, _audioPlayer)
        }
        _videoDecoder = null
        _audioPlayer = null
        _micCaptureManager?.release()
        _micCaptureManager = null
        _hfpPresence?.stop()
        _hfpPresence = null
        // The process VHAL owner remains subscribed across session teardown.
        _imuForwarder?.stop()
        _imuForwarder = null
        forecastExpiryJob?.cancel()
        forecastExpiryJob = null
        _vehicleEnergyForecast.value = null
        _navigationDisplay.clear()
        ClusterNavigationState.clear()
        // Do NOT release the MediaSession — it's the process-wide singleton and
        // the GM cluster is bound to its token. Just reset the now-playing tile
        // to idle so we don't keep showing the disconnected phone's track. The
        // reference is left intact; the next start() reuses the same singleton.
        _mediaSessionManager?.resetToIdle()
        lastMediaMetadata = null
        lastMediaPlaybackState = null
        _clusterManager?.release()
        _clusterManager = null
        DiagnosticLog.instance = null
        _remoteDiagnostics = null
        _phoneBatteryLevel.value = null
        _phoneBatteryCritical.value = false
        _voiceSessionActive.value = false
        _phoneSignalStrength.value = null
    }

    /**
     * Reconnect the AA session with new SDR/settings without tearing down
     * component islands (audio, mic, VHAL, IMU, cluster, diagnostics).
     *
     * Only the AA protocol session is restarted — the phone will reconnect
     * and renegotiate SDR with the new parameters. File logging, TCP log
     * streaming, telemetry, and all sensor forwarders stay alive.
     *
     * Falls back to full [start] if component islands haven't been initialized yet.
     */
    suspend fun reconnect(
        codecPreference: String = "h264",
        micSourcePreference: String = "car",
        scalingMode: String = "letterbox",
        directTransport: String = "hotspot",
        wppInterfaceName: String = AppPreferences.DEFAULT_WPP_AP_INTERFACE,
        hotspotSsid: String = "",
        hotspotPassword: String = "",
        videoAutoNegotiate: Boolean = true,
        aaResolution: String = "1080p",
        aaDpi: Int = 160,
        aaAutoDpi: Boolean = true,
        aaWidthMargin: Int = 0,
        aaHeightMargin: Int = 0,
        aaPixelAspect: Int = -1,
        aaTargetLayoutWidthDp: Int = 0,
        aaViewingDistanceMm: Int = 0,
        aaDecoderAdditionalDepth: Int = 0,
        aaAutoMargins: Boolean = true,
        videoFps: Int = 60,
        driveSide: String = "left",
        hideClock: Boolean = false,
        hideSignal: Boolean = false,
        hideBattery: Boolean = false,
        volumeOffsetMedia: Int = 0,
        volumeOffsetNavigation: Int = 0,
        volumeOffsetAssistant: Int = 0,
        manualIpAddress: String? = null,
        safeAreaTop: Int = 0,
        safeAreaBottom: Int = 0,
        safeAreaLeft: Int = 0,
        safeAreaRight: Int = 0,
        galVersion: String = AppPreferences.DEFAULT_GAL_VERSION,
        seedIdrThresholds: SeedIdrThresholds = SeedIdrThresholds(),
    ) {
        // "Save & Reconnect" from Settings doesn't know the resolved Car
        // Hotspot IP — fall back to the last value we successfully used so
        // TcpConnector doesn't drop to mDNS-only mode and stall.
        val effectiveManualIp = manualIpAddress?.takeIf { it.isNotBlank() }
            ?: _lastManualIpAddress
        if (!effectiveManualIp.isNullOrBlank()) _lastManualIpAddress = effectiveManualIp

        // If islands were never initialized, do a full start
        if (_audioPlayer == null) {
            interruptPendingTransportStart("reconnect")
            start(
                codecPreference, micSourcePreference, scalingMode, directTransport,
                wppInterfaceName, hotspotSsid, hotspotPassword, videoAutoNegotiate, aaResolution,
                aaDpi, aaAutoDpi, aaWidthMargin, aaHeightMargin, aaPixelAspect, aaTargetLayoutWidthDp,
                aaViewingDistanceMm, aaDecoderAdditionalDepth, aaAutoMargins, videoFps,
                driveSide, hideClock, hideSignal, hideBattery,
                volumeOffsetMedia, volumeOffsetNavigation, volumeOffsetAssistant,
                effectiveManualIp, safeAreaTop, safeAreaBottom, safeAreaLeft, safeAreaRight,
                galVersion,
                seedIdrThresholds = seedIdrThresholds,
            )
            return
        }

        OalLog.i(TAG, "Reconnect requested")
        // Reentrancy guard: rapid Save&Reconnect taps used to fire 20+ in <30ms.
        //
        // Self-expiring: the `finally` that clears it can be skipped if the
        // coroutine is cancelled, and a latched guard would make Save & Reconnect
        // permanently dead — the same failure that took the advertiser out for
        // eight hours on 2026-08-10.
        if (reconnectInProgress &&
            reconnectStartedAt != 0L &&
            System.currentTimeMillis() - reconnectStartedAt > RECONNECT_MAX_MS
        ) {
            OalLog.w(TAG, "reconnect() has been 'in progress' for " +
                    "${(System.currentTimeMillis() - reconnectStartedAt) / 1000}s — " +
                    "assuming it died and allowing a new one")
            reconnectInProgress = false
        }
        if (reconnectInProgress) {
            OalLog.w(TAG, "reconnect() already in progress — ignoring duplicate call")
            return
        }
        // Never restart while a Bluetooth handshake is in flight. In WPP mode the
        // session owns the socket the phone is about to connect to, and a restart
        // destroys it. Observed in-vehicle:
        //     13:38:16.806  Phone dialled back on the AA Wireless UUID
        //     13:38:16.956  Reconnect requested
        //     13:38:16.959  WPP TCP server stopped
        // 150ms after the phone dialled, the listener it was about to use was gone.
        if (com.leaplink.app.transport.bluetooth.AaWirelessBtControl.handshakeInFlight) {
            OalLog.w(TAG, "reconnect() deferred — a Bluetooth handshake is in flight and " +
                    "restarting now would destroy the socket the phone is about to use")
            return
        }
        interruptPendingTransportStart("reconnect")
        val transportStartGeneration = currentTransportStartGeneration()
        reconnectInProgress = true
        reconnectStartedAt = System.currentTimeMillis()
        val requestGeneration = lifecycleGeneration
        var lifecycleLockAcquired = false
        try {
            startMutex.lock()
            lifecycleLockAcquired = true
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            if (requestGeneration != lifecycleGeneration) {
                OalLog.i(TAG, "Reconnect request rejected — lifecycle stop completed while waiting")
                return@withContext
            }
        OalLog.i(TAG, "Reconnecting AA session with new settings (minimal restart)")
        micSource = micSourcePreference

        // 1. Cancel old session observer coroutines (await cancellation so the
        // new keyframeWatchJob doesn't race with the old one — the spam of
        // 20+ "Keyframe re-request #2" lines came from this exact race).
        // Run on IO so we don't block the Main thread (causes ANR — we wait on
        // cancelAndJoin and then aasdkSession.stop() which JNI-joins the io_thread).
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                // Say goodbye before tearing down, whenever a session exists.
                //
                // Without it the phone still believes the old session is live, so
                // the car's next dial is refused, its session dies, and the
                // Bluetooth advertiser re-handshakes — about 60 handshakes in 55
                // seconds in one log, and the car never reconnected.
                //
                // Deliberately not gated on whether video is flowing: a session
                // that exists at all is one the phone has state for.
                if (aasdkSession != null && sessionState.value != SessionState.IDLE) {
                    OalLog.i(TAG, "Reconnect — sending ByeBye so the phone tears down cleanly")
                    runCatching {
                        aasdkSession?.shutdownGracefully("reconnect", BYEBYE_TIMEOUT_MS)
                    }
                    // Give the ByeBye its window before we pull the transport out.
                    kotlinx.coroutines.delay(BYEBYE_TIMEOUT_MS.toLong())
                }
                try {
                    observeJob?.cancelAndJoin()
                    decoderWatchJob?.cancelAndJoin()
                    keyframeWatchJob?.cancelAndJoin()
                    videoStallWatchJob?.cancelAndJoin()
                    callStateJob?.cancelAndJoin()
                } catch (_: Exception) {}
                _projectionFocused.value = true
                // Depois do ByeBye o celular segue em modo acessorio com a
                // sessao encerrada do lado dele, e reabrir o mesmo acessorio
                // termina no timeout de 15 s do handshake. Reenumera antes,
                // como ja faz o botao Reconectar da tela de projecao. By fmuniz.
                if (directTransport == AppPreferences.DIRECT_TRANSPORT_USB) {
                    UsbConnectionManager.treatAccessoryAsStale()
                }
                doReconnectAfterCancel(
                    codecPreference, micSourcePreference, scalingMode, directTransport,
                    wppInterfaceName, hotspotSsid, hotspotPassword, videoAutoNegotiate, aaResolution,
                    aaDpi, aaAutoDpi, aaWidthMargin, aaHeightMargin, aaPixelAspect, aaTargetLayoutWidthDp,
                    aaViewingDistanceMm, aaDecoderAdditionalDepth, aaAutoMargins,
                    videoFps, driveSide, hideClock, hideSignal, hideBattery,
                    volumeOffsetMedia, volumeOffsetNavigation, volumeOffsetAssistant,
                    effectiveManualIp, safeAreaTop, safeAreaBottom, safeAreaLeft, safeAreaRight,
                    galVersion, transportStartGeneration,
                    seedIdrThresholds,
                )
            } catch (e: Exception) {
                OalLog.e(TAG, "reconnect() failed: ${e.message}")
                rollbackLifecycleFailure("reconnect", e)
            }
        }
        }
        } finally {
            // Always clear the guard so a future reconnect attempt can run.
            reconnectInProgress = false
            reconnectStartedAt = 0L
            if (lifecycleLockAcquired) startMutex.unlock()
        }
    }

    private suspend fun doReconnectAfterCancel(
        codecPreference: String, micSourcePreference: String, scalingMode: String,
        directTransport: String, wppInterfaceName: String,
        hotspotSsid: String, hotspotPassword: String,
        videoAutoNegotiate: Boolean, aaResolution: String, aaDpi: Int,
        aaAutoDpi: Boolean,
        aaWidthMargin: Int, aaHeightMargin: Int, aaPixelAspect: Int,
        aaTargetLayoutWidthDp: Int,
        aaViewingDistanceMm: Int, aaDecoderAdditionalDepth: Int,
        aaAutoMargins: Boolean,
        videoFps: Int, driveSide: String,
        hideClock: Boolean, hideSignal: Boolean, hideBattery: Boolean,
        volumeOffsetMedia: Int, volumeOffsetNavigation: Int, volumeOffsetAssistant: Int,
        manualIpAddress: String?,
        safeAreaTop: Int, safeAreaBottom: Int, safeAreaLeft: Int, safeAreaRight: Int,
        galVersion: String,
        transportStartGeneration: Long,
        seedIdrThresholds: SeedIdrThresholds,
    ) {
        observeJob = null
        decoderWatchJob = null
        keyframeWatchJob = null
        videoStallWatchJob = null
        callStateJob = null

        // 2. Stop old AA session. Revoke SDP first so
        // the phone cannot enter through callbacks owned by the retiring session.
        clearWirelessSessionAdmission()
        val retiringSession = synchronized(sessionStateLock) {
            revokeSessionOwnershipLocked()
        }
        stopRetiringSession(retiringSession)

        // 3. Flush video decoder (codec/scaling may have changed)
        _videoDecoder?.release()
        lastSeedIdrThresholds = seedIdrThresholds
        _videoDecoder = createVideoDecoder(
            codecPreference,
            scalingMode,
            seedIdrThresholds = seedIdrThresholds,
        )

        // 4. Update audio volume offsets in-place (no release/recreate)
        (_audioPlayer as? AudioPlayerImpl)?.coordinator?.let { coord ->
            coord.volumeOffsetMedia = volumeOffsetMedia
            coord.volumeOffsetNavigation = volumeOffsetNavigation
            coord.volumeOffsetAssistant = volumeOffsetAssistant
        }

        // 5. Break learner/session continuity without stopping process VHAL.
        detachProcessVehicleSession()
        _imuForwarder?.stop()

        // 6. Clear stale navigation state
        _navigationDisplay.clear()
        ClusterNavigationState.clear()

        // 7. Update status — don't go to IDLE, just show reconnecting
        _statusMessage.value = "Reconnecting..."
        _phoneBatteryLevel.value = null
        _phoneBatteryCritical.value = false
        _voiceSessionActive.value = false
        _phoneSignalStrength.value = null

        // 8. Start the replacement protocol session synchronously while the
        // lifecycle mutex is held. Only after its exact owner is installed do
        // we publish the long-lived watcher job.
        startSession(directTransport, wppInterfaceName, hotspotSsid, hotspotPassword,
            videoAutoNegotiate, codecPreference, aaResolution, aaDpi, aaAutoDpi,
            aaWidthMargin, aaHeightMargin, aaPixelAspect, aaTargetLayoutWidthDp,
            aaViewingDistanceMm, aaDecoderAdditionalDepth, aaAutoMargins,
            videoFps,
            driveSide, hideClock, hideSignal, hideBattery, scalingMode,
            manualIpAddress,
            safeAreaTop, safeAreaBottom, safeAreaLeft, safeAreaRight,
            galVersion,
            transportStartGeneration = transportStartGeneration)

        observeJob = scope.launch {
            decoderWatchJob = launch { watchDecoderState() }
            keyframeWatchJob = launch { watchKeyframeNeeds() }
            // IO, not Main. This watchdog calls into the native session
            // (requestKeyframe -> nativeRequestKeyframe), and SessionManager's
            // scope is Dispatchers.Main. Measured 2026-08-11 09:13:44: the
            // watchdog escalated to forceReconnect, which began tearing the
            // native session down on IO, and the main thread's next native call
            // blocked behind that teardown for 16.4 seconds — ANR, tombstone,
            // app restart. Nothing on the main thread should enter JNI.
            videoStallWatchJob = launch(kotlinx.coroutines.Dispatchers.IO) { watchVideoStall() }
            callStateJob = launch { watchCallState() }
        }

        // 9. Re-establish cluster binding — GM Templates Host may have killed
        // the session during sleep/suspend
        _clusterManager?.ensureAlive()

        // 10. Re-push MediaSession token — GM's media widget may have lost
        // the binding during sleep
        _mediaSessionManager?.getSessionToken()?.let { token ->
            OalMediaBrowserService.updateSessionToken(token)
        }
    }

    /**
     * Called from [MainActivity.onResume]. Belt-and-suspenders alongside the
     * SCREEN_ON broadcast receiver registered in [registerScreenReceiver] —
     * both call into [markWake], which dedupes via [WAKE_DEDUPE_MS] so only
     * one wake handler runs per real wake regardless of source.
     */
    fun onSystemWake() {
        markWake("activity_resume")
    }

    /**
     * Called from [MainActivity.onPause]. Mirrors [onSystemWake] on the sleep
     * side — both this and the SCREEN_OFF broadcast call [markGoingIdle],
     * which freezes [lastActiveTimestamp] so the gap on the next wake is
     * measured from this point rather than the last incoming control message.
     */
    fun onActivityPaused() {
        markGoingIdle("activity_pause")
    }

    /**
     * Called from [MainActivity.onConfigurationChanged] when the system
     * UI night-mode flag flips. On real GM hardware, the VHAL NIGHT_MODE
     * property drives the AA theme via [VehicleDataForwarder]; this hook
     * covers AAOS images (and emulators) where the head unit theme is
     * driven by [Configuration.uiMode] rather than VHAL.
     *
     * Always forwards — does NOT dedupe against [lastSentNightMode]. The
     * VHAL path emits its (possibly stale) value every ~100ms and would
     * otherwise reset [lastSentNightMode] between our UI events, silently
     * dropping the back-flip. UI changes are discrete user actions, so an
     * occasional duplicate event to the phone is harmless.
     */
    fun onUiNightModeChanged(night: Boolean) {
        lastKnownUiNightMode = night
        // O mesmo sinal da LeapOS vai ao CarPlay; a sessão guarda e reaplica.
        if (com.leaplink.app.FeatureFlags.PROTOCOL_CARPLAY) carPlay?.setNightMode(night)
        val session = aasdkSession ?: return
        lastSentNightMode = night
        OalLog.i(TAG, "UI night mode → $night (forwarding to phone)")
        // Off the caller's thread: MainActivity calls this directly from
        // onCreate/onResume, so sendNightMode() — a blocking JNI call — ran on
        // the UI thread. Two archived ANRs have a night-mode line immediately
        // before the last main-thread entry.
        scope.launch { session.sendNightMode(night) }
    }

    /**
     * Single entry point for "the system just woke up". Called from multiple
     * sources (Activity.onResume + SCREEN_ON / USER_PRESENT broadcasts);
     * deduplicated via [WAKE_DEDUPE_MS] so a second source firing within a
     * few seconds is a no-op.
     *
     * Behavior:
     *  - Emit a [WakeEvent] on [wakeEvents] for observers (e.g. ProjectionViewModel
     *    clears its in-memory active phone on a long gap).
     *  - Re-assert cluster binding + MediaSession token (cheap; GM cluster can
     *    drop these during suspend).
     *  - If the gap is "long" and we were not IDLE before sleep, force a clean
     *    reconnect — the TCP socket is almost certainly dead from the suspend.
     */
    fun markWake(reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeHandledAtMs < WAKE_DEDUPE_MS) {
            OalLog.d(TAG, "Wake dedup (reason=$reason within ${WAKE_DEDUPE_MS}ms)")
            return
        }
        val gap = now - lastActiveTimestamp
        lastWakeHandledAtMs = now
        lastActiveTimestamp = now
        isGoingIdle = false

        val gapStr = formatGap(gap)
        OalLog.i(TAG, "Wake: reason=$reason gap=$gapStr")
        DiagnosticLog.i("transport", "Wake: $reason gap=$gapStr")

        _wakeEvents.tryEmit(WakeEvent(reason, gap))

        // Re-establish cluster + MediaSession bindings — GM Templates Host can
        // drop these during suspend even when our process survives.
        _clusterManager?.ensureAlive()
        _mediaSessionManager?.getSessionToken()?.let { token ->
            OalMediaBrowserService.updateSessionToken(token)
        }

        // A long gap USUALLY means the socket died while the head unit slept, so
        // reconnecting beats waiting for the keepalive watchdog.
        //
        // But elapsed time alone cannot tell "the car was powered down" from "the
        // user looked at another app for a minute" — backgrounding stops our
        // Activity, not the socket, the companion, or the phone. Keying on the
        // gap alone tore down a perfectly healthy session:
        //
        //     00:45:41.532  vflow frames=42 ~822kbps      <- streaming fine
        //     00:44:48.901  Going idle: activity_pause    (user left, 53s)
        //     00:45:42.027  Long wake gap (53s) — forcing clean reconnect
        //
        // Recent video frames are direct evidence the transport survived, so ask
        // the data rather than the clock. If frames stopped, the gap reading was
        // right and we reconnect as before.
        val sinceFrame = SystemClock.elapsedRealtime() - lastVideoFrameArrivedMs
        val transportLooksAlive = lastVideoFrameArrivedMs > 0 &&
            sinceFrame < TRANSPORT_ALIVE_FRAME_WINDOW_MS
        if (gap > LONG_WAKE_FORCE_RECONNECT_MS &&
            _sessionState.value != SessionState.IDLE) {
            if (transportLooksAlive) {
                OalLog.i(TAG, "Long wake gap ($gapStr) but video arrived " +
                        "${sinceFrame}ms ago — transport is alive, keeping the session")
            } else {
                OalLog.w(TAG, "Long wake gap ($gapStr), no video for ${sinceFrame}ms " +
                        "— forcing clean reconnect")
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    aasdkSession?.forceReconnect("wake gap $gapStr")
                }
            }
        }
    }

    /**
     * Single entry point for "system is going idle." Called from
     * Activity.onPause and SCREEN_OFF. Freezes [lastActiveTimestamp] so the
     * gap measured at the next wake reflects time-since-going-idle, not
     * time-since-last-control-message (the latter can be many seconds stale
     * during steady streaming).
     */
    fun markGoingIdle(reason: String) {
        lastActiveTimestamp = SystemClock.elapsedRealtime()
        isGoingIdle = true
        OalLog.i(TAG, "Going idle: $reason")
        DiagnosticLog.i("transport", "Going idle: $reason")
    }

    /**
     * Debug-only simulation of an AAOS car sleep → wake cycle.
     *
     * Drives the same code paths a real car sleep does:
     *   1. markGoingIdle (publishes the idle timestamp used to compute the
     *      next wake gap).
     *   2. Stop the live aasdkSession with explicitStop=true so the
     *      AasdkSession auto-reconnect loop does NOT fire during the
     *      simulated sleep window. This leaves SessionState at IDLE just
     *      like a real network loss would.
     *   3. Wait [durationMs] real wall-clock seconds.
     *   4. markWake → the WakeEvent flow fires with gap≈durationMs. The
     *      ProjectionViewModel wake collector picks it up and (when
     *      conditions match: Car Hotspot mode, default set, resolved phone
     *      in discovery, idle) kicks connect(). This is exactly the same
     *      auto-reconnect path real car-wake uses.
     *
     * Trigger from adb:
     *   adb shell am broadcast \
     *     -a com.leaplink.app.DEBUG_SIMULATE_SLEEP \
     *     --el duration_ms 60000 \
     *     com.leaplink.app
     */
    fun debugSimulateSleep(durationMs: Long) {
        OalLog.i(TAG, "DEBUG: simulating car sleep for ${formatGap(durationMs)}")
        markGoingIdle("debug_sleep_sim")
        // Force a clean shutdown with explicitStop=true (AasdkSession.stop()
        // sets that), so the AA session's own retry loop doesn't fire during
        // the sleep window. The wake side will reconnect via the
        // ProjectionViewModel wake collector.
        val retiringSession = synchronized(sessionStateLock) {
            revokeSessionOwnershipLocked()
        }
        stopRetiringSession(retiringSession)
        scope.launch {
            kotlinx.coroutines.delay(durationMs)
            OalLog.i(TAG, "DEBUG: simulating car wake (after ${formatGap(durationMs)})")
            markWake("debug_wake_sim")
        }
    }

    /**
     * Reproduces a full ignition cycle without turning the car off.
     *
     * The existing sleep simulation only stops the session, which exercises none
     * of the parts that actually break. A real cycle also tears down Bluetooth,
     * loses the access point, and forces the advertiser to republish — and every
     * failure in this area has been in that sequence, not in the session stop.
     *
     * So this runs the same steps ignition-off does, in the same order:
     *   1. graceful shutdown (ByeBye to the phone)
     *   2. reset for the next ignition: tell the companion, clear stale ports
     *   3. stop the Bluetooth advertiser, as losing the radio would
     *   4. wait, so the phone's state times out the way it does in a real park
     *   5. bring the advertiser back, exactly as the ignition-ON path does
     *
     * Doing this in the driveway turns a one-per-drive experiment into a
     * repeatable thirty-second test.
     */
    fun debugSimulateIgnitionCycle(offDurationMs: Long = 45_000) {
        OalLog.i(TAG, "DEBUG: simulating an ignition cycle — off for ${formatGap(offDurationMs)}")
        scope.launch {
            runCatching {
                OalLog.i(TAG, "DEBUG ignition sim: step 1 — graceful shutdown")
                if (sessionState.value != SessionState.IDLE) {
                    shutdownGracefully("debug_ignition_sim")
                    kotlinx.coroutines.delay(BYEBYE_TIMEOUT_MS.toLong() + 200)
                }

                OalLog.i(TAG, "DEBUG ignition sim: step 2 — reset for next ignition")
                com.leaplink.app.transport.bluetooth.AaWirelessBtControl
                    .resetForNextIgnition()

                OalLog.i(TAG, "DEBUG ignition sim: step 3 — stopping the Bluetooth advertiser")
                com.leaplink.app.transport.bluetooth.AaWirelessBtControl.stopAdvertising()

                OalLog.i(TAG, "DEBUG ignition sim: step 4 — off for ${formatGap(offDurationMs)}")
                markGoingIdle("debug_ignition_sim")
                // Hold the session down for the whole window.
                //
                // markGoingIdle() alone is not enough: the app stays fully awake,
                // so the ordinary reconnect logic fired 23s into the "off" period,
                // dialled the companion and started a native session while the
                // simulation still believed the car was off. markWake() then saw a
                // 45s gap and force-reconnected, tearing down the session that had
                // just come up. The simulation was breaking the thing it was
                // supposed to be testing.
                //
                // A real ignition cycle does not have this problem because AAOS
                // actually suspends the app.
                com.leaplink.app.transport.bluetooth.AaWirelessBtControl
                    .simulatedIgnitionOff = true
                stop()
                kotlinx.coroutines.delay(offDurationMs)
                com.leaplink.app.transport.bluetooth.AaWirelessBtControl
                    .simulatedIgnitionOff = false

                OalLog.i(TAG, "DEBUG ignition sim: step 5 — ignition back on")
                // Deliberately NOT markWake(): its long-gap handler force-
                // reconnects, which is right after a real sleep but here would
                // just tear down whatever the advertiser is about to establish.
                com.leaplink.app.transport.bluetooth.AaWirelessBtControl.ensureAdvertising()
                OalLog.i(TAG, "DEBUG ignition sim: complete — watching for reconnect")
                OalLog.i(TAG, "DEBUG ignition sim: NOTE — this cannot drop the head " +
                        "unit's Bluetooth radio (BluetoothAdapter.disable() is a " +
                        "system API), so the phone's link was never broken and it " +
                        "has no reason to re-dial on its own. Use this to exercise " +
                        "teardown and endpoint recovery; a real ignition cycle is " +
                        "still the only way to test the phone re-dialling.")
            }.onFailure {
                OalLog.e(TAG, "DEBUG ignition sim failed: ${it.message}")
            }
            // Always clear it. A flag that suppresses reconnects and is only
            // cleared on the happy path would leave wireless dead until the app
            // restarts — the same latch shape that cost a session earlier.
            com.leaplink.app.transport.bluetooth.AaWirelessBtControl
                .simulatedIgnitionOff = false
        }
    }

    private fun formatGap(ms: Long): String = when {
        ms < 1_000 -> "${ms}ms"
        ms < 60_000 -> "${ms / 1000}s"
        ms < 3_600_000 -> "${ms / 60_000}m${(ms % 60_000) / 1000}s"
        else -> "${ms / 3_600_000}h${(ms % 3_600_000) / 60_000}m"
    }

    /**
     * Register a receiver for ACTION_SCREEN_OFF / _ON / USER_PRESENT. These
     * broadcasts are not reliably delivered on every AAOS build (empirical:
     * never observed firing on the 2024 Blazer EV during driving sessions),
     * so the Activity.onResume / onPause callbacks in [MainActivity] are the
     * primary signal. This receiver is belt-and-suspenders: when broadcasts
     * do fire, [markWake]'s dedupe ensures we don't run the handler twice.
     */
    private fun registerScreenReceiver() {
        if (screenReceiver != null) return
        val ctx = context ?: return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                when (intent?.action) {
                    android.content.Intent.ACTION_SCREEN_OFF ->
                        markGoingIdle("screen_off")
                    android.content.Intent.ACTION_SCREEN_ON,
                    android.content.Intent.ACTION_USER_PRESENT ->
                        markWake(intent.action ?: "screen_on")
                }
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_SCREEN_OFF)
            addAction(android.content.Intent.ACTION_SCREEN_ON)
            addAction(android.content.Intent.ACTION_USER_PRESENT)
        }
        try {
            // SCREEN_OFF / SCREEN_ON / USER_PRESENT are protected system
            // broadcasts so RECEIVER_NOT_EXPORTED is safe and required on
            // Android 14+ (target SDK 34+).
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(r, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(r, filter)
            }
            screenReceiver = r
            OalLog.i(TAG, "Screen on/off receiver registered")
        } catch (e: Exception) {
            OalLog.w(TAG, "Screen receiver registration failed: ${e.message}")
        }
    }

    private fun unregisterScreenReceiver() {
        val ctx = context ?: return
        screenReceiver?.let {
            try { ctx.unregisterReceiver(it) } catch (_: Exception) {}
        }
        screenReceiver = null
    }

    private var leapOsWheel: com.leaplink.app.input.LeapOsWheelBridge? = null
    private var leapOsCarPlayMedia: com.leaplink.app.media.LeapOsCarPlayMedia? = null
    private val leapOsCarPlayActive = MutableStateFlow(false)
    private val leapOsCarPlayProjecting = MutableStateFlow(false)
    private val projectionKeys = com.leaplink.app.input.WheelEventDeduplicator()

    /** Read current states at dispatch time; an old queued key cannot revive an idle session. */
    fun isProjectionInputActive(): Boolean = com.leaplink.app.input.ProjectionInputPolicy.isActive(
        _sessionState.value,
        _carPlay?.state?.value ?: com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Idle,
        externalStreaming = ExternalProjectionRegistry.current.value?.state?.value?.streaming == true,
    )

    /** O motor externo (o Carlinkit) com imagem na tela, para o volante acordar junto. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val externalProjectionStreaming: kotlinx.coroutines.flow.Flow<Boolean>
        get() = ExternalProjectionRegistry.current.flatMapLatest { projection ->
            projection?.state?.map { it.streaming } ?: kotlinx.coroutines.flow.flowOf(false)
        }.distinctUntilChanged()

    private fun installGmMediaControls() {
        synchronized(gmMediaControlLock) {
            if (_mediaSessionManager == null) {
                _mediaSessionManager = context?.let { OalMediaSessionManager.getInstance(it).also { media -> media.initialize() } }
            }
            _mediaSessionManager?.mediaControlCallback =
                object : OalMediaSessionManager.MediaControlCallback {
                    override fun onCommand(command: GmMediaControlPolicy.Command) {
                        routeMediaSessionCommand(command)
                    }
                }
            registerMuteStateReceiver()
            syncGmMuteState("controls-installed")
            _mediaSessionManager?.projectionInputActive = { isProjectionInputActive() }
            _mediaSessionManager?.setProjectionActive(isProjectionInputActive())
            if (leapOsWheel == null && context != null) {
                val wheel = com.leaplink.app.input.LeapOsWheelBridge(context) { key, source ->
                    routeProjectionKeyPress(key, "oem:$source", "wheel")
                }
                leapOsWheel = wheel
                leapOsCarPlayMedia = com.leaplink.app.media.LeapOsCarPlayMedia(context) { path, type, playing ->
                    _carPlay?.onNativeAudioSourceObserved(path, type, playing)
                }
                val mediaProbe = com.leaplink.app.media.LeapOsMediaProbe(context)
                val prefs = AppPreferences.getInstance(context)
                scope.launch { prefs.keyRemap.collect { wheel.customKeyMap = com.leaplink.app.input.KeyRemapParser.parse(it) } }
                scope.launch { prefs.leapOsWheelBinder.collect { wheel.setBinderEnabled(it) } }
                scope.launch {
                    var microphoneForeground: java.io.Closeable? = null
                    try {
                        // Establish the microphone FGS while projection starts in the foreground,
                        // before a native call/assistant overlay can put the Activity in background.
                        kotlinx.coroutines.flow.combine(sessionState, leapOsCarPlayActive, prefs.micSource) { aa, cp, mic ->
                            cp || (aa == SessionState.STREAMING && mic == "car")
                        }.collect { ready ->
                            if (ready && microphoneForeground == null &&
                                androidx.core.content.ContextCompat.checkSelfPermission(context,
                                    android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                microphoneForeground = com.leaplink.app.audio.MicrophoneForegroundService.retain(context)
                            } else if (!ready) {
                                microphoneForeground?.close()
                                microphoneForeground = null
                            }
                        }
                    } finally { microphoneForeground?.close() }
                }
                scope.launch {
                    kotlinx.coroutines.flow.combine(
                        sessionState, leapOsCarPlayProjecting, externalProjectionStreaming,
                    ) { _, _, _ ->
                        isProjectionInputActive()
                    }.collect { active ->
                        wheel.setProjectionActive(active)
                        mediaProbe.setActive(active && !leapOsCarPlayActive.value)
                        _mediaSessionManager?.setProjectionActive(active)
                        if (!active) projectionKeys.clear()
                    }
                }
            }
            _mediaSessionManager?.hardwareKeyCallback = { event -> onExternalProjectionKey(event, "media_session") }
            OalLog.i(TAG, "GM media controls active; legacy key-remap path unchanged")
        }
    }

    private fun routeMediaSessionCommand(command: GmMediaControlPolicy.Command) {
        val keyCode = GmMediaControlPolicy.keyCodeFor(command)
        routeProjectionKeyPress(keyCode, "media_session", command.toString())
    }

    /** Hardware and OEM copies share a short window; rapid presses on the same route survive. */
    fun duplicateHardwareKey(keyCode: Int): Boolean =
        isProjectionInputActive() && projectionKeyDuplicate(keyCode, "key_event")

    fun onExternalProjectionKey(event: android.view.KeyEvent, source: String): Boolean {
        if (!isProjectionInputActive()) return false
        val key = com.leaplink.app.input.ProjectionKeyPolicy.map(event.keyCode, leapOsWheel?.customKeyMap.orEmpty())
        if (key !in com.leaplink.app.input.ProjectionKeyPolicy.forwarded) return false
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            routeProjectionKeyPress(key, source, "raw_key")
        }
        return event.action == android.view.KeyEvent.ACTION_DOWN || event.action == android.view.KeyEvent.ACTION_UP
    }

    private fun projectionKeyDuplicate(keyCode: Int, source: String): Boolean {
        val canonical = if (leapOsCarPlayActive.value && keyCode in setOf(126, 127, 79)) 85 else keyCode
        return projectionKeys.duplicate(canonical, source, SystemClock.elapsedRealtime())
    }

    private fun routeProjectionKeyPress(keyCode: Int, source: String, command: String) {
        if (!isProjectionInputActive()) {
            OalLog.i(TAG, "Projection key rejected source=$source keycode=$keyCode reason=not-projecting")
            return
        }
        if (projectionKeyDuplicate(keyCode, source)) {
            OalLog.i(TAG, "Projection key duplicate source=$source keycode=$keyCode atNs=${System.nanoTime()}")
            return
        }
        OalLog.i(TAG, "Projection key source=$source keycode=$keyCode atNs=${System.nanoTime()}")

        // Com o dongle Carlinkit projetando, os comandos de mídia do sistema são dele.
        if (com.leaplink.app.FeatureFlags.PROTOCOL_CARLINKIT &&
            com.leaplink.app.carlinkit.CarlinkitEntry.sendKeyCode(keyCode)
        ) {
            OalLog.i(TAG, "MediaSession command outcome=carlinkit: command=$command keycode=$keyCode")
            return
        }

        // Com o CarPlay projetando, play/próxima/anterior do sistema (volante, painel,
        // app em segundo plano) são dele — o Android Auto nem está em sessão.
        val carPlay = _carPlay
        if (carPlay != null && com.leaplink.app.transport.usb.carplay.CarPlayUiState.isProjecting(carPlay.state.value)) {
            val token = carPlay.inputSessionToken()
            val mediaPath = carPlay.mediaPath
            scope.launch {
                val decision = com.leaplink.app.media.dispatchCarPlayMediaKey(
                    decide = { leapOsCarPlayMedia?.route(keyCode, mediaPath)
                        ?: com.leaplink.app.media.LeapOsMediaPolicy.route(keyCode, mediaPath,
                            com.leaplink.app.media.LeapOsMediaSource()) },
                    current = { token != null && carPlay.inputSessionToken() === token &&
                        com.leaplink.app.transport.usb.carplay.CarPlayUiState.isProjecting(carPlay.state.value) },
                    forward = { carPlay.sendKeyCode(keyCode, source) },
                )
                OalLog.i("LeapOsWheel", "wheel route=${when (decision?.route) {
                    com.leaplink.app.media.LeapOsMediaPolicy.Route.CENTRAL_AVRCP -> "central_avrcp"
                    com.leaplink.app.media.LeapOsMediaPolicy.Route.CARPLAY -> "carplay"
                    null -> "discarded"
                }} reason=${decision?.reason ?: "projection_changed"} source=$source keycode=$keyCode command=$command")
            }
            return
        }

        val lifecycle = lifecycleGeneration
        val target = synchronized(sessionStateLock) {
            aasdkSession?.let { it to it.currentNativeSessionGeneration() }
        }
        if (target == null || target.second == 0L) {
            OalLog.i(
                TAG,
                "MediaSession command outcome=rejected: command=$command keycode=$keyCode " +
                    "lifecycle=$lifecycle reason=no-native-session",
            )
            return
        }
        val (targetSession, nativeGeneration) = target
        OalLog.i(
            TAG,
            "MediaSession command attempted: command=$command keycode=$keyCode " +
                "lifecycle=$lifecycle nativeGeneration=$nativeGeneration",
        )
        scope.launch {
            val stillCurrent = synchronized(sessionStateLock) {
                aasdkSession === targetSession && lifecycle == lifecycleGeneration
            }
            val queued = stillCurrent && isProjectionInputActive() &&
                targetSession.sendKeyPress(keyCode, nativeGeneration)
            OalLog.i(
                TAG,
                "MediaSession command outcome=${if (queued) "queued" else "rejected"}: " +
                    "command=$command keycode=$keyCode lifecycle=$lifecycle " +
                    "nativeGeneration=$nativeGeneration",
            )
        }
    }

    private fun registerMuteStateReceiver() {
        if (muteStateReceiver != null) return
        val ctx = context ?: return
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                when (intent?.action) {
                    MASTER_MUTE_CHANGED_ACTION -> {
                        lastKnownMasterMuted = intent.getBooleanExtra(
                            EXTRA_MASTER_VOLUME_MUTED,
                            lastKnownMasterMuted,
                        )
                        scope.launch { syncGmMuteState("master-broadcast") }
                    }
                    STREAM_MUTE_CHANGED_ACTION -> {
                        if (intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1) == AudioManager.STREAM_MUSIC) {
                            scope.launch { syncGmMuteState("stream-broadcast") }
                        }
                    }
                }
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(MASTER_MUTE_CHANGED_ACTION)
            addAction(STREAM_MUTE_CHANGED_ACTION)
        }
        try {
            val stickyMaster = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, filter)
            }
            if (stickyMaster?.action == MASTER_MUTE_CHANGED_ACTION &&
                stickyMaster.hasExtra(EXTRA_MASTER_VOLUME_MUTED)
            ) {
                lastKnownMasterMuted = stickyMaster.getBooleanExtra(EXTRA_MASTER_VOLUME_MUTED, false)
            }
            muteStateReceiver = receiver
            OalLog.i(TAG, "GM master/stream mute receiver registered")
        } catch (e: Exception) {
            OalLog.w(TAG, "GM master/stream mute receiver registration failed: ${e.message}")
        }
    }

    private fun primeUnmutedState() {
        val manager = audioManager ?: return
        val streamMuted = runCatching { manager.isStreamMute(AudioManager.STREAM_MUSIC) }
            .getOrDefault(false)
        if (GmMediaControlPolicy.effectiveMuted(lastKnownMasterMuted, streamMuted)) return
        val primed = synchronized(sessionStateLock) { aasdkSession }
            ?.primeHeadUnitMuted(false) ?: false
        OalLog.i(
            TAG,
            "AA audio focus sync outcome=${if (primed) "primed" else "deferred"}: " +
                "state=GAIN source=built-in-initial-unmuted",
        )
    }

    private fun syncGmMuteState(reason: String) {
        synchronized(gmMediaControlLock) {
            val manager = audioManager ?: return
            val masterMuted = lastKnownMasterMuted
            val streamMuted = runCatching { manager.isStreamMute(AudioManager.STREAM_MUSIC) }
                .getOrElse {
                    OalLog.w(TAG, "Failed to read HU media-stream mute ($reason): ${it.message}")
                    return
                }
            val currentSession = synchronized(sessionStateLock) { aasdkSession }
            val targetMuted = GmMediaControlPolicy.nextMuteState(
                masterMuted = masterMuted,
                streamMuted = streamMuted,
                lastDeliveredMuted = lastDeliveredHuMuted,
                retainedMuted = currentSession?.desiredHeadUnitMuted,
            ) ?: return

            OalLog.i(
                TAG,
                "HU mute state changed: master=$masterMuted stream=$streamMuted " +
                    "effective=$targetMuted source=$reason",
            )
            val queued = synchronized(sessionStateLock) {
                if (aasdkSession === currentSession) {
                    currentSession?.setHeadUnitMuted(targetMuted) ?: false
                } else {
                    false
                }
            }
            if (queued) lastDeliveredHuMuted = targetMuted
            OalLog.i(
                TAG,
                "AA audio focus sync outcome=${if (queued) "queued" else "rejected"}: " +
                    "state=${if (targetMuted) "LOSS" else "GAIN"} source=$reason",
            )
        }
    }

    // ------------------------------------------------------------------
    // Debug-only: car sleep/wake simulation via broadcast.
    //
    // Trigger from a host running adb:
    //   adb shell am broadcast \
    //     -a com.leaplink.app.DEBUG_SIMULATE_SLEEP \
    //     --el duration_ms 60000 \
    //     com.leaplink.app
    //
    // Debug-only integration controls. Release builds never register this
    // receiver. Debug builds keep it exported so adb shell can drive the
    // ignition and phone-injection scenarios.
    // ------------------------------------------------------------------
    private var debugSleepReceiver: android.content.BroadcastReceiver? = null
    private fun isDebuggableBuild(): Boolean {
        val flags = context?.applicationInfo?.flags ?: return false
        return flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    }
    private fun registerDebugReceiver() {
        if (!isDebuggableBuild()) return
        if (debugSleepReceiver != null) return
        val ctx = context ?: return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                when (intent?.action) {
                    "com.leaplink.app.DEBUG_SIMULATE_SLEEP" -> {
                        val ms = intent.getLongExtra("duration_ms", 60_000L).coerceAtLeast(1_000L)
                        debugSimulateSleep(ms)
                    }
                    "com.leaplink.app.DEBUG_INJECT_PHONE" -> {
                        val host = intent.getStringExtra("host")
                        if (host.isNullOrBlank()) {
                            OalLog.w(TAG, "DEBUG_INJECT_PHONE missing 'host' extra")
                            return
                        }
                        val port = intent.getIntExtra("port", 5277)
                        val phoneId = intent.getStringExtra("phone_id")
                            ?: "debug_inject_${host.replace('.', '_')}"
                        val friendlyName = intent.getStringExtra("name")
                            ?: "Test Phone @ $host"
                        val ctxApp = context
                        if (ctxApp != null) {
                            com.leaplink.app.transport.PhoneDiscovery.getInstance(ctxApp)
                                .injectDebugPhone(
                                    host = host,
                                    port = port,
                                    friendlyName = friendlyName,
                                    phoneId = phoneId,
                                )
                            OalLog.i(TAG, "DEBUG injected phone: $friendlyName ($phoneId) @ $host:$port")
                        }
                    }
                }
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction("com.leaplink.app.DEBUG_SIMULATE_SLEEP")
            addAction("com.leaplink.app.DEBUG_INJECT_PHONE")
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(r, filter, android.content.Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(r, filter)
            }
            debugSleepReceiver = r
            OalLog.i(TAG, "Debug receivers registered (DEBUG_SIMULATE_SLEEP, DEBUG_INJECT_PHONE)")
        } catch (e: Exception) {
            OalLog.w(TAG, "Debug receiver registration failed: ${e.message}")
        }
    }
    private fun unregisterDebugReceiver() {
        val ctx = context ?: return
        debugSleepReceiver?.let {
            try { ctx.unregisterReceiver(it) } catch (_: Exception) {}
        }
        debugSleepReceiver = null
    }

    suspend fun requestKeyframe() {
        aasdkSession?.requestKeyframe()
    }

    private suspend fun syncLocalPreferences() {
        val ctx = context ?: return
        try {
            val prefs = AppPreferences.getInstance(ctx)
            ClusterNavigationState.distanceUnits = prefs.distanceUnits.first()
        } catch (e: Exception) {
            OalLog.w(TAG, "Failed to sync local preferences: ${e.message}")
        }
        // Start (idempotent-enough) EV tuning observer; coroutines just
        // re-read the same Volatiles on subsequent calls.
        observeEvTuningPrefs()
    }

    suspend fun sendControlMessage(message: ControlMessage) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) sendCtl@{
        // Never enter JNI from the main thread.
        //
        // Callers use viewModelScope, which is Dispatchers.Main, so every touch
        // and key event was a blocking native call on the UI thread. Harmless
        // while the session is healthy; when a teardown holds the native lock it
        // parks the main thread behind it. That is what produced the 16.4-second
        // main-thread stall and ANR on 2026-08-11.
        val session = aasdkSession
        if (session == null) {
            // Say so. This silent return meant every touch vanished while video
            // streamed perfectly and the log looked healthy — the user could see
            // maps animating and could not tap anything, and nothing in the log
            // said why. Rate-limited so a genuinely dead session cannot flood.
            val now = System.currentTimeMillis()
            if (now - lastNoSessionWarnAt > NO_SESSION_WARN_INTERVAL_MS) {
                lastNoSessionWarnAt = now
                OalLog.w(TAG, "Dropping ${message::class.simpleName} — no session " +
                        "reference. Input will not reach the phone even if video is " +
                        "streaming.")
            }
            return@sendCtl
        }
        when (message) {
            is ControlMessage.Touch -> {
                if (message.pointers != null && message.pointers.isNotEmpty()) {
                    // Multi-touch: send all pointers via native multi-touch API
                    val ids = message.pointers.map { it.id }.toIntArray()
                    val xs = message.pointers.map { it.x }.toFloatArray()
                    val ys = message.pointers.map { it.y }.toFloatArray()
                    session.sendMultiTouchEvent(
                        message.action, message.actionIndex ?: 0,
                        ids, xs, ys
                    )
                } else {
                    val x = message.x ?: return@sendCtl
                    val y = message.y ?: return@sendCtl
                    session.sendTouchEvent(
                        message.action, message.pointerId ?: 0, x, y, 1
                    )
                }
            }
            is ControlMessage.Button -> session.sendKeyEvent(message.keycode, message.down)
            is ControlMessage.KeyframeRequest -> session.requestKeyframe()
            is ControlMessage.VehicleData -> {
                message.speedKmh?.let { session.sendSpeed((it / 3.6f * 1000).toInt()) }
                // Same edge-trigger discipline as the inline sendMessage path
                // in start() — see lastSent* fields. Necessary because both
                // paths share these state vars; without it, manual injections
                // would force a resend even when value unchanged.
                message.gearRaw?.let {
                    if (lastSentGearRaw != it) { lastSentGearRaw = it; session.sendGear(it) }
                }
                message.parkingBrake?.let {
                    if (lastSentParkingBrake != it) { lastSentParkingBrake = it; session.sendParkingBrake(it) }
                }
                // NIGHT_MODE do VHAL ignorado, como em forwardVehicleData: o tema vem da central.
                message.driving?.let {
                    val drv = if (alwaysInPark) false else it
                    if (lastSentDriving != drv) { lastSentDriving = drv; session.sendDrivingStatus(drv) }
                }
            }
            else -> {}
        }
        }
    }

    fun ensureClusterAlive() {
        _clusterManager?.ensureAlive()
    }

    private suspend fun watchDecoderState() {
        while (_videoDecoder == null) { delay(500) }
        _videoDecoder?.decoderState?.collect { state ->
            if (state == DecoderState.ERROR) {
                OalLog.w(TAG, "Decoder error -- initiating recovery")
                _remoteDiagnostics?.log(DiagnosticLevel.ERROR, "video", "Decoder error -- recovery")
                _statusMessage.value = "Video error -- recovering..."
                recoverDecoder()
            }
        }
    }

    private suspend fun recoverDecoder() {
        delay(500)
        _videoDecoder?.let { decoder ->
            decoder.resume()
            requestKeyframe()
            OalLog.i(TAG, "Decoder recovery: resumed codec, requested keyframe")
        }
    }

    private suspend fun watchKeyframeNeeds() {
        while (_videoDecoder == null) { delay(500) }
        val decoder = _videoDecoder ?: return
        decoder.needsKeyframe.collect { needed ->
            if (needed) {
                var attempt = 0
                while (decoder.needsKeyframe.value) {
                    // Sem sessão AA (CarPlay) não há a quem pedir; com a tela fora, o
                    // laço só somava avisos — a ponte do CarPlay pede na volta.
                    if (aasdkSession == null && decoder.isInputPaused) { delay(250); continue }
                    attempt++
                    requestKeyframe()
                    if (attempt == 1) {
                        OalLog.i(TAG, "Keyframe re-request #$attempt")
                    } else {
                        OalLog.w(TAG, "Keyframe re-request #$attempt (still waiting)")
                        _remoteDiagnostics?.log(DiagnosticLevel.WARN, "video",
                            "Keyframe re-request #$attempt")
                    }
                    delay(2000)
                }
            }
        }
    }

    /**
     * Video-stall watchdog. Fires when video frames STOP ARRIVING from the
     * phone while we believe we're actively streaming — the freeze class that
     * [watchKeyframeNeeds] cannot catch (that only reacts to decode FAILURES,
     * but here the decoder is simply starved because nothing arrives).
     *
     * Two-stage recovery, both guarded against legitimate pauses:
     *   1. after [VIDEO_STALL_KEYFRAME_MS] with no frame → requestKeyframe()
     *      (cheap nudge; may un-wedge a video-only flow stall).
     *   2. after [VIDEO_STALL_RECONNECT_MS] with no frame → forceReconnect()
     *      (the half-open-TCP hammer; a keyframe can't cross a dead pipe).
     * A [VIDEO_STALL_WARMUP_MS] grace from entering STREAMING avoids racing the
     * first-frame warmup, and we skip entirely while going idle / not STREAMING.
     */
    private suspend fun watchVideoStall() {
        var reconnectRequested = false
        var lastUsbNudgeMs = 0L
        while (true) {
            delay(1000)
            if (_sessionState.value != SessionState.STREAMING || isGoingIdle) {
                reconnectRequested = false
                _awaitingPhoneApproval.value = false
                continue
            }
            // Projecao pausada: a ausencia de frames e o combinado, nao uma
            // falha. Sem esta guarda o relogio de stall dispararia em 7s e
            // reconectaria a sessao justamente por ela estar se comportando.
            if (!_projectionFocused.value) {
                reconnectRequested = false
                _awaitingPhoneApproval.value = false
                continue
            }
            val now = SystemClock.elapsedRealtime()

            // Esperando aprovacao no celular: sessao viva, quase nenhum quadro.
            val sinceVideo = now - (lastRealVideoFrameMs.takeIf { it > 0L } ?: streamingSinceMs)
            // Contar quadros nao basta: uma tela estatica ainda manda dezenas de
            // quadros minusculos (emulador, 08/10/2026). O sinal forte e o
            // decodificador nunca ter exibido nada — a tela preta com
            // "Waiting for video".
            val nothingShown = (_videoDecoder as? com.leaplink.app.video.MediaCodecDecoder)
                ?.hasRenderedFrame == false
            // O portão do sem fio segura a imagem de propósito: não é pedido de aprovação.
            val awaiting = streamingSinceMs > 0L && aasdkSession?.startupGatePending != true &&
                sinceVideo >= APPROVAL_SILENCE_MS &&
                (nothingShown || videoFramesThisSession <= APPROVAL_MAX_FRAMES)
            if (_awaitingPhoneApproval.value != awaiting) {
                _awaitingPhoneApproval.value = awaiting
                OalLog.i(TAG, if (awaiting) "Video silent after $videoFramesThisSession frame(s) — " +
                        "phone is probably waiting for user approval" else "Video flowing — approval wait over")
                DiagnosticLog.i("video", "awaitingPhoneApproval=$awaiting frames=$videoFramesThisSession")
            }

            val last = lastVideoFrameArrivedMs
            if (last == 0L) continue  // no frame yet this session — warmup
            val stallMs = now - last
            // Warmup grace: don't act until at least one frame is well past the
            // STREAMING transition (last is only set once frames actually flow).
            if (stallMs < VIDEO_STALL_KEYFRAME_MS) {
                reconnectRequested = false
                continue
            }

            // USB: sem quadro nao e sem sessao. Tela parada no celular (pedido
            // de aprovacao, mapa sem movimento) nao gera quadro novo, e um cabo
            // morto ja e pego pelo ping nativo (8 s sem resposta aborta a
            // sessao). Derrubar aqui so criava um ciclo: reconectar no
            // mesmo acessorio, com o celular ainda preso a sessao anterior.
            if (_transportMode.value == AppPreferences.DIRECT_TRANSPORT_USB) {
                if (now - lastUsbNudgeMs >= USB_STALL_NUDGE_INTERVAL_MS) {
                    lastUsbNudgeMs = now
                    OalLog.i(TAG, "No video for ${stallMs}ms over USB — keyframe nudge, session kept")
                    requestKeyframe()
                }
                continue
            }

            if (stallMs >= VIDEO_STALL_RECONNECT_MS) {
                if (!reconnectRequested) {
                    reconnectRequested = true
                    OalLog.w(TAG, "Video stall ${stallMs}ms — forcing reconnect")
                    DiagnosticLog.w("video", "Video stall ${stallMs}ms (no frames) — forceReconnect")
                    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        aasdkSession?.forceReconnect("video stall ${stallMs}ms")
                    }
                }
            } else {
                // 4s..7s window: cheap keyframe nudge, once per stall episode.
                OalLog.w(TAG, "Video stall ${stallMs}ms — requesting keyframe")
                DiagnosticLog.w("video", "Video stall ${stallMs}ms (no frames) — requestKeyframe")
                requestKeyframe()
            }
        }
    }

    private suspend fun watchCallState() {
        val player = _audioPlayer ?: return
        player.callState.collect { state ->
            val purpose = when (state) {
                CallState.IN_CALL -> AudioPurpose.PHONE_CALL
                else -> AudioPurpose.ASSISTANT
            }
            _micCaptureManager?.setMicPurpose(purpose)
            OalLog.d(TAG, "Call state: $state -- mic purpose: $purpose")
            com.leaplink.app.diagnostics.CallTrace.event("projeção", "estado=$state", active = state != CallState.IDLE)
        }
    }

    private fun handleControlMessage(sourceSession: AasdkSession, message: ControlMessage) {
        synchronized(sessionStateLock) {
            if (aasdkSession !== sourceSession) {
                OalLog.i(TAG, "Ignoring control message from stale session: ${message::class.simpleName}")
                return@synchronized
            }
            when (message) {
            is ControlMessage.PhoneConnected -> {
                _remoteDiagnostics?.log(DiagnosticLevel.INFO, "session", "Phone connected: ${message.phoneName}")
                resetLatchedVehicleSensorState("phone_connected")
                seedCurrentUiNightMode("phone_connected")
                val accepted = synchronized(sessionStateLock) {
                    if (aasdkSession === sourceSession) {
                        val startStreamingServices = shouldStartStreamingServices(
                            _sessionState.value,
                            SessionState.STREAMING,
                        )
                        _sessionState.value = SessionState.STREAMING
                        _statusMessage.value = "Streaming"
                        if (startStreamingServices) {
                            startStreamingServicesLocked(sourceSession)
                        }
                        true
                    } else {
                        false
                    }
                }
                if (!accepted) {
                    OalLog.i(TAG, "Ignoring PhoneConnected effects from stale session")
                    return
                }
                // The native "session started" callback reports CONNECTED. This
                // PhoneConnected message is the actual STREAMING boundary. Queue
                // sync outside sessionStateLock so GM/session lock order stays
                // consistent with settings and broadcast paths.
                scope.launch { syncGmMuteState("phone-connected") }
                // Reset the stall watchdog baseline: give the fresh session a
                // full warmup window before it can fire (avoids a stale
                // timestamp from a prior session tripping it immediately).
                lastVideoFrameArrivedMs = SystemClock.elapsedRealtime() + VIDEO_STALL_WARMUP_MS
                videoFramesThisSession = 0
                lastRealVideoFrameMs = 0L
                streamingSinceMs = SystemClock.elapsedRealtime()
                _awaitingPhoneApproval.value = false
            }
            is ControlMessage.PhoneDisconnected -> {
                _awaitingPhoneApproval.value = false
                _remoteDiagnostics?.log(DiagnosticLevel.INFO, "session", "Phone disconnected: ${message.reason}")
                detachProcessVehicleSession()
                _imuForwarder?.stop()
                _navigationDisplay.clear()
                ClusterNavigationState.clear()
                if (message.reason == "byebye_user_selection") {
                    // ByeBye de verdade: o celular encerrou a sessao. O
                    // "Sair" da gaveta do Android Auto NAO passa por aqui —
                    // ele pede VIDEO_FOCUS_NATIVE, que hoje so pausa a
                    // projecao (ver ControlMessage.ProjectionFocus).
                    OalLog.i(TAG, "Phone ended the session (user selection) — releasing cluster")
                    try {
                        com.leaplink.app.cluster.ClusterMainSession.endActiveNavigation()
                    } catch (e: Exception) {
                        OalLog.w(TAG, "endActiveNavigation() failed: ${e.message}")
                    }
                    try {
                        _clusterManager?.release()
                        _clusterManager = null
                    } catch (e: Exception) {
                        OalLog.w(TAG, "clusterManager.release() failed: ${e.message}")
                    }
                    // A janela do LeapLink FICA. Antes daqui saia um
                    // finishAndRemoveTask() em todas as tasks do app: a tela
                    // sumia junto com a sessao e so voltava pelo icone, sem
                    // reconectar sem desplugar o cabo (teste de campo
                    // 07/10/2026). Quem decide sair do app e o usuario.
                }
            }
            is ControlMessage.ProjectionFocus -> {
                _projectionFocused.value = message.projected
                _remoteDiagnostics?.log(
                    DiagnosticLevel.INFO, "session",
                    if (message.projected) "Projection resumed" else "Projection paused (native focus)",
                )
                // Pausada, a imagem para mas nada mais: nao desligamos audio,
                // navegacao, cluster nem transporte. O watchdog de stall ja
                // sabe nao contar (ver watchVideoStall).
                if (message.projected) {
                    lastVideoFrameArrivedMs = SystemClock.elapsedRealtime() + VIDEO_STALL_WARMUP_MS
                }
            }
            is ControlMessage.NavState -> {
                _navigationDisplay.onNavState(message)
                _navigationDisplay.currentManeuver.value?.let { maneuver ->
                    ClusterNavigationState.update(maneuver)
                }
            }
            is ControlMessage.NavStateClear -> {
                _navigationDisplay.clear()
                _vehicleEnergyForecast.value = null
                ClusterNavigationState.clear()
            }
            is ControlMessage.MediaMetadata -> {
                lastMediaMetadata = message
                // O Android Auto repete a música com capas diferentes em menos de 0,5 s
                // (carro, 16/10 14:37): a primeira vai na hora, o resto 600 ms depois.
                val wait = aaPanelThrottle.delayFor()
                aaPanelRefresh?.cancel()
                if (wait == 0L) {
                    publishAaMetadata()
                } else {
                    aaPanelRefresh = scope.launch {
                        kotlinx.coroutines.delay(wait)
                        publishAaMetadata()
                    }
                }
                if (message.playing != null) {
                    val pb = ControlMessage.MediaPlaybackState(
                        playing = message.playing, positionMs = message.positionMs ?: 0
                    )
                    lastMediaPlaybackState = pb
                    _mediaSessionManager?.updatePlaybackState(pb.playing, pb.positionMs)
                    _audioPlayer?.onPhoneMediaPlaying(pb.playing)
                }
            }
            is ControlMessage.MediaPlaybackState -> {
                lastMediaPlaybackState = message
                _audioPlayer?.onPhoneMediaPlaying(message.playing)
                _mediaSessionManager?.updatePlaybackState(
                    playing = message.playing, positionMs = message.positionMs
                )
            }
            is ControlMessage.AudioStart -> {
                _remoteDiagnostics?.log(DiagnosticLevel.INFO, "audio",
                    "Audio start: purpose=${message.purpose}, rate=${message.sampleRate}")
                try {
                    _audioPlayer?.startPurpose(message.purpose, message.sampleRate, message.channels)
                } catch (error: RuntimeException) {
                    logAudioFailure("start purpose=${message.purpose} rate=${message.sampleRate}", error)
                }
            }
            is ControlMessage.AudioStop -> {
                _audioPlayer?.stopPurpose(message.purpose)
            }
            is ControlMessage.MicStart -> {
                DiagnosticLog.i("mic", "MicStart: rate=${message.sampleRate}, source=$micSource")
                if (micSource == "car") {
                    _micCaptureManager?.start(message.sampleRate)
                }
            }
            is ControlMessage.MicStop -> {
                _micCaptureManager?.stop()
            }
            is ControlMessage.Error -> {
                OalLog.e(TAG, "Error ${message.code}: ${message.message}")
                // Don't surface raw aasdk error strings ("AASDK Error: 30, Native Code: 0")
                // to the user. We're auto-recovering. Just show a friendly status.
                if ("AASDK Error" in message.message) {
                    _statusMessage.value = "Reconnecting..."
                } else {
                    _statusMessage.value = "Error: ${message.message}"
                }
            }
            is ControlMessage.PhoneBattery -> {
                _phoneBatteryLevel.value = message.level
                _phoneBatteryCritical.value = message.critical
            }
            is ControlMessage.VoiceSession -> {
                _voiceSessionActive.value = message.started
            }
            is ControlMessage.PhoneStatus -> {
                _phoneSignalStrength.value = message.signalStrength
            }
            else -> {}
            }
        }
    }

    // ── EV energy-model tuning ──────────────────────────────────────

    @Volatile private var evTuningObserverStarted = false

    /**
     * Start observing tuning prefs and refreshing [evTuningEnabled] et al.
     * Safe to call repeatedly; only the first call starts the collectors.
     * See docs/ev-energy-model-tuning-plan.md.
     */
    private fun observeEvTuningPrefs() {
        if (evTuningObserverStarted) return
        val ctx = context ?: return
        evTuningObserverStarted = true
        val prefs = AppPreferences.getInstance(ctx)
        if (evLearnedEstimator == null) {
            evLearnedEstimator = EvLearnedRateEstimator.getInstance(prefs)
        }
        scope.launch { prefs.evTuningEnabled.collect { evTuningEnabled = it } }
        scope.launch { prefs.evDrivingMode.collect { evDrivingMode = it } }
        scope.launch { prefs.evDrivingWhPerKm.collect { evDrivingWhPerKm = it } }
        scope.launch { prefs.evDrivingMultiplierPct.collect { evDrivingMultiplierPct = it } }
        scope.launch { prefs.evAuxWhPerKmX10.collect { evAuxWhPerKmX10 = it } }
        scope.launch { prefs.evAeroCoefX100.collect { evAeroCoefX100 = it } }
        scope.launch { prefs.evReservePct.collect { evReservePct = it } }
        scope.launch { prefs.evMaxChargeKw.collect { evMaxChargeKw = it } }
        scope.launch { prefs.evMaxDischargeKw.collect { evMaxDischargeKw = it } }
        scope.launch { prefs.evUseEpaBaseline.collect { evUseEpaBaseline = it } }

        // Profile lookup runs inline in the VHAL sendMessage callback (see
        // the `refreshEvProfileLookup(vd)` call in start()). Doing it there
        // avoids a flaky retry-when-forwarder-arrives dance and guarantees
        // every identity tick is seen.
    }

    private fun refreshEvProfileLookup(vd: ControlMessage.VehicleData) {
        val ctx = context ?: return
        val repo = EvProfilesRepository.getInstance(ctx)
        val profile = repo.lookup(vd.carMake, vd.carModel, vd.carYear)
        val newDrv = profile?.drivingWhPerKm
        val newChg = profile?.maxChargeKw
        if (newDrv != epaDrivingWhPerKm || newChg != epaMaxChargeKw) {
            epaDrivingWhPerKm = newDrv
            epaMaxChargeKw = newChg
            if (profile != null) {
                DiagnosticLog.i(
                    "ev_profiles",
                    "matched ${profile.key}: drv=${newDrv}Wh/km chg=${newChg}kW",
                )
            }
        }
    }

    /**
     * Compute the driving Wh/km override the C++ side should use. Returns a
     * negative value when the C++ derived formula should be used instead
     * (`derived` mode). Callers must pass the same `batteryWh`/`rangeM` that
     * will reach [JniSession::sendEnergyModelSensor] so the multiplier mode
     * matches.
     */
    private fun computeDrivingOverride(batteryWh: Int, rangeM: Int): Float {
        if (!evTuningEnabled) return -1f
        return when (evDrivingMode) {
            AppPreferences.EV_DRIVING_MODE_MANUAL -> evDrivingWhPerKm.toFloat()
            AppPreferences.EV_DRIVING_MODE_MULTIPLIER -> {
                if (rangeM <= 0 || batteryWh <= 0) return -1f
                val derived = (batteryWh.toFloat() / rangeM.toFloat()) * 1000f
                derived * (evDrivingMultiplierPct / 100f)
            }
            AppPreferences.EV_DRIVING_MODE_LEARNED -> {
                // Fall back to legacy derived path until the EMA has enough
                // data to be trustworthy (>= 1 km of valid samples).
                val snap = evLearnedEstimator?.activeSnapshot?.value
                if (snap?.usable == true) snap.whPerKm else -1f
            }
            else -> -1f
        }
    }

    private fun sendEnergyModelWithTuning(
        session: AasdkSession, batteryWh: Int, capacityWh: Int, rangeM: Int, chargeW: Int,
        logSafetyInfo: Boolean,
    ) {
        val learnerReady = evLearnedEstimator?.activeSnapshot?.value?.usable == true
        val requestedMode = when {
            !evTuningEnabled && evUseEpaBaseline -> "epa-baseline"
            else -> evDrivingMode
        }
        val activation = EvLearningActivationPolicy.evaluate(
            tuningEnabled = evTuningEnabled || evUseEpaBaseline,
            requestedMode = requestedMode,
            learnerReady = learnerReady,
        )
        if (logSafetyInfo) {
            DiagnosticLog.i(
                "vem_safety",
                "requested=${activation.requestedMode} learnerReady=${activation.learnerReady} " +
                    "wireEffective=${activation.wireEffectiveMode} safetyHolds=${activation.safetyHolds.joinToString(",")}",
            )
        }
        if (!activation.wireTuningAllowed) {
            // Production safety chokepoint: neither learned nor manually/profile-tuned
            // coefficients may reach the external VEM until its semantics and receiver
            // behavior have been validated. Observer/collector lifecycle is irrelevant.
            session.sendEnergyModel(batteryWh, capacityWh, rangeM, chargeW)
            return
        }

        // EPA baseline path: master tuning OFF, but user opted in to "use EPA
        // as baseline". Apply driving Wh/km and max charge kW from the bundled
        // profile when available. All other fields stay at hardcoded defaults
        // (i.e. < 0 → C++ derives) so behavior remains close to the legacy
        // path for unmatched vehicles.
        if (!evTuningEnabled) {
            if (!evUseEpaBaseline) {
                session.sendEnergyModel(batteryWh, capacityWh, rangeM, chargeW)
                return
            }
            val drv = epaDrivingWhPerKm?.toFloat() ?: -1f
            val chg = epaMaxChargeKw?.let { it * 1000 } ?: -1
            session.sendEnergyModel(
                batteryWh, capacityWh, rangeM, chargeW,
                drivingWhPerKm = drv,
                maxChargeW = chg,
            )
            return
        }
        session.sendEnergyModel(
            batteryWh, capacityWh, rangeM, chargeW,
            drivingWhPerKm = computeDrivingOverride(batteryWh, rangeM),
            auxWhPerKm = evAuxWhPerKmX10 / 10f,
            aeroCoef = evAeroCoefX100 / 100f,
            reservePct = evReservePct.toFloat(),
            maxChargeW = evMaxChargeKw * 1000,
            maxDischargeW = evMaxDischargeKw * 1000,
        )
    }

    private fun currentEvLearningActivation(learnerReady: Boolean): EvLearningActivationPolicy.State {
        val requestedMode = when {
            !evTuningEnabled && evUseEpaBaseline -> "epa-baseline"
            else -> evDrivingMode
        }
        return EvLearningActivationPolicy.evaluate(
            tuningEnabled = evTuningEnabled || evUseEpaBaseline,
            requestedMode = requestedMode,
            learnerReady = learnerReady,
        )
    }

    private fun evTuningSummary(batteryWh: Int, rangeM: Int): String {
        if (!evTuningEnabled) return ""
        val drv = when (evDrivingMode) {
            AppPreferences.EV_DRIVING_MODE_MANUAL -> "manual:${evDrivingWhPerKm}"
            AppPreferences.EV_DRIVING_MODE_MULTIPLIER -> {
                val derived = if (rangeM > 0) (batteryWh.toFloat() / rangeM.toFloat()) * 1000f else 0f
                val effective = (derived * (evDrivingMultiplierPct / 100f)).toInt()
                "x${evDrivingMultiplierPct}%(${effective})"
            }
            AppPreferences.EV_DRIVING_MODE_LEARNED -> {
                val snap = evLearnedEstimator?.activeSnapshot?.value
                if (snap?.usable == true)
                    "learned:${snap.whPerKm.toInt()}(${"%.1f".format(snap.sampleKm)}km)"
                else "learned:warmup"
            }
            else -> "derived"
        }
        return " [tuning=ON drv=$drv aux=${evAuxWhPerKmX10 / 10f} aero=${evAeroCoefX100 / 100f}" +
            " res=${evReservePct}% chg=${evMaxChargeKw}kW]"
    }

    private fun rejectCurrentEnergyModel(reason: String, detail: String): Boolean {
        DiagnosticLog.w("vem", "sendCurrentEnergyModel[$reason] rejected: $detail")
        return false
    }

    private fun sendCurrentEnergyModel(reason: String): Boolean {
        val session = aasdkSession ?: return rejectCurrentEnergyModel(reason, "no-session")
        val vd = _vehicleDataForwarder?.latestVehicleData?.value
            ?: return rejectCurrentEnergyModel(reason, "no-forwarder")
        val batteryWh = vd.evBatteryLevelWh?.toInt() ?: 0
        val capacityWh = vd.evBatteryCapacityWh?.toInt() ?: 0
        val rangeM = ((vd.rangeKm ?: 0f) * 1000).toInt()
        if (batteryWh <= 0 || capacityWh <= 0 || rangeM <= 0) {
            return rejectCurrentEnergyModel(reason, "no-ev-snapshot")
        }
        val chargeW = vd.evChargeRateW?.toInt() ?: 0
        DiagnosticLog.i(
            "vem",
            "sendCurrentEnergyModel[$reason]: level=${batteryWh}Wh cap=${capacityWh}Wh range=${rangeM}m charge=${chargeW}W${evTuningSummary(batteryWh, rangeM)}",
        )
        sendEnergyModelWithTuning(
            session, batteryWh, capacityWh, rangeM, chargeW, logSafetyInfo = true,
        )
        return true
    }

    fun forceSendEnergyModel(): Boolean = sendCurrentEnergyModel("manual")

    /** Snapshot of the currently matched EV profile, for the tuning UI. */
    data class EvProfileMatch(
        val key: String?,
        val displayName: String?,
        val drivingWhPerKm: Int?,
        val maxChargeKw: Int?,
    )

    fun currentEvProfileMatch(): EvProfileMatch {
        val vd = _vehicleDataForwarder?.latestVehicleData?.value
        val ctx = context ?: return EvProfileMatch(null, null, null, null)
        val profile = EvProfilesRepository.getInstance(ctx)
            .lookup(vd?.carMake, vd?.carModel, vd?.carYear)
        return EvProfileMatch(
            key = profile?.key,
            displayName = profile?.displayName ?: profile?.key,
            drivingWhPerKm = profile?.drivingWhPerKm,
            maxChargeKw = profile?.maxChargeKw,
        )
    }
}
