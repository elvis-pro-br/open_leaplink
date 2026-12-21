package com.leaplink.app.cluster.panel

import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.transport.aasdk.AasdkNative
import com.leaplink.app.transport.usb.carplay.airplay.VideoCodec
import java.io.ByteArrayOutputStream

/**
 * "Mapa no painel do motorista" no Android Auto: a segunda tela que o LeapLink anuncia
 * no SDR (canal 3, DISPLAY_TYPE_CLUSTER, ver `jni_session.cpp`) chega aqui pelo
 * [com.leaplink.app.transport.aasdk.AasdkSessionCallback] e vai para o mesmo
 * [PanelMapController] do CarPlay: janela no display 2, transação 6 do AutoSDK e
 * manobras no cartão nativo.
 *
 * Experimental: não se sabe se o Android Auto do celular projeta a segunda tela para
 * esta central. O registro diz até onde ele foi (canal aberto, setup, início, quadros).
 */
object PanelMapAndroidAuto {
    private const val TAG = "PanelMapAA"

    // Estados de [com.leaplink.app.transport.aasdk.AasdkSessionCallback.onClusterVideoState].
    private const val STATE_ANNOUNCED = 0
    private const val STATE_OPEN = 1
    private const val STATE_SETUP = 2
    private const val STATE_START = 3
    private const val STATE_STOP = 4
    private const val STATE_FOCUS = 5

    // Codec do setup (MediaCodecType do AA): 3 = H.264 BP, 7 = H.265.
    private const val AA_CODEC_H265 = 7

    /** O mesmo tamanho que o `jni_session.cpp` anuncia para a segunda tela. */
    const val VIDEO_WIDTH = 1280
    const val VIDEO_HEIGHT = 720

    @Volatile private var codec = VideoCodec.H265

    /**
     * Proteção: no teste58 o Galaxy fechou a conexão meio segundo depois do SDR com a
     * segunda tela, antes de abrir qualquer canal, e o AA nunca conectava. Se a sessão
     * que anunciou a segunda tela acaba antes do setup do vídeo principal, as próximas
     * vão sem ela até o app reiniciar ou a opção ser mudada.
     *
     * Só conta a queda rápida ([REJECTION_WINDOW_MS] depois do SDR) e repetida
     * ([REJECTIONS_TO_DISABLE] seguidas): cabo puxado, Wi-Fi caindo ou o cancelar da
     * lista no meio do handshake não desligam a segunda tela.
     */
    @Volatile var rejectedByPhone = false
        private set
    @Volatile private var announced = false
    @Volatile private var announcedAt = 0L
    @Volatile private var earlyRejections = 0
    private const val REJECTION_WINDOW_MS = 3_000L
    private const val REJECTIONS_TO_DISABLE = 2
    @Volatile private var mainVideoSetup = false

    /** O SDR desta sessão leva a segunda tela? (opção ligada e o celular não recusou). */
    fun shouldAnnounce(context: android.content.Context): Boolean {
        // "Receber mapa e manobras do celular" decide a oferta; "Mostrar mini-mapa", a exibição.
        val enabled = PanelMapPreferences.request(context)
        if (enabled && rejectedByPhone) {
            DiagnosticLog.i("cluster", "AA segunda tela: não anunciada; o celular recusou a conexão com ela nesta execução")
        }
        return enabled && !rejectedByPhone
    }

    /** A opção mudou: tenta de novo na próxima conexão. */
    fun resetRejection() {
        rejectedByPhone = false
        earlyRejections = 0
    }

    /** O celular fez o setup do vídeo principal: aceitou o SDR. */
    fun onMainVideoSetup() {
        if (announced && !mainVideoSetup) DiagnosticLog.i("cluster", "AA segunda tela: o celular aceitou o SDR (setup do vídeo principal)")
        mainVideoSetup = true
        if (announced) earlyRejections = 0
    }
    @Volatile private var streaming = false
    @Volatile private var frames = 0L

