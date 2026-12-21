package com.leaplink.app.cluster.panel

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leaplink.app.R
import com.leaplink.app.audio.AudioStreamFormats
import com.leaplink.app.data.AppPreferences
import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.transport.AudioPurpose
import com.leaplink.app.ui.projection.ActiveProjectionInfo
import com.leaplink.app.ui.theme.LeapLinkTheme
import com.leaplink.app.video.ProjectionDensity
import kotlinx.coroutines.delay

/** O que o painel mostra agora, fora do mapa. Só o tipo: os dados vêm ao vivo dos fluxos. */
private enum class PanelScreen { DEVICES, BRAND, CONNECTING, ENDING, CONNECTED, NOW_PLAYING, NAVIGATION }

/** O que o carrossel alterna durante a projeção. Telas futuras entram aqui. */
private enum class Slide { MAP, NAVIGATION, CONNECTION, NOW_PLAYING }

/** Quanto fica a tela trocada à mão durante a rota, ou o anúncio da música nova. */
private const val TEMPORARY_SLIDE_MS = 5_000L

/**
 * As telas do LeapLink no painel do motorista. O painel mostra só o quadrado da direita
 * do display 2 (~720×720, a 160 dpi: 1 dp = 1 px), então tudo é desenhado nele, com as
 * faixas de cima e de baixo livres para o que o painel desenha por cima e uma margem
 * maior à esquerda, onde o painel escurece a imagem (fotos do teste74).
 */
