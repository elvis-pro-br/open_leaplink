package com.leaplink.app.cluster.panel

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.diagnostics.cluster.ClusterAutoSdkLink
import com.leaplink.app.diagnostics.cluster.ClusterDisplaySelection
import com.leaplink.app.diagnostics.cluster.ClusterTestLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

/**
 * O LeapLink ocupa a área do mini-mapa do painel do motorista enquanto está aberto
 * (aba "Painel" das configurações). Uma janela só, no display 2, aberta ao abrir o app:
 * boas-vindas, aparelhos recentes, conexão em andamento, informações da conexão e,
 * quando o protocolo manda, o mapa ([PanelMapController]) por baixo das telas.
 *
 * A área é liberada pela transação 6 do AutoSDK quando a janela desenha o primeiro
 * quadro e devolvida (prévia original) quando o app fecha. Ver docs/PAINEL-DO-MOTORISTA.md.
 */
object ClusterHost {
    // 4,5 s visível + 0,5 s de fade out = 5 s; o fade in de 0,5 s acontece dentro.
    const val WELCOME_MS = 7_000L

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var appContext: Context? = null
    private var activity: WeakReference<Activity>? = null
    @Volatile private var attemptId: String? = null
    @Volatile var link: ClusterAutoSdkLink? = null
        private set

    /** A janela é do host (e não do mapa avulso, com a opção desligada). */
    @Volatile var active = false
        private set

    private val mapVisibleMutable = MutableStateFlow(false)
    /** O mapa do protocolo está desenhando: as telas do host ficam transparentes. */
    val mapVisible: StateFlow<Boolean> = mapVisibleMutable.asStateFlow()

    private val welcomeMutable = MutableStateFlow(false)
    val welcomeVisible: StateFlow<Boolean> = welcomeMutable.asStateFlow()

    /** O que cada tela mostra, lido das preferências quando o host abre ou elas mudam. */
    private val optionsMutable = MutableStateFlow(Options())
    val options: StateFlow<Options> = optionsMutable.asStateFlow()

    /**
     * [carPlayMap] e [androidAutoMap]: o mapa de cada protocolo aparece no painel — hoje os
     * dois vêm de "Mostrar mini-mapa no painel" ([PanelMapPreferences.show]). Vale na hora:
     * desligada, o mapa segue decodificando por baixo (o iPhone só manda um quadro-chave)
     * e as informações da conexão ficam por cima.
     */
    data class Options(
        val devices: Boolean = true,
        val connection: Boolean = true,
        val carPlayMap: Boolean = true,
        val androidAutoMap: Boolean = true,
        val nowPlaying: Boolean = true,
        val navigation: Boolean = true,
        val navigationPriority: String = PanelScreenPreferences.PRIORITY_MAP,
        val announceMedia: Boolean = true,
        val calibration: Boolean = false,
        val carousel: Boolean = false,
        val carouselSeconds: Int = PanelScreenPreferences.CAROUSEL_DEFAULT_S,
    )

    private val mapSourceMutable = MutableStateFlow<PanelMapController.Source?>(null)
    /** De quem é o mapa que está chegando por baixo das telas, ou `null`. */
    val mapSource: StateFlow<PanelMapController.Source?> = mapSourceMutable.asStateFlow()

    fun mapWanted(source: PanelMapController.Source?): Boolean = when (source) {
        PanelMapController.Source.CARPLAY -> optionsMutable.value.carPlayMap
        PanelMapController.Source.ANDROID_AUTO -> optionsMutable.value.androidAutoMap
        null -> false
    }


    private val geometryMutable = MutableStateFlow(0 to 0)
    /** Tamanho do vídeo do mapa (largura, altura), para a janela posicionar a superfície. */
    val mapGeometry: StateFlow<Pair<Int, Int>> = geometryMutable.asStateFlow()

