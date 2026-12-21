package com.leaplink.app.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Base64
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.leaplink.app.R
import com.leaplink.app.cluster.ClusterNavigationState
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.navigation.ManeuverIconRenderer
import com.leaplink.app.navigation.ManeuverState
import com.leaplink.app.transport.usb.carplay.CarPlayRouteGuidance
import com.leaplink.app.transport.usb.carplay.iap2.Iap2RouteGuidance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

// REVERSIVEL(cartao-navegacao-painel): arquivo novo, apagar para reverter.

/**
 * O cartão de mídia do painel (e do SmartDock) mostrando a navegação no lugar da
 * música, pela mesma técnica da capa: a imagem da manobra vai como capa
 * ([AlbumArtProvider]), a distância como título e a rua como artista.
 *
 * O botão nota/volante da projeção alterna os dois. Regras:
 * - sem navegação, não há volante: o cartão fica na música;
 * - sem música, não há nota: com navegação, o cartão mostra a navegação;
 * - sem nenhum dos dois, não há botão.
 *
 * O modo não é gravado: vale só em memória e volta para a música quando a rota acaba.
 *
 * A imagem troca na hora quando muda a manobra ou a rua; quando só a distância
 * diminui, no máximo a cada [DISTANCE_REFRESH_MS], para o painel não redesenhar a capa
 * a cada metro.
 */
object PanelNavigation {
    private const val TAG = "PanelNavigation"
    private const val CARD_SIZE = 320
    private const val DISTANCE_REFRESH_MS = 5_000L

    /** O que o botão mostra; `null` = sem botão. */
    data class ButtonState(val showingNavigation: Boolean, val canToggle: Boolean)

    private data class Card(
        @DrawableRes val iconRes: Int,
        val phoneImage: String?,
        val distance: String,
        val road: String,
    ) {
        /** Manobra e rua: mudou, a imagem troca na hora. */
        val signature: List<Any?> get() = listOf(iconRes, phoneImage?.hashCode(), road)
    }

    private val requestedNavigation = MutableStateFlow(false)
    private val _button = MutableStateFlow<ButtonState?>(null)
    val button: StateFlow<ButtonState?> = _button.asStateFlow()

    // Uma thread só: a espera da distância e a coleta mexem nas mesmas variáveis.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    @Volatile private var started = false