@Composable
internal fun ClusterHostScreens() {
    val context = LocalContext.current
    val prefs = remember { AppPreferences.getInstance(context) }
    val accent by prefs.themeAccent.collectAsState(initial = null)
    val mapVisible by ClusterHost.mapVisible.collectAsState()
    val mapSource by ClusterHost.mapSource.collectAsState()
    val welcome by ClusterHost.welcomeVisible.collectAsState()
    val options by ClusterHost.options.collectAsState()
    val active by ClusterStatus.active.collectAsState()
    val connecting by ClusterStatus.connecting.collectAsState()
    val ending by ClusterStatus.ending.collectAsState()
    val devices by ClusterStatus.devices.collectAsState()
    val track by PanelNowPlaying.track.collectAsState()
    val route by PanelRoute.route.collectAsState()

    LeapLinkTheme(accent = accent) {
        // Gabarito de teste: ocupa o quadrado no lugar de tudo, mapa e boas-vindas inclusive.
        if (options.calibration) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight().aspectRatio(1f)) { PanelCalibration() }
            }
            return@LeapLinkTheme
        }
        // Com o mapa desenhando e "Mostrar mini-mapa" ligado, nada por cima: a SurfaceView
        // aparece. Escondido, ele segue decodificando por baixo das informações.
        val mapWanted = when (mapSource) {
            PanelMapController.Source.CARPLAY -> options.carPlayMap
            PanelMapController.Source.ANDROID_AUTO -> options.androidAutoMap
            null -> false
        }
        val mapReady = mapVisible && mapWanted
        val projecting = !welcome && connecting == null && active?.streaming == true
        // Carrossel: as telas com conteúdo agora, na ordem. A conexão está sempre; sobrando
        // uma só, nada alterna.
        val slides = buildList {
            if (mapReady) add(Slide.MAP)
            if (options.navigation && route != null) add(Slide.NAVIGATION)
            add(Slide.CONNECTION)
            if (options.nowPlaying && track != null) add(Slide.NOW_PLAYING)
        }
        // Rota ativa: o painel fica na tela da prioridade (aba Painel → Navegação). Sem a
        // escolhida, a outra; sem nenhuma das duas, o carrossel segue normal.
        val prioritySlide = if (route == null) null else {
            val order = if (options.navigationPriority == PanelScreenPreferences.PRIORITY_MANEUVERS)
                listOf(Slide.NAVIGATION, Slide.MAP) else listOf(Slide.MAP, Slide.NAVIGATION)
            order.firstOrNull { it in slides }
        }
        // Tela por 5 s: a troca manual durante a rota, ou o anúncio da música nova. Depois
        // volta para onde estava (a prioridade da rota, ou o carrossel).
        var temporary by remember { mutableStateOf<Slide?>(null) }
        var temporaryStamp by remember { androidx.compose.runtime.mutableIntStateOf(0) }
        androidx.compose.runtime.LaunchedEffect(temporaryStamp) {
            if (temporary == null) return@LaunchedEffect
            delay(TEMPORARY_SLIDE_MS)
            temporary = null
        }
        var slideIndex by remember { androidx.compose.runtime.mutableIntStateOf(0) }
        // Duplo clique no centro do volante: próxima tela já. Com rota, ela fica 5 s e volta à
        // prioridade; sem rota, o carrossel avança (e o intervalo recomeça, pela chave abaixo).
        val nextRequests by PanelCarousel.nextRequests.collectAsState()
        val nextAtStart = remember { PanelCarousel.nextRequests.value }
        androidx.compose.runtime.LaunchedEffect(nextRequests) {
            if (nextRequests <= nextAtStart || !projecting || slides.size < 2) return@LaunchedEffect
            if (prioritySlide != null) {
                val shown = temporary?.takeIf { it in slides } ?: prioritySlide
                val next = slides[(slides.indexOf(shown) + 1) % slides.size]
                temporary = next.takeIf { it != prioritySlide }
                temporaryStamp++
            } else {
                slideIndex = (slideIndex + 1) % slides.size
            }
        }
        // "Anunciar mídia": a música trocou, o "tocando agora" aparece por 5 s.
        val trackKey = track?.let { it.title to it.artist }
        var lastTrackKey by remember { mutableStateOf<Pair<String, String?>?>(null) }
        androidx.compose.runtime.LaunchedEffect(trackKey) {
            val previous = lastTrackKey
            if (trackKey != null) lastTrackKey = trackKey
            if (options.announceMedia && projecting && trackKey != null && previous != null && trackKey != previous) {
                temporary = Slide.NOW_PLAYING
                temporaryStamp++
            }
        }
        androidx.compose.runtime.LaunchedEffect(projecting, options.carousel, options.carouselSeconds, slides, prioritySlide, nextRequests) {
            if (!projecting || !options.carousel || slides.size < 2 || prioritySlide != null) return@LaunchedEffect
            while (true) {
                delay(options.carouselSeconds * 1_000L)
                slideIndex = (slideIndex + 1) % slides.size
            }
        }
        val slide = when {
            !projecting -> null
            temporary == Slide.NOW_PLAYING && track != null -> Slide.NOW_PLAYING
            temporary != null && temporary in slides -> temporary
            prioritySlide != null -> prioritySlide
            else -> slides[slideIndex % slides.size]
        }
        // A tela "Navegação" à frente: o cartão nativo do painel sai, para a seta não aparecer
        // duas vezes; nas outras telas ele volta.
        androidx.compose.runtime.LaunchedEffect(slide == Slide.NAVIGATION) {
            PanelManeuvers.setSuppressed(slide == Slide.NAVIGATION)
        }
        androidx.compose.runtime.DisposableEffect(Unit) {
            onDispose { PanelManeuvers.setSuppressed(false) }
        }
        // O mapa aparece por baixo: as telas do LeapLink saem e voltam com fade, em vez de
        // sumir de uma vez.
        val showOverlay = !(!welcome && mapReady && (slide == Slide.MAP || !projecting))
        AnimatedVisibility(visible = showOverlay, enter = fadeIn(tween(FADE_MS)), exit = fadeOut(tween(FADE_MS))) {
        Box(Modifier.fillMaxSize()) {
            Box(
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().aspectRatio(1f)
                    .background(MaterialTheme.colorScheme.background),
            ) {
                // Boas-vindas: o fundo com as ondas entra em 1 s; o texto, 1 s depois. Começam
                // invisíveis: aberto já com boas-vindas, o AnimatedVisibility pularia a entrada.
                val welcomeBackdrop = remember { androidx.compose.animation.core.MutableTransitionState(false) }
                welcomeBackdrop.targetState = welcome
                val welcomeText = remember { androidx.compose.animation.core.MutableTransitionState(false) }
                welcomeText.targetState = welcome
                AnimatedVisibility(visibleState = welcomeBackdrop, enter = fadeIn(tween(WELCOME_FADE_MS)),
                    exit = fadeOut(tween(FADE_MS))) {
                    com.leaplink.app.ui.components.NatureBackdrop(animated = true)
                }
            Box(
                Modifier.fillMaxSize().padding(start = START_MARGIN, end = END_MARGIN, top = TOP_MARGIN, bottom = BOTTOM_MARGIN),
                contentAlignment = Alignment.Center,
            ) {
                AnimatedVisibility(visibleState = welcomeText,
                    enter = fadeIn(tween(WELCOME_FADE_MS, delayMillis = WELCOME_FADE_MS)), exit = fadeOut(tween(FADE_MS))) {
                    Welcome()
                }
                AnimatedVisibility(visible = !welcome, enter = fadeIn(tween(FADE_MS)), exit = fadeOut(tween(FADE_MS))) {
                    val screen = when {
                        connecting != null -> PanelScreen.CONNECTING
                        active?.streaming == false && ending -> PanelScreen.ENDING
                        active?.streaming == false -> PanelScreen.CONNECTING
                        active != null && slide == Slide.NOW_PLAYING -> PanelScreen.NOW_PLAYING
                        active != null && slide == Slide.NAVIGATION -> PanelScreen.NAVIGATION
                        active != null -> PanelScreen.CONNECTED
                        else -> PanelScreen.DEVICES
                    }
                    // A animação só na troca de tela: as informações mudam a cada segundo e,
                    // com os dados no estado, cada mudança virava um fade (o "pulso" do teste74).
                    Crossfade(targetState = screen, modifier = Modifier.fillMaxSize(), animationSpec = tween(FADE_MS),
                        label = "painel") { current ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            when (current) {
                                PanelScreen.DEVICES -> Devices(devices)
                                PanelScreen.BRAND -> Brand()
                                PanelScreen.CONNECTING -> {
                                    // Guarda o último para o fade de saída não ficar vazio.
                                    val shown = connecting?.let { it.name to it.protocol }
                                        ?: active?.let { it.name to it.projects }
                                    val last = remember { LastShown(shown) }
                                    if (shown != null) last.value = shown
                                    last.value?.let { (name, protocol) -> Connecting(name, protocol) }
                                }
                                PanelScreen.ENDING -> {
                                    val shown = active?.let { it.name to it.projects }
                                    val last = remember { LastShown(shown) }
                                    if (shown != null) last.value = shown
                                    last.value?.let { (name, protocol) -> Ending(name, protocol) }
                                }
                                PanelScreen.NAVIGATION -> {
                                    val last = remember { LastShown(route) }
                                    if (route != null) last.value = route
                                    last.value?.let { RouteScreen(it) }
                                }
                                PanelScreen.NOW_PLAYING -> {
                                    val last = remember { LastShown(track) }
                                    if (track != null) last.value = track
                                    last.value?.let { NowPlaying(it) }
                                }
                                PanelScreen.CONNECTED -> {
                                    val last = remember { LastShown(active) }
                                    if (active != null) last.value = active
                                    last.value?.let { Connected(it, options.connection) }
                                }
                            }
                        }
                    }
                }
            }
            }
        }
        }
    }
}