    fun start(context: Context, reason: String): Unit = synchronized(lock) {
        val app = context.applicationContext
        appContext = app
        refreshOptions(app)
        if (active || !PanelScreenPreferences.enabled(app)) return
        val id = ClusterTestLog.begin(app)
        val displays = runCatching { ClusterDisplaySelection.enumerate(app) }.getOrDefault(emptyList())
        val chosen = ClusterDisplaySelection.select(displays, ClusterDisplaySelection.LAUNCHER_DISPLAY_ID)
        if (chosen !is ClusterDisplaySelection.Result.Chosen) {
            ClusterTestLog.event(id, "falha", "painel: display ${ClusterDisplaySelection.LAUNCHER_DISPLAY_ID} indisponível")
            return
        }
        ClusterTestLog.event(id, "modo", "painel do LeapLink aberto ($reason) no display ${chosen.id}")
        attemptId = id
        active = true
        mapVisibleMutable.value = false
        val autoSdk = ClusterAutoSdkLink(app, id, restoreLoading = true,
            onLoadingHidden = { PanelMapController.rememberLoadingHidden(it) })
        link = autoSdk
        autoSdk.connect()
        if (PanelScreenPreferences.welcome(app)) {
            welcomeMutable.value = true
            main.postDelayed({ welcomeMutable.value = false }, WELCOME_MS)
        }
        val intent = Intent(app, PanelMapActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(PanelMapActivity.EXTRA_ATTEMPT, id)
            .putExtra(PanelMapActivity.EXTRA_HOST, true)
        val allowed = runCatching {
            app.getSystemService(ActivityManager::class.java).isActivityStartAllowedOnDisplay(app, chosen.id, intent)
        }.getOrDefault(false)
        if (!allowed) {
            ClusterTestLog.event(id, "falha", "painel: o Android não permite abrir a janela no display ${chosen.id}")
            stopLocked("janela não permitida")
            return
        }
        runCatching { app.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(chosen.id).toBundle()) }
            .onFailure {
                ClusterTestLog.error(id, "lançamento", it)
                stopLocked("janela não abriu")
            }
        // Religado com a projeção no ar: o celular não recomeça o fluxo do mapa, então a
        // sessão é reaberta com o que já está chegando.
        if (active) main.post { PanelMapController.resumeIfStreaming("painel do LeapLink religado") }
    }

    /** O app fechou (ou a opção foi desligada): solta a área e devolve a prévia original. */
    fun stop(reason: String): Unit = synchronized(lock) { stopLocked(reason) }

    private fun stopLocked(reason: String) {
        if (!active) return
        active = false
        val id = attemptId
        attemptId = null
        PanelMapController.stop("painel do LeapLink fechado ($reason)")
        PanelManeuvers.stop()
        link?.release(reason)
        link = null
        activity?.get()?.let { owner -> main.post { runCatching { owner.finishAndRemoveTask() } } }
        activity = null
        mapVisibleMutable.value = false
        mapSourceMutable.value = null
        welcomeMutable.value = false
        id?.let { ClusterTestLog.event(it, "encerramento", "painel do LeapLink fechado: $reason") }
        DiagnosticLog.i("cluster", "painel do LeapLink fechado: $reason")
    }

    fun refreshOptions(context: Context) {
        val before = optionsMutable.value
        optionsMutable.value = Options(
            devices = PanelScreenPreferences.devices(context),
            connection = PanelScreenPreferences.connection(context),
            carPlayMap = PanelMapPreferences.show(context),
            androidAutoMap = PanelMapPreferences.show(context),
            nowPlaying = PanelScreenPreferences.nowPlaying(context),
            navigation = PanelScreenPreferences.navigation(context),
            navigationPriority = PanelScreenPreferences.navigationPriority(context),
            announceMedia = PanelScreenPreferences.announceMedia(context),
            calibration = PanelScreenPreferences.calibration(context),
            carousel = PanelScreenPreferences.carousel(context),
            carouselSeconds = PanelScreenPreferences.carouselSeconds(context),
        )
        if (before.carPlayMap != optionsMutable.value.carPlayMap || before.androidAutoMap != optionsMutable.value.androidAutoMap) {
            attemptId?.let { ClusterTestLog.event(it, "opção", "mapa no painel: CarPlay=${optionsMutable.value.carPlayMap} " +
                "Android Auto=${optionsMutable.value.androidAutoMap}") }
            PanelMapController.onMapWantedChanged()
        }
    }

    /** A janela do host abriu; devolve `false` se ela não é mais esperada (fecha-se). */
    fun onActivityCreated(owner: Activity, id: String?): Boolean = synchronized(lock) {
        if (!active || id == null || id != attemptId) return false
        activity = WeakReference(owner)
        ClusterTestLog.event(id, "activity.onCreate", "janela do painel aberta")
        true
    }

    fun onActivityDestroyed(owner: Activity) = synchronized(lock) {
        if (activity?.get() === owner) activity = null
    }

    /** A primeira tela do host foi desenhada: libera a área do painel (transação 6). */
    fun onContentDrawn() {
        link?.onFrameDrawn()
    }

    /** O mapa começou ou parou de desenhar. */
    fun setMapVisible(visible: Boolean) {
        if (mapVisibleMutable.value != visible) {
            mapVisibleMutable.value = visible
            attemptId?.let { ClusterTestLog.event(it, "tela", if (visible) "mapa do protocolo no painel" else "telas do LeapLink no painel") }
        }
    }

    fun setMapSource(source: PanelMapController.Source?) {
        mapSourceMutable.value = source
    }

    fun setMapGeometry(width: Int, height: Int) {
        geometryMutable.value = width to height
    }
}
