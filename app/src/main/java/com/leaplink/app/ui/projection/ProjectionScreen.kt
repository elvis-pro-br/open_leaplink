package com.leaplink.app.ui.projection

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInteropFilter

import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.leaplink.app.R
import com.leaplink.app.audio.AudioStats
import com.leaplink.app.session.SessionState
import com.leaplink.app.ui.components.DraggableOverlayButton
import com.leaplink.app.ui.components.NatureBackdrop
import com.leaplink.app.ui.components.GlassSurface
import com.leaplink.app.video.VideoStats

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun ProjectionScreen(
    viewModel: ProjectionViewModel = viewModel(),
    onNavigateToSettings: () -> Unit = {},
    onReconnect: () -> Unit = {},
    settingsOverlay: @Composable (onBack: () -> Unit, onShowDiagnostics: () -> Unit) -> Unit = { _, _ -> },
    diagnosticsOverlay: @Composable (onBack: () -> Unit) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val connectionMode by viewModel.connectionMode.collectAsStateWithLifecycle()
    val transportMode by viewModel.transportMode.collectAsStateWithLifecycle()
    val isUsbMode = transportMode == "usb"
    // Quem projeta: vem da sessão (Android Auto, ou CarPlay quando ele monta),
    // e é o que escolhe a geometria do quadro — o resto da tela não muda.
    val projectingProtocol = uiState.projectingProtocol
    val carPlayState by viewModel.carPlayState.collectAsStateWithLifecycle()
    val carPlayOwnsScreen = com.leaplink.app.transport.usb.carplay.CarPlayUiState.ownsScreen(carPlayState)
    // Motor isolado (o dongle AutoKit) usando esta mesma tela, pela interface neutra.
    val externalState by viewModel.externalProjection.collectAsStateWithLifecycle()
    val externalOwnsScreen = externalState.ownsScreen
    val usbConnectionState by com.leaplink.app.transport.usb.UsbConnectionManager
        .connectionState.collectAsStateWithLifecycle()
    // O CarPlay não usa o estado do cabo do AA (não há modo acessório): com ele de
    // pé, a tela não está "esperando o USB".
    val waitingForUsb = isUsbMode && !carPlayOwnsScreen && !externalOwnsScreen && usbConnectionState !=
        com.leaplink.app.transport.usb.UsbConnectionState.CONNECTED

    // Consentimento de VPN do CarPlay: o sistema só o pede por uma Activity, então
    // é a tela que o lança quando o controlador pede, e devolve o resultado.
    val carPlayVpnIntent by viewModel.carPlayVpnConsent.collectAsStateWithLifecycle()
    val carPlayVpnLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        viewModel.onCarPlayVpnConsentResult(result.resultCode == android.app.Activity.RESULT_OK)
    }
    LaunchedEffect(carPlayVpnIntent) {
        val intent = carPlayVpnIntent ?: return@LaunchedEffect
        runCatching { carPlayVpnLauncher.launch(intent) }
            .onFailure { viewModel.onCarPlayVpnConsentResult(false) }
    }
    val isCarHotspotMode = com.leaplink.app.FeatureFlags.WIRELESS &&
        !com.leaplink.app.FeatureFlags.WAA_DIRECT &&
        connectionMode == com.leaplink.app.data.AppPreferences.CONNECTION_MODE_CAR_HOTSPOT
    val carHotspotPhones by viewModel.carHotspotPhones.collectAsStateWithLifecycle()
    val carHotspotSweeping by viewModel.carHotspotSweepActive.collectAsStateWithLifecycle()
    val carHotspotSweepProgress by viewModel.carHotspotSweepProgress.collectAsStateWithLifecycle()
    val knownPhones by viewModel.knownPhones.collectAsStateWithLifecycle()
    val defaultPhoneId by viewModel.defaultPhoneId.collectAsStateWithLifecycle()
    val carHotspotSwitching by viewModel.carHotspotSwitching.collectAsStateWithLifecycle()
    val carHotspotStatus by viewModel.carHotspotStatus.collectAsStateWithLifecycle()
    val carHotspotStatusDetail by viewModel.carHotspotStatusDetail.collectAsStateWithLifecycle()
    val chooserMessage by viewModel.carHotspotChooserMessage.collectAsStateWithLifecycle()
    val bluetoothPhoneHost by viewModel.bluetoothPhoneHost.collectAsStateWithLifecycle()
    val activePhoneId by viewModel.activePhoneId.collectAsStateWithLifecycle()

    // Settings overlay state
    var showSettings by rememberSaveable { mutableStateOf(false) }
    // O ícone de saída do CarPlay pelo dongle pede a interface da central: abre as
    // configurações por cima da projeção, como o carlink_native faz.
    val hostUiAtStart = remember { externalState.hostUiRequest }
    LaunchedEffect(externalState.hostUiRequest) {
        if (externalState.hostUiRequest > hostUiAtStart) showSettings = true
    }
    // O mesmo para o CarPlay direto: o ícone do LeapLink na tela do iPhone.
    val carPlayHostUi by com.leaplink.app.transport.usb.carplay.CarPlayHostUi.requests.collectAsStateWithLifecycle()
    val carPlayHostUiAtStart = remember { com.leaplink.app.transport.usb.carplay.CarPlayHostUi.requests.value }
    LaunchedEffect(carPlayHostUi) {
        if (carPlayHostUi > carPlayHostUiAtStart) showSettings = true
    }
    // Diagnostics overlay state — rendered as overlay (not nav destination) so the
    // projection Surface stays alive underneath. Returning to projection avoids
    // a codec/Surface re-init and the black frames that come with it.
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }

    // Balão do Wi-Fi da central: a decisão é do [com.leaplink.app.diagnostics.LinkHealthMonitor],
    // que mede a perda uma vez por segundo (a mesma conta do painel do motorista).
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    LaunchedEffect(Unit) { com.leaplink.app.diagnostics.LinkHealthMonitor.start(appContext) }
    val showWifiBalloon by com.leaplink.app.diagnostics.LinkHealthMonitor.wifiBalloon.collectAsStateWithLifecycle()

    BackHandler(enabled = showSettings || showDiagnostics) {
        if (showDiagnostics) showDiagnostics = false else showSettings = false
    }

    LaunchedEffect(showSettings) {
        viewModel.setSettingsOpen(showSettings)
    }

    DisposableEffect(Unit) {
        viewModel.connect()
        onDispose {
            // Don't disconnect on dispose — session survives config changes
        }
    }

    // Insets lidos pelo Compose, que recompõe quando a janela recebe ou
    // troca os insets. Até a 0.3.7 eles vinham de `view.rootWindowInsets`,
    // lido direto na composição: na primeira composição a janela ainda não
    // tinha recebido insets, o valor vinha `null` e as barras ficavam
    // zeradas até alguma outra coisa recompor a tela. By fmuniz.
    val systemInsets = rememberSystemInsets()
    val density = LocalDensity.current

    // Effective system inset = max(systemBars, displayCutout) per edge. This
    // is what AA should treat as `content_insets` so dropdowns/dialogs avoid
    // both the AAOS chrome (in system_ui_visible mode) and the panel's
    // physical curves/cutouts (always). Push to SessionManager so any
    // start()/reconnect() picks it up as fallback when user hasn't
    // overridden the values in settings.
    //
    // We do NOT auto-push system bar / cutout insets to AA as
    // `content_insets`. In `system_ui_visible` mode the outer Box already
    // pads the SurfaceView away from the chrome, and auto-margin +
    // auto-DPI use the padded render rect — so AA naturally only fills
    // the chrome-free area. Pushing insets ALSO would double-count: AA
    // would shrink ITS UI inside the codec frame, leaving us with a
    // small island of UI inside an already-shrunk surface.
    //
    // In `fullscreen_immersive` we want AA to use the full panel; no
    // insets needed.
    //
    // Curved-corner / cutout cars where AAOS doesn't model the curve in
    // its insets API still need a way to tell AA "stay X pixels away
    // from the right edge". That's the Settings → Display Insets editor
    // (per-edge user override). Push those values verbatim — they're
    // the ONLY auto/system contribution to AA's content_insets now;
    // SessionManager merges them with any user-set safeAreaTop/Bottom/etc.
    LaunchedEffect(uiState.safeAreaTop, uiState.safeAreaBottom,
                   uiState.safeAreaLeft, uiState.safeAreaRight) {
        viewModel.setSystemInsets(0, 0, 0, 0)
    }

    // As reservas do quadro de projeção. A conta mora em [ProjectionFrame]
    // porque é a mesma para os três protocolos — é o pedaço de painel que
    // sobra depois das barras, e isso não depende de quem está no cabo. O que
    // varia por protocolo é o que cabe **dentro** do quadro, e isso é
    // [com.leaplink.app.video.ProjectionGeometry].
    val frameInsets = com.leaplink.app.video.ProjectionFrame.insets(
        displayMode = uiState.displayMode,
        statusBars = systemInsets.statusBars,
        navigationBars = systemInsets.navigationBars,
        displayCutout = systemInsets.displayCutout,
    )
    // Registro para conferir em campo o que a central informa de barras.
    LaunchedEffect(systemInsets, uiState.displayMode) {
        com.leaplink.app.diagnostics.DiagnosticLog.i(
            "display",
            "insets mode=${uiState.displayMode} status=${systemInsets.statusBars} " +
                "nav=${systemInsets.navigationBars} cutout=${systemInsets.displayCutout} " +
                "visibleStatus=${systemInsets.visibleStatusBars} " +
                "visibleNav=${systemInsets.visibleNavigationBars} frame=$frameInsets"
        )
    }
    // O painel inteiro e as barras do modo com barras, para o CarPlay pedir o vídeo
    // do painel com duas áreas de visualização (com barras / tela cheia).
    val barsInsets = com.leaplink.app.video.ProjectionFrame.insets(
        displayMode = com.leaplink.app.video.ProjectionFrame.MODE_SYSTEM_UI_VISIBLE,
        statusBars = systemInsets.statusBars,
        navigationBars = systemInsets.navigationBars,
        displayCutout = systemInsets.displayCutout,
    )
    val panelView = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(barsInsets) {
        runCatching {
            val b = panelView.context.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
            com.leaplink.app.video.CarPlayViewAreas.reportPanel(b.width(), b.height(),
                barsInsets.top, barsInsets.bottom, barsInsets.left, barsInsets.right)
        }
    }
    val carPlayPlan by com.leaplink.app.video.CarPlayViewAreas.active.collectAsStateWithLifecycle()
    LaunchedEffect(uiState.displayMode) {
        viewModel.setCarPlayFullscreen(
            uiState.displayMode == com.leaplink.app.video.ProjectionFrame.MODE_FULLSCREEN_IMMERSIVE)
    }
    val displayModePadding = with(density) {
        androidx.compose.foundation.layout.PaddingValues(
            top = frameInsets.top.toDp(),
            bottom = frameInsets.bottom.toDp(),
            start = frameInsets.left.toDp(),
            end = frameInsets.right.toDp(),
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // Faixas das barras visíveis: cor de fundo do tema, clara de dia e
            // escura de noite. A barra superior da LeapOS é transparente, e o
            // tema pede ícones escuros no modo claro (isAppearanceLightStatusBars);
            // com preto aqui eles ficavam sobre fundo preto. By fmuniz.
            .background(MaterialTheme.colorScheme.background)
            .padding(displayModePadding)
            // As barras já estão descontadas acima. Sem consumir, as camadas
            // de dentro (configurações, diagnóstico) que usam safeDrawing
            // descontavam de novo: fora da tela cheia sobravam faixas vazias
            // do tamanho das barras em cima e embaixo.
            .consumeWindowInsets(displayModePadding)
            // Preto só dentro do quadro: é a tarja do vídeo.
            .background(Color.Black)
            .testTag("projectionScreen")
    ) {
        // The Box's content area = the "render rect" — the region where the
        // AA SurfaceView actually lands after displayMode padding. Push it
        // (plus the panel's reported DPI) to SessionManager so auto-DPI can
        // mirror GM's getScaledDensity formula:
        //   density = panelDpi / (renderRectWidth / (codecW − widthMargin))
        // The same formula is used for fullscreen and system_ui_visible
        // modes; only the renderRect changes between them, which makes
        // auto-DPI track displayMode automatically.
        val panelDpi = androidx.compose.ui.platform.LocalConfiguration.current.densityDpi
        androidx.compose.foundation.layout.BoxWithConstraints(
            modifier = Modifier.fillMaxSize()
        ) {
            val rrW = constraints.maxWidth
            val rrH = constraints.maxHeight
            LaunchedEffect(rrW, rrH, panelDpi, uiState.displayMode) {
                viewModel.setRenderRect(rrW, rrH, panelDpi, uiState.displayMode)
            }
        }
        // ── Video surface rendering ────────────────────────────────────────
        // Two modes:
        //
        // "letterbox": SurfaceView constrained to 16:9, centered. Decoder
        //   stretches codec frame to that surface (uniform when codec is 16:9).
        //   No margin handling. Black bars visible on non-16:9 panels.
        //
        // "crop" (margin-zoom): SurfaceView is INFLATED beyond the parent
        //   so the codec's *inner content rect* (codec_w − widthMargin) ×
        //   (codec_h − heightMargin) lands at parent size. The codec's black
        //   margin pixels extend past the parent's clipToBounds and disappear.
        //   The decoder's non-uniform SCALE_TO_FIT is effectively uniform here
        //   because the SurfaceView's aspect == codec frame aspect, so square
        //   pixels survive intact. Touch coords map for free: the OnTouchListener
        //   receives MotionEvents in the inflated SurfaceView's coord space
        //   (only inside the parent's clipped region), and the existing linear
        //   TouchScaler.scalePoint(eventX, eventY, viewW, viewH, codecW, codecH)
        //   already produces the correct codec-space coordinate.
        //
        // Choose margins so inner aspect ≈ panel aspect for square pixels.
        // Example: 2914×1134 panel + 1080p codec → heightMargin ≈ 358
        // (inner 1920×722 ≈ 2.66:1 ≈ 2914:1134).
        // O motor externo decodifica por conta própria: o tamanho do vídeo vem dele.
        val codecW = if (externalOwnsScreen) externalState.videoWidth else uiState.videoStats.width
        val codecH = if (externalOwnsScreen) externalState.videoHeight else uiState.videoStats.height
        val userWm = uiState.aaWidthMargin.coerceAtLeast(0)
        val userHm = uiState.aaHeightMargin.coerceAtLeast(0)
        val autoMargins = uiState.aaAutoMargins
        // O CarPlay sempre passa pela conta de geometria (CONTAIN, centralizado): o
        // vídeo dele tem o tamanho do quadro, não 16:9, e o letterbox o esticaria.
        // Android Auto nativo (não pelo dongle): negociado para o painel
        // inteiro; ver SessionManager.AA_NEGOTIATE_FULL_PANEL.
        val aaFullPanel = com.leaplink.app.session.SessionManager.AA_NEGOTIATE_FULL_PANEL &&
            !externalOwnsScreen && projectingProtocol == com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO
        val viewForPanel = androidx.compose.ui.platform.LocalView.current
        val fullPanel = androidx.compose.runtime.remember(viewForPanel) {
            runCatching {
                val wm = viewForPanel.context.getSystemService(android.view.WindowManager::class.java)
                val b = wm.maximumWindowMetrics.bounds
                b.width() to b.height()
            }.getOrNull()
        }
        val isCropMode = uiState.videoScalingMode == "crop" ||
            projectingProtocol == com.leaplink.app.protocol.ProtocolKind.CARPLAY || externalOwnsScreen

        @SuppressLint("ClickableViewAccessibility")
        val surfaceFactory: (android.content.Context) -> SurfaceView = { context ->
            SurfaceView(context).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        com.leaplink.app.diagnostics.DiagnosticLog.i(
                            "video",
                            "SurfaceView.surfaceCreated: ${holder.surfaceFrame.width()}x${holder.surfaceFrame.height()}"
                        )
                        viewModel.onSurfaceAvailable(
                            holder.surface,
                            holder.surfaceFrame.width(),
                            holder.surfaceFrame.height()
                        )
                    }

                    override fun surfaceChanged(
                        holder: SurfaceHolder,
                        format: Int,
                        width: Int,
                        height: Int
                    ) {
                        com.leaplink.app.diagnostics.DiagnosticLog.i(
                            "video",
                            "SurfaceView.surfaceChanged: ${width}x${height} format=0x${Integer.toHexString(format)}"
                        )
                        viewModel.onSurfaceAvailable(holder.surface, width, height)
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        com.leaplink.app.diagnostics.DiagnosticLog.i(
                            "video",
                            "SurfaceView.surfaceDestroyed"
                        )
                        viewModel.onSurfaceDestroyed()
                    }
                })
                // No touch listener here — touches are captured by an
                // overlay sitting over the parent's visible rect (see Crop
                // and Letterbox branches below) which knows the panel and
                // codec inner-rect dims explicitly. Attaching a touch
                // listener to the inflated SurfaceView produced inconsistent
                // edge-of-panel mappings depending on Android version /
                // clip behaviour.
            }
        }

        // Key on mode + display mode + margins so the SurfaceView is recreated
        // when any of those change (avoids stale dimensions and re-runs holder
        // callbacks). NOTE: we MUST always emit exactly one AndroidView at
        // the same position in this composition slot — switching between
        // call sites (e.g. if/else with two AndroidViews) destroys and
        // recreates the SurfaceView mid-decode, putting MediaCodec in a bad
        // state. Render once, vary the Modifier instead.
        key(uiState.videoScalingMode, uiState.displayMode, userWm, userHm, autoMargins) {
            if (isCropMode) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds()
                ) {
                    val parentWPx = constraints.maxWidth
                    val parentHPx = constraints.maxHeight

                    // Uma conta só, em [ProjectionGeometry], para a
                    // superfície e para o toque — antes eram duas cópias da
                    // mesma fórmula de margem neste arquivo, que tinham de
                    // ser editadas juntas para o toque não descolar da
                    // imagem. É também o ponto de entrada por onde CarPlay e
                    // AutoKit vão usar este mesmo quadro com as regras deles
                    // (centralizado e CONTAIN em vez de topo-esquerda e
                    // COVER); ver a documentação daquele objeto.
                    val baseGeometry = com.leaplink.app.video.ProjectionGeometry.layout(
                        protocol = projectingProtocol,
                        frameWidth = codecW,
                        frameHeight = codecH,
                        rectWidth = parentWPx,
                        rectHeight = parentHPx,
                        autoMargins = autoMargins,
                        userWidthMargin = userWm,
                        userHeightMargin = userHm,
                        // Android Auto pelo dongle: faixas embutidas dos dois lados.
                        centeredInner = if (externalOwnsScreen && externalState.innerWidth > 0) {
                            externalState.innerWidth to externalState.innerHeight
                        } else {
                            null
                        },
                        // O Android Auto nativo negocia para o painel inteiro
                        // (SessionManager.AA_NEGOTIATE_FULL_PANEL): a margem do
                        // frame segue o painel, e o que as barras escondem vira
                        // content_insets logo abaixo.
                        marginReference = if (aaFullPanel) fullPanel else null,
                    )
                    // CarPlay com áreas de visualização: o vídeo é do painel inteiro e
                    // fica no lugar do painel, por trás das barras — o deslocamento
                    // desfaz o recuo do quadro. Em tela cheia o recuo é zero.
                    val plan = carPlayPlan?.takeIf {
                        projectingProtocol == com.leaplink.app.protocol.ProtocolKind.CARPLAY &&
                            !externalOwnsScreen && it.videoWidth == codecW && it.videoHeight == codecH
                    }
                    val carPlayPanelLayout = plan?.let {
                        com.leaplink.app.video.ProjectionGeometry.Layout(
                            innerWidth = codecW, innerHeight = codecH, widthMargin = 0, heightMargin = 0,
                            surfaceWidth = it.panelWidth, surfaceHeight = it.panelHeight,
                            offsetX = -frameInsets.left, offsetY = -frameInsets.top,
                            anchor = com.leaplink.app.video.ProjectionGeometry.Anchor.TOP_LEFT,
                            fit = com.leaplink.app.video.ProjectionGeometry.Fit.CONTAIN,
                        )
                    }
                    val geometry = carPlayPanelLayout ?: baseGeometry
                    if (aaFullPanel && !geometry.isEmpty) {
                        val hidden = com.leaplink.app.video.ProjectionGeometry
                            .hiddenInsets(geometry, codecW, parentWPx, parentHPx)
                        LaunchedEffect(hidden[0], hidden[1], hidden[2], hidden[3],
                            uiState.displayMode, uiState.sessionState) {
                            if (uiState.sessionState == SessionState.STREAMING) {
                                viewModel.setAaHiddenInsets(hidden[0], hidden[1], hidden[2], hidden[3],
                                    uiState.displayMode)
                            }
                        }
                    }

                    // Enche o quadro até as dimensões do codec chegarem, para
                    // a SurfaceView ser criada uma vez e só redimensionada
                    // quando o celular disser a resolução dele.
                    val surfaceModifier = if (!geometry.isEmpty) {
                        Modifier
                            // requiredSize maior que o quadro é CENTRALIZADO pelo
                            // Compose; o Android Auto precisa do topo-esquerda (a
                            // UI começa no (0,0) do frame). Sem isto a imagem
                            // descia metade da sobra para cima e para baixo e o
                            // toque, que mapeia a partir do topo, descolava da
                            // imagem — teste de campo de 15/10/2026, "aperto no
                            // mais e ele aperta no menos". O deslocamento de cada
                            // protocolo fica todo em [offset].
                            .wrapContentSize(Alignment.TopStart, unbounded = true)
                            .offset { IntOffset(geometry.offsetX, geometry.offsetY) }
                            .requiredSize(
                                with(density) { geometry.surfaceWidth.toDp() },
                                with(density) { geometry.surfaceHeight.toDp() }
                            )
                            .testTag("projectionSurface")
                    } else {
                        Modifier
                            .fillMaxSize()
                            .testTag("projectionSurface")
                    }

                    AndroidView(
                        factory = surfaceFactory,
                        modifier = surfaceModifier,
                    )

                    // Camada de toque sobre a área visível do quadro.
                    // `pointerInteropFilter` entrega as coordenadas no espaço
                    // local deste modificador — o retângulo do quadro — que é
                    // exatamente o que mapeia para o interior do frame.
                    val touchTarget = if (carPlayPanelLayout != null) {
                        // O vídeo inteiro, inclusive o que fica atrás das barras: o
                        // CarPlay normaliza o toque por este retângulo.
                        intArrayOf(carPlayPanelLayout.surfaceWidth, carPlayPanelLayout.surfaceHeight,
                            carPlayPanelLayout.offsetX, carPlayPanelLayout.offsetY)
                    } else {
                        com.leaplink.app.video.ProjectionGeometry.touchTarget(geometry, parentWPx, parentHPx)
                    }
                    if (projectingProtocol == com.leaplink.app.protocol.ProtocolKind.CARPLAY) {
                        // O CarPlay recebe o retângulo exato onde a imagem está —
                        // a mesma conta que posicionou a Surface acima.
                        SideEffect {
                            viewModel.setCarPlayDrawRect(
                                touchTarget[2], touchTarget[3], touchTarget[0], touchTarget[1],
                            )
                        }
                    }
                    // O toque cobre só a parte visível do quadro: no Android Auto com as
                    // barras à mostra, o pé do quadro fica atrás da barra de baixo. Antes o
                    // toque usava o quadro inteiro e esticava a altura (1176 → 1440 px),
                    // errando cada vez mais para baixo (teste47, 19/10). Em tela cheia
                    // nada fica escondido e a conta não muda.
                    val touchHidden = com.leaplink.app.video.ProjectionGeometry
                        .hiddenInsets(geometry, codecW, parentWPx, parentHPx)
                    androidx.compose.foundation.layout.Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInteropFilter { ev ->
                                if (!showSettings) {
                                    if (externalOwnsScreen) {
                                        viewModel.onExternalTouch(
                                            ev, touchTarget[0], touchTarget[1], touchTarget[2], touchTarget[3],
                                            geometry.surfaceWidth, geometry.surfaceHeight,
                                        )
                                    } else {
                                        viewModel.onTouchEvent(
                                            ev,
                                            touchTarget[0], touchTarget[1],
                                            (geometry.innerWidth - touchHidden[3]).coerceAtLeast(1),
                                            (geometry.innerHeight - touchHidden[1]).coerceAtLeast(1),
                                            touchTarget[0], touchTarget[1],
                                        )
                                    }
                                }
                                true
                            }
                            .testTag("projectionTouch")
                    )
                }
            } else {
                // Letterbox: 16:9 centered, with a touch overlay sitting
                // exactly over the same rect (so its local space ↔ codec
                // space is a uniform 1:1 ratio).
                androidx.compose.foundation.layout.BoxWithConstraints(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .aspectRatio(16f / 9f, matchHeightConstraintsFirst = true)
                ) {
                    val ltrW = constraints.maxWidth
                    val ltrH = constraints.maxHeight
                    AndroidView(
                        factory = surfaceFactory,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("projectionSurface")
                    )
                    androidx.compose.foundation.layout.Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInteropFilter { ev ->
                                if (!showSettings) {
                                    // No margin in letterbox — codec frame
                                    // = full surface, so inner = codec.
                                    viewModel.onTouchEvent(
                                        ev,
                                        ltrW, ltrH,
                                        codecW, codecH,
                                        ltrW, ltrH,
                                    )
                                }
                                true
                            }
                            .testTag("projectionTouch")
                    )
                }
            }
        }

        // Nature backdrop fills the screen whenever we're not streaming, so a
        // paused/idle session shows the LeapLink identity instead of the dead
        // black of an empty SurfaceView. It's drawn above the surface but below
        // the HUD; the moment streaming starts it's gone and the live video
        // (with its black letterbox bars) owns the screen again.
        if (uiState.sessionState != SessionState.STREAMING || uiState.projectionPaused ||
            uiState.awaitingPhoneApproval) {
            NatureBackdrop(animated = true)
        }

        // Sessao aberta, video parado quase sem quadros: o Android Auto do
        // celular esta esperando o usuario aceitar algo la (carro novo,
        // permissoes). Antes daqui a tela ficava vazia e o watchdog derrubava a
        // sessao em 7 s. O aviso some sozinho quando o video flui.
        // No USB o mesmo aviso mora na tela inicial ([UsbHomeOverlay]), que
        // fica a mostra ate a imagem chegar.
        if (!isUsbMode && uiState.awaitingPhoneApproval && !uiState.projectionPaused) {
            val usbPhone by com.leaplink.app.transport.usb.UsbConnectionManager
                .connectedPhone.collectAsStateWithLifecycle()
            val device = usbPhone?.displayName ?: uiState.phoneName?.ifBlank { null } ?: "celular"
            Column(
                modifier = Modifier.align(Alignment.Center).testTag("awaitingPhoneApproval"),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(48.dp))
                Spacer(Modifier.height(24.dp))
                Text(
                    "Carregando…",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Se necessário, aprove no $device...",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Projecao pausada pelo "Sair" da gaveta do Android Auto: a sessao
        // continua viva — musica e navegacao seguem tocando — e o celular so
        // espera a tela de volta. Um botao, no meio, e o caminho inteiro de
        // volta; antes daqui o app inteiro era finalizado e so o cabo
        // desplugado trazia a projecao de volta (teste de campo 07/10/2026).
        if (uiState.projectionPaused) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "Projeção pausada",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "O celular continua conectado — a música e a navegação seguem tocando.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(24.dp))
                // Estado local: sai junto com esta tela quando a imagem volta,
                // entao o proximo "Sair" comeca do zero.
                var resuming by remember { mutableStateOf(false) }
                var resumeFailed by remember { mutableStateOf(false) }
                LaunchedEffect(resuming) {
                    if (!resuming) return@LaunchedEffect
                    kotlinx.coroutines.delay(RESUME_TIMEOUT_MS)
                    resumeFailed = true
                }
                Button(
                    onClick = {
                        resuming = true
                        viewModel.resumeProjection()
                    },
                    enabled = !resuming,
                    modifier = Modifier.height(64.dp).testTag("resumeProjectionButton"),
                ) {
                    if (resuming) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text("Retomando…", modifier = Modifier.padding(start = 12.dp))
                    } else {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Text("Retomar projeção", modifier = Modifier.padding(start = 12.dp))
                    }
                }
                // O pedido de retomar e ignorado pela sessao nativa quando ela
                // nao esta transmitindo. Em vez de deixar o usuario tocando num
                // botao que nao responde, oferece reconectar. By fmuniz.
                if (resumeFailed) {
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "A imagem não voltou.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(
                        onClick = { viewModel.reconnect() },
                        modifier = Modifier.height(56.dp).testTag("resumeFailedReconnect"),
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                        Text("Reconectar", modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        }

        // USB has its own home screen; do not compose a second, hidden HUD.
        if (!isUsbMode && !showSettings && !showDiagnostics &&
            uiState.sessionState != SessionState.STREAMING) {
            ConnectionHud(
                uiState = uiState,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        // Car Hotspot status banner — visible whenever we're in Car Hotspot
        // mode and not actively streaming. Tells the user what the app is
        // doing (searching, switching, awaiting their pick, etc.) so a
        // black screen never feels like the app is frozen.
        if (isCarHotspotMode && carHotspotStatus != ProjectionViewModel.CarHotspotStatus.STREAMING &&
            carHotspotStatus != ProjectionViewModel.CarHotspotStatus.INACTIVE
        ) {
            CarHotspotStatusBanner(
                status = carHotspotStatus,
                detail = carHotspotStatusDetail,
                onTapPicker = { viewModel.showCarHotspotChooser() },
                onTapScan = { viewModel.rescanCarHotspotPhones() },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp),
            )
        }

        // Waiting-for-keyframe indicator — subtle spinner during STREAMING when
        // the decoder has no IDR yet (black video). Disappears as soon as first
        // frame is decoded. Placed bottom-center to avoid blocking the projection.
        // Also show while CONNECTED, not only STREAMING.
        //
        // The 112-second black screen measured in-vehicle happened with the
        // session healthy but no frames rendering yet, and gating on STREAMING
        // alone meant the one indicator that explains the wait stayed hidden for
        // the whole of it.
        // Tela vazia (conexão nova ou troca de tela cheia, até o primeiro quadro bom): o
        // ícone do protocolo pulsando no centro em vez de preto. O aviso pequeno abaixo
        // fica para a imagem congelada, que não deve ser coberta.
        var sessionHadPicture by remember { mutableStateOf(false) }
        LaunchedEffect(uiState.sessionState, uiState.videoStats.pictureShown) {
            if (uiState.sessionState != SessionState.STREAMING) sessionHadPicture = false
            else if (uiState.videoStats.pictureShown) sessionHadPicture = true
        }
        AnimatedVisibility(
            visible = uiState.sessionState == SessionState.STREAMING && !uiState.videoStats.pictureShown &&
                !uiState.awaitingPhoneApproval && !uiState.projectionPaused && !externalOwnsScreen,
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200)),
            exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(300)),
        ) {
            val videoStuck by com.leaplink.app.video.VideoCodecHealth.wedged.collectAsStateWithLifecycle()
            ProjectionWaitOverlay(protocol = projectingProtocol, resuming = sessionHadPicture, videoStuck = videoStuck)
        }
        if ((uiState.sessionState == SessionState.STREAMING ||
                uiState.sessionState == SessionState.CONNECTED) &&
            uiState.videoStats.waitingForKeyframe &&
            uiState.videoStats.pictureShown &&
            !uiState.awaitingPhoneApproval  // o aviso de aprovacao ja diz o que fazer
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0x99000000))
                    .padding(horizontal = 20.dp, vertical = 12.dp)
                    .testTag("keyframeWaitIndicator"),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = Color.White,
                        strokeWidth = 2.dp
                    )
                    Column {
                        Text(
                            text = "Aguardando imagem\u2026",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White
                        )
                        // Real progress, not a spinner that says nothing.
                        //
                        // We cannot ask the phone for a keyframe — the request is
                        // advisory and gearhead ignores it — so the honest readout
                        // is how long we have waited against how often this phone
                        // actually sends them, learned from the stream.
                        val waited = uiState.videoStats.waitingForKeyframeMs
                        val period = uiState.videoStats.estimatedKeyframePeriodMs
                        if (waited > 1500) {
                            val waitedS = waited / 1000
                            val detail = if (period > 0) {
                                val remain = ((period - waited) / 1000).coerceAtLeast(0)
                                "${waitedS} s \u00b7 costuma vir a cada ${period / 1000} s" +
                                    if (remain > 0) " \u00b7 faltam ~${remain} s" else ""
                            } else {
                                "${waitedS} s \u00b7 o celular manda a imagem no ritmo dele"
                            }
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFB0B0B0)
                            )
                            if (period > 0) {
                                Spacer(modifier = Modifier.height(6.dp))
                                LinearProgressIndicator(
                                    progress = { (waited.toFloat() / period).coerceIn(0f, 1f) },
                                    modifier = Modifier.width(220.dp),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Um celular entrou no cabo com outra projeção no ar: aviso curto no
        // topo, sem interromper. O toque troca; ignorado, some sozinho.
        val cableWaiting by viewModel.cableWaitingPhone.collectAsStateWithLifecycle()
        if (!showSettings && !showDiagnostics) {
            CableWaitingNotice(
                waiting = cableWaiting,
                onSwitch = viewModel::switchToCablePhone,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 16.dp),
            )
        }

        // Floating overlay buttons — bottom-right, above nav bar. Draggable.
        // Use BoxWithConstraints to get available bounds and pass them to
        // buttons so they can clamp positions when display mode changes.
        if (!showSettings && !showDiagnostics && !waitingForUsb) {
        BoxWithConstraints(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 16.dp),
        ) {
            // `maxWidth.value` returns DP, but the drag offset inside
            // DraggableOverlayButton is in PIXELS. Passing the DP value
            // was clamping the drag to ~screen_width/density pixels —
            // i.e. an "invisible wall" roughly 1/3 of the way across the
            // screen on common AAOS panel densities. Convert to pixels.
            val density = LocalDensity.current
            val maxBoundsX = with(density) { this@BoxWithConstraints.maxWidth.toPx() }
            val maxBoundsY = with(density) { this@BoxWithConstraints.maxHeight.toPx() }

            Column {
                // Settings button — draggable
                DraggableOverlayButton(
                    icon = Icons.Default.Settings,
                    contentDescription = "Configurações",
                    onClick = { showSettings = true },
                    positionKey = "overlay_settings",
                    modifier = Modifier.testTag("settingsButton"),
                    maxBoundsX = maxBoundsX,
                    maxBoundsY = maxBoundsY,
                )

                // O botão nota/volante (cartão do painel) saiu em 28/10/2026; a troca de tela do
                // painel segue no duplo clique do centro do volante ([com.leaplink.app.cluster.panel.PanelCarousel]).

                // Switch Phone button — Car Hotspot mode only. Tapping opens a
                // centered chooser overlay; the underlying AA session keeps
                // streaming until the user explicitly picks a different phone.
                if (uiState.overlayPhoneSwitchButton) {
                    Spacer(modifier = Modifier.height(8.dp))

                    DraggableOverlayButton(
                        icon = Icons.Default.PhoneAndroid,
                        contentDescription = "Switch Phone",
                        onClick = { viewModel.showWirelessHistory() },
                        positionKey = "overlay_switch_phone",
                        containerColor = if (carHotspotSwitching) {
                            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.5f)
                        },
                        tint = if (carHotspotSwitching) {
                            MaterialTheme.colorScheme.onTertiary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.testTag("switchPhoneButton"),
                        maxBoundsX = maxBoundsX,
                        maxBoundsY = maxBoundsY,
                    )
                }

                // Stats button — user-configurable, unlike Settings which always stays visible.
                if (uiState.overlayStatsButton) {
                    Spacer(modifier = Modifier.height(8.dp))

                    DraggableOverlayButton(
                        icon = Icons.Default.Info,
                        contentDescription = "Stats for nerds",
                        onClick = { viewModel.toggleStats() },
                        positionKey = "overlay_stats",
                        containerColor = if (uiState.showStats) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.5f)
                        },
                        tint = if (uiState.showStats) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.testTag("statsButton"),
                        maxBoundsX = maxBoundsX,
                        maxBoundsY = maxBoundsY,
                    )
                }

                // Reconnect button — invokes the exact same callback as Settings'
                // Save & Reconnect action, so preference reload and session behavior
                // cannot drift between the two entry points.
                if (uiState.overlayReconnectButton) {
                    Spacer(modifier = Modifier.height(8.dp))

                    DraggableOverlayButton(
                        icon = Icons.Default.Refresh,
                        contentDescription = "Reconnect",
                        onClick = onReconnect,
                        positionKey = "overlay_reconnect",
                        modifier = Modifier.testTag("reconnectButton"),
                        maxBoundsX = maxBoundsX,
                        maxBoundsY = maxBoundsY,
                    )
                }

                // O botão vermelho de gravação saiu em 28/10/2026: a gravação é sempre ligada
                // ([com.leaplink.app.diagnostics.ProcessFileLogging.startAlways]).

                // O envio da telemetria saiu daqui para dentro das
                // configuracoes, logo abaixo do interruptor que a liga: e uma
                // acao de uma vez por teste, que nao justifica um botao
                // permanente sobre a projecao.

                // Simulate ignition cycle — maintainer tool, off by default.
                // Runs the shutdown -> Bluetooth loss -> republish -> reconnect
                // sequence without turning the car off, so the path where the
                // reconnect failures actually happen can be tested in the
                // driveway instead of once per drive.
                if (uiState.simulateIgnitionButton) {
                    Spacer(modifier = Modifier.height(8.dp))

                    DraggableOverlayButton(
                        icon = Icons.Default.PowerSettingsNew,
                        contentDescription = "Simulate ignition cycle",
                        onClick = { viewModel.simulateIgnitionCycle() },
                        positionKey = "overlay_simulate_ignition",
                        modifier = Modifier.testTag("simulateIgnitionButton"),
                        maxBoundsX = maxBoundsX,
                        maxBoundsY = maxBoundsY,
                    )
                }
            }
        }

        }
        // Stats overlay panel — bottom-left
        if (uiState.showStats) {
            VideoStatsOverlay(
                stats = uiState.videoStats,
                audioStats = uiState.audioStats,
                sessionState = uiState.sessionState,
                phoneName = uiState.phoneName,
                phoneBatteryLevel = uiState.phoneBatteryLevel,
                aaPixelAspect = uiState.aaPixelAspect,
                aaDpi = uiState.aaDpi,
                effectiveDpi = uiState.effectiveDpi,
                wifiFrequencyMhz = uiState.wifiFrequencyMhz,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(12.dp)
            )
        }

        // Aviso do Wi-Fi da central, com a ponta no ícone de Wi-Fi da barra da LeapOS.
        WifiScanBalloon(
            visible = showWifiBalloon && !showSettings && !showDiagnostics,
            statusBarBottomPx = systemInsets.visibleStatusBars.top,
            onDismiss = com.leaplink.app.diagnostics.LinkHealthMonitor::dismissWifiBalloon,
        )

        // Settings overlay — slides in from left, video keeps playing underneath
        AnimatedVisibility(
            visible = showSettings,
            enter = slideInHorizontally { -it }, // slide in from left edge
            exit = slideOutHorizontally { -it },  // slide out to left edge
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.85f))
            ) {
                settingsOverlay(
                    { showSettings = false },
                    {
                        // Open diagnostics on top of settings; closing diagnostics
                        // returns the user to the settings overlay rather than
                        // straight to projection.
                        showDiagnostics = true
                    },
                )
            }
        }

        // Diagnostics overlay — same pattern as Settings. Projection keeps
        // rendering underneath so closing the overlay shows live video, not
        // a recreated Surface.
        AnimatedVisibility(
            visible = showDiagnostics,
            enter = slideInHorizontally { -it },
            exit = slideOutHorizontally { -it },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.85f))
            ) {
                diagnosticsOverlay { showDiagnostics = false }
            }
        }

        WirelessPhonesDialog(viewModel)

        // Phone chooser overlay — Car Hotspot mode uses the centered overlay
        // backed by PhoneDiscovery (mDNS + sweep).
        val showChooser by viewModel.showPhoneChooser.collectAsStateWithLifecycle()
        if (isCarHotspotMode) {
            // Fade-in centered modal — independent of the floating button's
            // movable position. Tapping outside the card dismisses without
            // disconnecting the active AA session.
            AnimatedVisibility(
                visible = showChooser,
                enter = androidx.compose.animation.fadeIn(),
                exit = androidx.compose.animation.fadeOut(),
            ) {
                CarHotspotPhoneChooserOverlay(
                    discovered = carHotspotPhones,
                    knownPhones = knownPhones,
                    defaultPhoneId = defaultPhoneId,
                    activePhoneId = activePhoneId,
                    sweeping = carHotspotSweeping,
                    sweepProgress = carHotspotSweepProgress,
                    switching = carHotspotSwitching,
                    chooserMessage = chooserMessage,
                    bluetoothPhoneHost = bluetoothPhoneHost,
                    onSelect = { viewModel.selectCarHotspotPhone(it) },
                    onSelectKnown = { kp ->
                        // Selecting a known-but-not-currently-discovered phone:
                        // build a synthetic DiscoveredPhone and ask the VM to
                        // dial. If it can't reach, the existing reconnect
                        // backoff handles it.
                        val match = carHotspotPhones.firstOrNull { it.phoneId == kp.phoneId }
                        if (match != null) {
                            viewModel.selectCarHotspotPhone(match)
                        }
                    },
                    onSetDefault = { viewModel.setDefaultPhoneId(it) },
                    onForget = { viewModel.forgetKnownPhone(it) },
                    onRescan = { viewModel.rescanCarHotspotPhones() },
                    onDismiss = { viewModel.dismissPhoneChooser() },
                )
            }
        }

        // The USB picker is above the floating controls in this Box. Never let
        // it cover Settings/Diagnostics, and offer an explicit way back to the
        // transport settings even while no phone is plugged in.
        if (UsbPickerVisibility.shouldShow(transportMode, showSettings, showDiagnostics)) {
            val usbAutoConnect by viewModel.usbAutoConnect.collectAsStateWithLifecycle()
            val projectionStarted by viewModel.projectionStarted.collectAsStateWithLifecycle()
            UsbHomeOverlay(
                viewModel = viewModel,
                autoConnectEnabled = usbAutoConnect,
                projectingProtocol = projectingProtocol,
                sessionState = uiState.sessionState,
                carPlayState = carPlayState,
                projectionStarted = projectionStarted,
                awaitingPhoneApproval = uiState.awaitingPhoneApproval,
                projectionPaused = uiState.projectionPaused,
                onOpenSettings = { showSettings = true },
                onReconnect = { viewModel.reconnect() },
                external = externalState,
            )
        }

    }
}