private const val FADE_MS = 500
/** Boas-vindas: 1 s de fade do fundo e, depois dele, 1 s do texto. */
private const val WELCOME_FADE_MS = 1_000

/** O último valor mostrado por uma tela, para ela não sumir vazia durante o fade de saída. */
private class LastShown<T>(var value: T)
/**
 * A área útil do quadrado de 720 × 720 dp, medida com o gabarito no C10 (23/10/2026, seis fotos
 * nos temas claro e escuro): fora dela a sombra do painel esmaece a imagem, e embaixo ainda
 * fica a linha de status dele. Valores da alternativa "menos rígida" (560 × 460 dp): um leve
 * esmaecimento nas bordas só no tema claro; a área sem nenhum é 140/60/160/160.
 */
private val START_MARGIN = 120.dp
private val END_MARGIN = 40.dp
private val TOP_MARGIN = 140.dp
private val BOTTOM_MARGIN = 120.dp

@Composable
private fun Welcome() {
    // Pulsação leve, só para a mensagem não parecer uma imagem parada.
    val pulse = rememberInfiniteTransition(label = "boas-vindas")
    val scale by pulse.animateFloat(
        initialValue = 1f, targetValue = 1.04f, label = "pulso",
        animationSpec = infiniteRepeatable(tween(1_600, easing = FastOutSlowInEasing), RepeatMode.Reverse),
    )
    Column(Modifier.fillMaxWidth().scale(scale), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Bem-vindo ao", fontSize = 40.sp, color = MaterialTheme.colorScheme.onBackground)
        Text("LeapLink", fontSize = 72.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun Brand() {
    Text("LeapLink", fontSize = 64.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun Devices(devices: List<ClusterStatus.Device>) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Text("Aparelhos", fontSize = 40.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
        if (devices.isEmpty()) {
            Text("Nenhum aparelho conectado ainda.", fontSize = 30.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        devices.take(MAX_DEVICES).forEach { device ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                ProtocolMark(device.protocol, 56.dp)
                Text(device.name, fontSize = 32.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onBackground)
            }
        }
    }
}

private const val MAX_DEVICES = 4

@Composable
private fun Connecting(name: String, protocol: ProtocolKind) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp)) {
        ProtocolMark(protocol, 200.dp)
        Text(name, fontSize = 40.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 2,
            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onBackground)
        Text("Conectando…", fontSize = 30.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Encerrando: o ícone menor e apagado, para não parecer o "Conectando". */
@Composable
private fun Ending(name: String, protocol: ProtocolKind) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp)) {
        Box(Modifier.alpha(0.45f)) { ProtocolMark(protocol, 140.dp) }
        Text(name, fontSize = 36.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 2,
            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Encerrando a conexão…", fontSize = 30.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Connected(info: ActiveProjectionInfo, details: Boolean) {
    val elapsed by produceState(initialValue = 0L, info.streamingSinceMs) {
        while (true) {
            value = info.streamingSinceMs?.let { System.currentTimeMillis() - it } ?: 0L
            delay(1_000)
        }
    }
    val density by ProjectionDensity.announced.collectAsState()
    val audio by AudioStreamFormats.formats.collectAsState()
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            ProtocolMark(info.projects, 64.dp)
            Column {
                Text(info.projects.label(), fontSize = 26.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(info.name, fontSize = 36.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onBackground)
            }
        }
        if (details) {
            Spacer(Modifier.height(8.dp))
            // Duas informações por linha, para o bloco "Qualidade" subir e sair de baixo da
            // sombra que o próprio painel desenha na parte de baixo do quadrado.
            // O adaptador negocia a própria densidade; a anunciada aqui é a do LeapLink.
            val dpi = if (info.projects != ProtocolKind.CARLINKIT && info.adapterName == null) {
                ProjectionDensity.dpiFor(density, info.videoWidth)
            } else null
            if (info.videoWidth > 0) {
                InfoLine("Resolução", "${info.videoWidth}×${info.videoHeight}" + (dpi?.let { " · $it ppp" } ?: ""))
            }
            listOfNotNull(info.codec, info.fps.takeIf { it > 0 }?.let { "$it fps" })
                .takeIf { it.isNotEmpty() }?.let { InfoLine("Vídeo", it.joinToString(" · ")) }
            if (info.bitrateKbps > 0) InfoLine("Taxa do vídeo", bitrate(info.bitrateKbps))
            audio[AudioPurpose.MEDIA]?.let { InfoLine("Áudio da mídia", AudioStreamFormats.describe(it)) }
            VOICE_PURPOSES.firstNotNullOfOrNull { audio[it] }?.let { InfoLine("Áudio da voz", AudioStreamFormats.describe(it)) }
            val hotspot = com.leaplink.app.diagnostics.LiveQuality.hotspot?.takeIf { info.route.contains("sem fio") }
            InfoLine("Conexão", hotspot?.let { "${info.route} · $it" } ?: info.route)
            if (info.streamingSinceMs != null) InfoLine("Conectado há", duration(elapsed))
            if (info.streaming) QualityBlock(info)
        }
    }
}

/**
 * "Tocando agora": capa, música, artista, álbum, a barra do tempo e o app de origem.
 * A barra anda pela hora local entre as atualizações do celular (uma por segundo no AA).
 */
@Composable
private fun NowPlaying(track: PanelNowPlaying.Track) {
    val app by PanelNowPlaying.app.collectAsState()
    val position by produceState(initialValue = track.positionMs, track) {
        while (true) {
            value = track.positionMs + if (track.playing) System.currentTimeMillis() - track.positionAtMs else 0L
            delay(1_000)
        }
    }
    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(28.dp)) {
        val art = remember(track.art) { track.art?.asImageBitmap() }
        Box(
            Modifier.size(220.dp).background(MaterialTheme.colorScheme.surfaceVariant,
                androidx.compose.foundation.shape.RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (art != null) {
                Image(art, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp)))
            } else {
                Icon(Icons.Filled.MusicNote, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(96.dp))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            app?.let { Text(it.uppercase(), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary) }
            Text(track.title, fontSize = 34.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onBackground)
            track.artist?.let { Text(it, fontSize = 26.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant) }
            track.album?.let { Text(it, fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant) }
            val duration = track.durationMs
            if (duration != null && duration > 0) {
                Spacer(Modifier.height(10.dp))
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { (position.toFloat() / duration).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(8.dp),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(clock(position.coerceAtMost(duration)), fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(clock(duration), fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** "3:07", "1:02:45". */
private fun clock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val sec = total % 60
    return if (h > 0) "$h:%02d:%02d".format(m, sec) else "$m:%02d".format(sec)
}

/** Navegação, assistente e chamada costumam vir no mesmo formato; mostra o primeiro visto. */
private val VOICE_PURPOSES = listOf(AudioPurpose.NAVIGATION, AudioPurpose.ASSISTANT, AudioPurpose.PHONE_CALL, AudioPurpose.ALERT)

@Composable
private fun InfoLine(label: String, value: String, health: Health? = null) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = INFO_SIZE, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Row(Modifier.weight(1f, fill = false), verticalAlignment = Alignment.CenterVertically) {
            Text(value, fontSize = INFO_SIZE, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End,
                color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f, fill = false))
            // A bolinha da qualidade no fim da linha, depois do valor.
            if (health != null) {
                Spacer(Modifier.width(10.dp))
                Box(Modifier.size(14.dp).background(health.color, androidx.compose.foundation.shape.CircleShape))
            }
        }
    }
}

/** Menor que os 26 sp de antes, para o bloco "Qualidade" caber no quadrado do mapa. */
private val INFO_SIZE = 22.sp

private enum class Health(val color: androidx.compose.ui.graphics.Color) {
    GOOD(androidx.compose.ui.graphics.Color(0xFF4CAF50)),
    WARN(androidx.compose.ui.graphics.Color(0xFFFFC107)),
    BAD(androidx.compose.ui.graphics.Color(0xFFF44336)),
    IDLE(androidx.compose.ui.graphics.Color(0xFF9E9E9E)),
}

private class QualityLine(val label: String, val value: String, val health: Health)

/**
 * "Qualidade": vídeo, áudio e (no CarPlay) atraso, uma vez por segundo enquanto a tela
 * está visível. Só lê contadores que o app já mantém ([com.leaplink.app.diagnostics.LiveQuality],
 * as estatísticas do decoder); não liga medição nova.
 */
@Composable
private fun QualityBlock(info: ActiveProjectionInfo) {
    val lines by produceState(initialValue = emptyList<QualityLine>(), info.projects, info.streamingSinceMs) {
        // Por segundo: quadros recebidos, descartados, música descartada e cortes acumulados.
        val history = com.leaplink.app.diagnostics.LinkLossWindow()
        val cutsBase = com.leaplink.app.diagnostics.LiveQuality.mediaRebuffers
        while (true) {
            value = qualityLines(info, history, cutsBase)
            delay(1_000)
        }
    }
    if (lines.isEmpty()) return
    Text("QUALIDADE", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
    lines.forEach { InfoLine(it.label, it.value, it.health) }
}

private fun qualityLines(info: ActiveProjectionInfo, history: com.leaplink.app.diagnostics.LinkLossWindow,
                         cutsBase: Long): List<QualityLine> {
    val live = com.leaplink.app.diagnostics.LiveQuality
    val now = System.currentTimeMillis()
    // O decoder do app só vale quando é ele que decodifica (o adaptador tem o próprio).
    val stats = if (info.codec != null) com.leaplink.app.session.SessionManager.instanceOrNull()?.videoStats?.value else null
    // Contadores zerados (decoder novo): a janela recomeça sozinha.
    history.add(stats?.framesReceived ?: 0L, stats?.framesDropped ?: 0L)
    val lines = mutableListOf<QualityLine>()

    if (stats != null) {
        val dropPct = history.videoDropPct()
        val target = when (info.projects) {
            ProtocolKind.CARPLAY -> com.leaplink.app.video.CarPlayVideoSettings.fps.value
            else -> com.leaplink.app.video.ProjectionFrameRate.androidAutoFps
        }
        lines += if (stats.waitingForKeyframe && stats.waitingForKeyframeMs >= 1_000) {
            QualityLine("Vídeo", "aguardando imagem há ${stats.waitingForKeyframeMs / 1000} s", Health.BAD)
        } else {
            val health = when {
                dropPct > 5f -> Health.BAD
                dropPct >= 1f -> Health.WARN
                else -> Health.GOOD
            }
            QualityLine("Vídeo", "${stats.fps.toInt()}/$target fps · ${"%.1f".format(PT_BR, dropPct)}% descart.", health)
        }
    }

    if (now - live.mediaAtMs < 3_000 && live.mediaLevelMs >= 0) {
        val recentCuts = history.rebuffersKept()
        val cuts = (live.mediaRebuffers - cutsBase).coerceAtLeast(0)
        val level = live.mediaLevelMs
        val health = when {
            level < 50 || recentCuts >= 2 -> Health.BAD
            level < 200 || recentCuts == 1 -> Health.WARN
            else -> Health.GOOD
        }
        lines += QualityLine("Áudio", "buffer $level ms · $cuts ${if (cuts == 1L) "corte" else "cortes"}", health)
    } else {
        lines += QualityLine("Áudio", "sem música tocando", Health.IDLE)
    }

    if (info.projects == ProtocolKind.CARPLAY && now - live.carPlayAtMs < 12_000 && live.carPlayDelayMs >= 0) {
        val delayMs = live.carPlayDelayMs
        val health = when {
            delayMs > 150 -> Health.BAD
            delayMs >= 80 -> Health.WARN
            else -> Health.GOOD
        }
        val touch = live.carPlayTouchMs.takeIf { it >= 0 }?.let { " · toque $it ms" } ?: ""
        lines += QualityLine("Atraso", "$delayMs ms$touch", health)
    }
    return lines
}

private val PT_BR = java.util.Locale.forLanguageTag("pt-BR")

/** O ícone colorido de cada protocolo (os do AutoPlay); o adaptador usa o pendrive. */
@Composable
private fun ProtocolMark(protocol: ProtocolKind, size: Dp) {
    when (protocol) {
        ProtocolKind.ANDROID_AUTO -> Image(painterResource(R.drawable.ic_android_auto), contentDescription = "Android Auto", modifier = Modifier.size(size))
        ProtocolKind.CARPLAY -> Image(painterResource(R.drawable.ic_carplay), contentDescription = "CarPlay", modifier = Modifier.size(size))
        ProtocolKind.CARLINKIT -> Icon(Icons.Filled.Usb, contentDescription = "AutoKit", tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(size))
    }
}

private fun ProtocolKind.label(): String = when (this) {
    ProtocolKind.ANDROID_AUTO -> "Android Auto"
    ProtocolKind.CARPLAY -> "CarPlay"
    ProtocolKind.CARLINKIT -> "AutoKit"
}

/** "691 kbit/s", "2,7 Mbit/s". */
internal fun bitrate(kbps: Int): String =
    if (kbps < 1000) "$kbps kbit/s" else "%.1f Mbit/s".format(java.util.Locale.forLanguageTag("pt-BR"), kbps / 1000.0)

/** "12 min 05 s", "1 h 03 min". */
internal fun duration(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "$hours h %02d min".format(minutes) else "$minutes min %02d s".format(seconds)
}
