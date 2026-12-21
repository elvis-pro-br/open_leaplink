package com.leaplink.app.cluster.panel

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * A janela do painel do motorista no display 2: uma SurfaceView para o vídeo do mapa,
 * encostada à direita (a área que o painel mostra), fundo preto no resto.
 *
 * Aberta pelo [ClusterHost] ([EXTRA_HOST]), ela também traz as telas do LeapLink
 * (boas-vindas, aparelhos, conexão) por cima do vídeo; o mapa aparece quando o
 * protocolo desenha. Aberta pelo [PanelMapController] (opção do painel desligada), é só
 * o mapa, como antes.
 */
class PanelMapActivity : ComponentActivity() {
    private var hostMode = false
    private var surfaceView: SurfaceView? = null
    private var side = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Sem foco nem toque, como a janela do launcher PaopaoYouth: no teste54 a janela
        // tirava o foco da tela principal ao abrir, e as teclas do volante e de mídia
        // podiam ir para o display 2.
        window.addFlags(
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        )
        val attempt = intent.getStringExtra(EXTRA_ATTEMPT)
        hostMode = intent.getBooleanExtra(EXTRA_HOST, false)
        if (hostMode && !ClusterHost.onActivityCreated(this, attempt)) {
            finishAndRemoveTask()
            return
        }
        val actual = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display?.displayId
            else @Suppress("DEPRECATION") windowManager.defaultDisplay.displayId
        }.getOrNull()
        val metrics = DisplayMetrics().also {
            @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(it)
        }
        side = minOf(metrics.widthPixels, metrics.heightPixels)
        val surface = SurfaceView(this)
        surfaceView = surface
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                PanelMapController.onSurfaceReady(holder.surface, width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                PanelMapController.onSurfaceGone()
            }
        })
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            clipChildren = true
        }
        root.addView(surface)
        applyGeometry(PanelMapController.videoWidth, PanelMapController.videoHeight)
        if (hostMode) {
            val screens = ComposeView(this).apply { setContent { ClusterHostScreens() } }
            root.addView(screens, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            // A área do painel só é liberada (transação 6) depois de a primeira tela desenhar.
            screens.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
                private var notified = false
                override fun onDraw() {
                    if (notified) return
                    notified = true
                    screens.post { ClusterHost.onContentDrawn() }
                }
            })
            lifecycleScope.launch {
                ClusterHost.mapGeometry.collect { (w, h) -> if (w > 0 && h > 0) applyGeometry(w, h) }
            }
        }
        setContentView(root)
        if (!hostMode) PanelMapController.onActivityCreated(this, attempt, actual)
    }

    /**
     * Vídeo mais largo que alto (Android Auto: 1280x720 com o conteúdo no quadrado do
     * meio): a superfície fica com a proporção do vídeo e passa da borda direita, para
     * o quadrado do meio cair na área visível do painel. As margens, pretas, sobram.
     */
    private fun applyGeometry(videoW: Int, videoH: Int) {
        val view = surfaceView ?: return
        val height = if (side > 0) side else ViewGroup.LayoutParams.MATCH_PARENT
        val width = if (side > 0 && videoH > 0 && videoW > videoH) side * videoW / videoH else height
        view.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.END or Gravity.TOP)
        view.translationX = if (side in 1 until width) ((width - side) / 2).toFloat() else 0f
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        PanelMapController.onWindowFocusInfo("topResumed=$isTopResumedActivity")
    }

    override fun onDestroy() {
        if (hostMode) ClusterHost.onActivityDestroyed(this) else PanelMapController.onActivityDestroyed(this)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ATTEMPT = "panel_map_attempt"
        const val EXTRA_HOST = "panel_map_host"
    }
}
