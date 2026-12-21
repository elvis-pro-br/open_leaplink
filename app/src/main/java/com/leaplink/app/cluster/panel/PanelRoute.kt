package com.leaplink.app.cluster.panel

import androidx.annotation.DrawableRes
import com.leaplink.app.cluster.ClusterNavigationState
import com.leaplink.app.media.PanelNavigation
import com.leaplink.app.navigation.DistanceFormatter
import com.leaplink.app.navigation.ManeuverIconRenderer
import com.leaplink.app.navigation.ManeuverState
import com.leaplink.app.navigation.ManeuverType
import com.leaplink.app.transport.usb.carplay.CarPlayRouteGuidance
import com.leaplink.app.transport.usb.carplay.iap2.Iap2RouteGuidance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * A próxima manobra para a tela "Navegação" do painel do motorista, igual para os dois
 * protocolos: o Android Auto pelo NavigationStatus ([ClusterNavigationState]) e o CarPlay
 * pelo iAP2 RouteGuidance ([CarPlayRouteGuidance]). `null` sem rota.
 */
object PanelRoute {
    /** Uma faixa: as direções que ela permite, em graus (0 em frente, negativo à esquerda). */
    data class Lane(val anglesDeg: List<Int>, val recommended: Boolean)

    data class Route(
        @DrawableRes val icon: Int,
        /** "350 m", "1,2 km". */
        val distance: String,
        val road: String,
        /** Número da saída na rotatória, quando o celular diz. */
        val roundaboutExit: Int? = null,
        val lanes: List<Lane> = emptyList(),
        val remainingSeconds: Long? = null,
        val remainingMeters: Long? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val route: StateFlow<Route?> = combine(
        ClusterNavigationState.state,
        CarPlayRouteGuidance.current,
        CarPlayRouteGuidance.lanes,
    ) { androidAuto, carPlay, carPlayLanes ->
        androidAuto?.let(::fromAndroidAuto) ?: carPlay?.let { snapshot ->
            fromCarPlay(snapshot, carPlayLanes.map { Lane(it.anglesDeg, it.recommended) })
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private fun fromAndroidAuto(m: ManeuverState) = Route(
        icon = ManeuverIconRenderer.drawableForManeuver(m.type),
        distance = m.formattedDistance,
        road = m.roadName.orEmpty(),
        roundaboutExit = m.roundaboutExitNumber?.takeIf {
            it > 0 && m.type in setOf(ManeuverType.ROUNDABOUT_ENTER, ManeuverType.ROUNDABOUT_ENTER_AND_EXIT_CW,
                ManeuverType.ROUNDABOUT_ENTER_AND_EXIT_CCW, ManeuverType.ROUNDABOUT_EXIT)
        },
        lanes = m.lanes.orEmpty().map { lane ->
            Lane(lane.directions.map { laneAngle(it.shape) }, lane.directions.any { it.highlighted })
        },
        remainingSeconds = m.timeToArrivalSeconds?.takeIf { it >= 0 },
        remainingMeters = m.destDistanceMeters?.takeIf { it >= 0 }?.toLong(),
    )

    private fun fromCarPlay(s: Iap2RouteGuidance.Snapshot, lanes: List<Lane>) = Route(
        icon = PanelNavigation.appleManeuverIcon(s.appleType),
        distance = DistanceFormatter.format(s.distanceMeters, unitPref = ClusterNavigationState.distanceUnits),
        road = s.road,
        // Na Apple as rotatórias 28 a 46 já trazem a saída: 28 é a primeira.
        roundaboutExit = (s.appleType - 27).takeIf { s.appleType in 28..46 },
        lanes = lanes,
        remainingSeconds = PanelManeuvers.timeRemainingSeconds,
        remainingMeters = PanelManeuvers.distanceRemainingMeters,
    )

    /** A direção de uma faixa do Android Auto em graus, como o iAP2 manda as do CarPlay. */
    internal fun laneAngle(shape: String): Int = when (shape) {
        "slight_left" -> -45
        "normal_left" -> -90
        "sharp_left" -> -135
        "u_turn_left" -> -180
        "slight_right" -> 45
        "normal_right" -> 90
        "sharp_right" -> 135
        "u_turn_right" -> 180
        else -> 0
    }
}
