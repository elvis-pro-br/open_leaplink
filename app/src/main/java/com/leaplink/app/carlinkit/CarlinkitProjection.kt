package com.leaplink.app.carlinkit

import android.content.Context
import android.view.MotionEvent
import android.view.Surface
import com.leaplink.app.carlinkit.input.CarlinkitTouch
import com.leaplink.app.carlinkit.input.CarlinkitTouchTracker
import com.leaplink.app.carlinkit.protocol.CarlinkitSerializer
import com.leaplink.app.carlinkit.protocol.PhoneType
import com.leaplink.app.carlinkit.protocol.TouchAction
import com.leaplink.app.carlinkit.session.CarlinkitState
import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.session.ExternalProjection
import com.leaplink.app.session.ExternalProjectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * O dongle na tela de projeção do app.
 *
 * O `ProjectionScreen` é um só — quadro, geometria, botões flutuantes,
 * configurações por cima. Esta classe traduz o estado do dongle para o que a
 * tela entende ([ExternalProjectionState]) e devolve a ela superfície e toque.
 */
class CarlinkitProjection private constructor(private val appContext: Context) : ExternalProjection {

    override val protocol: ProtocolKind = ProtocolKind.CARLINKIT

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tracker = CarlinkitTouchTracker()
    private val _state = MutableStateFlow(ExternalProjectionState())
    override val state: StateFlow<ExternalProjectionState> = _state.asStateFlow()

    /** Quando a etapa atual começou, para o aviso de demora. */
    @Volatile private var stageSince = System.currentTimeMillis()
    @Volatile private var lastStage: Class<*>? = null

    init {
        scope.launch {
            combine(CarlinkitEntry.state, CarlinkitEntry.frame, CarlinkitEntry.hostUiRequest, CarlinkitEntry.adapterEvent) {
                    s, f, h, _ -> Triple(s, f, h)
            }.collect { (s, f, h) -> publish(s, f, h) }
        }
        // O aviso de demora depende do relógio, não só de mudanças de estado.
        scope.launch {
            while (true) {
                delay(1_000)
                publish(CarlinkitEntry.state.value, CarlinkitEntry.frame.value, CarlinkitEntry.hostUiRequest.value)
            }
        }
    }

    private fun publish(state: CarlinkitState, frame: Pair<Int, Int>?, hostUi: Long) {
        if (state.javaClass != lastStage) {
            lastStage = state.javaClass
            stageSince = System.currentTimeMillis()
        }
        val owns = state is CarlinkitState.Starting || state is CarlinkitState.WaitingPhone ||
            state is CarlinkitState.PhoneConnected || state is CarlinkitState.Streaming
        val (title, detail) = CarlinkitStatus.text(state, CarlinkitEntry.adapterEvent.value)
        val video = if (state is CarlinkitState.Streaming) CarlinkitEntry.videoSize() else null
        // Android Auto pelo dongle: o vídeo é o nível do AA com faixas embutidas; a
        // imagem útil é o conteúdo que a sessão pediu (a proporção do quadro).
        val inner = if (state.connectedPhone == PhoneType.ANDROID_AUTO && frame != null) {
            CarlinkitSerializer.androidAutoSize(frame.first, frame.second)
        } else {
            null
        }
        _state.value = ExternalProjectionState(
            ownsScreen = owns,
            streaming = state is CarlinkitState.Streaming,
            status = title,
            detail = detail,
            slow = CarlinkitStatus.isSlow(state, System.currentTimeMillis() - stageSince),
            videoWidth = video?.first ?: 0,
            videoHeight = video?.second ?: 0,
            innerWidth = inner?.first ?: 0,
            innerHeight = inner?.second ?: 0,
            hostUiRequest = hostUi,
            resetLabel = if (owns) "Reiniciar o AutoKit" else null,
            phoneName = when (state) {
                is CarlinkitState.PhoneConnected -> state.name
                is CarlinkitState.Streaming -> state.name
                else -> null
            },
            phoneProjects = when (state.connectedPhone) {
                null -> null
                PhoneType.ANDROID_AUTO -> com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO
                else -> com.leaplink.app.protocol.ProtocolKind.CARPLAY
            },
            adapterName = CarlinkitEntry.dongleName(),
        )
    }

    override fun onFrameMeasured(width: Int, height: Int) = CarlinkitEntry.onFrameMeasured(appContext, width, height)

    override fun attachSurface(surface: Surface, width: Int, height: Int) =
        CarlinkitEntry.attachSurface(surface, width, height)

    override fun detachSurface() = CarlinkitEntry.detachSurface()

    override fun reconnect() = CarlinkitEntry.restart()

    override fun resetDevice() = CarlinkitEntry.resetAdapter(appContext)

    override fun onTouch(event: MotionEvent, targetWidth: Int, targetHeight: Int, surfaceWidth: Int, surfaceHeight: Int) {
        if (targetWidth <= 0 || targetHeight <= 0) return
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> TouchAction.DOWN
            MotionEvent.ACTION_MOVE -> TouchAction.MOVE
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> TouchAction.UP
            else -> return
        }
        val androidAuto = CarlinkitEntry.androidAutoConnected()
        fun norm(i: Int) = CarlinkitTouch.normalize(
            event.getX(i), event.getY(i), androidAuto, targetWidth, targetHeight, surfaceWidth, surfaceHeight,
        )
        val index = event.actionIndex
        val (x, y) = norm(index)
        val moves = if (action == TouchAction.MOVE) {
            (0 until event.pointerCount).associate { event.getPointerId(it) to norm(it) }
        } else {
            emptyMap()
        }
        val (encoder, offScreen) = CarlinkitEntry.encoderState()
        tracker.onEvent(action, event.getPointerId(index), x, y, moves, androidAuto, encoder, offScreen)
            ?.let(CarlinkitEntry::sendTouch)
    }

    companion object {
        @Volatile private var instance: CarlinkitProjection? = null

        fun get(context: Context): CarlinkitProjection = instance ?: synchronized(this) {
            instance ?: CarlinkitProjection(context.applicationContext).also { instance = it }
        }
    }
}
