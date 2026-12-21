package com.leaplink.app.video

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * O teto da resolução que a central pede ao iPhone no CarPlay. [AUTO] mantém os tetos de
 * sempre ([com.leaplink.app.transport.usb.carplay.CarPlayAccessory.videoSizeFor]): o quadro
 * da tela até 2560×1440 no cabo e até 1920×1080 no sem fio. Os outros valem para os dois e
 * mantêm a proporção do quadro.
 */
enum class CarPlayResolution(val label: String, val maxWidth: Int, val maxHeight: Int) {
    AUTO("Automática", 0, 0),
    HD("1280×720 (HD)", 1280, 720),
    FULL_HD("1920×1080 (Full HD)", 1920, 1080),
    QHD("2560×1440 (2K)", 2560, 1440),
}

/**
 * Posição de um slider presa a [min]..[max] de [step] em [step]. A mesma regra no slider
 * ([com.leaplink.app.ui.settings.DpiSlider]) e na validação, para não divergirem.
 */
fun snapToStep(position: Float, min: Int, max: Int, step: Int): Int =
    (min + Math.round((position - min) / step) * step).coerceIn(min, max)

/** Vídeo do CarPlay escolhido pelo usuário; lido uma vez por sessão. */
object CarPlayVideoSettings {
    /**
     * Quadros por segundo que a central anuncia ao iPhone (`maxFPS` do /info). O
     * [ProjectionFrameRate] travou tudo em 30; no carro o CarPlay aguentou 60 (testes
     * 38 a 40, 21 a 36 quadros/s medidos com 60 anunciado), então o CarPlay volta a 60
     * por padrão e o usuário escolhe. O Android Auto segue travado em 30.
     */
    val FPS_OPTIONS = listOf(30, 60)
    const val DEFAULT_FPS = 60

    /**
     * DPI que a central declara ao iPhone (o tamanho físico da tela no /info vem dele),
     * como o `/tmp/screen_dpi` dos adaptadores Carlinkit. Mais DPI, tela "menor" para o
     * iPhone e ícones maiores. Escolhido num slider de 120 a 320, de 20 em 20; 0 (o
     * automático das versões anteriores) continua valendo como o DPI do painel.
     */
    const val DPI_MIN = 120
    const val DPI_MAX = 320
    const val DPI_STEP = 20
    /** O padrão do slider: o DPI do painel do C10, o mesmo do antigo automático. */
    const val DEFAULT_DPI = 160
    /** Paradas intermediárias do slider (o Compose não conta as pontas). */
    const val DPI_SLIDER_STEPS = (DPI_MAX - DPI_MIN) / DPI_STEP - 1

    fun isValidDpi(value: Int): Boolean =
        value == 0 || (value in DPI_MIN..DPI_MAX && (value - DPI_MIN) % DPI_STEP == 0)

    /** Posição do slider para o valor salvo (0, o automático antigo, vira o padrão). */
    fun sliderDpi(saved: Int): Int = if (saved > 0 && isValidDpi(saved)) saved else DEFAULT_DPI

    /** Arredonda a posição do slider para o passo de 20 mais próximo. */
    fun snapDpi(position: Float): Int = snapToStep(position, DPI_MIN, DPI_MAX, DPI_STEP)

    private var context: Context? = null
    private val mutableSmoothVideo = MutableStateFlow(false)
    val smoothVideo = mutableSmoothVideo.asStateFlow()
    private val mutableFps = MutableStateFlow(DEFAULT_FPS)
    val fps = mutableFps.asStateFlow()
    private val mutableResolution = MutableStateFlow(CarPlayResolution.AUTO)
    val resolution = mutableResolution.asStateFlow()
    private val mutableDpi = MutableStateFlow(0)
    val dpi = mutableDpi.asStateFlow()

    fun init(context: Context) {
        this.context = context.applicationContext
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        mutableSmoothVideo.value = prefs.getBoolean(KEY, false)
        mutableFps.value = prefs.getInt(KEY_FPS, DEFAULT_FPS).takeIf { it in FPS_OPTIONS } ?: DEFAULT_FPS
        mutableResolution.value = CarPlayResolution.entries.firstOrNull { it.name == prefs.getString(KEY_RESOLUTION, null) }
            ?: CarPlayResolution.AUTO
        mutableDpi.value = prefs.getInt(KEY_DPI, 0).takeIf(::isValidDpi) ?: 0
    }

    fun updateDpi(value: Int) {
        require(isValidDpi(value)) { "DPI inválido" }
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY_DPI, value)?.apply()
        mutableDpi.value = value
    }

    /** O DPI da sessão: o escolhido, ou o do painel no automático. */
    fun effectiveDpi(panelDpi: Int): Int = dpi.value.takeIf { it > 0 } ?: panelDpi

    fun updateSmoothVideo(enabled: Boolean) {
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putBoolean(KEY, enabled)?.apply()
        mutableSmoothVideo.value = enabled
    }

    fun updateFps(value: Int) {
        require(value in FPS_OPTIONS) { "FPS inválido" }
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY_FPS, value)?.apply()
        mutableFps.value = value
    }

    fun updateResolution(value: CarPlayResolution) {
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(KEY_RESOLUTION, value.name)?.apply()
        mutableResolution.value = value
    }

    private const val PREFS = "carplay_video_diagnostics"
    private const val KEY = "smooth_video"
    private const val KEY_FPS = "fps"
    private const val KEY_RESOLUTION = "resolution"
    private const val KEY_DPI = "dpi"
}