    /** Chamado uma vez pela sessão de mídia, que vive o processo inteiro. */
    fun start(context: Context, media: OalMediaSessionManager) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        val app = context.applicationContext
        scope.launch {
            var shown: Card? = null
            var shownAt = 0L
            var pending: Job? = null
            combine(
                ClusterNavigationState.state,
                CarPlayRouteGuidance.current,
                media.hasMusic,
                requestedNavigation,
            ) { aa, carPlay, hasMusic, requested ->
                val card = carPlay?.let(::cardFor) ?: aa?.let(::cardFor)
                if (card == null && requested) requestedNavigation.value = false
                val showNavigation = card != null && (requested || !hasMusic)
                _button.value = if (card == null && !hasMusic) null
                else ButtonState(showNavigation, canToggle = card != null && hasMusic)
                if (showNavigation) card else null
            }.collect { card ->
                if (card == null) {
                    pending?.cancel()
                    pending = null
                    if (shown != null) {
                        shown = null
                        media.hideNavigationCard()
                        OalLog.i(TAG, "painel: volta para a música")
                    }
                    return@collect
                }
                val previous = shown
                if (previous == card) {
                    pending?.cancel()
                    pending = null
                    return@collect
                }
                val sinceShown = SystemClock.elapsedRealtime() - shownAt
                if (previous == null || previous.signature != card.signature || sinceShown >= DISTANCE_REFRESH_MS) {
                    pending?.cancel()
                    pending = null
                    if (previous == null) OalLog.i(TAG, "painel: mostra a navegação")
                    shown = card
                    shownAt = SystemClock.elapsedRealtime()
                    show(app, media, card)
                } else {
                    // Só a distância mudou: a última vale quando der o tempo.
                    pending?.cancel()
                    pending = launch {
                        delay(DISTANCE_REFRESH_MS - sinceShown)
                        shown = card
                        shownAt = SystemClock.elapsedRealtime()
                        show(app, media, card)
                    }
                }
            }
        }
    }

    /** O toque no botão; só faz algo quando há música e navegação ao mesmo tempo. */
    fun toggle() {
        val state = _button.value ?: return
        if (!state.canToggle) return
        requestedNavigation.value = !state.showingNavigation
    }

    private fun show(context: Context, media: OalMediaSessionManager, card: Card) {
        val bitmap = runCatching { render(context, card) }.getOrElse {
            OalLog.w(TAG, "cartão de navegação não desenhado: ${it.message}")
            return
        }
        media.showNavigationCard(
            title = card.distance.ifBlank { " " },
            subtitle = card.road.ifBlank { " " },
            bitmap = bitmap,
            key = listOf(card.signature, card.distance).hashCode(),
        )
    }

    private fun cardFor(maneuver: ManeuverState) = Card(
        iconRes = ManeuverIconRenderer.drawableForManeuver(maneuver.type),
        phoneImage = maneuver.navImageBase64,
        distance = maneuver.formattedDistance,
        road = maneuver.roadName ?: maneuver.cue ?: maneuver.currentRoad.orEmpty(),
    )

    private fun cardFor(route: Iap2RouteGuidance.Snapshot) = Card(
        iconRes = appleManeuverIcon(route.appleType),
        phoneImage = null,
        distance = com.leaplink.app.navigation.DistanceFormatter.format(
            route.distanceMeters, unitPref = ClusterNavigationState.distanceUnits),
        road = route.road,
    )

    /** O desenho da Apple para cada RouteGuidanceManeuverType; as rotatórias 28–46 usam a entrada. */
    @DrawableRes
    internal fun appleManeuverIcon(type: Int): Int = when (type) {
        1 -> R.drawable.cp_maneuver_01_left_turn
        2 -> R.drawable.cp_maneuver_02_right_turn
        3 -> R.drawable.cp_maneuver_03_straight_ahead
        4 -> R.drawable.cp_maneuver_04_uturn
        5 -> R.drawable.cp_maneuver_05_follow_road
        6, in 28..46 -> R.drawable.cp_maneuver_06_enter_roundabout
        7 -> R.drawable.cp_maneuver_07_exit_roundabout
        8 -> R.drawable.cp_maneuver_08_off_ramp
        9 -> R.drawable.cp_maneuver_09_on_ramp
        10 -> R.drawable.cp_maneuver_10_arrive_end_of_navigation
        11 -> R.drawable.cp_maneuver_11_start_route
        12 -> R.drawable.cp_maneuver_12_arrive_at_destination
        13 -> R.drawable.cp_maneuver_13_keep_left
        14 -> R.drawable.cp_maneuver_14_keep_right
        15 -> R.drawable.cp_maneuver_15_enter_ferry
        16 -> R.drawable.cp_maneuver_16_exit_ferry
        17 -> R.drawable.cp_maneuver_17_change_ferry
        18 -> R.drawable.cp_maneuver_18_start_route_with_uturn
        19 -> R.drawable.cp_maneuver_19_uturn_at_roundabout
        20 -> R.drawable.cp_maneuver_20_left_turn_at_end
        21 -> R.drawable.cp_maneuver_21_right_turn_at_end
        22 -> R.drawable.cp_maneuver_22_highway_off_ramp_left
        23 -> R.drawable.cp_maneuver_23_highway_off_ramp_right
        24 -> R.drawable.cp_maneuver_24_arrive_at_destination_left
        25 -> R.drawable.cp_maneuver_25_arrive_at_destination_right
        26 -> R.drawable.cp_maneuver_26_uturn_when_possible
        27 -> R.drawable.cp_maneuver_27_arrive_end_of_directions
        47 -> R.drawable.cp_maneuver_47_sharp_left_turn
        48 -> R.drawable.cp_maneuver_48_sharp_right_turn
        49 -> R.drawable.cp_maneuver_49_slight_left_turn
        50 -> R.drawable.cp_maneuver_50_slight_right_turn
        51 -> R.drawable.cp_maneuver_51_change_highway
        52 -> R.drawable.cp_maneuver_52_change_highway_left
        53 -> R.drawable.cp_maneuver_53_change_highway_right
        else -> R.drawable.cp_maneuver_00_no_turn
    }

    /** Fundo escuro, a seta branca em cima e a distância embaixo, para quando o painel só mostra a capa. */
    private fun render(context: Context, card: Card): Bitmap {
        val bitmap = Bitmap.createBitmap(CARD_SIZE, CARD_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(0x10, 0x1A, 0x20))
        val iconArea = Rect(60, 24, CARD_SIZE - 60, 224)

        val phone = card.phoneImage?.let {
            runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull()
                ?.let { bytes -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
        }
        if (phone != null) {
            canvas.drawBitmap(phone, null, fit(phone.width, phone.height, iconArea), Paint(Paint.FILTER_BITMAP_FLAG))
            phone.recycle()
        } else {
            val drawable = ContextCompat.getDrawable(context, card.iconRes)?.mutate()
            if (drawable != null) {
                val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: iconArea.width()
                val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: iconArea.height()
                drawable.bounds = fit(w, h, iconArea)
                drawable.draw(canvas)
            }
        }

        if (card.distance.isNotBlank()) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                typeface = Typeface.DEFAULT_BOLD
                textSize = 60f
            }
            while (paint.measureText(card.distance) > CARD_SIZE - 32 && paint.textSize > 24f) paint.textSize -= 4f
            canvas.drawText(card.distance, CARD_SIZE / 2f, 290f, paint)
        }
        return bitmap
    }

    private fun fit(width: Int, height: Int, area: Rect): Rect {
        val scale = minOf(area.width().toFloat() / width, area.height().toFloat() / height)
        val w = (width * scale).toInt()
        val h = (height * scale).toInt()
        val left = area.left + (area.width() - w) / 2
        val top = area.top + (area.height() - h) / 2
        return Rect(left, top, left + w, top + h)
    }
}
