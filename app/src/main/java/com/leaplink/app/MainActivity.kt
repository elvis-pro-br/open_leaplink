package com.leaplink.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.leaplink.app.data.AppPreferences
import com.leaplink.app.ui.navigation.AppNavHost
import com.leaplink.app.ui.projection.ProjectionViewModel
import com.leaplink.app.ui.theme.LeapLinkTheme
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private var wirelessIntentPending = false
    private var wirelessIntentJob: Job? = null
    private var permissionRequestInFlight = false
    private var diagnosticFilesEnabled = false
    private var authorizedUiInitialized = false

    /**
     * Modo de exibicao em vigor, para poder ser **reaplicado**.
     *
     * A central pode mostrar ou esconder as proprias barras enquanto o app
     * esta em segundo plano (outro app por cima, carro dormindo, dialogo do
     * sistema). Sem reaplicar na volta ao primeiro plano, a janela fica com o
     * padding do modo escolhido e as barras no estado que o sistema deixou —
     * e dai nasce a faixa reservada sem barra nenhuma dentro.
     */
    @Volatile
    private var currentDisplayMode: String = AppPreferences.DEFAULT_DISPLAY_MODE

    private val requiredPermissions = AppPermissions.required()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        permissionRequestInFlight = false
        val denied = results.filterValues { !it }.keys
        // No log exportado: mostra se a central negou sozinha ou se a pessoa negou.
        com.leaplink.app.diagnostics.OalLog.i("MainActivity",
            "Permissions result: granted=${results.filterValues { it }.keys} denied=$denied " +
                "rationale=${denied.filter { shouldShowRequestPermissionRationale(it) }}")
        requestMissingPermissions()
        startPendingWirelessIntent()
        // Na primeira abertura a conexão automática desiste por falta da permissão do
        // hotspot antes de o pedido ser respondido (carro, 16/10 23:03): tenta de novo agora.
        val wirelessPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        if (results[wirelessPermission] == true) {
            com.leaplink.app.session.AutoConnect.tryWireless(this, "permission-granted")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val authorized = com.leaplink.app.access.VinAccess.allowed &&
            com.leaplink.app.access.TermsOfUse.accepted(this)
        if (!authorized) setTheme(R.style.Theme_LeapLink_VinGate)
        super.onCreate(savedInstanceState)
        // Explicit/legacy launches must use the same gate as the launcher.
        if (!authorized) {
            startActivity(Intent(intent).setClass(this, com.leaplink.app.access.VinGateActivity::class.java))
            finish()
            return
        }
        enableEdgeToEdge()

        // Init version-prefixed logging (reads versionName from PackageInfo)
        try {
            val versionName = packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
            com.leaplink.app.diagnostics.OalLog.init(versionName)
        } catch (_: Exception) { /* OalLog falls back to [app ?] */ }

        authorizedUiInitialized = true
        initializeAuthorizedUi(savedInstanceState)
        // O LeapLink ocupa a área do mini-mapa do painel enquanto está aberto (aba Painel).
        com.leaplink.app.cluster.panel.ClusterHost.start(this, "app aberto")
    }

    override fun onDestroy() {
        // Saindo de vez (não uma recriação): devolve a área do painel e a prévia original.
        if (isFinishing) com.leaplink.app.cluster.panel.ClusterHost.stop("app fechado")
        super.onDestroy()
    }

    private fun initializeAuthorizedUi(savedInstanceState: Bundle?) {

        // Request runtime permissions on first launch
        requestMissingPermissions()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppPreferences.getInstance(this@MainActivity).logUploadEnabled.distinctUntilChanged().collectLatest { enabled ->
                    diagnosticFilesEnabled = enabled
                    if (enabled) requestMissingPermissions()
                }
            }
        }

        // Partida a frio disparada por plugar o cabo: o aparelho vem no intent
        // que abriu a activity, com a permissão USB já concedida.
        consumeUsbAttachIntent(intent)
        wirelessIntentPending = savedInstanceState?.getBoolean(EXTRA_CARPLAY_WIRELESS, false) == true
        consumeCarPlayWirelessIntent(intent)
        startPendingWirelessIntent()
        // Conexão automática: sem botão, o sem fio entra se o cabo não responder antes.
        if (savedInstanceState == null) {
            com.leaplink.app.session.AutoConnect.tryWireless(
                this, intent?.getStringExtra(com.leaplink.app.session.AutoConnect.EXTRA_REASON) ?: "app-open")
        }

        // Apply saved display mode (sync read for initial state)
        val prefs = AppPreferences.getInstance(this)
        val displayMode = runBlocking { prefs.displayMode.first() }
        // Lida já aqui para a primeira tela sair na cor escolhida, sem piscar
        // o verde padrão enquanto o DataStore carrega.
        val initialAccent = runBlocking { prefs.themeAccent.first() }
        applyDisplayMode(displayMode)

        // Observe display mode changes reactively — applies immediately when
        // the user changes the setting, no app restart needed.
        // Re-sends app_hello so the bridge can recompute pixel_aspect for the
        // new usable display area (system bars visible vs hidden).
        // O toque triplo com três dedos sobrepõe o modo só nesta transmissão
        // (DisplayModeOverride); a preferência salva não muda.
        lifecycleScope.launch {
            com.leaplink.app.video.DisplayModeOverride.effective(prefs.displayMode)
                .distinctUntilChanged()
                .collectLatest { mode ->
                    applyDisplayMode(mode)
                }
        }

        // Keep screen on during projection
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Hardcode landscape — AA is always landscape on car head units.
        // The manifest sets sensorLandscape, this is belt-and-suspenders.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        setContent {
            // Densidade das NOSSAS telas. A LeapOS reporta densidade baixa para
            // um painel de 2560, e o Material desenha tudo pequeno no vidro.
            //
            // Trocamos o LocalDensity do Compose em vez de sobrescrever a
            // Configuration da Activity de proposito: a geometria da projecao le
            // a densidade real do painel (ProjectionScreen, LocalConfiguration, e
            // SessionManager por displayMetrics) para negociar o video com o
            // celular. Mexer na Configuration mentiria para esses dois calculos,
            // que hoje estao certos.
            val uiDensityDpi by prefs.uiDensityDpi.collectAsState(
                initial = AppPreferences.DEFAULT_UI_DENSITY_DPI
            )
            // Cor do tema: a que está sendo arrastada na barra, enquanto
            // houver uma, senão a salva.
            val savedAccent by prefs.themeAccent.collectAsState(initial = initialAccent)
            val previewAccent by com.leaplink.app.ui.theme.ThemeAccentPreview.accent.collectAsState()
            LeapLinkTheme(accent = previewAccent ?: savedAccent) {
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(
                        density = uiDensityDpi / 160f,
                        fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale,
                    )
                ) {
                    AppNavHost()
                }
            }
        }

        // Seed SessionManager with the current AAOS day/night state even when
        // no configuration change event has fired yet.
        publishCurrentUiNightMode("onCreate")

        // Nao existe mais um "sair" que fecha o app: o "Sair" da gaveta do
        // Android Auto pede a tela nativa da central (VIDEO_FOCUS_NATIVE), e
        // isso agora apenas pausa a projecao — a sessao, o som e a navegacao
        // seguem, e a janela do LeapLink fica onde estava, com o botao de
        // retomar. Quem fecha o app e o usuario, pelo sistema.
    }

    override fun onResume() {
        super.onResume()
        if (!authorizedUiInitialized) return
        com.leaplink.app.diagnostics.DiagnosticLog.i("lifecycle", "MainActivity.onResume")
        // Volta ao painel se a opção foi ligada depois ou a janela dele fechou (idempotente).
        com.leaplink.app.cluster.panel.ClusterHost.start(this, "app retomado")
        com.leaplink.app.session.SessionManager.instanceOrNull()?.setUiForeground(true)
        com.leaplink.app.wake.PreWakeMonitor.reportActivity(
            com.leaplink.app.wake.PreWakeActivityCallback.RESUME
        )
        publishCurrentUiNightMode("onResume")
        // On AAOS, resume after car sleep leaves TCP sockets dead.
        // SessionManager dedupes against the SCREEN_ON broadcast receiver
        // (which empirically does not fire on this car) and emits a wake
        // event observers can react to.
        com.leaplink.app.session.SessionManager.instanceOrNull()?.onSystemWake()
        // Igual ao carlink: o modo e reaplicado na volta ao primeiro plano,
        // porque o sistema pode ter mexido nas barras enquanto o app estava
        // atras (outro app, tela nativa da central, dialogo de permissao).
        reapplyDisplayMode("onResume")
        requestMissingPermissions()
    }

    override fun onPause() {
        super.onPause()
        com.leaplink.app.diagnostics.DiagnosticLog.i("lifecycle", "MainActivity.onPause")
        com.leaplink.app.session.SessionManager.instanceOrNull()?.setUiForeground(false)
        com.leaplink.app.wake.PreWakeMonitor.reportActivity(
            com.leaplink.app.wake.PreWakeActivityCallback.PAUSE
        )
        // Mirror onResume on the sleep side. Lets the next markWake compute
        // gap from "going idle" rather than "last control message", which
        // matters when streaming keeps lastActiveTimestamp fresh right up
        // until the SoC suspends.
        com.leaplink.app.session.SessionManager.instanceOrNull()?.onActivityPaused()
    }

    override fun onStart() {
        super.onStart()
        com.leaplink.app.session.LeapLinkScreenVisibility.set(true)
        com.leaplink.app.diagnostics.DiagnosticLog.i("lifecycle", "MainActivity.onStart")
        com.leaplink.app.wake.PreWakeMonitor.reportActivity(
            com.leaplink.app.wake.PreWakeActivityCallback.START
        )
    }

    override fun onStop() {
        super.onStop()
        com.leaplink.app.session.LeapLinkScreenVisibility.set(false)
        com.leaplink.app.diagnostics.DiagnosticLog.i("lifecycle", "MainActivity.onStop")
        com.leaplink.app.wake.PreWakeMonitor.reportActivity(
            com.leaplink.app.wake.PreWakeActivityCallback.STOP
        )
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        com.leaplink.app.diagnostics.DiagnosticLog.i(
            "lifecycle",
            "MainActivity.onTopResumedActivityChanged: top=$isTopResumedActivity"
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        com.leaplink.app.diagnostics.DiagnosticLog.i(
            "lifecycle",
            "MainActivity.onWindowFocusChanged: focus=$hasFocus"
        )
        // O foco e o momento em que a janela ja esta anexada e a central ja
        // decidiu o estado das barras. Reaplicar aqui cobre a corrida de
        // partida a frio: o pedido feito no onCreate, antes do anexo, pode se
        // perder, e ai a barra nunca aparece.
        if (hasFocus) reapplyDisplayMode("focus")
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val nightMask = newConfig.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        val nightStr = when (nightMask) {
            android.content.res.Configuration.UI_MODE_NIGHT_YES -> "YES"
            android.content.res.Configuration.UI_MODE_NIGHT_NO -> "NO"
            android.content.res.Configuration.UI_MODE_NIGHT_UNDEFINED -> "UNDEFINED"
            else -> "0x${Integer.toHexString(nightMask)}"
        }
        com.leaplink.app.diagnostics.DiagnosticLog.i(
            "lifecycle",
            "MainActivity.onConfigurationChanged: nightMode=$nightStr uiMode=0x${Integer.toHexString(newConfig.uiMode)} orient=${newConfig.orientation} ${newConfig.screenWidthDp}x${newConfig.screenHeightDp}dp"
        )
        if (nightMask == android.content.res.Configuration.UI_MODE_NIGHT_YES ||
            nightMask == android.content.res.Configuration.UI_MODE_NIGHT_NO) {
            val isNight = nightMask == android.content.res.Configuration.UI_MODE_NIGHT_YES
            com.leaplink.app.session.SessionManager.instanceOrNull()?.onUiNightModeChanged(isNight)
            com.leaplink.app.session.SessionManager.noteUiNightMode(isNight)
        }
    }

    private fun publishCurrentUiNightMode(reason: String) {
        val nightMask = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        if (nightMask != android.content.res.Configuration.UI_MODE_NIGHT_YES &&
            nightMask != android.content.res.Configuration.UI_MODE_NIGHT_NO
        ) {
            return
        }
        val isNight = nightMask == android.content.res.Configuration.UI_MODE_NIGHT_YES
        com.leaplink.app.session.SessionManager.noteUiNightMode(isNight)
        com.leaplink.app.session.SessionManager.instanceOrNull()?.onUiNightModeChanged(isNight)
        com.leaplink.app.diagnostics.DiagnosticLog.i(
            "lifecycle",
            "publishCurrentUiNightMode[$reason]: night=$isNight"
        )
    }

    // Public Activity callback; AndroidX core carries an inherited restriction.
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!authorizedUiInitialized) return super.dispatchKeyEvent(event)
        // Settings "Assign key" capture takes priority — steering wheel keys
        // don't reach Compose focus inside an AlertDialog, so we intercept here.
        if (com.leaplink.app.input.KeyCaptureBus.handle(event,
                consume = com.leaplink.app.session.SessionManager.instanceOrNull()?.isProjectionInputActive() == true)) return true
        // Com o dongle projetando, volante e painel falam com ele; senão a tecla
        // segue para o Android Auto ou o CarPlay como sempre.
        if (FeatureFlags.PROTOCOL_CARLINKIT && com.leaplink.app.carlinkit.CarlinkitEntry.onKeyEvent(event)) return true
        val vm = ViewModelProvider(this)[ProjectionViewModel::class.java]
        if (vm.onKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        com.leaplink.app.diagnostics.DiagnosticLog.i(
            "input",
            "onKeyDown: keycode=$keyCode (${KeyEvent.keyCodeToString(keyCode)}) source=0x${Integer.toHexString(event.source)}"
        )
        return super.onKeyDown(keyCode, event)
    }

    /** Knob giratório e controles que não são toque: vão ao log antes do tratamento normal. */
    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!authorizedUiInitialized) return
        Log.i("MainActivity", "onNewIntent: action=${intent.action} extras=${intent.extras?.keySet()}")
        com.leaplink.app.diagnostics.DiagnosticLog.i(
            "input",
            "onNewIntent: action=${intent.action} extras=${intent.extras?.keySet()}"
        )
        intent.getStringExtra(com.leaplink.app.session.AutoConnect.EXTRA_REASON)?.let { reason ->
            intent.removeExtra(com.leaplink.app.session.AutoConnect.EXTRA_REASON)
            com.leaplink.app.session.AutoConnect.tryWireless(this, reason)
        }
        consumeUsbAttachIntent(intent)
        consumeCarPlayWirelessIntent(intent)
    }

    /**
     * Pedido de CarPlay sem fio vindo de fora (bancada:
     * `am start -n <pacote>/com.leaplink.app.MainActivity --ez carplay_wireless true`).
     */
    private fun consumeCarPlayWirelessIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_CARPLAY_WIRELESS, false) != true) return
        intent.removeExtra(EXTRA_CARPLAY_WIRELESS)
        wirelessIntentPending = true
        startPendingWirelessIntent()
    }

    private fun startPendingWirelessIntent() {
        if (!wirelessIntentPending || wirelessIntentJob?.isActive == true) return
        if (!FeatureFlags.PROTOCOL_CARPLAY) {
            wirelessIntentPending = false
            return
        }
        // Compose creates the projection ViewModel/SessionManager after onCreate.
        // Retain a cold-start request until that happens and the permission dialog ends.
        wirelessIntentJob = lifecycleScope.launch {
            var initializationWaits = 0
            while (wirelessIntentPending) {
                if (permissionRequestInFlight) {
                    delay(100)
                    continue
                }
                val carPlay = com.leaplink.app.session.SessionManager.instanceOrNull()?.carPlay
                if (carPlay != null) {
                    wirelessIntentPending = false
                    com.leaplink.app.session.AutoConnect.tryWireless(this@MainActivity, "wireless-intent")
                    com.leaplink.app.diagnostics.OalLog.i("MainActivity", "wireless intent routed to automatic phone selection")
                    return@launch
                }
                if (++initializationWaits >= 100) {
                    wirelessIntentPending = false
                    com.leaplink.app.diagnostics.OalLog.w("MainActivity", "carplay wireless: SessionManager não inicializou em 10s")
                    return@launch
                }
                delay(100)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(EXTRA_CARPLAY_WIRELESS, wirelessIntentPending)
        super.onSaveInstanceState(outState)
    }

    /**
     * Repassa o aparelho do intent USB_DEVICE_ATTACHED ao transporte.
     *
     * Antes este intent era so registrado em log e o aparelho descartado; o
     * transporte entao reenumerava por conta propria e pedia permissao pela
     * API, levantando um dialogo que a concessao implicita deste intent ja
     * tornava desnecessario.
     */
    private fun consumeUsbAttachIntent(intent: Intent?) {
        if (intent?.action != android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<android.hardware.usb.UsbDevice>(
            android.hardware.usb.UsbManager.EXTRA_DEVICE
        ) ?: return
        com.leaplink.app.transport.usb.UsbConnectionManager.onAttachIntent(device)
    }

    /**
     * Mostra ou esconde as barras da central conforme o modo escolhido.
     *
     * O `show(systemBars())` daqui so funciona porque o tema **nao** declara
     * mais `windowFullscreen`: aquela flag e legada, vence o controlador de
     * insets, e deixava o pedido de mostrar a barra sem efeito nenhum
     * (ver res/values/themes.xml). O recorte do painel tambem e decidido aqui,
     * por modo, em vez de ficar fixo no tema: so os modos que escondem barra
     * e que avancam sobre a area do recorte.
     *
     * `setDecorFitsSystemWindows(false)` vale para todos os modos: quem
     * desconta as barras e o `padding` da ProjectionScreen, uma vez so. Deixar
     * o sistema descontar tambem faz a conta dobrar.
     */
    private fun applyDisplayMode(mode: String) {
        Log.i("MainActivity", "applyDisplayMode: $mode")
        currentDisplayMode = mode
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val edgeToEdgeCutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val lp = window.attributes

        when (mode) {
            "system_ui_visible" -> {
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                window.attributes = lp
                // O comportamento VOLTA ao padrao antes do show(). Sem esta
                // linha, uma passagem anterior por qualquer modo que esconde
                // barra deixa BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE gravado na
                // janela: a barra mostrada aqui nasce transitoria e a central
                // a recolhe sozinha, enquanto o padding do quadro continua
                // reservando a faixa. E exatamente o defeito de campo — "a
                // area fica reservada e a barra nao aparece". O carlink do
                // lvalen91 nunca cai nisso porque fora da GM ele **nasce** em
                // SYSTEM_UI_VISIBLE e nunca chega a esconder barra; o LeapLink
                // nascia em fullscreen_immersive e passava por essa transicao
                // em toda troca de modo.
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
            "status_bar_hidden" -> {
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutout
                window.attributes = lp
                controller.hide(WindowInsetsCompat.Type.statusBars())
                controller.show(WindowInsetsCompat.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            "nav_bar_hidden" -> {
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutout
                window.attributes = lp
                controller.show(WindowInsetsCompat.Type.statusBars())
                controller.hide(WindowInsetsCompat.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            "fullscreen_immersive" -> {
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutout
                window.attributes = lp
                controller.hide(WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        reportBarState(mode)
    }

    /**
     * Registra o que a janela **de fato** ficou, depois do layout.
     *
     * Vai para o log que sobe na telemetria porque e a unica forma de saber,
     * do carro, se a barra de cima da central e uma `statusBars` do Android
     * (inset diferente de zero) ou uma sobreposicao do SystemUI da LeapOS
     * (inset zero) — e se, pedida, ela ficou visivel. Ate aqui isso era
     * suposicao nos dois sentidos.
     */
    private fun reportBarState(mode: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val decor = window.decorView
        decor.post {
            val insets = decor.rootWindowInsets ?: return@post
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            val stable = insets.getInsetsIgnoringVisibility(
                android.view.WindowInsets.Type.systemBars()
            )
            val cutout = insets.getInsetsIgnoringVisibility(
                android.view.WindowInsets.Type.displayCutout()
            )
            com.leaplink.app.diagnostics.OalLog.i(
                "MainActivity",
                "bar state mode=$mode " +
                    "statusVisible=${insets.isVisible(android.view.WindowInsets.Type.statusBars())} " +
                    "navVisible=${insets.isVisible(android.view.WindowInsets.Type.navigationBars())} " +
                    "bars=T${bars.top}/B${bars.bottom}/L${bars.left}/R${bars.right} " +
                    "stable=T${stable.top}/B${stable.bottom}/L${stable.left}/R${stable.right} " +
                    "cutout=T${cutout.top}/B${cutout.bottom}/L${cutout.left}/R${cutout.right}"
            )
        }
    }

    /**
     * Reaplica o modo atual ([currentDisplayMode]), como o AutoPlay e o
     * carlink fazem no `onResume`. O motivo vai para o registro ("display"),
     * para o log de campo mostrar quando a reaplicacao aconteceu.
     *
     * By fmuniz (reaplicar com registro), junto com a reaplicacao no
     * `onResume`/foco e o `BEHAVIOR_DEFAULT` que ja existiam aqui.
     */
    private fun reapplyDisplayMode(reason: String) {
        val mode = currentDisplayMode
        com.leaplink.app.diagnostics.DiagnosticLog.i("display", "reapplyDisplayMode[$reason]: $mode")
        applyDisplayMode(mode)
    }

    /**
     * Cada permissão é pedida **uma vez por instalação**. Antes era a cada abertura:
     * o microfone negado no C10 voltava a pedir em todo início (10/10/2026). O que
     * falta continua registrado em toda abertura, para o diagnóstico mostrar. Para
     * pedir de novo, Configurações > Geral > Permissões ([AppPermissions]).
     */
    private fun requestMissingPermissions() {
        if (!authorizedUiInitialized || !com.leaplink.app.access.VinAccess.allowed) return
        if (permissionRequestInFlight) return
        val permissions = requiredPermissions.toList()
        val missing = permissions.distinct().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return
        val prefs = getSharedPreferences(PERMISSION_ASKS_PREFS, MODE_PRIVATE)
        val asked = prefs.getStringSet(PERMISSION_ASKS_KEY, emptySet()).orEmpty()
        val neverAsked = missing.filterNot { it in asked }
        com.leaplink.app.diagnostics.OalLog.i("MainActivity",
            "Permissions missing: $missing; asking now: $neverAsked")
        if (neverAsked.isEmpty()) return
        prefs.edit().putStringSet(PERMISSION_ASKS_KEY, asked + neverAsked).apply()
        permissionRequestInFlight = true
        permissionLauncher.launch(neverAsked.toTypedArray())
    }

    private companion object {
        const val EXTRA_CARPLAY_WIRELESS = "carplay_wireless"
        const val PERMISSION_ASKS_PREFS = "leaplink_permission_asks"
        const val PERMISSION_ASKS_KEY = "runtime_asked"
    }
}