/**
 * Top-of-screen status banner for the Car Hotspot connect lifecycle. Renders
 * over the projection surface so the user always knows what's happening
 * when streaming hasn't yet started (or has dropped).
 *
 * Different statuses get different colors + actions:
 *   - SEARCHING / SWITCHING / CONNECTING: blue/grey, spinner, no actions.
 *   - AWAITING_USER_PICK: amber, "Pick a phone" button → opens chooser.
 *   - PHONE_NOT_FOUND: red, "Try again" button → kicks sweep.
 */
@Composable
private fun CarHotspotStatusBanner(
    status: ProjectionViewModel.CarHotspotStatus,
    detail: String?,
    onTapPicker: () -> Unit,
    onTapScan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (headline, accent, isError, isAwaitingPick) = when (status) {
        ProjectionViewModel.CarHotspotStatus.SEARCHING ->
            Quad("Looking for your phone…", Color(0xFF64B5F6), false, false)
        ProjectionViewModel.CarHotspotStatus.SWITCHING ->
            Quad("Switching phones…", Color(0xFFFFB74D), false, false)
        ProjectionViewModel.CarHotspotStatus.CONNECTING ->
            Quad("Connecting…", Color(0xFF64B5F6), false, false)
        ProjectionViewModel.CarHotspotStatus.AWAITING_USER_PICK ->
            Quad("Choose a phone to start", Color(0xFFFFB74D), false, true)
        ProjectionViewModel.CarHotspotStatus.PHONE_NOT_FOUND ->
            Quad("Couldn't find your phone", Color(0xFFEF5350), true, false)
        else -> Quad("", Color.White, false, false)
    }
    if (headline.isEmpty()) return

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xCC1B1B1F))
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!isError && !isAwaitingPick) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                color = accent,
                strokeWidth = 2.dp,
            )
        }
        Column {
            Text(
                text = headline,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    color = Color.White.copy(alpha = 0.75f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        when {
            isAwaitingPick -> {
                Spacer(modifier = Modifier.width(4.dp))
                androidx.compose.material3.FilledTonalButton(
                    onClick = onTapPicker,
                    modifier = Modifier.height(36.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 14.dp, vertical = 0.dp,
                    ),
                ) { Text("Pick phone", fontSize = 13.sp) }
            }
            isError -> {
                Spacer(modifier = Modifier.width(4.dp))
                androidx.compose.material3.FilledTonalButton(
                    onClick = onTapScan,
                    modifier = Modifier.height(36.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 14.dp, vertical = 0.dp,
                    ),
                ) { Text("Try again", fontSize = 13.sp) }
            }
        }
    }
}

/**
 * Tiny 4-tuple helper used by [CarHotspotStatusBanner] to pack its derived
 * display state. Kotlin's stdlib only goes to Triple.
 */
private data class Quad(
    val headline: String,
    val accent: Color,
    val isError: Boolean,
    val isAwaitingPick: Boolean,
)

/**
 * Centered, modal phone chooser for Car Hotspot mode.
 *
 * Layout requirements:
 *  - Centered on the screen, NOT anchored to the floating button (which is
 *    user-draggable).
 *  - Tap outside the card to dismiss without disconnecting the active session.
 *  - Tap inside the card does not propagate to the dismissable scrim.
 *
 * Sections:
 *  - Currently active phone (highlighted, no-op when tapped).
 *  - Known phones (persistent list); each shows online (mDNS+sweep visible)
 *    or offline (greyed). Trailing "Set default" / "Forget" actions.
 *  - "Other phones nearby" — discovered phones that aren't yet known.
 *  - "Scan" button (re-fires sweep + nudges mDNS).
 *  - "Cancel" / dismiss.
 */
@Composable
private fun CarHotspotPhoneChooserOverlay(
    discovered: List<com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone>,
    knownPhones: List<com.leaplink.app.data.KnownPhone>,
    defaultPhoneId: String,
    activePhoneId: String?,
    sweeping: Boolean,
    sweepProgress: String,
    switching: Boolean,
    chooserMessage: String?,
    /** Companion IP of the Bluetooth-connected phone; null outside WPP mode. */
    bluetoothPhoneHost: String?,
    onSelect: (com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone) -> Unit,
    onSelectKnown: (com.leaplink.app.data.KnownPhone) -> Unit,
    onSetDefault: (String) -> Unit,
    onForget: (String) -> Unit,
    onRescan: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Build a quick lookup of currently-discovered phones by phone_id.
    val discoveredById: Map<String, com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone> =
        remember(discovered) { discovered.mapNotNull { it.phoneId?.let { id -> id to it } }.toMap() }

    // Discovered phones that are NOT in the known-phones list — shown
    // separately as "new phones nearby".
    val knownIds: Set<String> = remember(knownPhones) { knownPhones.map { it.phoneId }.toSet() }
    val newlyDiscovered: List<com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone> =
        remember(discovered, knownIds) {
            discovered.filter { it.phoneId != null && it.phoneId !in knownIds && it.isResolved }
        }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.7f))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.Center,
    ) {
        // Force a fixed dark color scheme inside the chooser, regardless of
        // whatever the AAOS theme is doing. The projection screen runs over a
        // black surface (or a video stream), so a light card with dark text
        // becomes unreadable when video is missing. Hardcoding the palette
        // here keeps the chooser legible in every state.
        val darkScheme = androidx.compose.material3.darkColorScheme(
            surface = Color(0xFF1B1B1F),
            onSurface = Color.White,
            onSurfaceVariant = Color(0xFFCCCCCC),
            primary = Color(0xFF35D0A5),
            onPrimary = Color.Black,
            primaryContainer = Color(0xFF0D47A1),
            onPrimaryContainer = Color.White,
            secondaryContainer = Color(0xFF2C2C32),
            onSecondaryContainer = Color.White,
            tertiary = Color(0xFFFFB74D),
            tertiaryContainer = Color(0xFF3E2723),
            onTertiaryContainer = Color.White,
            surfaceVariant = Color(0xFF2A2A30),
            onError = Color.White,
            error = Color(0xFFEF5350),
        )
        androidx.compose.material3.MaterialTheme(colorScheme = darkScheme) {
            // Inner card — centered. `clickable(enabled = false)` blocks the
            // outer scrim's dismiss when tapping inside the card.
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(darkScheme.surface)
                    .clickable(enabled = false) {}
                    .padding(24.dp)
                    .widthIn(min = 360.dp, max = 520.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.PhoneAndroid,
                        contentDescription = null,
                        tint = darkScheme.primary,
                        modifier = Modifier.size(28.dp),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        "Switch Phone",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        modifier = Modifier.weight(1f),
                    )
                    if (switching) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = darkScheme.primary,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Active session keeps streaming until you pick a different phone.",
                    style = MaterialTheme.typography.bodySmall,
                    color = darkScheme.onSurfaceVariant,
                )

                if (!chooserMessage.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(darkScheme.error.copy(alpha = 0.18f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            chooserMessage!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = darkScheme.error,
                        )
                    }
                }

                // ── Known phones ─────────────────────────────────────
                if (knownPhones.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(20.dp))
                    Text(
                        "Your phones",
                        style = MaterialTheme.typography.labelLarge,
                        color = darkScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    knownPhones.forEach { kp ->
                    val online = kp.phoneId in discoveredById
                    val isActive = activePhoneId != null && activePhoneId == kp.phoneId
                    val isDefault = kp.phoneId == defaultPhoneId
                    KnownPhoneRow(
                        phone = kp,
                        online = online,
                        // Only meaningful in WPP mode. In Car Hotspot mode every
                        // online phone is genuinely selectable, so flagging one
                        // would be misleading rather than helpful.
                        isBluetoothPhone = bluetoothPhoneHost != null &&
                            discoveredById[kp.phoneId]?.host == bluetoothPhoneHost,
                        isActive = isActive,
                        isDefault = isDefault,
                        onTap = {
                            if (online && !isActive) onSelectKnown(kp)
                        },
                        onSetDefault = { onSetDefault(kp.phoneId) },
                        onForget = { onForget(kp.phoneId) },
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }
            }

            // ── New phones nearby ────────────────────────────────
            if (newlyDiscovered.isNotEmpty()) {
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    "New phones nearby",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(8.dp))
                newlyDiscovered.forEach { phone ->
                    DiscoveredPhoneRow(phone = phone, onTap = { onSelect(phone) })
                    Spacer(modifier = Modifier.height(6.dp))
                }
            }

            // ── Empty state ──────────────────────────────────────
            if (knownPhones.isEmpty() && newlyDiscovered.isEmpty()) {
                Spacer(modifier = Modifier.height(20.dp))
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (sweeping) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(28.dp),
                                strokeWidth = 2.5.dp,
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                        }
                        Text(
                            if (sweeping) "Searching for phones…"
                            else "No phones found yet. Make sure the companion app is running on your phone and that the phone is connected to this car's WiFi.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            // ── Sweep progress (when running with results already shown) ──
            if (sweeping && (knownPhones.isNotEmpty() || newlyDiscovered.isNotEmpty())) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    sweepProgress.ifEmpty { "Scanning…" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            // ── Bottom actions ───────────────────────────────────
            Spacer(modifier = Modifier.height(20.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                androidx.compose.material3.OutlinedButton(
                    onClick = onRescan,
                    enabled = !sweeping,
                ) {
                    Text(if (sweeping) "Scanning…" else "Scan")
                }
                Spacer(modifier = Modifier.width(8.dp))
                androidx.compose.material3.TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
            }
        }
    }
}

@Composable
private fun KnownPhoneRow(
    phone: com.leaplink.app.data.KnownPhone,
    online: Boolean,
    isActive: Boolean,
    isDefault: Boolean,
    /**
     * True for the phone connected to this car over Bluetooth.
     *
     * Only that phone can start Android Auto, so without marking it the list
     * implies every online phone is equally usable.
     */
    isBluetoothPhone: Boolean = false,
    onTap: () -> Unit,
    onSetDefault: () -> Unit,
    onForget: () -> Unit,
) {
    val containerColor = when {
        isActive -> MaterialTheme.colorScheme.primaryContainer
        online -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(containerColor)
            .clickable(enabled = online && !isActive, onClick = onTap)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Online indicator dot.
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(
                    if (online) Color(0xFF4CAF50) else Color(0xFF9E9E9E)
                ),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    phone.friendlyName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                )
                if (isActive) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        "ACTIVE",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (isDefault) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        "DEFAULT",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Text(
                when {
                    isBluetoothPhone -> "Bluetooth connected — Android Auto starts here"
                    online -> "Online — id ${phone.phoneId.take(8)}"
                    else -> "Not on car WiFi"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Trailing actions (compact). Always available so the user can mark
        // a phone as default or forget it without it being currently online.
        if (!isDefault) {
            androidx.compose.material3.TextButton(onClick = onSetDefault) {
                Text("Default", fontSize = 12.sp)
            }
        }
        androidx.compose.material3.TextButton(onClick = onForget) {
            Text("Forget", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun DiscoveredPhoneRow(
    phone: com.leaplink.app.transport.PhoneDiscovery.DiscoveredPhone,
    onTap: () -> Unit,
) {
    val sourceLabel = when (phone.source) {
        com.leaplink.app.transport.PhoneDiscovery.Source.MDNS -> "via mDNS"
        com.leaplink.app.transport.PhoneDiscovery.Source.SWEEP -> "via sweep"
        com.leaplink.app.transport.PhoneDiscovery.Source.BOTH -> "via mDNS + sweep"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f))
            .clickable(onClick = onTap)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Default.PhoneAndroid,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                phone.friendlyName ?: phone.serviceName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Text(
                buildString {
                    phone.host?.let { append(it) }
                    if (phone.port > 0) append(":").append(phone.port)
                    append("  ").append(sourceLabel)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            "Connect",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun VideoStatsOverlay(
    stats: VideoStats,
    audioStats: AudioStats,
    sessionState: SessionState,
    phoneName: String?,
    phoneBatteryLevel: Int?,
    aaPixelAspect: Int,
    aaDpi: Int,
    effectiveDpi: Int,
    wifiFrequencyMhz: Int = 0,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black.copy(alpha = 0.72f))
            .padding(14.dp)
            .testTag("videoStatsOverlay")
    ) {
        Column {
            StatLine("Stats for nerds", "", header = true)
            Spacer(modifier = Modifier.height(6.dp))

            StatLine("Session", sessionState.name)

            // WiFi band
            if (wifiFrequencyMhz > 0) {
                val band = if (wifiFrequencyMhz > 4000) "5 GHz" else "2.4 GHz"
                StatLine("WiFi", "$band (${wifiFrequencyMhz} MHz)",
                    valueColor = if (wifiFrequencyMhz > 4000) Color.Green else Color(0xFFFFFF00))
            }

            // Phone info
            if (phoneName != null) {
                StatLine("Phone", phoneName)
            }
            if (phoneBatteryLevel != null) {
                StatLine("Battery", "$phoneBatteryLevel%",
                    valueColor = when {
                        phoneBatteryLevel >= 50 -> Color.Green
                        phoneBatteryLevel >= 20 -> Color(0xFFFFFF00)
                        else -> Color.Red
                    })
            }

            if (stats.codec != "none") {
                Spacer(modifier = Modifier.height(4.dp))
                if (stats.codecFormat.isNotBlank()) {
                    StatLine("Codec", stats.codecFormat)
                }
                StatLine("Decoder", "${stats.decoderName}${if (stats.isHardware) " HW" else " SW"}")
                if (stats.width > 0) {
                    StatLine("Resolution", "${stats.width}x${stats.height}")
                }
                StatLine("DPI setting", "$aaDpi")
                if (effectiveDpi > 0 && effectiveDpi != aaDpi) {
                    StatLine("Auto DPI base", "$effectiveDpi",
                        valueColor = Color(0xFF64B5F6))
                }
                if (aaPixelAspect > 0) {
                    StatLine("Pixel Aspect", "${"%.4f".format(aaPixelAspect / 10000f)} (${aaPixelAspect}e⁻⁴)")
                } else {
                    StatLine("Pixel Aspect", "auto")
                }
                StatLine("FPS", "${"%.1f".format(stats.fps)} fps",
                    valueColor = when {
                        stats.fps >= 50 -> Color.Green
                        stats.fps >= 25 -> Color(0xFFFFFF00)
                        else -> Color.Red
                    })
                StatLine("Frames", "Rx:${stats.framesReceived}  Dec:${stats.framesDecoded}")
                if (stats.bitrateKbps > 0) {
                    val bitrateStr = if (stats.bitrateKbps >= 1000) {
                        "${"%.1f".format(stats.bitrateKbps / 1000)} Mbps"
                    } else {
                        "${stats.bitrateKbps.toInt()} kbps"
                    }
                    StatLine("Bitrate", bitrateStr,
                        valueColor = when {
                            stats.bitrateKbps >= 4000 -> Color.Green
                            stats.bitrateKbps >= 2000 -> Color(0xFFFFFF00)
                            else -> Color.Red
                        })
                }
                if (stats.framesDropped > 0) {
                    StatLine("Dropped", stats.framesDropped.toString(),
                        valueColor = Color(0xFFFFAB00))
                }
                if (stats.codecResets > 0) {
                    StatLine("Resets", stats.codecResets.toString(),
                        valueColor = Color(0xFFFF6E40))
                }
            } else {
                StatLine("Video", "not active")
            }

            // Audio stats section
            Spacer(modifier = Modifier.height(6.dp))
            if (audioStats.activePurposes.isNotEmpty()) {
                StatLine("Audio", audioStats.activePurposes.joinToString(", ") { it.name.lowercase() })
                if (audioStats.sampleRate > 0) {
                    StatLine("Rate", "${audioStats.sampleRate} Hz")
                }
                val totalFrames = audioStats.framesWritten.values.sum()
                if (totalFrames > 0) {
                    StatLine("Frames", totalFrames.toString())
                }
                audioStats.underruns.forEach { (purpose, count) ->
                    if (count > 0) {
                        StatLine("${purpose.name.lowercase()} xrun", count.toString(),
                            valueColor = Color(0xFFFFAB00))
                    }
                }
            } else {
                StatLine("Audio", "not active")
            }
        }
    }
}

@Composable
private fun StatLine(
    label: String,
    value: String,
    header: Boolean = false,
    valueColor: Color = Color.White,
) {
    Row(modifier = Modifier.padding(vertical = 1.dp)) {
        Text(
            text = label,
            color = if (header) Color(0xFF64FFDA) else Color(0xFFB0BEC5),
            fontSize = if (header) 16.sp else 13.sp,
            fontWeight = if (header) FontWeight.Bold else FontWeight.Normal,
            fontFamily = FontFamily.Monospace,
            lineHeight = if (header) 20.sp else 16.sp,
            modifier = Modifier.width(if (header) 200.dp else 100.dp),
        )
        if (value.isNotEmpty()) {
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = value,
                color = valueColor,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 16.sp,
            )
        }
    }
}

private fun formatUptime(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "${h}h ${m}m ${s}s" else if (m > 0) "${m}m ${s}s" else "${s}s"
}

@Composable
private fun ConnectionHud(
    uiState: ProjectionUiState,
    modifier: Modifier = Modifier
) {
    GlassSurface(
        modifier = modifier.testTag("connectionHud"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(36.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Image(
                painter = painterResource(id = R.drawable.ic_logo),
                contentDescription = "LeapLink",
                modifier = Modifier.height(120.dp),
            )

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = "LeapLink",
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(16.dp))

            when (uiState.sessionState) {
                SessionState.IDLE -> {
                    // "Disconnected" on its own reads as "gave up", which is
                    // wrong: after an ignition cycle the app sits here retrying
                    // every few seconds and reconnects on its own. Show that it
                    // is still working rather than leaving the user to guess.
                    val retrying = uiState.reconnectAttempt > 0 ||
                        uiState.statusMessage == "Disconnected"
                    if (retrying) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            color = MaterialTheme.colorScheme.primary,
                            strokeWidth = 3.dp,
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Waiting for your phone\u2026",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = if (uiState.reconnectAttempt > 1) {
                                "Reconnecting automatically — attempt ${uiState.reconnectAttempt}"
                            } else {
                                "Reconnecting automatically"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            text = uiState.statusMessage,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                SessionState.CONNECTING -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(32.dp),
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 3.dp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = uiState.statusMessage,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                SessionState.CONNECTED -> {
                    Text(
                        text = "Connected",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                SessionState.STREAMING -> {
                    // HUD is hidden during streaming
                }
                SessionState.ERROR -> {
                    Text(
                        text = uiState.statusMessage,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

/**
 * Transparent overlay showing dashed lines at safe area and content inset boundaries.
 * Teal = stable (safe area), Red = content (hard cutoff).
 */
@Composable
private fun SafeAreaOverlay(
    top: Int,
    bottom: Int,
    left: Int,
    right: Int,
    contentTop: Int,
    contentBottom: Int,
    contentLeft: Int,
    contentRight: Int,
    videoWidth: Int,
    videoHeight: Int,
    modifier: Modifier = Modifier,
) {
    val hasStable = top > 0 || bottom > 0 || left > 0 || right > 0
    val hasContent = contentTop > 0 || contentBottom > 0 || contentLeft > 0 || contentRight > 0
    if (!hasStable && !hasContent) return

    val stableColor = Color(0xFF64FFDA)
    val contentColor = Color(0xFFFF6E40)
    val dashEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(
        floatArrayOf(12f, 8f), 0f
    )

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height

        fun drawInsetLines(t: Int, b: Int, l: Int, r: Int, color: Color) {
            if (t > 0) {
                val y = (t.toFloat() / videoHeight) * h
                drawLine(color, androidx.compose.ui.geometry.Offset(0f, y),
                    androidx.compose.ui.geometry.Offset(w, y), 3f, pathEffect = dashEffect)
            }
            if (b > 0) {
                val y = h - (b.toFloat() / videoHeight) * h
                drawLine(color, androidx.compose.ui.geometry.Offset(0f, y),
                    androidx.compose.ui.geometry.Offset(w, y), 3f, pathEffect = dashEffect)
            }
            if (l > 0) {
                val x = (l.toFloat() / videoWidth) * w
                drawLine(color, androidx.compose.ui.geometry.Offset(x, 0f),
                    androidx.compose.ui.geometry.Offset(x, h), 3f, pathEffect = dashEffect)
            }
            if (r > 0) {
                val x = w - (r.toFloat() / videoWidth) * w
                drawLine(color, androidx.compose.ui.geometry.Offset(x, 0f),
                    androidx.compose.ui.geometry.Offset(x, h), 3f, pathEffect = dashEffect)
            }
        }

        drawInsetLines(top, bottom, left, right, stableColor)
        drawInsetLines(contentTop, contentBottom, contentLeft, contentRight, contentColor)
    }
}

/**
 * Tela inicial da v1 (somente cabo).
 *
 * Mostra apenas os celulares memorizados, isto é, que já fecharam uma sessão
 * Android Auto pelo cabo. Um celular novo não precisa ser escolhido: ao plugar,
 * [com.leaplink.app.transport.usb.UsbConnectionManager] conecta sozinho e o
 * memoriza. A lista bruta de dispositivos USB só aparece quando a escolha
 * automática é ambígua.
 *
 * Esta tela é para trocar de celular e para esperar — nunca uma etapa
 * obrigatória. Tocar num celular memorizado conecta a ele; é o caminho único
 * quando [autoConnectEnabled] está desligado.
 *
 * A tela fica à mostra até a primeira imagem — não até o cabo ficar pronto —
 * e diz em que etapa a conexão está ([UsbStartupProgress]). Enquanto conecta,
 * a lista de aparelhos fica apagada e não responde a toque. By fmuniz.
 *
 * Desde a 0.3.7 o topo traz as abas de protocolo
 * ([com.leaplink.app.ui.protocol.ProtocolTabs]). A aba selecionada só muda o
 * que esta tela mostra: a de Android Auto traz os celulares memorizados, as
 * outras duas dizem o que falta para projetarem. Nenhuma troca o motor —
 * trocar motor é mexer em `FeatureFlags.PROTOCOL_*`.
 */
@Composable
private fun UsbHomeOverlay(
    viewModel: ProjectionViewModel,
    autoConnectEnabled: Boolean,
    projectingProtocol: com.leaplink.app.protocol.ProtocolKind,
    sessionState: SessionState,
    carPlayState: com.leaplink.app.transport.usb.carplay.CarPlaySessionState,
    projectionStarted: Boolean,
    awaitingPhoneApproval: Boolean,
    projectionPaused: Boolean,
    onOpenSettings: () -> Unit,
    onReconnect: () -> Unit,
    external: com.leaplink.app.session.ExternalProjectionState = com.leaplink.app.session.ExternalProjectionState(),
) {
    val busDevices by com.leaplink.app.transport.usb.UsbConnectionManager
        .availableDevices.collectAsStateWithLifecycle()
    val state by com.leaplink.app.transport.usb.UsbConnectionManager
        .connectionState.collectAsStateWithLifecycle()
    // So aparece quem ja respondeu ao AOA (pedido de 08/10/2026). O resto do
    // barramento e sondado sozinho, na ordem dos provaveis; quem responde -1
    // nunca chega a ser mostrado.
    //
    // Excecao: aparelhos de outro protocolo (iPhone, adaptador) nao tem
    // resposta AOA para dar — eles nao falam AOA. Para esses a identificacao
    // pelo catalogo vale como a confirmacao que o `respondsAoa` daria, e eles
    // aparecem na mesma lista, junto dos celulares.
    val devices = busDevices.filter {
        it.respondsAoa || it.protocol != com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO
    }
    // Quantos desta lista o Android Auto poderia de fato conectar. Zero
    // significa que a lista e a unica informacao que o usuario tem — nao ha
    // conexao automatica para tomar conta, e esconde-la deixaria a tela
    // dizendo "conecte o cabo" com o cabo plugado.
    val connectableCount = devices.count {
        it.protocol == com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO
    }

    val stage = UsbStartupProgress.stage(
        usb = state,
        session = sessionState,
        projectionStarted = projectionStarted,
        awaitingApproval = awaitingPhoneApproval,
        paused = projectionPaused,
        carPlay = carPlayState,
        wirelessTransport = viewModel.transportMode.collectAsStateWithLifecycle().value == "wpp",
    )
    // Motor externo dono da tela: as etapas são dele, e a tela inicial sai da
    // frente quando a imagem dele chega.
    val externalOwns = external.ownsScreen
    val visible = if (externalOwns) !external.streaming else UsbStartupProgress.overlayVisible(stage)
    val inProgress = externalOwns || UsbStartupProgress.inProgress(stage)
    // "Encerrar projeção" nas configurações: nada conecta sozinho até um toque.
    val stoppedByUser by com.leaplink.app.session.ProjectionArbiter.stoppedByUser
        .collectAsStateWithLifecycle()
    val showStopped = stoppedByUser && !inProgress
    val connectedPhone by com.leaplink.app.transport.usb.UsbConnectionManager
        .connectedPhone.collectAsStateWithLifecycle()

    // Tempo desde o começo da conexão, para o "N s" e o aviso de demora.
    // Reinicia a cada pedido de reconectar.
    var reconnectRequests by remember { mutableStateOf(0) }
    var elapsedMs by remember { mutableStateOf(0L) }
    LaunchedEffect(inProgress, reconnectRequests) {
        elapsedMs = 0L
        if (!inProgress) return@LaunchedEffect
        val since = android.os.SystemClock.elapsedRealtime()
        while (true) {
            kotlinx.coroutines.delay(1_000)
            elapsedMs = android.os.SystemClock.elapsedRealtime() - since
        }
    }
    // Com a conexao automatica ligada, a lista crua so serve ao caso
    // ambiguo. Desligada, ela e o unico caminho para comecar a projetar -
    // inclusive com um unico dispositivo no cabo, que a automatica pegaria
    // sozinha mas aqui precisa de um toque.
    val needsPick =
        state == com.leaplink.app.transport.usb.UsbConnectionState.AWAITING_USER_SELECTION &&
            devices.isNotEmpty() &&
            // `connectableCount == 0`: so ha aparelhos de outro protocolo no
            // cabo. A conexao automatica nao tem o que fazer, entao a lista
            // deixa de ser o caso ambiguo e passa a ser a unica forma de o
            // usuario saber que o aparelho foi reconhecido.
            (devices.size > 1 || !autoConnectEnabled || connectableCount == 0 || stoppedByUser)

    AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.fadeIn(),
        exit = androidx.compose.animation.fadeOut(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center,
        ) {
            NatureBackdrop(animated = true)
            GlassSurface(
                modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(24.dp),
            ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.Start,
            ) {
                // Título e Configurações no topo: com uma lista grande de aparelhos, o
                // botão no fim do cartão ficava longe (pedido de 20/10).
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "LeapLink",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.height(56.dp).testTag("usbConnectionSettingsButton"),
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Configurações")
                    }
                }
                // Sem o nome do protocolo: o LeapLink serve a CarPlay, Android Auto e
                // AutoKit, e "Android Auto" sozinho parecia dizer o contrário. Só o
                // adaptador reconhecido no cabo, quando há um (`devices`, não
                // `busDevices`: nomear um aparelho ainda não confirmado faria a linha
                // mudar sozinha durante a sondagem).
                val gadget = ProjectionIdentityText.gadgetName(devices)
                if (gadget.isNotBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = gadget,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("projectionIdentityLine"),
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.testTag("usbStartupStatus"),
                ) {
                    if (inProgress) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                    }
                    Text(
                        text = if (showStopped) "Projeção encerrada"
                        else if (externalOwns) external.status.orEmpty() else UsbStartupProgress.status(
                            stage = stage,
                            usb = state,
                            deviceAttached = devices.isNotEmpty(),
                            deviceName = connectedPhone?.displayName,
                            carPlay = carPlayState,
                        ),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (inProgress) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                (if (showStopped) "Toque num aparelho para conectar de novo."
                else if (externalOwns) external.detail else UsbStartupProgress.detail(stage, elapsedMs))?.let { detail ->
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = if (inProgress) 28.dp else 0.dp),
                    )
                }
                // O "Reset" do adaptador: tira o celular preso numa sessão anterior.
                if (externalOwns) external.resetLabel?.let { label ->
                    Spacer(modifier = Modifier.height(12.dp))
                    androidx.compose.material3.OutlinedButton(
                        onClick = {
                            reconnectRequests++
                            viewModel.resetExternalDevice()
                        },
                        modifier = Modifier.height(56.dp).testTag("externalReset"),
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(label)
                    }
                }
                if (if (externalOwns) external.slow else UsbStartupProgress.isSlow(stage, elapsedMs)) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.testTag("usbStartupSlow"),
                    ) {
                        Text(
                            text = "Está demorando mais que o normal.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        FilledTonalButton(
                            onClick = {
                                reconnectRequests++
                                onReconnect()
                            },
                            modifier = Modifier.height(56.dp).testTag("usbStartupReconnect"),
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Reconectar")
                        }
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))

                WirelessPhonesPanel(viewModel, enabled = true)

                if (needsPick) {
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = UsbHomeText.pickTitle(
                            connectableCount = connectableCount,
                            autoConnectEnabled = autoConnectEnabled,
                        ),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    // Mostrada direto, sem ficar atras de um toque extra: quando
                    // esta lista aparece, escolher nela e a unica forma de
                    // comecar, e esconde-la foi a reclamacao do teste de campo.
                    devices.forEach { device ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable {
                                    com.leaplink.app.transport.usb.UsbConnectionManager
                                        .selectDevice(device.deviceName)
                                }
                                .padding(horizontal = 16.dp, vertical = 16.dp)
                                .testTag("usbCandidate_${device.deviceName}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            com.leaplink.app.ui.protocol.ProtocolIcon(
                                protocol = device.protocol,
                                contentDescription = null,
                                tint = if (device.isLikelyPhone) MaterialTheme.colorScheme.primary
                                       else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = device.friendlyName,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }

            }
            }
        }
    }
}

/** Sem imagem depois de "Retomar projeção" por este tempo, a tela oferece reconectar. */
private const val RESUME_TIMEOUT_MS = 5_000L

/** Insets de sistema da janela, em pixels do painel. */
private data class SystemInsets(
    /** Barras medidas ignorando visibilidade: o espaço que ocupam quando à mostra. */
    val statusBars: com.leaplink.app.video.ProjectionFrame.Insets,
    val navigationBars: com.leaplink.app.video.ProjectionFrame.Insets,
    val displayCutout: com.leaplink.app.video.ProjectionFrame.Insets,
    /** Só para o registro: o que está à mostra agora. */
    val visibleStatusBars: com.leaplink.app.video.ProjectionFrame.Insets,
    val visibleNavigationBars: com.leaplink.app.video.ProjectionFrame.Insets,
)

/**
 * Insets observados da janela.
 *
 * Os `WindowInsets` do Compose são estado: a tela recompõe quando a janela
 * recebe os insets pela primeira vez e sempre que eles mudam. Para insets da
 * plataforma o `getTop(density)` devolve pixels crus, então o `LocalDensity`
 * trocado pelo tamanho de interface do app não interfere na conta.
 *
 * By fmuniz.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun rememberSystemInsets(): SystemInsets {
    val density = LocalDensity.current
    val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
    fun WindowInsets.px() =
        com.leaplink.app.video.ProjectionFrame.Insets(
            top = getTop(density),
            bottom = getBottom(density),
            left = getLeft(density, direction),
            right = getRight(density, direction),
        )
    return SystemInsets(
        statusBars = WindowInsets.statusBarsIgnoringVisibility.px(),
        navigationBars = WindowInsets.navigationBarsIgnoringVisibility.px(),
        displayCutout = WindowInsets.displayCutout.px(),
        visibleStatusBars = WindowInsets.statusBars.px(),
        visibleNavigationBars = WindowInsets.navigationBars.px(),
    )
}

