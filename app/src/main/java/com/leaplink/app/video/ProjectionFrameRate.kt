package com.leaplink.app.video

import android.content.Context

/**
 * Quadros por segundo do Android Auto.
 *
 * Em 15/10/2026 a projeção toda foi travada em 30 fps (decisão do dono): 30 fps dão ao
 * celular e à central o dobro do tempo por quadro. Desde 18/10 cada protocolo tem a sua
 * escolha: aqui a do Android Auto, que continua em 30 por padrão; o CarPlay fica em
 * [CarPlayVideoSettings.fps] e o AutoKit em `CarlinkitSettings.fps`.
 */
object ProjectionFrameRate {
    val OPTIONS = listOf(30, 60)
    const val DEFAULT_ANDROID_AUTO_FPS = 30

    @Volatile var androidAutoFps: Int = DEFAULT_ANDROID_AUTO_FPS
        private set
    private var context: Context? = null

    fun init(context: Context) {
        this.context = context.applicationContext
        androidAutoFps = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_ANDROID_AUTO, DEFAULT_ANDROID_AUTO_FPS).takeIf { it in OPTIONS } ?: DEFAULT_ANDROID_AUTO_FPS
    }

    fun updateAndroidAuto(fps: Int) {
        require(fps in OPTIONS) { "FPS inválido" }
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY_ANDROID_AUTO, fps)?.apply()
        androidAutoFps = fps
    }

    /** O pedido do Android Auto limitado à escolha do usuário. */
    fun capAndroidAuto(requested: Int): Int =
        if (requested <= 0) androidAutoFps else minOf(requested, androidAutoFps)

    private const val PREFS = "projection_frame_rate"
    private const val KEY_ANDROID_AUTO = "android_auto_fps"
}
