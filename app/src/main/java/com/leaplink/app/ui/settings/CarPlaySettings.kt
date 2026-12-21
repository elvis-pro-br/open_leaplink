package com.leaplink.app.ui.settings

import android.bluetooth.BluetoothManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.leaplink.app.transport.usb.carplay.wireless.CarPlayWirelessPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CarPlaySettings() {
    val context = LocalContext.current
    val preferences = remember { CarPlayWirelessPreferences(context) }
    val controller = remember { com.leaplink.app.session.SessionManager.instanceOrNull()?.carPlay }
    val routeFlow = remember(controller) { controller?.wirelessAudioStatus ?:
        kotlinx.coroutines.flow.MutableStateFlow("Áudio sem fio: nenhuma sessão ativa.") }
    val routeStatus by routeFlow.collectAsState()
    val scope = rememberCoroutineScope()
    var savingAudio by remember { mutableStateOf(false) }
    var localHotspot by remember { mutableStateOf(preferences.localHotspot) }
    var p2pChannel by remember { mutableStateOf(preferences.p2pChannel) }
    val centralWifiOn = remember {
        runCatching { context.getSystemService(android.net.wifi.WifiManager::class.java)?.isWifiEnabled }.getOrNull() == true
    }
    var phone by remember { mutableStateOf(preferences.bluetoothAddress) }
    var bluetoothAudio by remember { mutableStateOf(preferences.bluetoothAudio) }
    var mainBufferedAudio by remember { mutableStateOf(preferences.mainBufferedAudio) }
    var hevcVideo by remember { mutableStateOf(preferences.hevcVideo) }
    var usbCompatibility by remember { mutableStateOf(preferences.usbCompatibilityMode) }
    val videoResolution by com.leaplink.app.video.CarPlayVideoSettings.resolution.collectAsState()
    val videoFps by com.leaplink.app.video.CarPlayVideoSettings.fps.collectAsState()
    val videoDpi by com.leaplink.app.video.CarPlayVideoSettings.dpi.collectAsState()
    val smoothVideo by com.leaplink.app.video.CarPlayVideoSettings.smoothVideo.collectAsState()
    var alacMedia by remember { mutableStateOf(preferences.alacMedia) }
    var navigationOpusHigh by remember { mutableStateOf(preferences.navigationOpusHigh) }
    var musicTarget by remember { mutableStateOf(com.leaplink.app.audio.CarPlayWirelessAudioSettings.targetMs) }
    var result by remember { mutableStateOf("") }
    val changeAudio: (Boolean) -> Unit = { enabled ->
        if (!savingAudio && !mainBufferedAudio && enabled != bluetoothAudio) {
            savingAudio = true
            scope.launch {
                try {
                    val reconnecting = withContext(Dispatchers.IO) {
                        preferences.saveBluetoothAudio(enabled)
                        controller?.applyWirelessAudioPreference() == true
                    }
                    bluetoothAudio = enabled
                    result = if (reconnecting) "Rota salva. Reconectando o CarPlay…"
                        else "Rota salva para a próxima conexão sem fio."
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: IllegalStateException) {
                    bluetoothAudio = preferences.bluetoothAudio
                    result = "Não foi possível aplicar o áudio. Tente novamente."
                } finally { savingAudio = false }
            }
        }
    }
    val changeBufferedAudio: (Boolean) -> Unit = { enabled ->
        if (!savingAudio && enabled != mainBufferedAudio) {
            savingAudio = true
            scope.launch {
                try {
                    val reconnecting = withContext(Dispatchers.IO) {
                        preferences.saveMainBufferedAudio(enabled)
                        controller?.applyBufferedAudioPreference() == true
                    }
                    mainBufferedAudio = enabled
                    result = if (reconnecting) "Opção salva. Reconectando o CarPlay…"
                        else "Opção salva para a próxima conexão CarPlay."
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: IllegalStateException) {
                    mainBufferedAudio = preferences.mainBufferedAudio
                    result = "Não foi possível aplicar a opção. Reconecte o CarPlay para tentar novamente."
                } finally { savingAudio = false }
            }
        }
    }
    // Resolução, FPS e vídeo suave: salva e reconecta, como o H.265 (o /info só vale numa sessão nova).
    val changeVideoFormat: (() -> Unit) -> Unit = { save ->
        if (!savingAudio) {
            savingAudio = true
            scope.launch {
                try {
                    val reconnecting = withContext(Dispatchers.IO) {
                        save()
                        controller?.applyVideoFormatPreference() == true
                    }
                    result = if (reconnecting) "Vídeo salvo. Reconectando o CarPlay…"
                        else "Vídeo salvo para a próxima conexão CarPlay."
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: IllegalStateException) { result = "Não foi possível aplicar o vídeo. Reconecte o CarPlay." }
                finally { savingAudio = false }
            }
        }
    }
    val changeHevc: (Boolean) -> Unit = { enabled ->
        if (!savingAudio && enabled != hevcVideo) {
            savingAudio = true
            scope.launch {
                try {
                    val reconnecting = withContext(Dispatchers.IO) {
                        preferences.saveHevcVideo(enabled)
                        controller?.applyVideoCodecPreference() == true
                    }
                    hevcVideo = enabled
                    result = if (reconnecting) "Opção salva. Reconectando o CarPlay…"
                        else "Opção salva para a próxima conexão CarPlay."
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: IllegalStateException) {
                    hevcVideo = preferences.hevcVideo
                    result = "Não foi possível aplicar a opção. Reconecte o CarPlay para tentar novamente."
                } finally { savingAudio = false }
            }
        }
    }
    // Só salva: o cabo lê a opção ao montar, então vale para a próxima conexão por cabo.
    val changeUsbCompatibility: (Boolean) -> Unit = { enabled ->
        if (!savingAudio && enabled != usbCompatibility) {
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { preferences.saveUsbCompatibilityMode(enabled) } }
                    .onSuccess {
                        usbCompatibility = enabled
                        result = "Opção salva. Vale na próxima conexão por cabo: desconecte e conecte o iPhone."
                    }
                    .onFailure { result = "Não foi possível salvar a opção." }
            }
        }
    }
    val changeNavigationOpus: (Boolean) -> Unit = { enabled ->
        if (!savingAudio && enabled != navigationOpusHigh) {
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { preferences.saveNavigationOpusHigh(enabled) } }
                    .onSuccess { navigationOpusHigh = enabled; result = "Opção salva para a próxima conexão CarPlay." }
                    .onFailure { result = "Não foi possível salvar a opção." }
            }
        }
    }
    val changeAlac: (Boolean) -> Unit = { enabled ->
        if (!savingAudio && enabled != alacMedia) {
            savingAudio = true
            scope.launch {
                try {
                    val reconnecting = withContext(Dispatchers.IO) {
                        preferences.saveAlacMedia(enabled)
                        controller?.applyAlacPreference() == true
                    }
                    alacMedia = enabled
                    result = if (reconnecting) "Opção salva. Reconectando o CarPlay…"
                        else "Opção salva para a próxima conexão por cabo."
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: IllegalStateException) {
                    alacMedia = preferences.alacMedia
                    result = "Não foi possível aplicar a opção. Reconecte o CarPlay para tentar novamente."
                } finally { savingAudio = false }
            }
        }
    }
    val bluetoothAllowed = android.os.Build.VERSION.SDK_INT < 31 ||
        context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
    val paired = remember(bluetoothAllowed) {
        if (!bluetoothAllowed) emptyList() else try {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
                .orEmpty().map { it.address to (it.name ?: it.address) }.sortedBy { it.second }
        } catch (_: SecurityException) { emptyList() }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingTitle("CarPlay por cabo e sem fio", "Para conectar sem fio, pareie o iPhone nas configurações de Bluetooth. " +
            "O LeapLink conecta sozinho: pelo cabo, se houver, senão sem fio — com preferência para o último usado.",
            style = androidx.compose.material3.MaterialTheme.typography.titleLarge)
        // No topo da aba (29/10/2026): é a primeira coisa a tentar quando o cabo não conecta.
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
            value = usbCompatibility, enabled = !savingAudio, role = Role.Switch,
            onValueChange = changeUsbCompatibility), verticalAlignment = Alignment.CenterVertically) {
            SettingTitle("Ativar modo de compatibilidade do AirPlay com fio",
                "Use se o CarPlay pelo cabo não conectar. Volta à forma de transferir dados pelo USB da versão 0.4.1g, " +
                    "que pode ter mais cortes de áudio, mas conectava. Desligado por padrão. Vale na próxima conexão por cabo.",
                Modifier.weight(1f))
            Switch(checked = usbCompatibility, enabled = !savingAudio, onCheckedChange = null)
        }
        if (!bluetoothAllowed) Text("Permita o acesso ao Bluetooth nas configurações da central para listar os celulares pareados.")
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
            value = hevcVideo, enabled = !savingAudio, role = Role.Switch,
            onValueChange = changeHevc), verticalAlignment = Alignment.CenterVertically) {
            SettingTitle("Fluxo de vídeo aprimorado, H265 (HEVC)", "Imagem mais nítida com menos dados, decodificada pelo hardware da central. Ligado por padrão. Alterar salva e reconecta o CarPlay atual, por cabo ou sem fio.", Modifier.weight(1f))
            Switch(checked = hevcVideo, enabled = !savingAudio, onCheckedChange = null)
        }
        // Com a projeção no ar, o que a conexão estabeleceu.
        val cpNegotiated = negotiatedVideo(com.leaplink.app.protocol.ProtocolKind.CARPLAY)
        val cpNegotiatedResolution = cpNegotiated?.let { n ->
            com.leaplink.app.video.CarPlayResolution.entries.firstOrNull { it.maxWidth == n.width }
        }
        BoxChoicePicker(
            title = "Resolução do CarPlay",
            info = "Automática: a da tela, até 2560×1440 por cabo e 1920×1080 sem fio. As outras valem para os dois e mantêm a proporção da tela. No sem fio pelo hotspot local (2,4 GHz), resoluções maiores podem travar a imagem. Alterar salva e reconecta o CarPlay atual.",
            options = com.leaplink.app.video.CarPlayResolution.entries,
            selected = cpNegotiatedResolution ?: videoResolution,
            label = { it.label },
            onSelect = { option -> changeVideoFormat { com.leaplink.app.video.CarPlayVideoSettings.updateResolution(option) } },
            tagPrefix = "carPlayResolution",
            default = com.leaplink.app.video.CarPlayResolution.AUTO,
            enabled = !savingAudio,
        )
        cpNegotiated?.let {
            NegotiatedNote(it, videoResolution.label.takeIf { cpNegotiatedResolution != videoResolution })
        }
        DpiSlider(
            title = "DPI do CarPlay (tamanho dos ícones)",
            info = "O iPhone desenha o CarPlay pelo tamanho da tela que a central informa. Mais DPI, ícones e letras maiores; menos DPI, mais coisas na tela. O padrão é 160, o da tela da central. Alterar salva e reconecta o CarPlay atual.",
            saved = cpNegotiated?.dpi?.coerceIn(com.leaplink.app.video.CarPlayVideoSettings.DPI_MIN,
                com.leaplink.app.video.CarPlayVideoSettings.DPI_MAX)
                ?: com.leaplink.app.video.CarPlayVideoSettings.sliderDpi(videoDpi),
            hint = cpNegotiated?.dpi?.let { "Na conexão atual: $it ppp" },
            min = com.leaplink.app.video.CarPlayVideoSettings.DPI_MIN,
            max = com.leaplink.app.video.CarPlayVideoSettings.DPI_MAX,
            step = com.leaplink.app.video.CarPlayVideoSettings.DPI_STEP,
            default = com.leaplink.app.video.CarPlayVideoSettings.DEFAULT_DPI,
            onCommit = { chosen -> changeVideoFormat { com.leaplink.app.video.CarPlayVideoSettings.updateDpi(chosen) } },
            tag = "carPlayDpiSlider",
            enabled = !savingAudio,
        )
        BoxChoicePicker(
            title = "Quadros por segundo do CarPlay",
            info = "O máximo que o iPhone pode mandar. 30 FPS dá mais folga ao Wi-Fi e à central. Alterar salva e reconecta o CarPlay atual.",
            options = com.leaplink.app.video.CarPlayVideoSettings.FPS_OPTIONS,
            selected = videoFps,
            label = { "$it FPS" },
            onSelect = { fps -> changeVideoFormat { com.leaplink.app.video.CarPlayVideoSettings.updateFps(fps) } },
            tagPrefix = "carPlayFps",
            default = com.leaplink.app.video.CarPlayVideoSettings.DEFAULT_FPS,
            enabled = !savingAudio,
        )
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
            value = smoothVideo, enabled = !savingAudio, role = Role.Switch,
            onValueChange = { enabled -> changeVideoFormat { com.leaplink.app.video.CarPlayVideoSettings.updateSmoothVideo(enabled) } }),
            verticalAlignment = Alignment.CenterVertically) {
            SettingTitle("Vídeo suave (opcional)", "Mostra cada quadro no ritmo em que o iPhone o gerou, em vez de soltar as rajadas que o Wi-Fi provoca. O toque fica um pouco mais lento (até 0,2 s). Desligado por padrão. Alterar salva e reconecta o CarPlay atual.", Modifier.weight(1f))
            Switch(checked = smoothVideo, enabled = !savingAudio, onCheckedChange = null)
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
            value = alacMedia, enabled = !savingAudio, role = Role.Switch,
            onValueChange = changeAlac), verticalAlignment = Alignment.CenterVertically) {
            SettingTitle("Música em ALAC (Apple Lossless) no cabo (experimental)", "Por cabo, a música vem sem perda em PCM 44,1 kHz estéreo; com esta opção o iPhone também pode mandar ALAC. Sem fio, a música vem em AAC-LC. Desligado por padrão. Alterar salva e reconecta o CarPlay atual.", Modifier.weight(1f))
            Switch(checked = alacMedia, enabled = !savingAudio, onCheckedChange = null)
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
            value = navigationOpusHigh, enabled = !savingAudio, role = Role.Switch,
            onValueChange = changeNavigationOpus), verticalAlignment = Alignment.CenterVertically) {
            SettingTitle("Voz da navegação em qualidade maior (experimental)", "O iPhone manda as instruções de navegação em Opus 16 kHz. Com esta opção a central não oferece essa taxa, e o iPhone tem que usar 24 ou 48 kHz. Se a voz da navegação sumir, desligue. Desligado por padrão; vale na próxima conexão.", Modifier.weight(1f))
            Switch(checked = navigationOpusHigh, enabled = !savingAudio, onCheckedChange = null)
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
            value = mainBufferedAudio, enabled = !savingAudio, role = Role.Switch,
            onValueChange = changeBufferedAudio), verticalAlignment = Alignment.CenterVertically) {
            SettingTitle("Main Buffered Audio (experimental)", "Recebe música antecipadamente para reduzir cortes, em apps compatíveis. Desligado por padrão. Alterar salva e reconecta o CarPlay atual, por cabo ou sem fio.", Modifier.weight(1f))
            Switch(checked = mainBufferedAudio, enabled = !savingAudio,
                onCheckedChange = null)
        }
        if (mainBufferedAudio) Text("O LeapLink gerencia a reserva de música e usa áudio pelo CarPlay. As escolhas de Bluetooth e buffer convencional ficam guardadas para quando esta opção for desligada.")
        BoxChoicePicker(
            title = "Rede do CarPlay sem fio",
            info = "Hotspot local do LeapLink (padrão): o LeapLink cria a própria rede Wi-Fi, com nome e senha que o iPhone recebe sozinho. Na central do C10 ela fica em 2,4 GHz. Deixe o Wi-Fi da central desligado: ligado, ele busca redes a cada 10 s e a música engasga.\n\nWi-Fi Direct · 5 GHz: rede em 5 GHz, com canal conhecido. Precisa do Wi-Fi da central ligado, e as buscas de rede da central podem engasgar a música. Vale na próxima conexão, depois de Salvar CarPlay.",
            options = listOf(true, false),
            selected = localHotspot,
            label = { if (it) "Hotspot local do LeapLink" else "Wi-Fi Direct · 5 GHz" },
            onSelect = { localHotspot = it; result = "" },
            tagPrefix = "carPlayNetwork",
            default = true,
        )
        if (localHotspot) {
            if (centralWifiOn) Text("⚠ O Wi-Fi da central está ligado. Desligue-o nas configurações da central.",
                color = androidx.compose.material3.MaterialTheme.colorScheme.error)
        } else {
            if (!centralWifiOn) Text("⚠ O Wi-Fi Direct precisa do Wi-Fi da central ligado. Ligue-o nas configurações da central.",
                color = androidx.compose.material3.MaterialTheme.colorScheme.error)
            BoxChoicePicker(
                title = "Canal do Wi-Fi Direct",
                info = "Automático pede 5 GHz à central. Se a música sem fio engasgar, compare com outro canal. Vale na próxima conexão, depois de Salvar CarPlay.",
                options = com.leaplink.app.transport.usb.carplay.wireless.WifiP2pChannels.settingsChoices,
                selected = p2pChannel,
                label = { if (it == com.leaplink.app.transport.usb.carplay.wireless.WifiP2pChannels.AUTO) "Automático (5 GHz)" else "Canal $it" },
                onSelect = { p2pChannel = it; result = "" },
                tagPrefix = "carPlayP2pChannel",
                default = com.leaplink.app.transport.usb.carplay.wireless.WifiP2pChannels.AUTO,
            )
        }
        Column(Modifier.alpha(if (mainBufferedAudio) 0.45f else 1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
                value = bluetoothAudio && !mainBufferedAudio, enabled = !savingAudio && !mainBufferedAudio,
                role = Role.Switch, onValueChange = changeAudio), verticalAlignment = Alignment.CenterVertically) {
                SettingTitle("Áudio Bluetooth no CarPlay sem fio", "Desligada (padrão): o som vem pelo próprio CarPlay. Ligada, o som do iPhone vai pelo Bluetooth do carro. Alterar esta opção salva e reconecta o CarPlay sem fio ao mesmo iPhone. A conexão por cabo leva o som sempre pelo cabo.\n\nPara o som vir pelo CarPlay, o LeapLink tira o iPhone do Bluetooth do carro durante a projeção e o devolve no fim. Se ficar sem som, ligue esta opção.", Modifier.weight(1f))
                Switch(checked = bluetoothAudio && !mainBufferedAudio, enabled = !savingAudio && !mainBufferedAudio,
                    onCheckedChange = null)
            }
        }
        Text(routeStatus)
        Column(Modifier.alpha(if (mainBufferedAudio) 0.45f else 1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val musicOptions = com.leaplink.app.audio.CarPlayWirelessAudioSettings.OPTIONS
            BoxChoicePicker(
                title = "Buffer de música do CarPlay sem fio",
                info = "Fila máxima: %,d ms. Escolha o alvo de reprodução. ".format(java.util.Locale("pt", "BR"), com.leaplink.app.audio.CarPlayWirelessAudioSettings.MAX_PENDING_MS) +
                    "Próxima faixa e faixa anterior do volante seguem a rota de áudio da projeção sem fio. " +
                    "O alvo salvo é ajustado na próxima troca de faixa ou no início de uma nova conexão, depois de Salvar CarPlay.",
                options = musicOptions.map { it.first },
                selected = musicTarget,
                label = { ms -> "${musicOptions.first { it.first == ms }.second} · $ms ms" },
                onSelect = { musicTarget = it; result = "" },
                tagPrefix = "carPlayMusicTarget",
                default = com.leaplink.app.audio.CarPlayWirelessAudioSettings.DEFAULT_TARGET_MS,
                enabled = !mainBufferedAudio && !savingAudio,
            )
        }
        // Cabo (canal 100): salvo na hora, independente do sem fio; vale na próxima música aberta.
        var wiredMusicTarget by remember { mutableStateOf(com.leaplink.app.audio.CarPlayWiredAudioSettings.targetMs) }
        BoxChoicePicker(
            title = "Buffer de música do CarPlay por cabo",
            info = wiredMusicBufferInfo(),
            options = com.leaplink.app.audio.WiredMusicBufferSettings.OPTIONS.map { it.first },
            selected = wiredMusicTarget,
            label = { ms -> "${com.leaplink.app.audio.CarPlayWiredAudioSettings.label(ms)} · $ms ms" },
            onSelect = { ms ->
                com.leaplink.app.audio.CarPlayWiredAudioSettings.update(ms)
                wiredMusicTarget = com.leaplink.app.audio.CarPlayWiredAudioSettings.targetMs
            },
            tagPrefix = "carPlayWiredMusicTarget",
            default = com.leaplink.app.audio.WiredMusicBufferSettings.DEFAULT_TARGET_MS,
        )
        SettingTitle("iPhone", null)
        TextButton(onClick = { phone = ""; result = "" }, modifier = Modifier.heightIn(min = 56.dp)) {
            Text(if (phone.isEmpty()) "✓ Seleção automática" else "Seleção automática")
        }
        paired.forEach { (address, name) ->
            TextButton(onClick = { phone = address; result = "" }, modifier = Modifier.heightIn(min = 56.dp)) {
                Text(if (phone == address) "✓ $name" else name)
            }
        }
        Button(onClick = {
            result = try {
                preferences.save(false, preferences.ssid, preferences.password, phone)
                preferences.saveLocalHotspot(localHotspot)
                preferences.saveP2pChannel(p2pChannel)
                if (!mainBufferedAudio) com.leaplink.app.audio.CarPlayWirelessAudioSettings.update(musicTarget)
                if (mainBufferedAudio) "Salvo. A rede e a seleção de iPhone valem na próxima conexão; o buffer convencional permanece guardado."
                else "Salvo. O alvo de música vale na próxima troca de faixa; a rede e a seleção de iPhone, na próxima conexão."
            } catch (error: IllegalArgumentException) { error.message ?: "Confira os dados da rede." }
            catch (_: IllegalStateException) { "Não foi possível salvar. Tente novamente." }
        }, enabled = !savingAudio, modifier = Modifier.sizeIn(minHeight = 56.dp)) { Text("Salvar CarPlay") }
        if (result.isNotEmpty()) Text(result)
    }
}