    fun onState(state: Int, detail: Int) {
        when (state) {
            STATE_ANNOUNCED -> {
                announced = true
                announcedAt = android.os.SystemClock.elapsedRealtime()
                mainVideoSetup = false
                DiagnosticLog.i("cluster", "AA segunda tela: anunciada no SDR (principal display 0, painel display 1)")
            }
            STATE_OPEN -> DiagnosticLog.i("cluster", "AA segunda tela: o celular abriu o canal do painel")
            STATE_SETUP -> {
                codec = if (detail == AA_CODEC_H265) VideoCodec.H265 else VideoCodec.H264
                DiagnosticLog.i("cluster", "AA segunda tela: setup codec=$detail ($codec)")
            }
            STATE_START -> {
                streaming = true
                frames = 0
                DiagnosticLog.i("cluster", "AA segunda tela: vídeo começou")
                PanelMapController.keyFrameRequester = {
                    runCatching { AasdkNative.nativeRequestClusterKeyframe() }.isSuccess
                }
                PanelMapController.beginAndroidAuto(codec, VIDEO_WIDTH, VIDEO_HEIGHT)
            }
            STATE_STOP -> stop("o Android Auto parou a segunda tela")
            STATE_FOCUS -> DiagnosticLog.i("cluster", "AA segunda tela: o celular pediu foco modo=$detail")
        }
    }

    fun onFrame(data: ByteArray, flags: Int) {
        if (!streaming) return
        if (frames++ == 0L) DiagnosticLog.i("cluster", "AA segunda tela: primeiro quadro bytes=${data.size} flags=$flags")
        if ((flags and FLAG_CODEC_CONFIG) != 0) {
            val params = parameterSets(codec, data)
            if (params.isNotEmpty()) PanelMapController.onAnnexBConfig(params)
            // Só config, sem imagem: o decodificador já recebe pelo csd-0.
            if ((flags and FLAG_KEYFRAME) == 0 && params.size == data.size) return
        }
        PanelMapController.onFrame(data, System.nanoTime())
    }

    /** Fim da sessão AA (o canal some sem parada). */
    fun onSessionEnded() {
        if (announced && !mainVideoSetup) {
            val afterMs = android.os.SystemClock.elapsedRealtime() - announcedAt
            if (afterMs <= REJECTION_WINDOW_MS) earlyRejections++ else earlyRejections = 0
            if (earlyRejections >= REJECTIONS_TO_DISABLE) {
                rejectedByPhone = true
                DiagnosticLog.i("cluster", "AA segunda tela: $earlyRejections sessões seguidas caíram logo depois do SDR " +
                    "(${afterMs} ms); as próximas conexões vão sem a segunda tela")
            } else {
                DiagnosticLog.i("cluster", "AA segunda tela: a sessão acabou ${afterMs} ms depois do SDR, antes do setup " +
                    "do vídeo principal ($earlyRejections/$REJECTIONS_TO_DISABLE quedas rápidas)")
            }
        }
        announced = false
        mainVideoSetup = false
        stop("sessão Android Auto encerrada")
    }

    private fun stop(reason: String) {
        if (!streaming) return
        streaming = false
        DiagnosticLog.i("cluster", "AA segunda tela: parada ($reason) quadros=$frames")
        PanelMapController.keyFrameRequester = null
        PanelMapController.onStreamClosed(reason)
    }

    private const val FLAG_KEYFRAME = 0x0001
    private const val FLAG_CODEC_CONFIG = 0x0002

    /** Os NALs de parâmetros (VPS/SPS/PPS no H.265, SPS/PPS no H.264), com os códigos de início. */
    internal fun parameterSets(codec: VideoCodec, annexB: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val starts = mutableListOf<Pair<Int, Int>>() // (início do código, início do NAL)
        var i = 0
        while (i + 3 <= annexB.size) {
            if (annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte()) {
                if (annexB[i + 2] == 1.toByte()) { starts += i to i + 3; i += 3; continue }
                if (i + 4 <= annexB.size && annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte()) {
                    starts += i to i + 4; i += 4; continue
                }
            }
            i++
        }
        starts.forEachIndexed { n, (codeStart, nalStart) ->
            if (nalStart >= annexB.size) return@forEachIndexed
            val end = if (n + 1 < starts.size) starts[n + 1].first else annexB.size
            val header = annexB[nalStart].toInt() and 0xff
            val isParameterSet = when (codec) {
                VideoCodec.H265 -> ((header ushr 1) and 0x3f) in 32..34
                VideoCodec.H264 -> (header and 0x1f) in 7..8
            }
            if (isParameterSet) out.write(annexB, codeStart, end - codeStart)
        }
        return out.toByteArray()
    }
}
