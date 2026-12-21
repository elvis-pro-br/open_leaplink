package com.leaplink.app.session

import android.view.MotionEvent
import android.view.Surface
import com.leaplink.app.protocol.ProtocolKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Um motor de projeção que mora fora do app e usa a tela de projeção dele.
 *
 * O `ProjectionScreen` é um só para todos os protocolos — quadro, geometria,
 * botões flutuantes, configurações por cima da projeção. O Android Auto e o
 * CarPlay nativos falam com ele diretamente; um motor isolado (o dongle
 * Carlinkit) entra por esta interface, e a tela não sabe quem está por trás.
 */
interface ExternalProjection {

    val protocol: ProtocolKind

    val state: StateFlow<ExternalProjectionState>

    /** O quadro de projeção medido pela tela (o retângulo do [com.leaplink.app.video.ProjectionFrame]). */
    fun onFrameMeasured(width: Int, height: Int)

    fun attachSurface(surface: Surface, width: Int, height: Int)

    fun detachSurface()

    /**
     * Um toque sobre o alvo de toque da tela.
     *
     * @param targetWidth alvo de toque ([com.leaplink.app.video.ProjectionGeometry.touchTarget]);
     *        as coordenadas do [event] são relativas a ele.
     * @param surfaceWidth a superfície dimensionada pela geometria (pode passar do quadro).
     */
    fun onTouch(event: MotionEvent, targetWidth: Int, targetHeight: Int, surfaceWidth: Int, surfaceHeight: Int)

    /** O "Reconectar" da tela. */
    fun reconnect()

    /** O botão de reiniciar o aparelho ([ExternalProjectionState.resetLabel]), quando há. */
    fun resetDevice() {}
}

/** O que a tela de projeção precisa saber de um [ExternalProjection]. */
data class ExternalProjectionState(
    /** Montando ou projetando: a tela é dele e o Android Auto espera. */
    val ownsScreen: Boolean = false,
    /** Imagem na tela: a tela inicial sai da frente. */
    val streaming: Boolean = false,
    /** Linha de etapa da tela inicial enquanto não há imagem. */
    val status: String? = null,
    /** Segunda linha, quando há. */
    val detail: String? = null,
    /** A conexão está demorando: a tela oferece reconectar. */
    val slow: Boolean = false,
    /** Tamanho do vídeo decodificado (0 enquanto não chega). */
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    /**
     * Imagem útil centralizada dentro do vídeo, quando menor que ele (o Android
     * Auto pelo dongle traz faixas pretas embutidas). 0 = o vídeo inteiro.
     */
    val innerWidth: Int = 0,
    val innerHeight: Int = 0,
    /** Cresce quando o celular pede a interface da central (o ícone de saída do CarPlay). */
    val hostUiRequest: Long = 0,
    /** Texto do botão que reinicia o aparelho (o "Reset" do adaptador); `null` sem botão. */
    val resetLabel: String? = null,
    /** O celular conectado, para o cartão das configurações; `null` antes de um conectar. */
    val phoneName: String? = null,
    /** O que esse celular projeta; `null` antes de um conectar. */
    val phoneProjects: com.leaplink.app.protocol.ProtocolKind? = null,
    /** Nome do aparelho do meio (o adaptador), quando ele informa. */
    val adapterName: String? = null,
)

/** Onde um [ExternalProjection] se registra para a tela achar. */
object ExternalProjectionRegistry {
    private val _current = MutableStateFlow<ExternalProjection?>(null)
    val current: StateFlow<ExternalProjection?> = _current.asStateFlow()

    fun register(projection: ExternalProjection) {
        _current.value = projection
    }
}
