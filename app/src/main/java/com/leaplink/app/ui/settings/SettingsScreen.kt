package com.leaplink.app.ui.settings

import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.leaplink.app.FeatureFlags
import com.leaplink.app.session.SessionState
import com.leaplink.app.ui.components.GlassSurface
import com.leaplink.app.ui.components.NatureBackdrop
import com.leaplink.app.data.AppPreferences

/** C10 por cabo: somente escolhas que dependem da preferência do usuário. */
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel = viewModel(),
    sessionState: SessionState = SessionState.IDLE,
    onSaveAndConnect: () -> Unit = {},
    onBack: () -> Unit = {},
    onNavigateToDiagnostics: () -> Unit = {},
    onNavigateToSafeAreaEditor: () -> Unit = {},
    /** A projeção de agora, para o cartão do topo. */
    activeProjection: com.leaplink.app.ui.projection.ActiveProjectionInfo? = null,
    /** Celular no cabo esperando outra projeção; o cartão oferece a troca. */
    cableWaitingPhone: com.leaplink.app.ui.projection.CableWaitingPhone? = null,
    onSwitchToCablePhone: (com.leaplink.app.ui.projection.CableWaitingPhone) -> Unit = {},
) {
    val settings by viewModel.settingsState.collectAsStateWithLifecycle()
    // Nome do aparelho que está no cabo agora, independente do estado da sessão:
    // o identificado pelo transporte quando já há um, senão o primeiro candidato
    // com cara de celular que a enumeração USB achou.
    val usbCandidates by com.leaplink.app.transport.usb.UsbConnectionManager
        .availableDevices.collectAsStateWithLifecycle()
    val identifiedPhone by com.leaplink.app.transport.usb.UsbConnectionManager
        .connectedPhone.collectAsStateWithLifecycle()
    val cablePhone: String? = identifiedPhone?.displayName
        ?: usbCandidates.firstOrNull { it.respondsAoa }?.friendlyName
    var selectedTab by rememberSaveable { mutableStateOf(AppSettingsTab.GENERAL) }
    var choicesChanged by remember { mutableStateOf(false) }
    val closeSettings: () -> Unit = {
        if (choicesChanged) onSaveAndConnect()
        else onBack()
    }
    BackHandler(onBack = closeSettings)

    Box(Modifier.fillMaxSize().testTag("settingsScreen")) {
        NatureBackdrop(animated = true)
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                Modifier.widthIn(max = 880.dp).fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                FilledTonalIconButton(onClick = closeSettings, modifier = Modifier.size(56.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Voltar")
                }
                Text("Configurações", style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground)
            }
            // Qual projeção está ativa e o botão de encerrá-la. Encerrada, nada
            // conecta sozinho até o usuário tocar num aparelho na tela inicial.
            val projecting by com.leaplink.app.session.ProjectionArbiter.holder
                .collectAsStateWithLifecycle()
            ActiveProjectionCard(
                holder = projecting,
                info = activeProjection,
                onEnd = {
                    // Com o AA projetando, o celular recebe o ByeBye antes.
                    com.leaplink.app.session.SessionManager.instanceOrNull()?.endProjectionByUser()
                        ?: com.leaplink.app.session.ProjectionArbiter.stopByUser()
                    onBack()
                },
                waiting = cableWaitingPhone,
                onSwitch = {
                    onSwitchToCablePhone(it)
                    onBack()
                },
                modifier = Modifier.widthIn(max = 880.dp).fillMaxWidth(),
            )
            GlassSurface(Modifier.widthIn(max = 880.dp).fillMaxWidth().weight(1f, fill = false)) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SettingsTabs(selected = selectedTab, onSelect = { selectedTab = it })
                    key(selectedTab) {
                        Column(
                            Modifier.fillMaxWidth().weight(1f, fill = false)
                                .verticalScroll(rememberScrollState()).testTag("settingsContent_${selectedTab.name}"),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            when (selectedTab) {
                                AppSettingsTab.GENERAL -> GeneralSettings(settings, viewModel,
                                    onChoiceChanged = { choicesChanged = true })
                                AppSettingsTab.CARPLAY -> CarPlaySettings()
                                AppSettingsTab.ANDROID_AUTO -> AndroidAutoSettings(
                                    settings = settings,
                                    viewModel = viewModel,
                                    sessionState = sessionState,
                                    cablePhone = cablePhone,
                                    onChoiceChanged = { choicesChanged = true },
                                    onSaveAndConnect = onSaveAndConnect,
                                )
                                // Os ajustes do dongle moram no pacote dele.
                                AppSettingsTab.CARLINKIT ->
                                    com.leaplink.app.carlinkit.ui.CarlinkitSettingsSection()
                                AppSettingsTab.PANEL -> PanelScreenSettings()
                                AppSettingsTab.ABOUT -> AboutContent(onOpenDiagnostics = onNavigateToDiagnostics)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Slider do tamanho da interface do Android Auto: os mesmos extremos dos cinco passos antigos. */
private const val AA_DPI_MIN = 120
private const val AA_DPI_MAX = 360
private const val AA_DPI_STEP = 20

/** Settings navigation is independent from the selected projection protocol. */
private enum class AppSettingsTab(val label: String) {
    GENERAL("Geral"),
    CARPLAY("CarPlay"),
    ANDROID_AUTO("Android Auto"),
    // Nome exibido; CARLINKIT permanece como identificador interno compatível.
    CARLINKIT("AutoKit"),
    // O painel do motorista: o que o LeapLink mostra no mini-mapa do painel.
    PANEL("Painel"),
    ABOUT("Sobre");

    val enabled: Boolean get() = when (this) {
        GENERAL, ABOUT, PANEL -> true
        CARPLAY -> FeatureFlags.PROTOCOL_CARPLAY
        ANDROID_AUTO -> FeatureFlags.PROTOCOL_ANDROID_AUTO
        CARLINKIT -> FeatureFlags.PROTOCOL_CARLINKIT
    }
}

@Composable
private fun SettingsTabs(selected: AppSettingsTab, onSelect: (AppSettingsTab) -> Unit) {
    androidx.compose.material3.ScrollableTabRow(
        selectedTabIndex = AppSettingsTab.entries.indexOf(selected),
        edgePadding = 0.dp,
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.fillMaxWidth().testTag("settingsTabs"),
    ) {
        AppSettingsTab.entries.forEach { tab ->
            androidx.compose.material3.Tab(
                selected = tab == selected,
                enabled = tab.enabled,
                onClick = { onSelect(tab) },
                text = { Text(tab.label, style = MaterialTheme.typography.titleMedium) },
                modifier = Modifier.heightIn(min = 64.dp).testTag("settingsTab_${tab.name}"),
            )
        }
    }
}

@Composable
private fun GeneralSettings(
    settings: SettingsUiState,
    viewModel: SettingsViewModel,
    onChoiceChanged: () -> Unit,
) {
    Text("Geral", style = MaterialTheme.typography.titleLarge)
    PreferenceSwitch(
        title = "Conexão automática por USB",
        description = "Projetar automaticamente quando um celular entrar no cabo. " +
            "Desligado, toque no aparelho detectado para iniciar a projeção.",
        checked = settings.usbAutoConnect,
        tag = "usbAutoConnectSwitch",
        // Não marca `choicesChanged`: vale na hora, sem
        // derrubar a sessão para reconectar.
        onChange = viewModel::updateUsbAutoConnect,
    )
    TextButton(onClick = viewModel::clearSavedPhones,
        modifier = Modifier.heightIn(min = 56.dp).testTag("clearSavedWirelessPhones")) {
        Text("Limpar lista de aparelhos salvos")
    }
    var confirmReset by remember { mutableStateOf(false) }
    var resetting by remember { mutableStateOf(false) }
    TextButton(onClick = { confirmReset = true }, enabled = !resetting,
        modifier = Modifier.heightIn(min = 56.dp).testTag("resetSettings")) {
        Text(if (resetting) "Limpando configurações…" else "Limpar configurações")
    }
    if (confirmReset) androidx.compose.material3.AlertDialog(
        onDismissRequest = { confirmReset = false },
        title = { Text("Limpar configurações?") },
        text = {
            Text("Todas as configurações do LeapLink, do Android Auto, do CarPlay e do painel voltam ao padrão, " +
                "e o LeapLink reinicia. Uma projeção em andamento é encerrada. Os aparelhos salvos, os " +
                "pareamentos Bluetooth e a rede do hotspot continuam.")
        },
        confirmButton = {
            TextButton(onClick = {
                confirmReset = false
                resetting = true
                viewModel.resetSettings()
            }, modifier = Modifier.testTag("resetSettingsConfirm")) { Text("Limpar e reiniciar") }
        },
        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancelar") } },
    )
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    PermissionsSettings()
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    // Um controle só para o enquadramento, igual para todos os
    // protocolos: as barras da central à mostra (padrão) ou o
    // painel inteiro. É o que decide como a projeção começa. O
    // quadro sai dos insets reais do Android
    // ([com.leaplink.app.video.ProjectionFrame]); não há faixa
    // para calibrar à mão.
    PreferenceSwitch(
        title = "Tela cheia",
        description = "Usar toda a tela para a projeção, escondendo as barras da central.",
        checked = settings.displayMode ==
            com.leaplink.app.video.ProjectionFrame.MODE_FULLSCREEN_IMMERSIVE,
        tag = "fullscreenSwitch",
        onChange = {
            onChoiceChanged()
            viewModel.updateDisplayMode(
                if (it) com.leaplink.app.video.ProjectionFrame.MODE_FULLSCREEN_IMMERSIVE
                else com.leaplink.app.video.ProjectionFrame.MODE_SYSTEM_UI_VISIBLE,
            )
        },
    )
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    // Cor e tamanho juntos: os dois mudam estas telas na hora.
    val accent by viewModel.themeAccent.collectAsStateWithLifecycle()
    ThemeColorPicker(
        saved = accent,
        onPreview = viewModel::previewThemeAccent,
        onSelect = viewModel::updateThemeAccent,
    )
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    // A projeção e as telas do LeapLink têm densidades
    // separadas: a da aba descreve a tela ao celular, esta
    // vale aqui dentro. Ajustar uma nunca mexeu na outra, e foi
    // por isso que a projeção ficou boa e estas telas seguiram
    // pequenas no teste de 07/10/2026.
    UiScalePicker(
        options = com.leaplink.app.ui.theme.AppUiScale.ordered,
        selected = com.leaplink.app.ui.theme.AppUiScale.fromDpi(settings.uiDensityDpi),
        step = { it.step }, label = { it.label }, summary = { it.summary },
        onSelect = { viewModel.updateAppUiDensity(it) },
        title = "Tamanho das telas do LeapLink",
        description = "Vale para estas telas de configuração, não para a projeção.",
        tagPrefix = "appUiScale",
    )
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    VolumeBoostSetting()
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    LeapOsWheelSettings(viewModel, settings.keyRemap)
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    PreferenceSwitch(
        title = "Enviar logs para o suporte",
        description = "Envia os logs do app para o servidor para investigar problemas de " +
            "funcionamento e conexão. Só quando você toca em enviar.",
        checked = settings.logUploadEnabled,
        tag = "telemetrySwitch",
        onChange = viewModel::updateTelemetry,
    )
    if (settings.logUploadEnabled) {
        TelemetrySendButton(viewModel)
    }
}

/** "Reforço de volume": ganho no áudio do LeapLink; ver [com.leaplink.app.audio.VolumeBoost]. */
@Composable
private fun VolumeBoostSetting() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val boost = com.leaplink.app.audio.VolumeBoost
    val selected by boost.db.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingTitle("Reforço de volume", "Deixa mais alto o som do Android Auto, do CarPlay e do AutoKit " +
            "(música, navegação e voz; ligações não), com limitador para não distorcer. Vale na hora. Não passa " +
            "do volume máximo da central, e não vale para o CarPlay com áudio pelo Bluetooth do carro.")
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().testTag("volumeBoost")) {
            boost.OPTIONS_DB.forEachIndexed { i, db ->
                SegmentedButton(
                    selected = selected == db,
                    onClick = { boost.set(context, db) },
                    shape = SegmentedButtonDefaults.itemShape(index = i, count = boost.OPTIONS_DB.size),
                    modifier = Modifier.testTag("volumeBoost_$db"),
                ) { Text(if (db == 0) "Desligado" else "+$db dB") }
            }
        }
    }
}

/** Tudo o que é específico do Android Auto: conexão, áudio, imagem e sem fio. */
@Composable
private fun AndroidAutoSettings(
    settings: SettingsUiState,
    viewModel: SettingsViewModel,
    sessionState: SessionState,
    cablePhone: String?,
    onChoiceChanged: () -> Unit,
    onSaveAndConnect: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingTitle("Android Auto por cabo e sem fio", "Conecte pelo USB ou escolha um Android em Conexões recentes " +
            "na tela inicial. O ajuste da imagem é automático.", style = MaterialTheme.typography.titleLarge)
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        PreferenceSwitch(
            title = "Microfone da central",
            description = "Desative para usar o microfone do celular.",
            checked = settings.micSource == "car",
            tag = "carMicrophoneSwitch",
            onChange = {
                onChoiceChanged()
                viewModel.updateMicSource(if (it) "car" else "phone")
            },
        )
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        // Como no CarPlay: Automática até 2560×1440; as outras são o teto.
        var aaResolution by remember { mutableStateOf(com.leaplink.app.video.AndroidAutoResolution.selected) }
        // Com a projeção no ar, o que a conexão estabeleceu (o sem fio fica em 1280×720).
        val aaNegotiated = negotiatedVideo(com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO)
        val aaNegotiatedResolution = aaNegotiated?.let { com.leaplink.app.video.AndroidAutoResolution.forWidth(it.width) }
        BoxChoicePicker(
            title = "Resolução do Android Auto",
            info = "O máximo que a central oferece; o celular escolhe dela para baixo. Automática vai até 2560×1440. " +
                "No sem fio pelo hotspot local o celular só aceita 1280×720. O tamanho dos ícones acompanha a resolução. " +
                "Vale na próxima conexão.",
            options = com.leaplink.app.video.AndroidAutoResolution.entries,
            selected = aaNegotiatedResolution ?: aaResolution,
            label = { it.label },
            onSelect = { option ->
                com.leaplink.app.video.AndroidAutoResolution.update(option)
                aaResolution = option
                onChoiceChanged()
            },
            tagPrefix = "androidAutoResolution",
            default = com.leaplink.app.video.AndroidAutoResolution.AUTO,
        )
        aaNegotiated?.let {
            NegotiatedNote(it, aaResolution.label.takeIf { aaNegotiatedResolution != aaResolution })
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        // Automático (0.4.0i): a densidade sai do painel real da central (SessionManager,
        // aaAutoDpi). Desligado, o slider fixa o valor.
        PreferenceSwitch(
            title = "Tamanho da interface automático",
            description = "O LeapLink calcula o tamanho dos ícones e do texto do Android Auto pela tela da central. " +
                "Desligado, escolha o tamanho no controle abaixo. Vale na próxima conexão.",
            checked = settings.aaAutoDpi,
            tag = "aaAutoDpiSwitch",
            onChange = {
                onChoiceChanged()
                viewModel.updateAaAutoDpi(it)
            },
        )
        if (!settings.aaAutoDpi) DpiSlider(
            title = "Tamanho da interface",
            info = "Vale para os ícones e o texto do Android Auto: mais DPI, ícones e letras maiores; menos DPI, " +
                "mais coisas na tela. O padrão é ${AppPreferences.DEFAULT_AA_DPI}. Recomendado por resolução: " +
                "1280×720, 160; 1920×1080, 200; 2560×1440, 240. O DPI vale para a resolução escolhida; se o celular usar outra " +
                "(o sem fio usa 1280×720), ele acompanha a resolução e o tamanho na tela fica o mesmo. " +
                "Vale na próxima conexão.",
            // O controle é sempre o DPI escolhido para a resolução configurada; a
            // conexão pode usar outro, proporcional à resolução que o celular escolheu.
            saved = settings.aaDpi,
            min = AA_DPI_MIN, max = AA_DPI_MAX, step = AA_DPI_STEP,
            default = AppPreferences.DEFAULT_AA_DPI,
            hint = aaNegotiated?.dpi?.let { "Na conexão atual: $it ppp em ${aaNegotiated.width}×${aaNegotiated.height}" + if (it != settings.aaDpi) " (proporcional à resolução)" else "" }
                ?: aaResolution.recommendedDpi?.let { "Recomendado para ${aaResolution.label}: $it ppp" },
            onCommit = {
                onChoiceChanged()
                viewModel.updateAaDpiChoice(it)
            },
            tag = "aaDpiSlider",
        )
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        // FPS próprio do Android Auto; o CarPlay e o AutoKit têm o deles.
        var aaFps by remember { mutableStateOf(com.leaplink.app.video.ProjectionFrameRate.androidAutoFps) }
        BoxChoicePicker(
            title = "Quadros por segundo do Android Auto",
            info = "O máximo que o celular pode mandar. Se a central não decodificar 60 FPS na resolução escolhida, " +
                "fica em 30. Vale na próxima conexão.",
            options = com.leaplink.app.video.ProjectionFrameRate.OPTIONS,
            selected = aaFps,
            label = { "$it FPS" },
            onSelect = { fps ->
                com.leaplink.app.video.ProjectionFrameRate.updateAndroidAuto(fps)
                aaFps = fps
                onChoiceChanged()
            },
            tagPrefix = "androidAutoFps",
            default = com.leaplink.app.video.ProjectionFrameRate.DEFAULT_ANDROID_AUTO_FPS,
        )
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        AudioBufferPicker(onChoiceChanged)
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        SettingTitle("Android Auto sem fio",
            "Na tela inicial, em Conexões recentes, toque em Conectar novo telefone via Bluetooth ou em um Android salvo. " +
                "O LeapLink confirma o telefone pelo Bluetooth e prepara a rede sem fio automaticamente. " +
                "Ative Bluetooth, Wi-Fi e Android Auto sem fio no telefone. Não é necessário aplicativo auxiliar.\n\n" +
                "Hotspot local do LeapLink: o LeapLink cria a própria rede Wi-Fi (2,4 GHz) e manda nome e senha " +
                "ao telefone pelo Bluetooth. Deixe o Wi-Fi da central desligado: ligado, ele busca redes a cada 10 s e a " +
                "projeção engasga. Experimental no Android Auto.")
        val context = androidx.compose.ui.platform.LocalContext.current
        val centralWifiOn = remember {
            runCatching { context.getSystemService(android.net.wifi.WifiManager::class.java)?.isWifiEnabled }.getOrNull() == true
        }
        if (centralWifiOn) Text("⚠ O Wi-Fi da central está ligado. Desligue-o nas configurações da central.",
            color = MaterialTheme.colorScheme.error)
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        // O que o cabo tem, não o que a sessão acha. A camada USB
        // enumera e nomeia o aparelho muito antes de a sessão subir;
        // dizer "Aguardando conexão USB" com o celular plugado foi o
        // que mais confundiu no teste de campo de 07/10/2026 — o
        // testador via o cabo na mão e o app dizendo que esperava.
        Text(
            when (sessionState) {
                SessionState.STREAMING -> "Projeção ativa"
                SessionState.CONNECTED ->
                    cablePhone?.let { "$it conectado" } ?: "Celular conectado"
                SessionState.CONNECTING ->
                    cablePhone?.let { "$it no cabo — conectando…" }
                        ?: "Aguardando conexão USB"
                SessionState.IDLE ->
                    cablePhone?.let { "$it no cabo — toque em Reconectar" }
                        ?: "Conecte pelo USB ou escolha um Android em Aparelhos"
                SessionState.ERROR ->
                    cablePhone?.let { "$it no cabo — confira e tente reconectar" }
                        ?: "Confira a conexão e tente novamente em Aparelhos ou pelo USB"
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        Button(onClick = onSaveAndConnect,
            modifier = Modifier.height(64.dp).testTag("saveAndConnectButton")) {
            Icon(Icons.Default.Refresh, contentDescription = null)
            Text("Reconectar", modifier = Modifier.padding(start = 12.dp))
        }
    }
}

/**
 * Envia agora o que a telemetria gravou.
 *
 * Fica logo abaixo do interruptor que a liga, e só enquanto ela está ligada:
 * é onde o usuário acabou de decidir participar, e é a única ação que resta
 * para ele. Antes era um botão flutuante sobre a projeção — espaço
 * permanente na tela para algo que se faz uma vez por teste.
 */
@Composable
internal fun TelemetrySendButton(viewModel: SettingsViewModel) {
    val state by viewModel.telemetryUpload.collectAsStateWithLifecycle()
    val detail by viewModel.telemetryUploadDetail.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Button(
            onClick = viewModel::sendTelemetryNow,
            enabled = state != SettingsViewModel.TelemetryUpload.SENDING,
            modifier = Modifier.height(56.dp).testTag("telemetrySendButton"),
        ) {
            Text(
                when (state) {
                    SettingsViewModel.TelemetryUpload.SENDING -> "Enviando…"
                    else -> "Enviar agora"
                },
            )
        }
        when (state) {
            SettingsViewModel.TelemetryUpload.SENT ->
                Text(
                    "Enviado.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
            SettingsViewModel.TelemetryUpload.FAILED ->
                // O motivo, nao "nao foi possivel": sem token, sem registro
                // novo, servidor recusando e rede fora pedem acoes diferentes,
                // e quem le a tela esta dentro do carro, longe do log.
                Text(
                    detail.ifBlank { "Não foi possível enviar. Tente de novo mais tarde." },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    // Uma frase inteira ao lado do botao: sem peso ela e
                    // espremida contra a borda e quebra letra a letra.
                    modifier = Modifier.weight(1f),
                )
            else -> Unit
        }
    }
}

/** Passo do alvo "Automático" no seletor de tamanho do Android Auto. */
private const val AUTO_SCALE_STEP = Int.MIN_VALUE

/**
 * Tamanho da interface do Android Auto, em cinco passos.
 *
 * Mostrado como cinco alvos grandes com um "A" no tamanho relativo de cada
 * passo, no modelo do ajuste de fonte do próprio Android: na central o
 * usuário acerta o passo sem precisar de pontaria, e o efeito da escolha é
 * visível antes de aplicar. Um slider contínuo erraria o alvo com o carro em
 * movimento e exporia uma precisão que a negociação não usa.
 */
@Composable
private fun <T> UiScalePicker(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    step: (T) -> Int,
    label: (T) -> String,
    summary: (T) -> String,
    title: String = "Tamanho da interface",
    description: String = "Vale para os ícones e o texto do Android Auto.",
    tagPrefix: String = "uiScale",
    glyph: (T) -> String = { "A" },
) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("${tagPrefix}Picker"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SettingTitle(title, description)
        Text(summary(selected), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { level ->
                val isSelected = level == selected
                Surface(
                    onClick = { onSelect(level) },
                    selected = isSelected,
                    shape = RoundedCornerShape(12.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                   else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .height(76.dp)
                        .semantics { contentDescription = label(level) }
                        .testTag(if (step(level) == AUTO_SCALE_STEP) "${tagPrefix}_auto" else "${tagPrefix}_${step(level)}"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        // 14sp..30sp: a diferenca entre passos vizinhos tem de
                        // ser perceptivel de relance.
                        Text(
                            glyph(level),
                            fontSize = if (step(level) == AUTO_SCALE_STEP) 18.sp else (14 + (step(level) + 2) * 4).sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Buffers de música do Android Auto, um por transporte (25/10/2026), como no CarPlay:
 * - por cabo, [com.leaplink.app.audio.AndroidAutoWiredAudioSettings]: acumulador de 1000 ms e alvo;
 * - sem fio, [com.leaplink.app.audio.AndroidAutoWirelessAudioSettings]: fila máxima fixa e alvo.
 * Os dois valem na próxima conexão.
 */
@Composable
private fun AudioBufferPicker(onChoiceChanged: () -> Unit) {
    val wired = com.leaplink.app.audio.AndroidAutoWiredAudioSettings
    var wiredSelected by remember { mutableStateOf(wired.targetMs) }
    BoxChoicePicker(
        title = "Buffer de música do Android Auto por cabo",
        info = wiredMusicBufferInfo(),
        options = com.leaplink.app.audio.WiredMusicBufferSettings.OPTIONS.map { it.first },
        selected = wiredSelected,
        label = { ms -> "${wired.label(ms)} · $ms ms" },
        onSelect = { ms ->
            wired.update(ms)
            wiredSelected = wired.targetMs
            onChoiceChanged()
        },
        tagPrefix = "audioBuffer",
        default = com.leaplink.app.audio.WiredMusicBufferSettings.DEFAULT_TARGET_MS,
    )
    val wireless = com.leaplink.app.audio.AndroidAutoWirelessAudioSettings
    var wirelessSelected by remember { mutableStateOf(wireless.targetMs) }
    BoxChoicePicker(
        title = "Buffer de música do Android Auto sem fio",
        info = "Fila máxima: %,d ms. Escolha o alvo de reprodução: quanto de música é guardado antes de tocar. "
            .format(java.util.Locale("pt", "BR"), com.leaplink.app.audio.AndroidAutoWirelessAudioSettings.MAX_PENDING_MS) +
            "Se a rede travar e a música secar, ela volta com %d ms e o atraso que sobrar é pulado. "
                .format(com.leaplink.app.audio.CarPlayWirelessAudioSettings.RESUME_MS) +
            "No começo de cada conexão sem fio, imagem e música só aparecem depois de %,d ms sem travada. "
                .format(java.util.Locale("pt", "BR"),
                    com.leaplink.app.transport.usb.carplay.airplay.StartupStabilityGate.STABLE_MS) +
            "Vale na próxima conexão.",
        options = wireless.OPTIONS.map { it.first },
        selected = wirelessSelected,
        label = { ms -> "${wireless.label(ms)} · $ms ms" },
        onSelect = { ms ->
            wireless.update(ms)
            wirelessSelected = wireless.targetMs
            onChoiceChanged()
        },
        tagPrefix = "androidAutoWirelessMusicTarget",
        default = com.leaplink.app.audio.AndroidAutoWirelessAudioSettings.DEFAULT_TARGET_MS,
    )
}

@Composable
private fun PreferenceSwitch(
    title: String,
    description: String,
    checked: Boolean,
    tag: String,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .testTag(tag).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        SettingTitle(title, description, Modifier.weight(1f))
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}

/**
 * Aba "Painel": o que o LeapLink mostra na área do mini-mapa do painel do motorista — o
 * mapa do celular (Android Auto e CarPlay) e as telas do LeapLink fora dele.
 */
@Composable
private fun PanelScreenSettings() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = com.leaplink.app.cluster.panel.PanelScreenPreferences
    var enabled by remember { mutableStateOf(prefs.enabled(context)) }
    var connection by remember { mutableStateOf(prefs.connection(context)) }
    val mapPrefs = com.leaplink.app.cluster.panel.PanelMapPreferences
    var requestMap by remember { mutableStateOf(mapPrefs.requestSaved(context)) }
    var showMap by remember { mutableStateOf(mapPrefs.showSaved(context)) }
    var nowPlaying by remember { mutableStateOf(prefs.nowPlaying(context)) }
    var navigationScreen by remember { mutableStateOf(prefs.navigationSaved(context)) }
    var navigationPriority by remember { mutableStateOf(prefs.navigationPriority(context)) }
    var announceMedia by remember { mutableStateOf(prefs.announceMediaSaved(context)) }
    var calibration by remember { mutableStateOf(prefs.calibration(context)) }
    var carousel by remember { mutableStateOf(prefs.carousel(context)) }
    var carouselSeconds by remember { mutableStateOf(prefs.carouselSeconds(context).toFloat()) }
    fun save(key: String, value: Boolean) {
        prefs.save(context, key, value)
        com.leaplink.app.cluster.panel.ClusterHost.refreshOptions(context)
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingTitle("Painel do motorista", "O LeapLink usa a área do mini-mapa do painel do motorista enquanto está " +
            "aberto: boas-vindas ao abrir, aparelhos sem projeção e, durante a projeção, mini-mapa, manobras, conexão e música. O mapa do CarPlay e do " +
            "Android Auto no painel é escolhido abaixo. Enquanto o LeapLink usa a área, o mini-mapa " +
            "da navegação do carro não aparece; ao fechar o app, o painel volta à imagem original.",
            style = MaterialTheme.typography.titleLarge)
        PreferenceSwitch(
            title = "Usar o painel do motorista",
            description = "Ocupar a área do mini-mapa do painel enquanto o LeapLink estiver aberto. Desligado, o painel " +
                "fica com a imagem original e as opções abaixo ficam indisponíveis.",
            checked = enabled,
            tag = "panelEnabledSwitch",
            onChange = {
                enabled = it
                save(com.leaplink.app.cluster.panel.PanelScreenPreferences.KEY_ENABLED, it)
                if (it) com.leaplink.app.cluster.panel.ClusterHost.start(context, "opção ligada")
                else com.leaplink.app.cluster.panel.ClusterHost.stop("opção desligada")
            },
        )
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        PreferenceSwitch(
            title = "Receber mapa e manobras do celular",
            description = "Oferece ao celular (Android Auto ou CarPlay) uma segunda tela, a do mini-mapa do painel. " +
                "Com ela, o celular manda o mapa e as manobras da navegação, que aparecem no painel com o mini-mapa. " +
                "Ligado por padrão; vale na próxima conexão.",
            checked = enabled && requestMap,
            enabled = enabled,
            tag = "panelRequestMapSwitch",
            onChange = {
                requestMap = it
                mapPrefs.save(context, com.leaplink.app.cluster.panel.PanelMapPreferences.KEY_REQUEST, it)
                com.leaplink.app.cluster.panel.ClusterHost.refreshOptions(context)
            },
        )
        PreferenceSwitch(
            title = "Mostrar mini-mapa no painel",
            description = "Mostra no painel o mapa que o celular manda. Desligado, o celular continua mandando, mas o " +
                "painel mostra as telas do LeapLink ou a imagem original, sem as manobras. Ligado por padrão. Com o painel do LeapLink " +
                "ligado, vale na hora; sem ele, na próxima conexão. Depende de \"Receber mapa e manobras do celular\".",
            checked = enabled && requestMap && showMap,
            enabled = enabled && requestMap,
            tag = "panelShowMapSwitch",
            onChange = {
                showMap = it
                mapPrefs.save(context, com.leaplink.app.cluster.panel.PanelMapPreferences.KEY_SHOW, it)
                com.leaplink.app.cluster.panel.ClusterHost.refreshOptions(context)
            },
        )
        PreferenceSwitch(
            title = "Manobras",
            description = "A tela de manobras do LeapLink: a próxima manobra, a distância, a rua, as faixas e a " +
                "chegada. Enquanto ela aparece, o cartão de manobras do próprio painel fica apagado.",
            checked = enabled && requestMap && navigationScreen,
            enabled = enabled && requestMap,
            tag = "panelNavigationSwitch",
            onChange = { navigationScreen = it; save(com.leaplink.app.cluster.panel.PanelScreenPreferences.KEY_NAVIGATION, it) },
        )
        BoxChoicePicker(
            title = "Prioridade",
            info = "Com uma rota no celular, o painel fica nesta tela. O duplo clique no botão do centro do volante " +
                "mostra outra tela por 5 segundos, e o painel volta a esta. Só escolhe com o mini-mapa e as manobras ligados.",
            options = listOf(com.leaplink.app.cluster.panel.PanelScreenPreferences.PRIORITY_MAP,
                com.leaplink.app.cluster.panel.PanelScreenPreferences.PRIORITY_MANEUVERS),
            selected = navigationPriority,
            label = { if (it == com.leaplink.app.cluster.panel.PanelScreenPreferences.PRIORITY_MANEUVERS) "Manobras" else "Mapa" },
            onSelect = {
                navigationPriority = it
                prefs.saveNavigationPriority(context, it)
                com.leaplink.app.cluster.panel.ClusterHost.refreshOptions(context)
            },
            tagPrefix = "panelNavigationPriority",
            default = com.leaplink.app.cluster.panel.PanelScreenPreferences.PRIORITY_MAP,
            enabled = enabled && requestMap && showMap && navigationScreen,
        )
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        SettingTitle("Mídia", null)
        PreferenceSwitch(
            title = "Tocando agora",
            description = "Capa, música, artista, álbum, tempo e o app que está tocando.",
            checked = enabled && nowPlaying,
            enabled = enabled,
            tag = "panelNowPlayingSwitch",
            onChange = { nowPlaying = it; save(com.leaplink.app.cluster.panel.PanelScreenPreferences.KEY_NOW_PLAYING, it) },
        )
        PreferenceSwitch(
            title = "Anunciar mídia",
            description = "A cada música nova, o \"tocando agora\" aparece por 5 segundos e o painel volta para a " +
                "tela em que estava.",
            checked = enabled && nowPlaying && announceMedia,
            enabled = enabled && nowPlaying,
            tag = "panelAnnounceMediaSwitch",
            onChange = { announceMedia = it; save(com.leaplink.app.cluster.panel.PanelScreenPreferences.KEY_ANNOUNCE_MEDIA, it) },
        )
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        SettingTitle("Telas durante a projeção", "Sem rota, o painel alterna entre o mini-mapa, as manobras, a " +
            "conexão e a música. Telas sem conteúdo ficam de fora (sem rota, sem manobras; sem música, sem " +
            "\"tocando agora\").")
        PreferenceSwitch(
            title = "Informações da conexão",
            description = "Na tela da conexão: resolução, quadros por segundo, vídeo, caminho, tempo de conexão e a " +
                "qualidade. Desligado, só o protocolo e o celular.",
            checked = enabled && connection,
            enabled = enabled,
            tag = "panelConnectionSwitch",
            onChange = { connection = it; save(com.leaplink.app.cluster.panel.PanelScreenPreferences.KEY_CONNECTION, it) },
        )
        PreferenceSwitch(
            title = "Alternar telas automaticamente",
            description = "Troca a tela do painel a cada intervalo. Desligado, a tela fica fixa. Nos dois casos, o " +
                "duplo clique no botão do centro do volante passa para a próxima tela.",
            checked = enabled && carousel,
            enabled = enabled,
            tag = "panelCarouselSwitch",
            onChange = { carousel = it; save(com.leaplink.app.cluster.panel.PanelScreenPreferences.KEY_CAROUSEL, it) },
        )
        Column(Modifier.fillMaxWidth().testTag("panelCarouselInterval")) {
            Text("Intervalo: ${carouselSeconds.toInt()} s", style = MaterialTheme.typography.bodyLarge,
                color = if (enabled && carousel) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            val min = com.leaplink.app.cluster.panel.PanelScreenPreferences.CAROUSEL_MIN_S
            val max = com.leaplink.app.cluster.panel.PanelScreenPreferences.CAROUSEL_MAX_S
            androidx.compose.material3.Slider(
                value = carouselSeconds,
                onValueChange = { carouselSeconds = (Math.round(it / 5f) * 5f).coerceIn(min.toFloat(), max.toFloat()) },
                onValueChangeFinished = {
                    prefs.saveCarouselSeconds(context, carouselSeconds.toInt())
                    com.leaplink.app.cluster.panel.ClusterHost.refreshOptions(context)
                },
                valueRange = min.toFloat()..max.toFloat(),
                steps = (max - min) / 5 - 1,
                enabled = enabled && carousel,
            )
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        PreferenceSwitch(
            title = "Gabarito da área útil (teste)",
            description = "Mostra no painel retângulos numerados a cada 20 dp da borda, no lugar das telas. Fotografe " +
                "o painel no tema claro e no escuro: o primeiro número legível de cada lado é a margem livre da sombra.",
            checked = enabled && calibration,
            enabled = enabled,
            tag = "panelCalibrationSwitch",
            onChange = { calibration = it; save(com.leaplink.app.cluster.panel.PanelScreenPreferences.KEY_CALIBRATION, it) },
        )
    }
}

