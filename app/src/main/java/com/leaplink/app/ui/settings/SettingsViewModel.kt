package com.leaplink.app.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.leaplink.app.data.AppPreferences
import com.leaplink.app.transport.bluetooth.WppConfigBtServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SettingsUiState(
    val directTransport: String = AppPreferences.DEFAULT_DIRECT_TRANSPORT,
    val hotspotSsid: String = AppPreferences.DEFAULT_HOTSPOT_SSID,
    val hotspotPassword: String = AppPreferences.DEFAULT_HOTSPOT_PASSWORD,
    /** AP BSSID advertised to the phone in WPP mode. */
    val wppBssid: String = "",
    /** Interface serving the car's hotspot; its IPv4 is advertised to the phone. */
    val wppApInterface: String = AppPreferences.DEFAULT_WPP_AP_INTERFACE,
    /** Exact AP frequency in MHz sent to the phone; 0 = advertise the default 5GHz set. */
    val wppChannelMhz: String = "",
    val videoAutoNegotiate: Boolean = AppPreferences.DEFAULT_VIDEO_AUTO_NEGOTIATE,
    val videoCodec: String = AppPreferences.DEFAULT_VIDEO_CODEC,
    val videoSeedThresholdH264: Int = AppPreferences.DEFAULT_VIDEO_SEED_THRESHOLD_H264,
    val videoSeedThresholdH265: Int = AppPreferences.DEFAULT_VIDEO_SEED_THRESHOLD_H265,
    val videoSeedThresholdVp9: Int = AppPreferences.DEFAULT_VIDEO_SEED_THRESHOLD_VP9,
    val videoFps: Int = AppPreferences.DEFAULT_VIDEO_FPS,
    val galVersion: String = AppPreferences.DEFAULT_GAL_VERSION,
    val displayMode: String = AppPreferences.DEFAULT_DISPLAY_MODE,
    val micSource: String = AppPreferences.DEFAULT_MIC_SOURCE,
    val btMacOverride: String = AppPreferences.DEFAULT_BT_MAC_OVERRIDE,
    val videoScalingMode: String = AppPreferences.DEFAULT_VIDEO_SCALING_MODE,
    val aaResolution: String = AppPreferences.DEFAULT_AA_RESOLUTION,
    val aaDpi: Int = AppPreferences.DEFAULT_AA_DPI,
    /** Densidade das telas do proprio app — nao viaja no protocolo. */
    val uiDensityDpi: Int = AppPreferences.DEFAULT_UI_DENSITY_DPI,
    val aaAutoDpi: Boolean = AppPreferences.DEFAULT_AA_AUTO_DPI,
    val usbAutoConnect: Boolean = AppPreferences.DEFAULT_USB_AUTO_CONNECT,
    val aaWidthMargin: Int = AppPreferences.DEFAULT_AA_WIDTH_MARGIN,
    val aaHeightMargin: Int = AppPreferences.DEFAULT_AA_HEIGHT_MARGIN,
    val aaAutoMargins: Boolean = AppPreferences.DEFAULT_AA_AUTO_MARGINS,
    val aaPixelAspect: Int = AppPreferences.DEFAULT_AA_PIXEL_ASPECT,
    val aaTargetLayoutWidthDp: Int = AppPreferences.DEFAULT_AA_TARGET_LAYOUT_WIDTH_DP,
    val aaViewingDistanceMm: Int = AppPreferences.DEFAULT_AA_VIEWING_DISTANCE_MM,
    val aaDecoderAdditionalDepth: Int = AppPreferences.DEFAULT_AA_DECODER_ADDITIONAL_DEPTH,
    // App-side
    val driveSide: String = AppPreferences.DEFAULT_DRIVE_SIDE,
    val alwaysInPark: Boolean = AppPreferences.DEFAULT_ALWAYS_IN_PARK,
    val clusterNavigation: Boolean = AppPreferences.DEFAULT_CLUSTER_NAVIGATION,
    val overlayStatsButton: Boolean = AppPreferences.DEFAULT_OVERLAY_STATS_BUTTON,
    val overlayPhoneSwitchButton: Boolean = AppPreferences.DEFAULT_OVERLAY_PHONE_SWITCH_BUTTON,
    val overlayReconnectButton: Boolean = AppPreferences.DEFAULT_OVERLAY_RECONNECT_BUTTON,
    val fileLoggingEnabled: Boolean = AppPreferences.DEFAULT_FILE_LOGGING_ENABLED,
    val fileLoggingAutoStartUsb: Boolean = AppPreferences.DEFAULT_FILE_LOGGING_AUTOSTART_USB,
    val logcatCaptureEnabled: Boolean = AppPreferences.DEFAULT_LOGCAT_CAPTURE_ENABLED,
    val logPersistEnabled: Boolean = AppPreferences.DEFAULT_LOG_PERSIST_ENABLED,
    // Maintainer log upload (off by default)
    val logUploadEnabled: Boolean = AppPreferences.DEFAULT_LOG_UPLOAD_ENABLED,
    val simulateIgnitionButton: Boolean = AppPreferences.DEFAULT_SIMULATE_IGNITION_BUTTON,
    val logUploadUrl: String = AppPreferences.DEFAULT_LOG_UPLOAD_URL,
    val logUploadToken: String = AppPreferences.DEFAULT_LOG_UPLOAD_TOKEN,
    val logUploadDeviceLabel: String = AppPreferences.DEFAULT_LOG_UPLOAD_DEVICE_LABEL,
    val evContributionConsent: Boolean = AppPreferences.DEFAULT_EV_CONTRIBUTION_CONSENT,
    // UI customization
    val syncAaTheme: Boolean = AppPreferences.DEFAULT_SYNC_AA_THEME,
    val hideAaClock: Boolean = AppPreferences.DEFAULT_HIDE_AA_CLOCK,
    val hidePhoneSignal: Boolean = AppPreferences.DEFAULT_HIDE_PHONE_SIGNAL,
    val hideBatteryLevel: Boolean = AppPreferences.DEFAULT_HIDE_BATTERY_LEVEL,
    val sendImuSensors: Boolean = AppPreferences.DEFAULT_SEND_IMU_SENSORS,
    val distanceUnits: String = AppPreferences.DEFAULT_DISTANCE_UNITS,
    // AA safe area insets
    val safeAreaTop: Int = AppPreferences.DEFAULT_SAFE_AREA_TOP,
    val safeAreaBottom: Int = AppPreferences.DEFAULT_SAFE_AREA_BOTTOM,
    val safeAreaLeft: Int = AppPreferences.DEFAULT_SAFE_AREA_LEFT,
    val safeAreaRight: Int = AppPreferences.DEFAULT_SAFE_AREA_RIGHT,
    // Key remap
    val keyRemap: String = AppPreferences.DEFAULT_KEY_REMAP,
    // Volume offsets
    val volumeOffsetMedia: Int = AppPreferences.DEFAULT_VOLUME_OFFSET_MEDIA,
    val volumeOffsetNavigation: Int = AppPreferences.DEFAULT_VOLUME_OFFSET_NAVIGATION,
    val volumeOffsetAssistant: Int = AppPreferences.DEFAULT_VOLUME_OFFSET_ASSISTANT,
    // Multi-phone
    val defaultPhoneName: String = AppPreferences.DEFAULT_DEFAULT_PHONE_NAME,
    // Manual IP (emulator testing)
    val manualIpEnabled: Boolean = AppPreferences.DEFAULT_MANUAL_IP_ENABLED,
    val manualIpAddress: String = AppPreferences.DEFAULT_MANUAL_IP_ADDRESS,
)

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    /** Volta as escolhas ao padrão e reinicia o app ([com.leaplink.app.data.SettingsReset]). */
    fun resetSettings() {
        viewModelScope.launch(Dispatchers.IO) {
            com.leaplink.app.data.SettingsReset.resetAndRestart(getApplication())
        }
    }

    fun clearSavedPhones() {
        viewModelScope.launch(Dispatchers.IO) {
            com.leaplink.app.data.WirelessPhonesStore.get(getApplication()).clear()
            val preferences = AppPreferences.getInstance(getApplication())
            preferences.setKnownUsbPhonesJson("[]")
            preferences.setKnownPhonesJson("[]")
            preferences.setDefaultPhoneId("")
            com.leaplink.app.session.AutoConnect.clearHistory(getApplication())
            com.leaplink.app.transport.usb.carplay.wireless.CarPlayWirelessPreferences(getApplication()).clearPreferredPhone()
            com.leaplink.app.diagnostics.DiagnosticLog.i("connection", "Wireless saved phones cleared; Android bonds retained")
        }
    }

    private val preferences = AppPreferences.getInstance(application)
    private val wppConfigServer = WppConfigBtServer(application, viewModelScope)
    @Volatile private var pendingUserChoice: Job? = null

    val uiState: StateFlow<SettingsUiState> = combine(
        preferences.videoAutoNegotiate,
        preferences.videoCodec,
        preferences.videoFps,
        preferences.displayMode,
        preferences.micSource,
        preferences.videoScalingMode,
        preferences.aaResolution,
        preferences.aaDpi,
        preferences.aaAutoDpi,
        preferences.aaWidthMargin,
        preferences.aaHeightMargin,
        preferences.aaAutoMargins,
        preferences.aaPixelAspect,
        preferences.aaTargetLayoutWidthDp,
        preferences.aaViewingDistanceMm,
        preferences.aaDecoderAdditionalDepth,
        preferences.driveSide,
        preferences.clusterNavigation,
        preferences.overlayStatsButton,
        preferences.fileLoggingEnabled,
        preferences.fileLoggingAutoStartUsb,
        preferences.logcatCaptureEnabled,
        preferences.syncAaTheme,
        preferences.hideAaClock,
        preferences.hidePhoneSignal,
        preferences.hideBatteryLevel,
        preferences.sendImuSensors,
        preferences.distanceUnits,
        preferences.safeAreaTop,
        preferences.safeAreaBottom,
        preferences.safeAreaLeft,
        preferences.safeAreaRight,
        preferences.keyRemap,
        preferences.volumeOffsetMedia,
        preferences.volumeOffsetNavigation,
        preferences.volumeOffsetAssistant,
        preferences.defaultPhoneName,
        preferences.manualIpEnabled,
        preferences.manualIpAddress,
        preferences.btMacOverride,
        preferences.logUploadEnabled,
        preferences.logUploadUrl,
        preferences.logUploadToken,
        preferences.logUploadDeviceLabel,
        preferences.logPersistEnabled,
        preferences.alwaysInPark,
        preferences.simulateIgnitionButton,
        preferences.overlayPhoneSwitchButton,
        preferences.overlayReconnectButton,
        preferences.evContributionConsent,
        // No fim da lista de proposito: um flow inserido no meio desloca todos
        // os values[n] abaixo dele, e sao mais de quarenta lidos por indice.
        preferences.uiDensityDpi,
    ) { values: Array<Any> ->
        SettingsUiState(
            videoAutoNegotiate = values[0] as Boolean,
            uiDensityDpi = values[values.size - 1] as Int,
            videoCodec = values[1] as String,
            videoFps = values[2] as Int,
            displayMode = values[3] as String,
            micSource = values[4] as String,
            videoScalingMode = values[5] as String,
            aaResolution = values[6] as String,
            aaDpi = values[7] as Int,
            aaAutoDpi = values[8] as Boolean,
            aaWidthMargin = values[9] as Int,
            aaHeightMargin = values[10] as Int,
            aaAutoMargins = values[11] as Boolean,
            aaPixelAspect = values[12] as Int,
            aaTargetLayoutWidthDp = values[13] as Int,
            aaViewingDistanceMm = values[14] as Int,
            aaDecoderAdditionalDepth = values[15] as Int,
            driveSide = values[16] as String,
            clusterNavigation = values[17] as Boolean,
            overlayStatsButton = values[18] as Boolean,
            fileLoggingEnabled = values[19] as Boolean,
            fileLoggingAutoStartUsb = values[20] as Boolean,
            logcatCaptureEnabled = values[21] as Boolean,
            syncAaTheme = values[22] as Boolean,
            hideAaClock = values[23] as Boolean,
            hidePhoneSignal = values[24] as Boolean,
            hideBatteryLevel = values[25] as Boolean,
            sendImuSensors = values[26] as Boolean,
            distanceUnits = values[27] as String,
            safeAreaTop = values[28] as Int,
            safeAreaBottom = values[29] as Int,
            safeAreaLeft = values[30] as Int,
            safeAreaRight = values[31] as Int,
            keyRemap = values[32] as String,
            volumeOffsetMedia = values[33] as Int,
            volumeOffsetNavigation = values[34] as Int,
            volumeOffsetAssistant = values[35] as Int,
            defaultPhoneName = values[36] as String,
            manualIpEnabled = values[37] as Boolean,
            manualIpAddress = values[38] as String,
            btMacOverride = values[39] as String,
            logUploadEnabled = values[40] as Boolean,
            logUploadUrl = values[41] as String,
            logUploadToken = values[42] as String,
            logUploadDeviceLabel = values[43] as String,
            logPersistEnabled = values[44] as Boolean,
            alwaysInPark = values[45] as Boolean,
            simulateIgnitionButton = values[46] as Boolean,
            overlayPhoneSwitchButton = values[47] as Boolean,
            overlayReconnectButton = values[48] as Boolean,
            evContributionConsent = values[49] as Boolean,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        SettingsUiState()
    )

    val leapOsWheelBinder = preferences.leapOsWheelBinder.stateIn(viewModelScope,
        SharingStarted.WhileSubscribed(5000), false)
    fun updateLeapOsWheelBinder(enabled: Boolean) {
        viewModelScope.launch { preferences.setLeapOsWheelBinder(enabled) }
    }

    val galVersion: StateFlow<String> = preferences.galVersion.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppPreferences.DEFAULT_GAL_VERSION,
    )

    val wppConfigBtStatus: StateFlow<String> = wppConfigServer.status
    val wppConfigBtAppliedConfig = wppConfigServer.appliedConfig

    private val _hotspotSsidOverride = MutableStateFlow(AppPreferences.DEFAULT_HOTSPOT_SSID)
    private val _hotspotPasswordOverride = MutableStateFlow(AppPreferences.DEFAULT_HOTSPOT_PASSWORD)
    private val _wppBssidOverride = MutableStateFlow("")
    private val _wppApInterfaceOverride = MutableStateFlow(AppPreferences.DEFAULT_WPP_AP_INTERFACE)
    private val _wppChannelMhzOverride = MutableStateFlow("")
    private val _directTransportOverride = MutableStateFlow(AppPreferences.DEFAULT_DIRECT_TRANSPORT)

    private val seedIdrThresholds = preferences.seedIdrThresholds.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        com.leaplink.app.video.SeedIdrThresholds(),
    )

    init {
        viewModelScope.launch {
            preferences.hotspotSsid.collect { _hotspotSsidOverride.value = it }
        }
        viewModelScope.launch {
            preferences.hotspotPassword.collect { _hotspotPasswordOverride.value = it }
        }
        viewModelScope.launch {
            preferences.wppBssid.collect { _wppBssidOverride.value = it }
        }
        viewModelScope.launch {
            preferences.wppApInterface.collect { _wppApInterfaceOverride.value = it }
        }
        viewModelScope.launch {
            preferences.wppChannelMhz.collect {
                _wppChannelMhzOverride.value = if (it > 0) it.toString() else ""
            }
        }
        viewModelScope.launch {
            preferences.directTransport.collect { _directTransportOverride.value = it }
        }
    }

    val settingsState: StateFlow<SettingsUiState> = combine(
        uiState,
        _hotspotSsidOverride,
        _hotspotPasswordOverride,
        _directTransportOverride,
        _wppBssidOverride,
        _wppApInterfaceOverride,
        _wppChannelMhzOverride,
        galVersion,
        seedIdrThresholds,
        // Entra aqui, e não em [uiState], porque aquele combine já está no
        // limite de argumentos — ver o comentário logo abaixo.
        preferences.usbAutoConnect,
    ) { arr ->
        val state = arr[0] as SettingsUiState
        state.copy(
            hotspotSsid = arr[1] as String, hotspotPassword = arr[2] as String,
            directTransport = arr[3] as String, wppBssid = arr[4] as String,
            wppApInterface = arr[5] as String,
            wppChannelMhz = arr[6] as String,
            galVersion = arr[7] as String,
            videoSeedThresholdH264 = (arr[8] as com.leaplink.app.video.SeedIdrThresholds).h264Bytes,
            videoSeedThresholdH265 = (arr[8] as com.leaplink.app.video.SeedIdrThresholds).h265Bytes,
            videoSeedThresholdVp9 = (arr[8] as com.leaplink.app.video.SeedIdrThresholds).vp9Bytes,
            usbAutoConnect = arr[9] as Boolean,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        SettingsUiState()
    )

    // ── Multi-phone (Car Hotspot mode) ─────────────────────────────────
    // Exposed as separate flows rather than baked into [SettingsUiState] —
    // [combine] is already at its max-arg limit and the multi-phone settings
    // change independently of the rest.

    private val knownPhonesStore = com.leaplink.app.data.KnownPhonesStore(preferences)

    val connectionMode: StateFlow<String> = preferences.connectionMode.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppPreferences.DEFAULT_CONNECTION_MODE,
    )

    val defaultPhoneId: StateFlow<String> = preferences.defaultPhoneId.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppPreferences.DEFAULT_DEFAULT_PHONE_ID,
    )

    val knownPhones: StateFlow<List<com.leaplink.app.data.KnownPhone>> =
        knownPhonesStore.phones.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            emptyList(),
        )

    val alwaysAskPhone: StateFlow<Boolean> = preferences.alwaysAskPhone.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppPreferences.DEFAULT_ALWAYS_ASK_PHONE,
    )

    fun updateConnectionMode(mode: String) {
        viewModelScope.launch { preferences.setConnectionMode(mode) }
    }

    fun setDefaultPhoneId(id: String) {
        viewModelScope.launch { preferences.setDefaultPhoneId(id) }
    }

    fun forgetKnownPhone(id: String) {
        viewModelScope.launch { knownPhonesStore.remove(id) }
    }

    fun setAlwaysAskPhone(enabled: Boolean) {
        viewModelScope.launch { preferences.setAlwaysAskPhone(enabled) }
    }

    val carHotspotAutoInterface: StateFlow<Boolean> =
        preferences.carHotspotAutoInterface.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            AppPreferences.DEFAULT_CAR_HOTSPOT_AUTO_INTERFACE,
        )

    val carHotspotInterfaceName: StateFlow<String> =
        preferences.carHotspotInterfaceName.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            AppPreferences.DEFAULT_CAR_HOTSPOT_INTERFACE_NAME,
        )

    fun setCarHotspotAutoInterface(enabled: Boolean) {
        viewModelScope.launch { preferences.setCarHotspotAutoInterface(enabled) }
    }

    fun setCarHotspotInterfaceName(name: String) {
        viewModelScope.launch { preferences.setCarHotspotInterfaceName(name) }
    }

    /**
     * Snapshot of currently-up, non-virtual interfaces from
     * [com.leaplink.app.transport.PhoneDiscovery]. Used by the dropdown
     * when the user disables auto-detection.
     */
    fun listCarHotspotInterfaces(): List<Pair<String, String>> {
        return com.leaplink.app.transport.PhoneDiscovery
            .getInstance(getApplication())
            .listRealInterfaces()
    }

    fun updateWppChannelMhz(mhz: String) {
        _wppChannelMhzOverride.value = mhz
        viewModelScope.launch { preferences.setWppChannelMhz(mhz.trim().toIntOrNull() ?: 0) }
    }

    fun updateWppApInterface(name: String) {
        _wppApInterfaceOverride.value = name
        viewModelScope.launch { preferences.setWppApInterface(name) }
    }

    fun updateWppBssid(bssid: String) {
        _wppBssidOverride.value = bssid
        viewModelScope.launch { preferences.setWppBssid(bssid) }
    }

    fun startWppConfigListener() {
        wppConfigServer.start()
    }

    fun stopWppConfigListener() {
        wppConfigServer.stop()
    }

    fun updateDirectTransport(transport: String) {
        viewModelScope.launch { preferences.setDirectTransport(transport) }
    }

    fun updateHotspotSsid(ssid: String) {
        viewModelScope.launch { preferences.setHotspotSsid(ssid) }
    }

    fun updateHotspotPassword(password: String) {
        viewModelScope.launch { preferences.setHotspotPassword(password) }
    }
    fun updateVideoCodec(codec: String) {
        viewModelScope.launch { preferences.setVideoCodec(codec) }
    }

    fun updateVideoSeedThresholdH264(bytes: Int) {
        viewModelScope.launch { preferences.setVideoSeedThresholdH264(bytes) }
    }

    fun updateVideoSeedThresholdH265(bytes: Int) {
        viewModelScope.launch { preferences.setVideoSeedThresholdH265(bytes) }
    }

    fun updateVideoSeedThresholdVp9(bytes: Int) {
        viewModelScope.launch { preferences.setVideoSeedThresholdVp9(bytes) }
    }

    fun updateVideoAutoNegotiate(enabled: Boolean) {
        viewModelScope.launch { preferences.setVideoAutoNegotiate(enabled) }
    }

    fun updateVideoFps(fps: Int) {
        viewModelScope.launch { preferences.setVideoFps(fps) }
    }

    fun updateGalVersion(version: String) {
        viewModelScope.launch { preferences.setGalVersion(version) }
    }

    fun updateDisplayMode(mode: String) {
        val previousWrite = pendingUserChoice
        pendingUserChoice = viewModelScope.launch {
            previousWrite?.join()
            preferences.setDisplayMode(mode)
        }
    }

    fun updateMicSource(source: String) {
        val previousWrite = pendingUserChoice
        pendingUserChoice = viewModelScope.launch {
            previousWrite?.join()
            preferences.setMicSource(source)
        }
    }

    fun updateBtMacOverride(mac: String) {
        viewModelScope.launch { preferences.setBtMacOverride(mac) }
    }

    fun updateVideoScalingMode(mode: String) {
        viewModelScope.launch { preferences.setVideoScalingMode(mode) }
    }

    fun updateAaResolution(resolution: String) {
        viewModelScope.launch { preferences.setAaResolution(resolution) }
    }

    fun updateAaDpi(dpi: Int) {
        viewModelScope.launch { preferences.setAaDpi(dpi) }
    }

    fun updateAaAutoDpi(value: Boolean) {
        viewModelScope.launch { preferences.setAaAutoDpi(value) }
    }

    /**
     * Tamanho da interface na escala de cinco passos do perfil C10.
     *
     * Desliga o auto-DPI junto: sem isso a escolha do usuário seria medida por
     * cima na próxima sessão e nada mudaria na tela.
     */
    /** Estado do envio manual, para o botao dentro das configuracoes. */
    enum class TelemetryUpload { IDLE, SENDING, SENT, FAILED }

    private val _telemetryUpload = MutableStateFlow(TelemetryUpload.IDLE)
    val telemetryUpload: StateFlow<TelemetryUpload> = _telemetryUpload

    /**
     * Por que o envio falhou, em uma frase que o testador consegue repetir.
     *
     * Sem isto a tela dizia so "nao foi possivel enviar" para causas que pedem
     * acoes opostas — APK sem token, nada novo para enviar, servidor recusando,
     * rede fora. No teste de 07/10/2026 essa frase unica apareceu tres
     * vezes seguidas sem dar para saber qual das quatro causas era.
     */
    private val _telemetryUploadDetail = MutableStateFlow("")
    val telemetryUploadDetail: StateFlow<String> = _telemetryUploadDetail

    /**
     * Traduz o motivo tecnico do [com.leaplink.app.diagnostics.UploadResult].
     *
     * O codigo HTTP do servidor entra literal: e o unico numero que distingue
     * token recusado (401) de pacote grande demais (413) do outro lado.
     */
    private fun telemetryFailureText(reason: String): String = when {
        reason.startsWith("upload not configured") ||
            reason.startsWith("telemetria nao configurada") ->
            "Este APK saiu sem endereco e token de envio — precisa de um build novo."
        reason.startsWith("HTTPS upload URL required") ->
            "O endereco de envio precisa comecar com https."
        reason.startsWith("no eligible log files") ->
            "Nao ha registro novo para enviar: o anterior ja foi enviado e apagado da central."
        reason.startsWith("log snapshot failed") ->
            "Falha ao empacotar os registros. Eles continuam na central; tente de novo."
        reason.startsWith("server HTTP") ->
            "O servidor recusou (${reason.removePrefix("server HTTP").substringBefore(';').trim()}). " +
                "Os registros continuam na central."
        reason.startsWith("network upload failed") ->
            "Nao foi possivel falar com o servidor. Confira a internet da central."
        else -> reason
    }

    /**
     * Envia agora o que foi gravado ate aqui.
     *
     * Mora no mesmo lugar do interruptor que liga a telemetria: era um botao
     * flutuante sobre a projecao, onde ocupava espaco permanente para uma
     * acao que o usuario faz uma vez a cada teste.
     */
    fun sendTelemetryNow() {
        if (_telemetryUpload.value == TelemetryUpload.SENDING) return
        _telemetryUpload.value = TelemetryUpload.SENDING
        _telemetryUploadDetail.value = ""
        viewModelScope.launch {
            val url = preferences.logUploadUrl.first()
            val token = preferences.logUploadToken.first()
            val label = preferences.logUploadDeviceLabel.first()
            val result = if (!preferences.logUploadEnabled.first() ||
                url.isBlank() || token.isBlank()
            ) {
                com.leaplink.app.diagnostics.UploadResult.Failure("telemetria nao configurada")
            } else {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    com.leaplink.app.diagnostics.LogUploader(getApplication())
                        .upload(url, token, label)
                }
            }
            _telemetryUpload.value =
                if (result is com.leaplink.app.diagnostics.UploadResult.Success) {
                    _telemetryUploadDetail.value = ""
                    TelemetryUpload.SENT
                } else {
                    _telemetryUploadDetail.value = telemetryFailureText(
                        (result as com.leaplink.app.diagnostics.UploadResult.Failure).reason
                    )
                    TelemetryUpload.FAILED
                }
            // O sucesso some sozinho: e um aviso, nao um estado. A falha fica,
            // porque o motivo dela e o que o testador precisa ler e repetir
            // para nos — some no proximo toque em "Enviar agora".
            kotlinx.coroutines.delay(4000)
            if (_telemetryUpload.value == TelemetryUpload.SENT) {
                _telemetryUpload.value = TelemetryUpload.IDLE
            }
        }
    }

    /**
     * Liga ou desliga o envio de diagnostico num gesto so.
     *
     * Sao quatro preferencias separadas (gravar em arquivo, comecar a gravar ao
     * plugar um pendrive, gravar sempre na memoria interna, e poder enviar) que so
     * fazem sentido juntas: sem a gravacao nao
     * ha o que enviar, e sem o envio a gravacao nao chega a lugar nenhum. O
     * testador nao tem por que saber disso.
     */
    fun updateTelemetry(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setFileLoggingEnabled(enabled)
            preferences.setFileLoggingAutoStartUsb(enabled)
            preferences.setLogUploadEnabled(enabled)
            // Gravar também sem pendrive (memória interna): sem isto, "Enviar
            // diagnóstico" só gravava com um pendrive montado e não havia o que enviar.
            preferences.setLogPersistEnabled(enabled)
        }
    }

    fun updateUsbAutoConnect(enabled: Boolean) {
        viewModelScope.launch { preferences.setUsbAutoConnect(enabled) }
    }

    /**
     * Tamanho das telas do proprio LeapLink.
     *
     * Separado de [updateUiScale], que descreve a tela ao celular: um nunca
     * mexeu no outro, e foi por isso que a projecao ficou boa enquanto estas
     * telas seguiram pequenas no teste de campo de 07/10/2026.
     */
    fun updateAppUiDensity(level: com.leaplink.app.ui.theme.AppUiScale) {
        viewModelScope.launch { preferences.setUiDensityDpi(level.dpi) }
    }

    /** Cor principal salva; null é o verde original. */
    val themeAccent: StateFlow<com.leaplink.app.ui.theme.ThemeAccent?> =
        preferences.themeAccent.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Pinta o app com [accent] sem gravar, enquanto o dedo arrasta a barra. */
    fun previewThemeAccent(accent: com.leaplink.app.ui.theme.ThemeAccent) {
        com.leaplink.app.ui.theme.ThemeAccentPreview.accent.value = accent
    }

    /** Grava a cor e encerra a prévia; null volta ao verde original. */
    fun updateThemeAccent(accent: com.leaplink.app.ui.theme.ThemeAccent?) {
        viewModelScope.launch {
            preferences.setThemeAccent(accent)
            com.leaplink.app.ui.theme.ThemeAccentPreview.accent.value = null
        }
    }

    /** Slider do tamanho da interface do Android Auto: DPI fixo, sem o automático. */
    fun updateAaDpiChoice(dpi: Int) {
        viewModelScope.launch {
            preferences.setAaAutoDpi(false)
            preferences.setAaDpi(dpi)
        }
    }

    fun updateUiScale(level: com.leaplink.app.video.UiScaleLevel) {
        viewModelScope.launch {
            preferences.setAaAutoDpi(false)
            preferences.setAaDpi(level.dpi)
        }
    }

    fun updateAaWidthMargin(margin: Int) {
        viewModelScope.launch { preferences.setAaWidthMargin(margin) }
    }

    fun updateAaHeightMargin(margin: Int) {
        viewModelScope.launch { preferences.setAaHeightMargin(margin) }
    }

    fun updateAaAutoMargins(value: Boolean) {
        viewModelScope.launch { preferences.setAaAutoMargins(value) }
    }

    fun updateAaPixelAspect(value: Int) {
        viewModelScope.launch { preferences.setAaPixelAspect(value) }
    }

    fun updateAaTargetLayoutWidthDp(value: Int) {
        viewModelScope.launch { preferences.setAaTargetLayoutWidthDp(value) }
    }

    fun updateAaViewingDistanceMm(value: Int) {
        viewModelScope.launch { preferences.setAaViewingDistanceMm(value) }
    }

    fun updateAaDecoderAdditionalDepth(value: Int) {
        viewModelScope.launch { preferences.setAaDecoderAdditionalDepth(value) }
    }

    fun updateDriveSide(side: String) {
        viewModelScope.launch { preferences.setDriveSide(side) }
    }

    fun updateAlwaysInPark(enabled: Boolean) {
        viewModelScope.launch { preferences.setAlwaysInPark(enabled) }
    }

    fun updateClusterNavigation(enabled: Boolean) {
        viewModelScope.launch { preferences.setClusterNavigation(enabled) }
    }

    fun updateOverlayStatsButton(visible: Boolean) {
        viewModelScope.launch { preferences.setOverlayStatsButton(visible) }
    }

    fun updateOverlayPhoneSwitchButton(visible: Boolean) {
        viewModelScope.launch { preferences.setOverlayPhoneSwitchButton(visible) }
    }

    fun updateOverlayReconnectButton(visible: Boolean) {
        viewModelScope.launch { preferences.setOverlayReconnectButton(visible) }
    }

    fun updateFileLoggingEnabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setFileLoggingEnabled(enabled) }
    }

    fun updateFileLoggingAutoStartUsb(enabled: Boolean) {
        viewModelScope.launch { preferences.setFileLoggingAutoStartUsb(enabled) }
    }

    fun updateLogcatCaptureEnabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setLogcatCaptureEnabled(enabled) }
    }

    fun updateLogPersistEnabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setLogPersistEnabled(enabled) }
    }

    fun updateLogUploadEnabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setLogUploadEnabled(enabled) }
    }

    fun updateSimulateIgnitionButton(enabled: Boolean) {
        viewModelScope.launch { preferences.setSimulateIgnitionButton(enabled) }
    }

    fun updateLogUploadUrl(url: String) {
        viewModelScope.launch { preferences.setLogUploadUrl(url) }
    }

    fun updateLogUploadToken(token: String) {
        viewModelScope.launch { preferences.setLogUploadToken(token) }
    }

    fun updateLogUploadDeviceLabel(label: String) {
        viewModelScope.launch { preferences.setLogUploadDeviceLabel(label) }
    }

    fun updateSyncAaTheme(enabled: Boolean) {
        viewModelScope.launch { preferences.setSyncAaTheme(enabled) }
    }

    fun updateHideAaClock(enabled: Boolean) {
        viewModelScope.launch { preferences.setHideAaClock(enabled) }
    }

    fun updateHidePhoneSignal(enabled: Boolean) {
        viewModelScope.launch { preferences.setHidePhoneSignal(enabled) }
    }

    fun updateHideBatteryLevel(enabled: Boolean) {
        viewModelScope.launch { preferences.setHideBatteryLevel(enabled) }
    }

    fun updateSendImuSensors(enabled: Boolean) {
        viewModelScope.launch { preferences.setSendImuSensors(enabled) }
    }

    fun updateDistanceUnits(units: String) {
        viewModelScope.launch {
            preferences.setDistanceUnits(units)
            com.leaplink.app.cluster.ClusterNavigationState.distanceUnits = units
        }
    }

    fun updateSafeAreaInsets(top: Int, bottom: Int, left: Int, right: Int) {
        viewModelScope.launch {
            preferences.setSafeAreaTop(top)
            preferences.setSafeAreaBottom(bottom)
            preferences.setSafeAreaLeft(left)
            preferences.setSafeAreaRight(right)
        }
    }

    fun updateKeyRemap(json: String) {
        viewModelScope.launch {
            preferences.setKeyRemap(json)
            val count = if (json.isBlank()) {
                0
            } else {
                runCatching { org.json.JSONObject(json).length() }.getOrDefault(0)
            }
            com.leaplink.app.diagnostics.OalLog.i(
                "input",
                "Key remap persisted: count=$count mappings=$json",
            )
        }
    }

    fun updateVolumeOffsetMedia(offset: Int) {
        viewModelScope.launch { preferences.setVolumeOffsetMedia(offset) }
    }

    fun updateVolumeOffsetNavigation(offset: Int) {
        viewModelScope.launch { preferences.setVolumeOffsetNavigation(offset) }
    }

    fun updateVolumeOffsetAssistant(offset: Int) {
        viewModelScope.launch { preferences.setVolumeOffsetAssistant(offset) }
    }

    fun updateManualIpEnabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setManualIpEnabled(enabled) }
    }

    fun updateManualIpAddress(address: String) {
        viewModelScope.launch { preferences.setManualIpAddress(address) }
    }

    override fun onCleared() {
        wppConfigServer.stop()
        super.onCleared()
    }

    /** Reconnect the AA session with current settings. Called from Settings "Save & Reconnect". */
    fun saveAndReconnect() {
        val pendingWrite = pendingUserChoice
        viewModelScope.launch(Dispatchers.IO) {
            pendingWrite?.join()
            val sm = com.leaplink.app.session.SessionManager.instanceOrNull() ?: return@launch
            if (sm.carPlay?.isRunning == true) {
                sm.carPlay?.restart()
                return@launch
            }
            val autoVideo = com.leaplink.app.video.VideoAutoConfigurator.detect(getApplication())
            val codec = autoVideo.codec
            val seedIdrThresholds = preferences.seedIdrThresholds.first()
            val micSrc = preferences.micSource.first()
            val scalingMode = preferences.videoScalingMode.first()
            val hotspotSsid = preferences.hotspotSsid.first()
            val hotspotPassword = preferences.hotspotPassword.first()
            val directTransport = preferences.directTransport.first()
            val wppInterfaceName = if (com.leaplink.app.FeatureFlags.WAA_DIRECT &&
                directTransport == AppPreferences.DIRECT_TRANSPORT_WPP) preferences.wppApInterface.first()
                else _wppApInterfaceOverride.value
            if (!com.leaplink.app.FeatureFlags.WAA_DIRECT) preferences.setWppApInterface(wppInterfaceName)
            // Resolução escolhida pelo usuário: o teto da negociação.
            val videoAutoNeg = com.leaplink.app.video.AndroidAutoResolution.autoNegotiate(preferences.videoAutoNegotiate.first())
            val aaRes = com.leaplink.app.video.AndroidAutoResolution.resolutionFor(autoVideo.resolution)
            val aaDpi = preferences.aaDpi.first()
            val aaAutoDpi = preferences.aaAutoDpi.first()
            val aaWM = preferences.aaWidthMargin.first()
            val aaHM = preferences.aaHeightMargin.first()
            val aaPA = preferences.aaPixelAspect.first()
            val aaTargetLayoutDp = preferences.aaTargetLayoutWidthDp.first()
            val aaViewDistMm = preferences.aaViewingDistanceMm.first()
            val aaDecAddDepth = preferences.aaDecoderAdditionalDepth.first()
            val aaAutoM = preferences.aaAutoMargins.first()
            val videoFps = autoVideo.fps
            val galVersion = preferences.galVersion.first()
            val driveSide = preferences.driveSide.first()
            val hideClock = preferences.hideAaClock.first()
            val hideSignal = preferences.hidePhoneSignal.first()
            val hideBattery = preferences.hideBatteryLevel.first()
            val volMedia = preferences.volumeOffsetMedia.first()
            val volNav = preferences.volumeOffsetNavigation.first()
            val volAssistant = preferences.volumeOffsetAssistant.first()
            val manualIpEnabled = preferences.manualIpEnabled.first()
            val manualIp = if (manualIpEnabled) preferences.manualIpAddress.first().takeIf { it.isNotBlank() } else null
            val saTop = preferences.safeAreaTop.first()
            val saBottom = preferences.safeAreaBottom.first()
            val saLeft = preferences.safeAreaLeft.first()
            val saRight = preferences.safeAreaRight.first()
            sm.awaitRenderRectFor(preferences.displayMode.first()) // By fmuniz
            sm.reconnect(
                codecPreference = codec,
                micSourcePreference = micSrc,
                scalingMode = scalingMode,
                directTransport = directTransport,
                wppInterfaceName = wppInterfaceName,
                hotspotSsid = hotspotSsid,
                hotspotPassword = hotspotPassword,
                videoAutoNegotiate = videoAutoNeg,
                aaResolution = aaRes,
                aaDpi = aaDpi,
                aaAutoDpi = aaAutoDpi,
                aaWidthMargin = aaWM,
                aaHeightMargin = aaHM,
                aaPixelAspect = aaPA,
                aaTargetLayoutWidthDp = aaTargetLayoutDp,
                aaViewingDistanceMm = aaViewDistMm,
                aaDecoderAdditionalDepth = aaDecAddDepth,
                aaAutoMargins = aaAutoM,
                videoFps = videoFps,
                driveSide = driveSide,
                hideClock = hideClock,
                hideSignal = hideSignal,
                hideBattery = hideBattery,
                volumeOffsetMedia = volMedia,
                volumeOffsetNavigation = volNav,
                volumeOffsetAssistant = volAssistant,
                manualIpAddress = manualIp,
                safeAreaTop = saTop,
                safeAreaBottom = saBottom,
                safeAreaLeft = saLeft,
                safeAreaRight = saRight,
                galVersion = galVersion,
                seedIdrThresholds = seedIdrThresholds,
            )
        }
    }
}
