package com.leaplink.app.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaCodecInfo
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.leaplink.app.diagnostics.DiagnosticLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * MediaCodec-based video decoder that renders OAL video frames to a Surface.
 *
 * Uses synchronous MediaCodec mode:
 * - onFrame() is called from the transport IO thread — queues input buffers directly
 * - A dedicated output drain thread dequeues and renders output buffers
 *
 * Lifecycle:
 * 1. attach(surface) — bind output surface
 * 2. onFrame(codecConfig) — configure codec from SPS/PPS
 * 3. onFrame(idr) — first keyframe starts decode
 * 4. onFrame(p-frame) — ongoing decode
 * 5. detach() — release codec and surface binding
 */
class MediaCodecDecoder(
    private val codecPreference: String = "h264",
    private val scalingMode: String = "letterbox", // "letterbox" or "crop"
    private val seedIdrThresholds: SeedIdrThresholds = SeedIdrThresholds(),
    private val onSessionRestartNeeded: (String) -> Unit = {},
    /**
     * A tela voltou e a cadeia de referência do Android Auto se perdeu (quadros
     * descartados com a superfície fora). Quem cria liga ao pulso de foco que faz o
     * celular mandar um IDR novo.
     */
    private val onReferenceChainLost: () -> Unit = {},
) : VideoDecoder {

    companion object {
        private const val TAG = "MediaCodecDecoder"

        /**
         * How long to drop P-frames waiting for a fresh IDR after re-attach.
         *
         * There is no reliable way to ask the phone for one: the request is a
         * VideoFocusIndication, which gearhead ignores for this purpose. Past
         * this point a brief patch of blockiness is much better than a picture
         * frozen indefinitely.
         */
        private const val AWAITING_IDR_TIMEOUT_MS = 3_000L
        private const val INPUT_TIMEOUT_US = 16000L // 16ms — one frame period at 60fps
        private const val INPUT_TIMEOUT_BEHIND_US = 5000L // 5ms — shorter when catching up
        private const val OUTPUT_TIMEOUT_US = 1000L // 1ms timeout for output drain
        private const val STATS_INTERVAL_MS = 500L
        // Seed cutoffs are codec-specific and user-configurable. The archive has
        // an 8,176-byte H.264 startup splash, 898-1,075-byte H.265 placeholders,
        // and legitimate H.265 content IDRs down to 43,026 bytes. One global
        // 50,000-byte cutoff therefore blanked Clark's healthy stream for 2.5s.
        // After accepting a seed IDR, silently decode P-frames for this long before
        // rendering. Era 2,5 s, na esperança de os quadros P completarem a imagem — no
        // C10 (teste87, 23/10/2026) não completam: as 13 conexões do Android Auto
        // mostraram a semente verde por 1,5 a 5 s, até o IDR real, que chegou entre 2,6
        // e 7,4 s depois da semente. Agora a semente não aparece: a tela fica escura até
        // o IDR real, e só sem ele em 8 s o desenho é liberado (a tela de aprovação
        // estática, que nunca manda outro IDR, do item C de 08/10).
        private const val SEED_WARMUP_MS = 8_000L
    }

    init {
        val message = "Seed IDR thresholds: h264=${seedIdrThresholds.h264Bytes} " +
            "h265=${seedIdrThresholds.h265Bytes} vp9=${seedIdrThresholds.vp9Bytes}"
        Log.i(TAG, message)
        DiagnosticLog.i("video", message)
    }

    private val _decoderState = MutableStateFlow(DecoderState.IDLE)
    override val decoderState: StateFlow<DecoderState> = _decoderState.asStateFlow()

    private val _stats = MutableStateFlow(VideoStats())
    override val stats: StateFlow<VideoStats> = _stats.asStateFlow()

    @Volatile private var codec: MediaCodec? = null
    /** Serializes releaseCodec invocations. Without this, the drain thread,
     *  the frame-input coroutine, the surface-detach path, and the
     *  SessionManager teardown can all race into release() concurrently and
     *  produce a storm of stop()/release() calls on the same MediaCodec
     *  instance — observed in production as 20+ "Codec released (reset #1)"
     *  log lines at the same millisecond, which on some Qualcomm decoders
     *  leaves the codec in an unrecoverable state. */
    private val codecReleaseLock = Any()
    @Volatile private var activeDecoderName: String? = null
    @Volatile private var surface: Surface? = null
    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0

    private var codecConfigData: ByteArray? = null
    private var cachedIdrFrame: VideoFrame? = null  // IDR that arrived before surface was attached
    @Volatile private var receivedIdr = false
    private var mimeType: String = CodecSelector.codecToMime(codecPreference)

    /** O mime com que o decoder aberto foi configurado; `null` sem decoder. */
    @Volatile private var configuredMime: String? = null
    /** A resolução com que o decoder aberto foi configurado; ver [handleCodecConfig]. */
    @Volatile private var configuredDims: Pair<Int, Int>? = null
    /**
     * O tamanho real do vídeo (SPS lida ou formato de saída do decoder). Os
     * cabeçalhos dos quadros trazem o tamanho da sessão (2560×1440), não o que o
     * celular escolheu: no Android Auto sem fio (teste46, 19/10) ele escolheu
     * 1280×720 e a tela mediu as barras como se o quadro fosse 1440p.
     */
    @Volatile private var decodedDims: Pair<Int, Int>? = null
    private var detectedCodec: String = codecPreference

    // ---- #18 H.265 green-startup diagnostics -------------------------------
    // Purpose: separate the three candidate causes of "green for the first 60s"
    // that are indistinguishable in the current logs:
    //   (a) a non-picture keyframe (gearhead's ~8176B splash) opening the render
    //       gate, then 60s of P-frames anchored to it (gearhead's wireless
    //       keyframe interval is hard-coded to 60s — teardown p000/acgw.java);
    //   (b) H.265 SPS parse failure -> decoder configured at fallback 1920x1080
    //       while the stream is actually 1440p/4K;
    //   (c) colour-standard mismatch (gearhead sets BT.709 explicitly on its HEVC
    //       encoder, p000/iiw.java; we never set KEY_COLOR_STANDARD on the decoder).
    // Counters are reset on each codec config so they describe the current stream.
    /** P-frames fed to the decoder since the last IDR. Distinguishes "P-frames
     *  flowing but never re-anchored" from "encoder silent" — opposite fixes. */
    private val pFramesSinceIdr = AtomicLong(0)
    /** Wall-clock of the last IDR that opened the render gate. */
    @Volatile private var lastRealIdrMs = 0L
    /** Count of IDRs seen this stream, by classification. */
    private var realIdrCount = 0
    private var subThresholdIdrCount = 0

    /** True when the current stream is H.265 — gates the verbose #18 logging. */
    private fun isH265Stream(): Boolean =
        detectedCodec == "h265" || detectedCodec == "hevc" || mimeType == CodecSelector.MIME_H265

    /** Emit the #18 diagnostic line for an IDR, naming the branch that consumed it. */
    private fun logIdrDiag(branch: String, frame: VideoFrame) {
        if (!isH265Stream()) return
        val thresholdBytes = SeedIdrPolicy.thresholdBytes(detectedCodec, seedIdrThresholds)
        val sinceLast = if (lastRealIdrMs > 0) System.currentTimeMillis() - lastRealIdrMs else -1L
        val msg = "H265-IDR branch=$branch size=${frame.data.size}B " +
                "threshold=$thresholdBytes pSinceLastIdr=${pFramesSinceIdr.get()} " +
                "msSinceLastIdr=$sinceLast real=$realIdrCount sub=$subThresholdIdrCount " +
                "renderGate=$renderingEnabled outFmt=$outputFormatReceived"
        Log.i(TAG, msg)
        DiagnosticLog.i("video", msg)
    }
    // -----------------------------------------------------------------------

    /**
     * Set the negotiated codec type from the AA protocol (video setup response).
     * Must be called before video frames arrive.
     * @param aaCodecType aasdk MediaCodecType: 3=H.264, 5=VP9, 7=H.265
     */
    fun setNegotiatedCodec(aaCodecType: Int) {
        val newCodec = SeedIdrPolicy.codecForAaType(aaCodecType) ?: return
        if (newCodec != detectedCodec) {
            val newMime = CodecSelector.codecToMime(newCodec)
            Log.i(TAG, "Negotiated codec from AA protocol: $newCodec ($newMime) — was $detectedCodec ($mimeType)")
            detectedCodec = newCodec
            mimeType = newMime
        }
    }

    // Output drain thread
    private var drainThread: Thread? = null
    private val drainRunning = AtomicBoolean(false)

    // Stats tracking
    private val framesDecoded = AtomicLong(0)
    private val surfaceSubmissions = AtomicLong(0)
    /** Output buffers handed to the Surface, distinct from buffers merely decoded or discarded. */
    val surfaceFramesSubmitted: Long get() = surfaceSubmissions.get()
    private val framesDropped = AtomicLong(0)
    private var codecResetCount = 0
    private var lastStatsTime = 0L
    private var lastStatsFrames = 0L
    @Volatile private var currentFps = 0f
    @Volatile private var firstFrameRendered = false

    /**
     * Há uma imagem desta conexão na superfície de agora. Falso numa superfície nova
     * (troca de tela cheia) e num codec novo, até o primeiro quadro desenhado; a tela
     * mostra o ícone do protocolo pulsando enquanto isso, em vez do preto.
     */
    @Volatile private var pictureOnSurface = false

    private fun setPictureOnSurface(value: Boolean) {
        if (pictureOnSurface == value) return
        pictureOnSurface = value
        updateStats(null)
    }

    /** Algum quadro ja chegou a tela neste codec. Ver SessionManager.awaitingPhoneApproval. */
    val hasRenderedFrame: Boolean get() = firstFrameRendered
    @Volatile private var decodeStartTimeMs = 0L

    private val _needsKeyframeFlow = MutableStateFlow(false)
    override val needsKeyframe: StateFlow<Boolean> = _needsKeyframeFlow.asStateFlow()
    @Volatile private var _needsKeyframe = false

    /**
     * Marca a necessidade de quadro-chave nos **dois** estados de uma vez. Os erros de
     * codec (fila de entrada e drenagem) escreviam só o campo, e quem observa pelo
     * [needsKeyframe] — a ponte do CarPlay — nunca via o pedido.
     */
    private fun markNeedsKeyframe() {
        _needsKeyframe = true
        _needsKeyframeFlow.value = true
    }

    /**
     * Modo estrito da cadeia de referência, ligado pelo CarPlay (`CarPlayMediaBridge`).
     *
     * Um quadro que não entra no codec (sem buffer de entrada, ou PTS voltando) deixa
     * os dependentes dele sem referência: decodificá-los dá blocos que se espalham até
     * o próximo IDR. No CarPlay há como pedir esse IDR (`forceKeyFrame`), então a perda
     * fecha a porta dos dependentes e marca o pedido. No Android Auto não há pedido
     * que o celular honre (ver `awaitingFreshIdr`), e esperar um IDR que não vem
     * congelaria a tela — por isso o padrão é desligado e o AA segue como estava.
     */
    @Volatile var invalidateReferenceOnInputDrop: Boolean = false
    @Volatile private var carPlayVideoSession: CarPlayVideoSession? = null

    /**
     * `KEY_OPERATING_RATE` do Android Auto: a trava de 30 fps, como o CarPlay já
     * informa pela [CarPlayVideoSession]. O decoder Qualcomm dimensiona o clock pela
     * taxa pedida em vez de adivinhar pela fila. Vai a 0 (sem a chave) quando o
     * fabricante recusa no configure ou o codec falha antes do primeiro quadro.
     */
    @Volatile private var aaOperatingRate = ProjectionFrameRate.androidAutoFps
    @Volatile private var activeOperatingRate = 0
    private var presentationThread: HandlerThread? = null

    internal fun beginCarPlayVideo(session: CarPlayVideoSession) {
        if (session.cancelled() || carPlayVideoSession === session) return
        // Decodificador novo a cada sessão: o de antes pode ter ficado aberto (o Android
        // Auto que saiu do cabo de repente) e, reaproveitado, não entregou nenhum quadro.
        endStream("sessão nova do CarPlay")
        carPlayVideoSession = session
        invalidateReferenceOnInputDrop = true
        DiagnosticLog.i("video", "CarPlay decoder policy inputAgeMs=150 smooth=${session.smooth} operatingRate=${session.operatingRate}")
    }

    /** O CarPlay está usando este decodificador agora. */
    val carPlayVideoActive: Boolean get() = carPlayVideoSession != null

    internal fun endCarPlayVideo(session: CarPlayVideoSession) {
        if (carPlayVideoSession !== session) return
        carPlayVideoSession = null
        invalidateReferenceOnInputDrop = false
        presentationThread?.quitSafely()
        presentationThread = null
    }

    private fun onInputDropped(frame: VideoFrame) {
        if (!invalidateReferenceOnInputDrop) return
        carPlayVideoSession?.metrics?.rejected()
        if (receivedIdr) {
            Log.w(TAG, "Input drop broke the reference chain (keyframe=${frame.isKeyframe}) — waiting for IDR")
            DiagnosticLog.w("video", "Reference chain broken by input drop; waiting for IDR")
        }
        receivedIdr = false
        if (keyframeWaitSince == 0L) keyframeWaitSince = System.currentTimeMillis()
        markNeedsKeyframe()
    }
    private var pendingWidth: Int? = null
    private var pendingHeight: Int? = null

    // Drop-only stats tracking — updates stats even when only dropping frames
    private var lastDropStatsTime = 0L
    private var lastDropStatsCount = 0L
    private val DROP_STATS_INTERVAL_MS = 1000L

    // Bitrate tracking — rolling window
    private var bitrateWindowStartMs = 0L
    private var bitrateWindowBytes = 0L
    private var currentBitrateKbps = 0f
    private val BITRATE_WINDOW_MS = 1000L

    // Late frame tracking — PTS monotonicity
    @Volatile private var lastQueuedPtsMs = -1L
    private var consecutiveDrops = 0

    // Seed IDR warmup: when a tiny seed IDR is accepted, we decode P-frames
    // silently for SEED_WARMUP_MS before enabling rendering. This avoids
    // showing green (uninitialized decoder buffer) while still getting
    // near-instant video once the warmup completes.
    @Volatile private var seedIdrTimeMs = 0L

    // Render gate: don't render output until after a valid keyframe has been
    // queued to the decoder. Prevents green/blocky frames from P-frames
    // decoded before a valid IDR reference is established.
    // The bridge-side fix (no stale IDR replay) ensures the first IDR the app
    // receives is always fresh from the phone, so a single-IDR gate suffices.
    @Volatile private var renderingEnabled = false
    // After replaying a cached IDR on surface re-attach, P-frames will
    // reference content we never decoded (we missed everything between
    // the cached IDR and now). Feed them to the decoder → blocky artifacts.
    // Instead, drop all P-frames until a fresh real IDR arrives from the
    // phone, showing a frozen-but-clean cached frame in the meantime.
    @Volatile private var awaitingFreshIdr = false

    /** When [awaitingFreshIdr] was armed, so the gate cannot latch forever. */
    @Volatile private var awaitingFreshIdrSince = 0L

    /**
     * Timestamp of the last real IDR, used to predict when the next one is due.
     *
     * The phone sends them on its own GOP schedule and ignores our requests, so
     * the only honest progress bar is one built from observed history. Measured
     * across the log archive: median 139s between IDRs, p90 173s, max 263s.
     */
    @Volatile private var lastRealIdrAtMs = 0L

    /**
     * True while the surface is detached and the codec must not be fed.
     *
     * Queueing into a codec whose output surface was destroyed throws on every
     * call and leaves it unusable, which defeats the point of keeping it.
     */
    @Volatile private var inputPaused = false
    override val isInputPaused: Boolean get() = inputPaused

    /** Quadros descartados desde o último [detach] com o codec vivo. */
    @Volatile private var framesDroppedWhilePaused = 0

    /** O [cachedIdrFrame] atual chegou com a superfície fora. */
    @Volatile private var idrCachedWhilePaused = false

    /** Tela em branco até o próximo IDR; o portão de [AWAITING_IDR_TIMEOUT_MS] libera. */
    @Volatile private var blankUntilFreshIdr = false

    /** When the current keyframe wait started, for the progress readout. */
    @Volatile private var keyframeWaitSince = 0L

    /** Observed intervals between real IDRs, newest last. Small on purpose. */
    private val idrIntervals = ArrayDeque<Long>()

    /**
     * Best estimate of the phone's IDR period, in ms, or null before we have
     * seen two. Median of observed intervals — resistant to the one-off long
     * gap that follows a reconnect.
     */
    val estimatedIdrPeriodMs: Long?
        get() = synchronized(idrIntervals) {
            if (idrIntervals.size < 2) null
            else idrIntervals.sorted()[idrIntervals.size / 2]
        }

    /** How long the picture has been frozen waiting for a fresh IDR, or null. */
    val awaitingIdrForMs: Long?
        get() = if (awaitingFreshIdr && awaitingFreshIdrSince > 0)
            System.currentTimeMillis() - awaitingFreshIdrSince else null
    // Skip first few frames after codec init to avoid green hue from resolution
    // transition. When codec is configured at 1920x1080 but video is 2560x1440,
    // the first frames decode with wrong color plane alignment until the codec
    // internally adjusts via output format change.
    @Volatile private var outputFormatReceived = false

    override fun attach(surface: Surface, width: Int, height: Int) {
        if (!surface.isValid) {
            Log.w(TAG, "Ignoring invalid output surface ${width}x${height}")
            DiagnosticLog.w("video", "Invalid output surface ignored: ${width}x${height}")
            return
        }
        val surfaceChanged = this.surface !== surface
        this.surface = surface
        if (surfaceChanged) setPictureOnSurface(false)
        this.surfaceWidth = width
        this.surfaceHeight = height
        Log.i(TAG, "Surface attached: ${width}x${height} (surfaceChanged=$surfaceChanged, codecActive=${codec != null}, receivedIdr=$receivedIdr, renderingEnabled=$renderingEnabled)")
        DiagnosticLog.i("video", "Surface attached: ${width}x${height} surfaceChanged=$surfaceChanged codecActive=${codec != null} renderGate=$renderingEnabled")

        // Fast path: a live codec can be handed the new surface directly.
        //
        // This is the return half of the detach() change — swapping the output
        // surface keeps the decode chain and its P-frame anchor intact, so the
        // picture comes back immediately instead of waiting out the phone's
        // ~139s median IDR interval. Only available while the codec still
        // exists, which is why detach() no longer releases it.
        if (surfaceChanged && codec != null) {
            // Use attach()'s non-null parameter, not the nullable field.
            // setOutputSurface throws on null and detach() sets the field null.
            val target = surface ?: return
            val swapped = runCatching { codec?.setOutputSurface(target) }.isSuccess
            when (SurfaceRecoveryPolicy.afterSwap(
                swapSucceeded = swapped,
                hasCachedRealIdr = cachedIdrFrame != null,
            )) {
                SurfaceRecoveryAction.KEEP_LIVE_CODEC -> {
                    inputPaused = false
                    val dropped = framesDroppedWhilePaused
                    val pausedIdr = cachedIdrFrame?.takeIf { idrCachedWhilePaused }
                    framesDroppedWhilePaused = 0
                    idrCachedWhilePaused = false
                    val resume = SurfaceRecoveryPolicy.afterLiveSwap(
                        strictReferenceChain = invalidateReferenceOnInputDrop,
                        framesDroppedWhilePaused = dropped,
                        hasIdrFromPause = pausedIdr != null,
                    )
                    Log.i(TAG, "Swapped output surface on the live codec — $resume (dropped=$dropped)")
                    DiagnosticLog.i("video", "Output surface swapped on live codec — $resume " +
                        "droppedWhileAway=$dropped idrFromPause=${pausedIdr != null}")
                    when (resume) {
                        LiveSwapResume.RESUME, LiveSwapResume.RESUME_AND_REQUEST_KEYFRAME -> {
                            awaitingFreshIdr = false
                            renderingEnabled = true
                            // The new surface starts empty, and an iPhone on a static
                            // screen sends nothing to draw on it: the triple-tap toggle
                            // left the picture black (C10, 11/10/2026). CarPlay honours
                            // forceKeyFrame, so ask for one; the next IDR clears it.
                            if (resume == LiveSwapResume.RESUME_AND_REQUEST_KEYFRAME) markNeedsKeyframe()
                        }
                        LiveSwapResume.REPLAY_PAUSED_IDR_AND_WAIT, LiveSwapResume.BLANK_UNTIL_IDR -> {
                            // Os quadros P de agora apontam para o que foi descartado
                            // com a tela fora (a câmera de ré do C10, 20/10/2026):
                            // desenhá-los é a tela verde até o IDR seguinte.
                            if (pausedIdr != null) {
                                cachedIdrFrame = null
                                handleKeyframe(pausedIdr)
                            } else {
                                renderingEnabled = false
                                blankUntilFreshIdr = true
                            }
                            awaitingFreshIdr = true
                            awaitingFreshIdrSince = System.currentTimeMillis()
                            markNeedsKeyframe()
                            if (keyframeWaitSince == 0L) keyframeWaitSince = System.currentTimeMillis()
                            updateStats(null)
                            onReferenceChainLost()
                        }
                    }
                    return
                }
                SurfaceRecoveryAction.RESTART_SESSION -> {
                    inputPaused = false
                    Log.w(TAG, "setOutputSurface rejected with no cached real IDR — restarting the AA session")
                    DiagnosticLog.w("video", "Output surface swap failed without cached IDR — restarting session")
                    releaseCodec()
                    onSessionRestartNeeded("surface swap rejected without cached IDR")
                    return
                }
                SurfaceRecoveryAction.RECONFIGURE_WITH_CACHED_IDR -> {
                    inputPaused = false
                    Log.w(TAG, "setOutputSurface rejected — reconfiguring from the cached real IDR")
                    DiagnosticLog.w("video", "setOutputSurface rejected — reconfiguring codec from cached IDR")
                    releaseCodec()
                }
            }
        }

        // Only reconfigure codec if the Surface object itself changed (e.g., after surfaceDestroyed).
        // Size-only changes don't require codec reset — MediaCodec renders to whatever size the surface is.
        if (surfaceChanged) {
            codecConfigData?.let { config ->
                configureCodec(config)
                // Codec configured from cached SPS/PPS, but the IDR that arrived with it
                // was likely lost (surface wasn't attached when it arrived during replay).
                // Check if we have a cached IDR to replay before requesting a fresh one.
                val cachedIdr = cachedIdrFrame
                if (cachedIdr != null && codec != null) {
                    Log.i(TAG, "Replaying cached IDR (${cachedIdr.data.size} bytes) after surface attach")
                    DiagnosticLog.i("video", "Replaying cached IDR (${cachedIdr.data.size} bytes) after surface attach")
                    cachedIdrFrame = null
                    handleKeyframe(cachedIdr)
                    // Cached IDR gives us a fast unblank, but it's only the
                    // anchor frame for a P-frame chain we no longer have
                    // (we missed everything between when the IDR was sent
                    // and now). Drop all P-frames until a fresh real IDR
                    // arrives — shows a frozen-but-clean cached frame
                    // instead of progressively-corrupting blocky garbage.
                    awaitingFreshIdr = true
                    awaitingFreshIdrSince = System.currentTimeMillis()
                    // TRUE, not false: this is exactly the state the "waiting for
                    // video" indicator exists to describe. It was cleared here, so
                    // waitingForKeyframe read false during the one situation the
                    // user actually sees — a frozen cached frame with the stream
                    // reporting healthy.
                    _needsKeyframe = true
                    if (keyframeWaitSince == 0L) keyframeWaitSince = System.currentTimeMillis()
                    _needsKeyframeFlow.value = true
                    // Publish immediately. updateStats() normally runs off the
                    // decode path, and during a black screen nothing decodes —
                    // so the flag the "waiting for video" indicator reads was
                    // only ever pushed once video was already back.
                    updateStats(null)
                } else {
                    // No cached IDR to replay: the screen is blank until the
                    // phone sends one, which is exactly the wait to advertise.
                    _needsKeyframe = true
                    if (keyframeWaitSince == 0L) keyframeWaitSince = System.currentTimeMillis()
                    _needsKeyframeFlow.value = true  // Signal caller to request IDR
                    updateStats(null)
                }
            }
        }
    }

    override fun detach() {
        // Keep the codec alive across a transient nav-away.
        //
        // Releasing it here is what makes a two-second glance at another app cost
        // a black screen for up to two minutes: the codec dies, the return path
        // has to reconfigure from cached SPS/PPS, and the resulting stream is
        // anchorless until the phone sends its next periodic IDR. Measured across
        // the log archive, that arrives every 139s at the median (p90 173s, max
        // 263s) — and we cannot ask for one, because requestKeyframe is advisory
        // and gearhead ignores it.
        //
        // MediaCodec.setOutputSurface() exists precisely for this: hand the codec
        // a new surface without tearing down the decode chain, so the P-frame
        // chain stays valid and the picture resumes immediately. Only fall back
        // to a full release if the codec refuses the swap.
        if (codec != null) {
            // Stop feeding it FIRST.
            //
            // Keeping the codec alive is only useful if it is still usable when
            // we come back. Left running, the drain thread keeps queueing frames
            // into a codec whose output surface has been destroyed, and every
            // call throws IllegalStateException — thousands of them across a
            // 17-second nav-away, after which setOutputSurface() is rejected
            // because the codec is already in an error state. Measured:
            //
            //     01:12:39.022  Surface detached, codec kept alive
            //     01:12:50…55   W Codec in bad state (IllegalStateException) xN
            //     01:12:56.303  setOutputSurface rejected — reconfiguring codec
            //
            // Pausing input keeps it in a state the swap can actually accept.
            inputPaused = true
            framesDroppedWhilePaused = 0
            idrCachedWhilePaused = false
            Log.i(TAG, "Detaching surface — pausing input, keeping codec alive for a fast return")
            DiagnosticLog.i("video", "Surface detached, codec kept alive (input paused)")
            surface = null
            surfaceWidth = 0
            surfaceHeight = 0
            return
        }
        Log.i(TAG, "Detaching surface")
        releaseCodec()
        // Keep codecConfigData and cachedIdrFrame across detach. This path
        // fires on transient backgrounding (nav-away to AAOS home, OEM
        // overlays, etc.) where the AA session is still alive and the phone
        // does NOT re-send SPS/PPS — only an IDR in response to our
        // VideoFocusIndication. Wiping the cached config would leave the
        // decoder unconfigurable on return, producing permanent black until
        // the phone's next periodic IDR (~2 min) coincides with re-attach.
        // Phone-switch / session-teardown wipes happen via [release] instead.
        surface = null
        surfaceWidth = 0
        surfaceHeight = 0
    }

    override fun onFrame(frame: VideoFrame) {
        // While detached, keep the codec untouched so the surface swap can
        // succeed on return. Frames arriving now are for a screen nobody can
        // see; queueing them only throws and poisons the codec.
        if (inputPaused) {
            // Still cache config and the newest IDR — they are what lets the
            // fallback reconfigure path work if the swap is refused.
            val seedThresholdBytes = SeedIdrPolicy.thresholdBytes(detectedCodec, seedIdrThresholds)
            if (frame.isKeyframe &&
                (seedThresholdBytes == 0 || frame.data.size >= seedThresholdBytes)
            ) {
                cachedIdrFrame = frame
                idrCachedWhilePaused = true
            }
            framesDroppedWhilePaused++
            framesDropped.incrementAndGet()
            onInputDropped(frame)
            // Keeps the elapsed-wait readout ticking once a second while nothing
            // decodes — otherwise the progress text freezes at its first value.
            updateDropStats()
            return
        }

        // Track video dimensions from frame headers
        if (frame.width > 0 && frame.height > 0) {
            pendingWidth = frame.width
            pendingHeight = frame.height
        }

        // Track bitrate from frame sizes
        trackBitrate(frame.length)

        when {
            frame.isCodecConfig && frame.isKeyframe -> {
                // Combined SPS/PPS + IDR frame — configure codec, then queue the keyframe.
                // But verify the data actually contains IDR NALs — the bridge replay may
                // incorrectly flag SPS/PPS-only data as keyframe.
                handleCodecConfig(frame)
                if (NalParser.containsIdr(frame.data)) {
                    handleKeyframe(frame)
                } else {
                    Log.w(TAG, "Frame flagged as codec_config+keyframe but no IDR NAL found (${frame.data.size} bytes)")
                }
            }
            frame.isCodecConfig -> {
                handleCodecConfig(frame)
                // H.265 phones often send VPS+SPS+PPS+IDR in one buffer.
                // C++ scans all NALs now, but as defense-in-depth: if the
                // codec is ready and the buffer contains an IDR, process it.
                if (codec != null && !receivedIdr && NalParser.containsIdr(frame.data)) {
                    Log.i(TAG, "Config frame contains embedded IDR — processing as keyframe")
                    DiagnosticLog.i("video", "Config frame has embedded IDR, processing")
                    handleKeyframe(frame)
                }
            }
            frame.isEndOfStream -> handleEndOfStream()
            frame.isKeyframe -> handleKeyframe(frame)
            else -> handleRegularFrame(frame)
        }
    }

    override fun requestKeyframe(): Boolean {
        if (_needsKeyframe) return false
        _needsKeyframe = true
        _needsKeyframeFlow.value = true
        return true
    }

    override fun pause() {
        Log.i(TAG, "Pausing decoder")
        releaseCodec()
        _decoderState.value = DecoderState.PAUSED
    }

    override fun resume() {
        Log.i(TAG, "Resuming decoder")
        _decoderState.value = DecoderState.IDLE
        receivedIdr = false
        awaitingFreshIdr = false
        _needsKeyframe = true
        _needsKeyframeFlow.value = true
        codecConfigData?.let { config ->
            if (surface != null) configureCodec(config)
        }
    }

    /**
     * Fecha o vídeo da sessão que acabou, mantendo a superfície: a próxima sessão abre um
     * decodificador novo. No C10 (24/10/2026, teste99) o Android Auto saiu do cabo, o
     * decodificador dele ficou aberto, o CarPlay sem fio o reaproveitou ("Codec already
     * active") e nenhum quadro saiu: som sem imagem, e o `stop()` da recuperação travou o
     * hardware até reiniciar a central. Criar outro custa ~160 ms, escondidos na espera
     * do primeiro quadro-chave.
     */
    fun endStream(reason: String) {
        if (codec == null && codecConfigData == null && cachedIdrFrame == null) return
        DiagnosticLog.i("video", "Fim do vídeo da sessão ($reason): decodificador liberado")
        releaseCodec()
        cachedIdrFrame = null
        codecConfigData = null
        _decoderState.value = DecoderState.IDLE
    }

    override fun release() {
        releaseCodec()
        cachedIdrFrame = null
        // O fim de sessão apaga também o config guardado. Sem isso, a volta da tela
        // (attach com superfície nova) recriava um codec com o config da sessão já
        // encerrada, preso à superfície, e o decodificador da sessão seguinte não
        // conseguia se configurar nela: IllegalArgumentException em todos os codecs e
        // o CarPlay caía sem imagem (teste54, 10:38–10:39). O afastamento passageiro
        // usa detach, que continua guardando o config.
        codecConfigData = null
        _decoderState.value = DecoderState.IDLE
    }

    private fun handleCodecConfig(frame: VideoFrame) {
        Log.i(TAG, "Codec config received: ${frame.data.size} bytes (flags=0x${frame.flags.toString(16)})")
        DiagnosticLog.i("video", "Codec config received: ${frame.data.size} bytes")

        // Auto-detect codec from NAL stream data — the bridge controls what codec
        // the phone uses, so the actual stream may differ from the app's preference.
        val streamCodec = detectCodecFromConfig(frame.data)
        if (streamCodec != null && streamCodec != detectedCodec) {
            val newMime = CodecSelector.codecToMime(streamCodec)
            Log.i(TAG, "Codec auto-detected from stream: $streamCodec ($newMime) — was $detectedCodec ($mimeType)")
            DiagnosticLog.i("video", "Codec auto-detected: $streamCodec (was $detectedCodec)")
            detectedCodec = streamCodec
            mimeType = newMime
            // Force full reconfigure with new codec
            releaseCodec()
        }

        // New SPS/PPS means a new stream — any cached IDR from a previous session
        // is now invalid and would produce corrupt video if replayed. Clear it.
        if (cachedIdrFrame != null) {
            Log.i(TAG, "Clearing stale cached IDR (new codec config received)")
            cachedIdrFrame = null
        }

        // O decoder aberto é de outro codec (o AA deixou um H.265 aberto e o CarPlay
        // chega em H.264): reaproveitá-lo decodifica lixo — o "borrão" do carro em
        // 15/10. setNegotiatedCodec só troca o esperado; quem fecha o velho é aqui.
        if (codec != null && configuredMime != null && configuredMime != mimeType) {
            Log.i(TAG, "Open decoder is $configuredMime but the stream is $mimeType — reconfiguring")
            DiagnosticLog.i("video", "Decoder aberto em $configuredMime, fluxo em $mimeType — reconfigurando")
            releaseCodec()
        }

        // O mesmo codec com outra resolução: o AA deixou um H.265 de 2560x1440 aberto e
        // o CarPlay chegou em H.265 de 2560x1176. Sem reabrir, o "já ativo" abaixo
        // reaproveitava o decoder velho e a tela virava um borrão (carro, 15/10 23:23).
        val streamDims = spsDimensions(frame.data)
        val openDims = configuredDims
        if (codec != null && streamDims != null && openDims != null && streamDims != openDims) {
            Log.i(TAG, "Open decoder is ${openDims.first}x${openDims.second} but the stream is ${streamDims.first}x${streamDims.second} — reconfiguring")
            DiagnosticLog.i("video", "Decoder aberto em ${openDims.first}x${openDims.second}, fluxo em " +
                "${streamDims.first}x${streamDims.second} — reconfigurando")
            releaseCodec()
        }

        // Skip reconfigure if the codec is already running.
        // H.265 SPS/PPS varies slightly between frames (timing metadata changes),
        // but the resolution and codec profile stay the same. Reconfiguring on every
        // SPS change creates an infinite reset loop where receivedIdr never becomes true.
        // Only reconfigure if we don't have a codec yet (first config) or codec errored out.
        if (codec != null && _decoderState.value == DecoderState.DECODING) {
            Log.d(TAG, "Codec already active — skipping reconfigure")
            // Still save the latest config data for potential future codec reset
            codecConfigData = frame.data.copyOf()
            return
        }

        codecConfigData = frame.data.copyOf()
        receivedIdr = false
        awaitingFreshIdr = false
        // #18: counters describe the CURRENT stream only.
        pFramesSinceIdr.set(0)
        lastRealIdrMs = 0L
        realIdrCount = 0
        subThresholdIdrCount = 0
        _needsKeyframe = true  // Request IDR after codec reconfigure
        _needsKeyframeFlow.value = true

        if (surface != null) {
            configureCodec(frame.data)
        }
    }

    private fun handleKeyframe(frame: VideoFrame) {
        if (codec == null) {
            if (CodecSelector.isNalCodec(detectedCodec)) {
                // H.264/H.265: try to extract SPS/PPS/VPS from the IDR frame.
                val hasInlineConfig = if (detectedCodec == "h265" || detectedCodec == "hevc") {
                    NalParser.isH265CodecConfig(frame.data)
                } else {
                    val nalTypes = NalParser.collectH264NalTypes(frame.data)
                    nalTypes.contains(NalParser.H264_NAL_SPS)
                }
                if (hasInlineConfig) {
                    Log.i(TAG, "IDR contains inline SPS/PPS — extracting codec config")
                    handleCodecConfig(frame)
                    if (surface == null) {
                        // Surface not attached — cache IDR for instant replay on reattach
                        Log.i(TAG, "IDR with inline config but no surface — caching (${frame.data.size} bytes)")
                        DiagnosticLog.i("video", "IDR cached (no surface, inline config): ${frame.data.size} bytes")
                        cachedIdrFrame = frame
                        return
                    }
                    // Fall through to queue as keyframe below
                } else if (codecConfigData != null) {
                    // IDR arrived but codec not ready yet (still configuring) or
                    // surface not attached. Cache it for replay when codec/surface is ready.
                    Log.i(TAG, "IDR received but codec not ready — caching for replay (${frame.data.size} bytes)")
                    DiagnosticLog.i("video", "IDR cached (codec configuring): ${frame.data.size} bytes")
                    cachedIdrFrame = frame
                    return
                } else {
                    Log.w(TAG, "IDR received but codec not configured (no inline SPS), dropping")
                    framesDropped.incrementAndGet()
                    return
                }
            } else {
                // VP9/AV1: no SPS/PPS needed — configure codec from frame dimensions
                Log.i(TAG, "Non-NAL keyframe, configuring codec directly (${frame.width}x${frame.height})")
                val w = if (frame.width > 0) frame.width else pendingWidth ?: surfaceWidth
                val h = if (frame.height > 0) frame.height else pendingHeight ?: surfaceHeight
                if (surface != null && w > 0 && h > 0) {
                    configureCodecDirect(w, h)
                } else if (surface == null) {
                    Log.i(TAG, "Keyframe received but no surface — caching for later replay")
                    cachedIdrFrame = frame
                    return
                } else {
                    Log.w(TAG, "Keyframe but no surface or dimensions, dropping")
                    framesDropped.incrementAndGet()
                    return
                }
            }
        }
        // Guard against tiny "seed" IDRs from the phone's H.265 encoder startup.
        // These ~900-byte placeholder IDRs decode to green (uninitialized chroma planes).
        // Strategy: accept the seed IDR so P-frames can flow and build up picture content,
        // but suppress rendering for SEED_WARMUP_MS. After warmup, enough P-frame blocks
        // have accumulated that the picture is mostly complete. A real IDR (when it arrives
        // at the phone's natural GOP interval) will clean up any remaining artifacts.
        val seedThresholdBytes = SeedIdrPolicy.thresholdBytes(detectedCodec, seedIdrThresholds)
        if (seedThresholdBytes > 0 && frame.data.size < seedThresholdBytes) {
            subThresholdIdrCount++
            logIdrDiag("sub-threshold(seed-or-splash)", frame)
            Log.w(TAG, "Seed IDR detected (${frame.data.size} bytes < $seedThresholdBytes for $detectedCodec) — silent decode for ${SEED_WARMUP_MS}ms before rendering")
            DiagnosticLog.w("video", "Seed IDR: ${frame.data.size}B, warmup ${SEED_WARMUP_MS}ms")
            val queued = queueFrame(frame) // Feed to decoder — establishes reference for P-frames
            if (!queued && invalidateReferenceOnInputDrop) return
            receivedIdr = true  // Allow P-frames to flow to decoder
            renderingEnabled = false  // Don't show green seed output
            seedIdrTimeMs = System.currentTimeMillis()  // Start warmup timer
            // A semente abre um fluxo novo (o celular reinicia o vídeo depois do
            // UpdateUiConfig do toque triplo): os quadros P seguintes apontam para
            // ela, não para o que se perdeu com a troca de superfície. Manter a
            // espera do IDR descartava esses quadros e, aos 3 s, ligava o desenho
            // sobre a semente crua — a tela verde até o IDR real (C10, 22/10/2026).
            // Quem libera o desenho agora é o aquecimento da semente.
            if (awaitingFreshIdr || blankUntilFreshIdr) {
                DiagnosticLog.i("video", "Seed IDR re-anchored the stream — dropping the fresh-IDR wait")
                awaitingFreshIdr = false
                blankUntilFreshIdr = false
            }
            // Don't cache the seed IDR — if surface is recreated, we don't want
            // to replay a green frame. Better to wait for a real one.
            // Keep requesting a real IDR — the phone may eventually respond
            if (!_needsKeyframe) {
                _needsKeyframe = true
                _needsKeyframeFlow.value = true
            }
            return
        }

        realIdrCount++
        logIdrDiag("real", frame)
        lastRealIdrMs = System.currentTimeMillis()
        pFramesSinceIdr.set(0)
        Log.i(TAG, "IDR keyframe received: ${frame.data.size} bytes, renderGate: false->true")
        DiagnosticLog.i("video", "IDR received: ${frame.data.size}B, codecActive=${codec != null}, enabling render")
        receivedIdr = true
        _needsKeyframe = false
        _needsKeyframeFlow.value = false
        // Fresh IDR from the phone re-anchors the reference chain — safe to
        // resume feeding P-frames (clears the cached-IDR-replay guard).
        if (awaitingFreshIdr) {
            val waitedMs = System.currentTimeMillis() - awaitingFreshIdrSince
            Log.i(TAG, "Fresh IDR arrived after ${waitedMs}ms — clearing awaitingFreshIdr, P-frames will flow")
            DiagnosticLog.i("video", "Fresh IDR cleared awaitingFreshIdr after ${waitedMs}ms")
            awaitingFreshIdr = false
        }
        blankUntilFreshIdr = false
        // Always keep the latest IDR cached — if the surface is destroyed (user
        // navigates away), we can replay it instantly when the surface returns
        // instead of requesting a fresh keyframe from the bridge and waiting.
        cachedIdrFrame = frame
        // Queue the IDR BEFORE enabling rendering — this ensures the decoder
        // processes the IDR as its first frame. If we enable rendering first,
        // the drain thread could render a stale output buffer before the IDR
        // is decoded, producing green/blocky artifacts.
        val queued = queueFrame(frame)
        if (!queued && invalidateReferenceOnInputDrop) return
        renderingEnabled = true

        // Learn this phone's GOP cadence from what it actually does.
        //
        // We cannot request an IDR, so the only way to tell the user how long a
        // frozen picture will last is to measure the interval and extrapolate.
        val nowMs = System.currentTimeMillis()
        if (lastRealIdrAtMs > 0) {
            val interval = nowMs - lastRealIdrAtMs
            // Ignore implausible gaps: sub-second duplicates, and anything past
            // the observed ceiling (max seen across the archive was 263s), which
            // usually means a reconnect happened in between rather than a GOP.
            if (interval in 1_000..300_000) {
                synchronized(idrIntervals) {
                    idrIntervals.addLast(interval)
                    while (idrIntervals.size > 8) idrIntervals.removeFirst()
                }
            }
        }
        lastRealIdrAtMs = nowMs
        keyframeWaitSince = 0L

        updateStats(null)  // Immediately update waitingForKeyframe state for UI
    }

    private fun handleRegularFrame(frame: VideoFrame) {
        if (!receivedIdr) {
            // No IDR received yet — P-frames can't decode without a reference.
            // These MUST be dropped, not queued — they corrupt the decoder's
            // reference picture buffer.
            framesDropped.incrementAndGet()
            updateDropStats()
            return
        }
        if (awaitingFreshIdr) {
            // After replaying a cached IDR on surface re-attach, we show a
            // frozen-but-clean frame. P-frames arriving now reference content
            // we never decoded (missed during backgrounding). Feeding them
            // would produce progressively-worse blockiness. Drop until a
            // fresh real IDR from the phone re-anchors the reference chain.
            //
            // Bounded, because nothing guarantees that IDR ever arrives. Our
            // only way to ask is a VideoFocusIndication, which gearhead does not
            // treat as a keyframe request — as our own log line says, it is a
            // protocol no-op. On a static screen the phone may not emit an IDR
            // for a very long time, and until it does this drops every frame
            // while the stats still report healthy decoding. Observed in-vehicle
            // as video and touch frozen while the app itself stayed responsive.
            //
            // Blockiness for a moment is a far better failure than an
            // indefinitely frozen picture, so after the timeout we let P-frames
            // through and let the stream repair itself on the next natural IDR.
            val waitedMs = System.currentTimeMillis() - awaitingFreshIdrSince
            if (waitedMs < AWAITING_IDR_TIMEOUT_MS) {
                framesDropped.incrementAndGet()
                updateDropStats()
                return
            }
            Log.w(TAG, "No fresh IDR after ${waitedMs}ms — releasing the frame gate " +
                    "rather than staying frozen")
            DiagnosticLog.w("video", "No fresh IDR after ${waitedMs}ms — releasing the " +
                    "frame gate; brief artifacts are preferable to a frozen picture")
            awaitingFreshIdr = false
            // Em branco desde a volta da tela: sem IDR, melhor alguns blocos do que
            // a tela preta indefinida.
            if (blankUntilFreshIdr) {
                blankUntilFreshIdr = false
                renderingEnabled = true
            }
        }
        if (codec == null) {
            framesDropped.incrementAndGet()
            updateDropStats()
            return
        }
        // After a seed IDR, P-frames flow to the decoder (silent decode) and
        // rendering is enabled after SEED_WARMUP_MS. The drain thread handles
        // render suppression via the renderingEnabled flag — output buffers are
        // dequeued and released without rendering, keeping the decoder pipeline
        // active so picture content accumulates in the reference buffers.
        if (!renderingEnabled && seedIdrTimeMs > 0) {
            val elapsed = System.currentTimeMillis() - seedIdrTimeMs
            if (elapsed >= SEED_WARMUP_MS) {
                Log.i(TAG, "Seed warmup complete (${elapsed}ms) — enabling render")
                DiagnosticLog.i("video", "Seed warmup done (${elapsed}ms), render enabled")
                renderingEnabled = true
                seedIdrTimeMs = 0  // Clear — warmup is done
                _needsKeyframe = false
                _needsKeyframeFlow.value = false
            }
        }
        // #18: count P-frames between IDRs and periodically report. During a green
        // window this distinguishes "P-frames flowing but never re-anchored to a
        // real IDR" (expected on the 60s wireless GOP) from "encoder silent".
        val pCount = pFramesSinceIdr.incrementAndGet()
        if (isH265Stream() && pCount % 120L == 0L) {
            val sinceIdr = if (lastRealIdrMs > 0) System.currentTimeMillis() - lastRealIdrMs else -1L
            DiagnosticLog.i(
                "video",
                "H265-pflow p=$pCount msSinceRealIdr=$sinceIdr renderGate=$renderingEnabled " +
                        "awaitingFreshIdr=$awaitingFreshIdr real=$realIdrCount sub=$subThresholdIdrCount"
            )
        }
        queueFrame(frame)
    }

    private fun handleEndOfStream() {
        Log.i(TAG, "End of stream received")
        releaseCodec()
        _decoderState.value = DecoderState.IDLE
    }

    /**
     * Detect codec type from codec config data by examining NAL unit types.
     * H.264: first NAL is SPS (type 7) or PPS (type 8)
     * H.265: first NAL is VPS (type 32), SPS (type 33), or PPS (type 34)
     * Returns "h264", "h265", or null if unknown.
     */
    private fun detectCodecFromConfig(data: ByteArray): String? {
        // Try H.265 first — VPS (32) is unique to H.265
        val h265Type = NalParser.findFirstH265NalType(data)
        if (h265Type in listOf(NalParser.H265_NAL_VPS, NalParser.H265_NAL_SPS, NalParser.H265_NAL_PPS)) {
            // Verify it's really H.265 by checking the raw byte — H.264 SPS (7) maps to
            // H.265 NAL type 3 which is not VPS/SPS/PPS, so VPS (32) is unambiguous.
            // But H.264 SPS byte 0x67 → h265NalType = (0x67 >> 1) & 0x3F = 0x33 = 51, not 32/33/34.
            // H.264 PPS byte 0x68 → h265NalType = (0x68 >> 1) & 0x3F = 0x34 = 52, not 32/33/34.
            // So if h265Type is exactly 32, 33, or 34, it's definitely H.265.
            if (h265Type == NalParser.H265_NAL_VPS) return "h265"
            // For SPS/PPS, double-check with H.264 parser to disambiguate
            val h264Type = NalParser.findFirstH264NalType(data)
            if (h264Type == NalParser.H264_NAL_SPS || h264Type == NalParser.H264_NAL_PPS) {
                return "h264"
            }
            return "h265"
        }
        // Try H.264
        val h264Type = NalParser.findFirstH264NalType(data)
        if (h264Type == NalParser.H264_NAL_SPS || h264Type == NalParser.H264_NAL_PPS) {
            return "h264"
        }
        return null
    }

    private fun trackBitrate(frameBytes: Int) {
        val now = System.currentTimeMillis()
        if (bitrateWindowStartMs == 0L) {
            bitrateWindowStartMs = now
            bitrateWindowBytes = 0
        }
        bitrateWindowBytes += frameBytes
        val elapsed = now - bitrateWindowStartMs
        if (elapsed >= BITRATE_WINDOW_MS) {
            currentBitrateKbps = (bitrateWindowBytes * 8f) / elapsed // bits/ms = kbps
            if (currentBitrateKbps < 2000f && receivedIdr) {
                // Below 2 Mbps at 1080p60 is very low — flag it
                Log.w(TAG, "Low encoder bitrate: ${currentBitrateKbps.toInt()} kbps")
            }
            bitrateWindowStartMs = now
            bitrateWindowBytes = 0
        }
    }

    /** A resolução no SPS de [configData], ou `null` se não deu para ler. */
    private fun spsDimensions(configData: ByteArray): Pair<Int, Int>? = runCatching {
        when (mimeType) {
            CodecSelector.MIME_H264 -> NalParser.parseSpsResolution(configData)
            CodecSelector.MIME_H265 -> NalParser.parseH265SpsResolution(configData)
            else -> null
        }
    }.getOrNull()

    private fun configureCodec(configData: ByteArray) {
        releaseCodec()
        _decoderState.value = DecoderState.CONFIGURING

        try {
            val candidates = CodecSelector.decoderCandidates(mimeType)
            if (candidates.isEmpty()) {
                Log.e(TAG, "No decoder available for $mimeType")
                DiagnosticLog.e("video", "No decoder available for $mimeType")
                _decoderState.value = DecoderState.ERROR
                return
            }

            // Parse codec config to get actual video dimensions
            val spsDims = spsDimensions(configData)
            // Use parsed SPS dimensions if available, then pending dimensions from frame headers.
            // Do NOT fall back to surfaceWidth/Height — surface is the display size
            // (portrait phone = 1080x2340) which corrupts H.265 decoder init.
            val videoWidth = spsDims?.first ?: pendingWidth ?: 0
            val videoHeight = spsDims?.second ?: pendingHeight ?: 0

            // Ensure we have valid dimensions — H.265 initial config may arrive before
            // frame headers provide width/height. Use a reasonable default to avoid 0x0.
            // CRITICAL: Do NOT use surfaceWidth/Height as fallback — the surface is the
            // display size (e.g. 1080x2340 portrait) which is wrong for the video
            // (e.g. 1920x1080). Wrong dimensions cause green/corrupt first frames.
            val configWidth = if (videoWidth > 0) videoWidth else 1920
            val configHeight = if (videoHeight > 0) videoHeight else 1080
            // #18 candidate (b): if the H.265 SPS fails to parse we silently fall
            // back to 1920x1080 while the stream may actually be 1440p/4K — a
            // classic green/corrupt-init source. Make that failure LOUD.
            if (isH265Stream()) {
                DiagnosticLog.i(
                    "video",
                    "H265-config spsParsed=${spsDims != null} spsDims=${spsDims?.first}x${spsDims?.second} " +
                            "pending=${pendingWidth}x${pendingHeight} using=${configWidth}x${configHeight} " +
                            "fallback=${spsDims == null} configBytes=${configData.size}"
                )
                if (spsDims == null) {
                    DiagnosticLog.w(
                        "video",
                        "H265-config SPS PARSE FAILED — decoder init uses fallback " +
                                "${configWidth}x${configHeight}; suspect #18 cause (b)"
                    )
                }
            }
            Log.i(TAG, "Configuring codec with video dims: ${configWidth}x${configHeight} " +
                    "(parsed=${spsDims != null}, pending=${pendingWidth}x${pendingHeight}, surface: ${surfaceWidth}x${surfaceHeight})")

            val configured = configureCandidates(candidates, configWidth, configHeight, configData)
            // O tamanho com que o decoder abriu, mesmo sem SPS lida: a troca de resolução compara com ele.
            if (configured) configuredDims = configWidth to configHeight
            if (configured && spsDims != null) decodedDims = spsDims

            if (!configured) {
                Log.e(TAG, "Failed to configure any decoder for $mimeType")
                DiagnosticLog.e("video", "All decoder configuration attempts failed for $mimeType")
                _decoderState.value = DecoderState.ERROR
                return
            }

            firstFrameRendered = false
            setPictureOnSurface(false)
            // Set outputFormatReceived based on whether we have reliable dimensions.
            // When SPS was successfully parsed, dimensions match the stream — no
            // resolution transition will occur, so INFO_OUTPUT_FORMAT_CHANGED may
            // not fire on some Qualcomm H.265 decoders. Waiting for it would block
            // rendering indefinitely, showing green (uninitialized surface).
            // Only gate on format change when using fallback dimensions.
            outputFormatReceived = (spsDims != null)
            decodeStartTimeMs = System.currentTimeMillis()
            renderingEnabled = false  // Don't render until first IDR is queued

            // Start output drain thread
            startDrainThread(codec!!)

            _decoderState.value = DecoderState.DECODING
            updateStats(activeDecoderName)

            // Replay cached IDR if one arrived while codec was configuring
            val cachedIdr = cachedIdrFrame
            if (cachedIdr != null) {
                Log.i(TAG, "Replaying cached IDR after codec configure (${cachedIdr.data.size} bytes)")
                cachedIdrFrame = null
                handleKeyframe(cachedIdr)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure codec", e)
            DiagnosticLog.e("video", "Failed to configure codec: ${e.message}")
            _decoderState.value = DecoderState.ERROR
        }
    }

    /**
     * Configure codec without SPS/PPS (for VP9/AV1 which are self-describing).
     * MediaCodec auto-detects codec parameters from the bitstream.
     */
    private fun configureCodecDirect(width: Int, height: Int) {
        releaseCodec()
        _decoderState.value = DecoderState.CONFIGURING

        try {
            val candidates = CodecSelector.decoderCandidates(mimeType)
            if (candidates.isEmpty()) {
                Log.e(TAG, "No decoder available for $mimeType")
                DiagnosticLog.e("video", "No decoder available for $mimeType")
                _decoderState.value = DecoderState.ERROR
                return
            }

            Log.i(TAG, "Configuring codec direct: ${width}x${height} ($mimeType)")

            val configured = configureCandidates(candidates, width, height, null)

            if (!configured) {
                Log.e(TAG, "Failed to configure any decoder for $mimeType (direct)")
                DiagnosticLog.e("video", "All direct decoder configuration attempts failed for $mimeType")
                _decoderState.value = DecoderState.ERROR
                return
            }

            firstFrameRendered = false
            setPictureOnSurface(false)
            decodeStartTimeMs = System.currentTimeMillis()
            renderingEnabled = true  // VP9/AV1: no reference dependency, render immediately

            startDrainThread(codec!!)

            _decoderState.value = DecoderState.DECODING
            updateStats(activeDecoderName)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure codec direct", e)
            DiagnosticLog.e("video", "Failed to configure codec: ${e.message}")
            _decoderState.value = DecoderState.ERROR
        }
    }

    /** Try a minimal format on the same decoder before switching hardware or using software. */
    private fun configureCandidates(candidates: List<String>, width: Int, height: Int, csd: ByteArray?): Boolean {
        val session = carPlayVideoSession
        for (name in candidates) {
            for (attempt in VideoCodecAttempt.forRate(session?.operatingRate ?: aaOperatingRate)) {
                if (session?.cancelled() == true) return false
                // Hardware travado nesta execução: cada tentativa só esperaria o prazo de
                // novo; vai direto ao decodificador de software.
                if (VideoCodecHealth.wedged.value && VideoCodecHealth.isHardware(name)) break
                var next: MediaCodec? = null
                val attemptStartedMs = android.os.SystemClock.elapsedRealtime()
                try {
                    val candidate = MediaCodec.createByCodecName(name)
                    next = candidate
                    val format = MediaFormat.createVideoFormat(mimeType, width, height)
                    csd?.let { format.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(it)) }
                    if (attempt.tuned) {
                        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                        val supportsLowLatency = runCatching {
                            candidate.codecInfo.getCapabilitiesForType(mimeType)
                                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                        }.getOrDefault(false)
                        if (supportsLowLatency) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        if (name.startsWith("c2.qti.") || name.startsWith("OMX.qcom.")) {
                            // Decodificador Qualcomm (o C10 é SA8155P, família Snapdragon
                            // 855, `c2.qti.hevc.decoder`/`c2.qti.avc.decoder`). As duas
                            // chaves de fabricante são as que o Moonlight usa nos
                            // Snapdragon para streaming em tempo real:
                            //  - low-latency: o decoder devolve cada quadro assim que fica
                            //    pronto, sem a economia de energia que segura a saída;
                            //  - picture-order: saída na ordem de decodificação, sem a fila
                            //    de reordenação. Seguro porque nem o Android Auto nem o
                            //    CarPlay mandam quadros B (fluxo de baixa latência).
                            // O Android 11 da central nem sempre anuncia FEATURE_LowLatency,
                            // então as chaves vão sempre; um decoder que as recuse no
                            // configure cai na tentativa sem ajuste logo abaixo.
                            format.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
                            format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                        }
                        if (attempt.operatingRate > 0) format.setInteger(MediaFormat.KEY_OPERATING_RATE, attempt.operatingRate)
                    }
                    candidate.configure(format, surface, null, 0)
                    runCatching { candidate.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT) }
                    candidate.start()
                    if (session?.cancelled() == true) {
                        VideoCodecHealth.release(candidate, "vídeo principal $name (sessão cancelada)")
                        return false
                    }
                    runCatching { candidate.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT) }
                    codec = candidate
                    activeDecoderName = name
                    configuredMime = mimeType
                    activeOperatingRate = attempt.operatingRate
                    if (session?.configured(attempt.operatingRate) == true) {
                        DiagnosticLog.i("video", "CarPlay operatingRate disabled after vendor refusal")
                    }
                    if (session == null && attempt.operatingRate == 0 && aaOperatingRate > 0) {
                        aaOperatingRate = 0
                        DiagnosticLog.i("video", "AA operatingRate disabled after vendor refusal")
                    }
                    DiagnosticLog.i("video", "Codec selected: $name ($mimeType) tuned=${attempt.tuned} " +
                        "operatingRate=${attempt.operatingRate} csdBytes=${csd?.size ?: 0} size=${width}x$height")
                    return true
                } catch (error: Throwable) {
                    val attemptMs = android.os.SystemClock.elapsedRealtime() - attemptStartedMs
                    DiagnosticLog.w("video", "Codec configuration failed name=$name tuned=${attempt.tuned} " +
                        "operatingRate=${attempt.operatingRate} failureClass=${error.javaClass.simpleName} ms=$attemptMs")
                    if (VideoCodecHealth.isHardware(name) && attemptMs >= VideoCodecHealth.START_STALL_MS) {
                        VideoCodecHealth.markWedged("vídeo principal $name: início falhou depois de $attemptMs ms")
                    }
                    // Liberado na hora: deixado para o coletor, o finalize de um decodificador
                    // travado derruba o app (teste99, 08:33: "MediaCodec.finalize() timed out").
                    next?.let { VideoCodecHealth.release(it, "vídeo principal $name (falhou)") }
                }
            }
        }
        return false
    }

    /**
     * Queue a frame into the MediaCodec input.
     * CarPlay retries on its video worker, within the remaining 150 ms ingress age.
     * AA retains its single 16/5 ms attempt. Output is drained independently.
     */
    private fun queueFrame(frame: VideoFrame): Boolean {
        val mc = codec ?: return false
        val session = carPlayVideoSession

        // AA keeps its original stale-PTS check. CarPlay arrives in TCP order;
        // clock resets/missing sender stamps must not discard valid references.
        // Its codec PTS is made unique/monotonic by CarPlayVideoSession instead.
        if (session == null && !frame.isKeyframe && lastQueuedPtsMs >= 0 && frame.ptsMs > 0 && frame.ptsMs < lastQueuedPtsMs) {
            framesDropped.incrementAndGet()
            onInputDropped(frame)
            return false
        }

        // Adaptive timeout: keyframes always wait, P-frames use shorter timeout when behind
        // but never drop to 0 — that creates a vicious cycle where ALL frames are dropped
        val timeout = if (frame.isKeyframe) {
            INPUT_TIMEOUT_US
        } else if (consecutiveDrops >= 5) {
            // Decoder is significantly behind — use shorter timeout but still try
            INPUT_TIMEOUT_BEHIND_US
        } else {
            INPUT_TIMEOUT_US
        }

        val waitStartedNs = System.nanoTime()
        var queuedPtsUs: Long? = null
        var waitRecorded = false
        try {
            val inputIndex = if (session == null) mc.dequeueInputBuffer(timeout) else VideoInputPump.acquire(
                arrivalNanos = frame.arrivalNanos,
                maxAgeNanos = VideoInputPump.MAX_FRAME_AGE_NANOS,
                running = { codec === mc && carPlayVideoSession === session && !session.cancelled() &&
                    !inputPaused && !Thread.currentThread().isInterrupted },
                dequeue = { mc.dequeueInputBuffer(it) },
            )
            session?.metrics?.input(frame.arrivalNanos?.let { waitStartedNs - it } ?: 0L,
                System.nanoTime() - waitStartedNs)
            waitRecorded = true
            if (session != null && (carPlayVideoSession !== session || session.cancelled())) {
                if (inputIndex >= 0) runCatching { mc.queueInputBuffer(inputIndex, 0, 0, 0, 0) }
                return false
            }
            if (inputIndex < 0) {
                framesDropped.incrementAndGet()
                onInputDropped(frame)
                consecutiveDrops++
                if (session != null && !inputPaused && codec === mc &&
                    System.nanoTime() - waitStartedNs >= VideoInputPump.STALL_RECOVERY_NANOS) {
                    DiagnosticLog.w("video", "CarPlay input stalled for at least 100ms; scheduling codec recovery")
                    carPlayCodecFailed(session)
                }
                if (consecutiveDrops == 5 || (consecutiveDrops > 5 && consecutiveDrops % 30 == 0)) {
                    Log.w(TAG, "Decoder behind: $consecutiveDrops consecutive frame drops")
                }
                return false
            }

            val inputBuffer = mc.getInputBuffer(inputIndex)
            if (inputBuffer == null) {
                mc.queueInputBuffer(inputIndex, 0, 0, 0, 0)
                framesDropped.incrementAndGet()
                onInputDropped(frame)
                return false
            }
            if (frame.length > inputBuffer.capacity()) {
                Log.w(TAG, "Frame too large: ${frame.length} > ${inputBuffer.capacity()}")
                mc.queueInputBuffer(inputIndex, 0, 0, 0, 0)
                framesDropped.incrementAndGet()
                onInputDropped(frame)
                return false
            }

            inputBuffer.clear()
            inputBuffer.put(frame.data, 0, frame.length)

            // Time can expire during the native wait or the copy. Return an unused
            // input slot and recover references rather than submit an old picture.
            if (session != null && (session.cancelled() || carPlayVideoSession !== session || inputPaused || codec !== mc ||
                System.nanoTime() - (frame.arrivalNanos ?: waitStartedNs) >= VideoInputPump.MAX_FRAME_AGE_NANOS)) {
                mc.queueInputBuffer(inputIndex, 0, 0, 0, 0)
                framesDropped.incrementAndGet()
                if (!session.cancelled() && carPlayVideoSession === session) onInputDropped(frame)
                return false
            }

            val flags = if (frame.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            val ptsUs = session?.queued(frame, System.nanoTime()) ?: frame.ptsMs * 1000
            queuedPtsUs = ptsUs
            mc.queueInputBuffer(inputIndex, 0, frame.length, ptsUs, flags)
            lastQueuedPtsMs = frame.ptsMs
            consecutiveDrops = 0
            return true
        } catch (e: MediaCodec.CodecException) {
            queuedPtsUs?.let { session?.discard(it) }
            if (session != null && !session.cancelled() && carPlayVideoSession === session && codec === mc) {
                onInputDropped(frame)
                carPlayCodecFailed(session)
                throw e
            }
            Log.e(TAG, "Codec error queuing frame", e)
            DiagnosticLog.e("video", "Codec error queuing frame: ${e.message}, recoverable=${e.isRecoverable}")
            if (!e.isRecoverable) {
                aaCodecFailed()
                _decoderState.value = DecoderState.ERROR
                markNeedsKeyframe()
            }
        } catch (e: IllegalStateException) {
            queuedPtsUs?.let { session?.discard(it) }
            if (session != null && !session.cancelled() && carPlayVideoSession === session && codec === mc) {
                onInputDropped(frame)
                carPlayCodecFailed(session)
                throw e
            }
            Log.w(TAG, "Codec in bad state", e)
        } finally {
            if (session != null && !waitRecorded) session.metrics.input(
                frame.arrivalNanos?.let { waitStartedNs - it } ?: 0L, System.nanoTime() - waitStartedNs)
        }
        return false
    }

    /** O fabricante pode aceitar a taxa no configure e recusar no primeiro quadro. */
    private fun aaCodecFailed() {
        if (firstFrameRendered || activeOperatingRate == 0 || aaOperatingRate == 0) return
        aaOperatingRate = 0
        DiagnosticLog.w("video", "AA operatingRate disabled after failure before first output")
    }

    private fun carPlayCodecFailed(session: CarPlayVideoSession) {
        if (session.codecFailed()) DiagnosticLog.w("video", "CarPlay operatingRate disabled after failure before first output")
        _decoderState.value = DecoderState.ERROR
        markNeedsKeyframe()
    }

    /**
     * Start a dedicated thread that continuously drains and renders output buffers.
     */
    private fun startDrainThread(mc: MediaCodec) {
        val session = carPlayVideoSession
        if (session != null) {
            val callbackThread = HandlerThread("CarPlayVideo-presentation").apply { start() }
            presentationThread = callbackThread
            val registered = runCatching {
                mc.setOnFrameRenderedListener(MediaCodec.OnFrameRenderedListener { outputCodec, _, _ ->
                    if (codec === outputCodec && carPlayVideoSession === session && !session.cancelled()) {
                        session.metrics.presented()
                    }
                }, Handler(callbackThread.looper))
            }.isSuccess
            if (!registered) {
                callbackThread.quitSafely()
                presentationThread = null
                DiagnosticLog.i("video", "CarPlay presentation callback unavailable; submission counters remain enabled")
            }
        }
        drainRunning.set(true)
        drainThread = Thread({
            val bufferInfo = MediaCodec.BufferInfo()
            // Ultimo quadro decodificado durante a espera do seed IDR, ainda nao
            // devolvido ao codec. Ver releaseHeldSeedOutput.
            var heldSeedOutput = -1
            while (drainRunning.get() && codec === mc) {
                try {
                    heldSeedOutput = releaseHeldSeedOutput(mc, heldSeedOutput)
                    val outputIndex = mc.dequeueOutputBuffer(bufferInfo, OUTPUT_TIMEOUT_US)
                    when {
                        outputIndex >= 0 -> {
                            // Don't render until:
                            // 1. IDR received (renderingEnabled) — prevents green from stale P-frames
                            // 2. Output format received (outputFormatReceived) — prevents green from
                            //    codec resolution transition (configured 1920x1080 but video is 2560x1440)
                            val shouldRender = renderingEnabled && outputFormatReceived &&
                                (session == null || (!inputPaused && !session.cancelled()))
                            val targetNs = session?.output(bufferInfo.presentationTimeUs, System.nanoTime(), shouldRender) ?: 0L
                            if (!shouldRender && seedIdrTimeMs > 0 && outputFormatReceived) {
                                // Espera do seed: segura o quadro mais novo em vez de
                                // descarta-lo; o anterior segurado sai sem desenhar.
                                if (heldSeedOutput >= 0) mc.releaseOutputBuffer(heldSeedOutput, false)
                                heldSeedOutput = outputIndex
                            } else if (!shouldRender) {
                                mc.releaseOutputBuffer(outputIndex, false)
                            } else {
                                // Render to surface — this is live UI state, render immediately
                                if (targetNs > 0L) mc.releaseOutputBuffer(outputIndex, targetNs)
                                else mc.releaseOutputBuffer(outputIndex, true)
                                surfaceSubmissions.incrementAndGet()
                                setPictureOnSurface(true)
                                session?.metrics?.submitted()
                            }
                            val decoded = framesDecoded.incrementAndGet()
                            if (!firstFrameRendered && shouldRender) {
                                firstFrameRendered = true
                                val elapsed = System.currentTimeMillis() - decodeStartTimeMs
                                Log.i(TAG, "First frame RENDERED in ${elapsed}ms (renderGate=$renderingEnabled)")
                                DiagnosticLog.i("video", "First frame rendered in ${elapsed}ms")
                            }
                            updateFps(decoded)
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val format = mc.outputFormat
                            Log.i(TAG, "Output format changed: $format")
                            outputFormatReceived = true
                            // #18 candidate (c): gearhead's HEVC encoder explicitly sets
                            // color-standard=1 (BT.709) — teardown p000/iiw.java — while
                            // its AVC encoder does not. We never set KEY_COLOR_STANDARD on
                            // the decoder, so a decoder defaulting to BT.601 is itself a
                            // green-tint mechanism. Dump what the decoder actually reports.
                            if (isH265Stream()) {
                                fun key(n: String): String = try {
                                    if (format.containsKey(n)) format.getInteger(n).toString() else "unset"
                                } catch (_: Throwable) { "n/a" }
                                DiagnosticLog.i(
                                    "video",
                                    "H265-outfmt color-standard=${key("color-standard")} " +
                                            "color-range=${key("color-range")} " +
                                            "color-transfer=${key("color-transfer")} " +
                                            "fmt=$format"
                                )
                            }
                            // Use crop rect for actual video dimensions (KEY_WIDTH includes padding)
                            val cropLeft = format.getInteger("crop-left", 0)
                            val cropRight = format.getInteger("crop-right", -1)
                            val cropTop = format.getInteger("crop-top", 0)
                            val cropBottom = format.getInteger("crop-bottom", -1)
                            val w = if (cropRight >= 0) cropRight - cropLeft + 1
                                    else format.getInteger(MediaFormat.KEY_WIDTH, 0)
                            val h = if (cropBottom >= 0) cropBottom - cropTop + 1
                                    else format.getInteger(MediaFormat.KEY_HEIGHT, 0)
                            if (w > 0 && h > 0) {
                                decodedDims = w to h
                                _stats.value = _stats.value.copy(width = w, height = h)
                            }
                        }
                        // INFO_TRY_AGAIN_LATER — just loop
                    }
                } catch (e: MediaCodec.CodecException) {
                    Log.e(TAG, "Codec error in drain loop", e)
                    DiagnosticLog.e("video", "Codec error in drain loop: ${e.message}")
                    _decoderState.value = DecoderState.ERROR
                    markNeedsKeyframe()
                    if (session != null && carPlayVideoSession === session && !session.cancelled()) carPlayCodecFailed(session)
                    if (session == null) aaCodecFailed()
                    break
                } catch (e: IllegalStateException) {
                    // Codec was released
                    if (session != null && codec === mc && carPlayVideoSession === session && !session.cancelled() && !inputPaused) {
                        carPlayCodecFailed(session)
                    }
                    break
                }
            }
        }, "VideoDecoder-drain").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY  // Drain thread should never be starved
            start()
        }
    }

    /**
     * Item C (emulador, 08/10/2026): a tela de aprovacao do Android Auto e
     * estatica. O celular manda um IDR pequeno (8 KB em H.264), que cai na
     * guarda de seed, e depois quase nada. A liberacao do desenho so acontecia
     * na chegada do quadro seguinte (ver o caminho de P-frames), entao a tela
     * ficava preta para sempre. Aqui, se a espera do seed terminou e nenhum
     * quadro novo liberou o desenho, o ultimo quadro decodificado e mostrado.
     *
     * Roda so na thread de drenagem: nada alem dela toca nos buffers de saida.
     * @return o indice ainda segurado, ou -1.
     */
    private fun releaseHeldSeedOutput(mc: MediaCodec, held: Int): Int {
        if (held < 0) return -1
        if (renderingEnabled) {
            // Um quadro novo ja liberou o desenho; o segurado e mais velho.
            runCatching { mc.releaseOutputBuffer(held, false) }
            return -1
        }
        val since = seedIdrTimeMs
        if (since <= 0L || System.currentTimeMillis() - since < SEED_WARMUP_MS) return held
        Log.i(TAG, "Seed warmup ended with no newer frame — rendering the held frame (static screen)")
        DiagnosticLog.i("video", "Seed warmup ended without frames — rendering held seed output")
        renderingEnabled = true
        seedIdrTimeMs = 0
        _needsKeyframe = false
        _needsKeyframeFlow.value = false
        val rendered = runCatching { mc.releaseOutputBuffer(held, true) }.isSuccess
        if (rendered) {
            surfaceSubmissions.incrementAndGet()
            carPlayVideoSession?.metrics?.submitted()
            setPictureOnSurface(true)
        }
        if (rendered && !firstFrameRendered) {
            firstFrameRendered = true
            val elapsed = System.currentTimeMillis() - decodeStartTimeMs
            Log.i(TAG, "First frame RENDERED in ${elapsed}ms (held seed output)")
            DiagnosticLog.i("video", "First frame rendered in ${elapsed}ms (held seed)")
        }
        return -1
    }

    private fun stopDrainThread() {
        drainRunning.set(false)
        drainThread?.join(1000)
        drainThread = null
    }

    private fun releaseCodec() {
        synchronized(codecReleaseLock) {
            val current = codec ?: return  // already released; nothing to do
            configuredMime = null
            configuredDims = null
            decodedDims = null
            stopDrainThread()
            presentationThread?.quitSafely()
            presentationThread = null
            carPlayVideoSession?.resetCodec()
            // Só o release, com prazo; ver VideoCodecHealth.
            VideoCodecHealth.release(current, "vídeo principal ${activeDecoderName ?: "?"}")
            codecResetCount++
            // Never leave input paused across a codec teardown: the flag only
            // means "the current codec has no surface", and there is no current
            // codec any more. Latching it would silently drop every frame.
            inputPaused = false
            DiagnosticLog.i("video", "Codec released (reset #$codecResetCount), renderGate -> false")
            codec = null
            activeDecoderName = null
            receivedIdr = false
            renderingEnabled = false
            awaitingFreshIdr = false
            seedIdrTimeMs = 0
            lastQueuedPtsMs = -1
            consecutiveDrops = 0
        }
    }

    /**
     * Update stats periodically when only frames are being dropped (no decodes).
     * Without this, telemetry shows stale dropped count during IDR starvation.
     */
    private fun updateDropStats() {
        val now = System.currentTimeMillis()
        if (lastDropStatsTime == 0L) {
            lastDropStatsTime = now
            lastDropStatsCount = framesDropped.get()
            return
        }
        val elapsed = now - lastDropStatsTime
        if (elapsed >= DROP_STATS_INTERVAL_MS) {
            lastDropStatsTime = now
            lastDropStatsCount = framesDropped.get()
            updateStats(null)
        }
    }

    private fun updateFps(decoded: Long) {
        val now = System.currentTimeMillis()
        if (lastStatsTime == 0L) {
            lastStatsTime = now
            lastStatsFrames = decoded
            return
        }

        val elapsed = now - lastStatsTime
        if (elapsed >= STATS_INTERVAL_MS) {
            val framesDelta = decoded - lastStatsFrames
            currentFps = framesDelta * 1000f / elapsed
            lastStatsTime = now
            lastStatsFrames = decoded
            updateStats(null)
        }
    }

    private fun updateStats(codecName: String?) {
        val current = _stats.value
        val isHw = codecName?.let {
            try { android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS)
                .codecInfos.firstOrNull { info -> info.name == it }
                ?.isHardwareAccelerated == true
            } catch (_: Exception) { false }
        } ?: current.isHardware
        val codecFormat = when (mimeType) {
            CodecSelector.MIME_H264 -> "H.264"
            CodecSelector.MIME_H265 -> "H.265"
            CodecSelector.MIME_VP9 -> "VP9"
            else -> mimeType
        }
        _stats.value = current.copy(
            fps = currentFps,
            framesReceived = (framesDecoded.get() + framesDropped.get()),
            framesDecoded = framesDecoded.get(),
            framesDropped = framesDropped.get(),
            codec = codecName ?: current.codec,
            codecFormat = codecFormat,
            decoderName = codecName ?: current.decoderName,
            isHardware = isHw,
            width = decodedDims?.first ?: pendingWidth ?: current.width,
            height = decodedDims?.second ?: pendingHeight ?: current.height,
            codecResets = codecResetCount,
            bitrateKbps = currentBitrateKbps,
            waitingForKeyframe = _needsKeyframe,
            waitingForKeyframeMs = if (_needsKeyframe && keyframeWaitSince > 0)
                System.currentTimeMillis() - keyframeWaitSince else 0L,
            estimatedKeyframePeriodMs = estimatedIdrPeriodMs ?: 0L,
            pictureShown = pictureOnSurface,
        )
    }
}
