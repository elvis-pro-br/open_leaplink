package com.leaplink.app.cluster.panel

import android.os.SystemClock
import com.leaplink.app.diagnostics.cluster.ClusterAutoSdkLink
import com.leaplink.app.navigation.ManeuverType
import com.leaplink.app.transport.usb.carplay.CarPlayRouteGuidance
import com.leaplink.app.transport.usb.carplay.iap2.Iap2BodyReader
import com.leaplink.app.transport.usb.carplay.iap2.Iap2Frame
import com.leaplink.app.transport.usb.carplay.iap2.Iap2RouteGuidance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * As manobras do CarPlay no cartão nativo do painel: a rota do iPhone (iAP2
 * RouteGuidance, lida pelo [CarPlayRouteGuidance]) vira o JSON da transação 14 do
 * AutoSDK, no mesmo formato da navegação Neusoft. O painel desenha a seta, a
 * distância, a rua, o tempo e a distância restantes (teste53: o cartão sobre o mapa e
 * a seta do centro mudam com a transação 14).
 *
 * Só durante o mapa no painel ([PanelMapController]). Ao parar, manda o JSON "sem
 * navegação" (números -1, textos vazios) e apaga as faixas, como o Neusoft.
 */
object PanelManeuvers {
    private const val MIN_DISTANCE_INTERVAL_MS = 1_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var link: ClusterAutoSdkLink? = null
    private var sentAny = false
    private var lastKey: Pair<Int, String>? = null
    private var lastSentAt = 0L

    // Tempo e distância até o destino, do RouteGuidanceUpdate (0x5201, campos 6 e 7).
    @Volatile private var timeRemainingSec: Long = -1
    @Volatile private var distanceRemainingM: Long = -1
    @Volatile private var loggedTotals = false

    /** Tempo até o destino no CarPlay, em segundos; `null` sem rota. Para a tela "Navegação". */
    val timeRemainingSeconds: Long? get() = timeRemainingSec.takeIf { it >= 0 }
    /** Distância até o destino no CarPlay, em metros; `null` sem rota. */
    val distanceRemainingMeters: Long? get() = distanceRemainingM.takeIf { it >= 0 }

    /**
     * A tela "Navegação" do LeapLink está à frente no painel: as setas iam aparecer duas
     * vezes. Enquanto vale, o cartão nativo fica limpo; ao sair, volta com a manobra atual.
     */
    @Volatile private var suppressed = false
    /** Qual fonte [job] acompanha, para reenviar a manobra ao sair de [suppressed]. */
    @Volatile private var followingAndroidAuto = false

    fun setSuppressed(value: Boolean) = synchronized(this) {
        if (suppressed == value) return@synchronized
        suppressed = value
        val target = link ?: return@synchronized
        if (value) {
            clearJob?.cancel()
            clearJob = null
            if (sentAny) target.sendNavigation(clearedNaviJson(), emptyLanesJson(), "tela de navegação do LeapLink à frente")
            sentAny = false
            lastKey = null
        } else {
            lastKey = null
            lastSentAt = 0L
            if (followingAndroidAuto) onAndroidAuto(com.leaplink.app.cluster.ClusterNavigationState.state.value)
            else onSnapshot(CarPlayRouteGuidance.current.value)
        }
    }

    /** Os canais iAP2 entregam aqui todo quadro; só o 0x5201 interessa. */
    fun observeRouteTotals(frame: Iap2Frame) {
        if (frame.messageId != Iap2RouteGuidance.ROUTE_GUIDANCE_UPDATE) return
        runCatching {
            val body = Iap2BodyReader.of(frame)
            val state = body.optionalU8(STATE)
            if (state == 0 || state == 2) {
                timeRemainingSec = -1
                distanceRemainingM = -1
                return
            }
            body.optionalRaw(TIME_REMAINING)?.let(::unsigned)?.takeIf { it in 0..MAX_SECONDS }?.let { timeRemainingSec = it }
            body.optionalRaw(DISTANCE_REMAINING)?.let(::unsigned)?.takeIf { it in 0..MAX_METERS }?.let { distanceRemainingM = it }
            noteFields(body)
        }
    }

    /**
     * Quais campos do 0x5201 o app de navegação manda, quando muda. O Google Maps chegou
     * com a distância até a manobra sempre 0 (teste55): isto mostra se ele manda o 0x0a
     * ou só o texto (0x0b) e a unidade (0x0c).
     */
    private fun noteFields(body: Iap2BodyReader) {
        val target = link ?: return
        val present = (0..0x14).filter { body.has(it) }
        val signature = present.joinToString(",") { "0x%02x".format(it) }
        if (signature == lastFieldSignature) return
        lastFieldSignature = signature
        val details = present.joinToString(" ") { id ->
            val raw = body.optionalRaw(id) ?: ByteArray(0)
            when (id) {
                0x03, 0x04, 0x08, 0x0b -> "0x%02x=\"%s\"".format(id, body.optionalString(id).orEmpty().take(24))
                else -> "0x%02x=%s".format(id, if (raw.size in 1..8) unsigned(raw)?.toString() ?: "?" else "${raw.size}B")
            }
        }
        target.note("rota do iPhone (0x5201): $details")
    }

    @Volatile private var lastFieldSignature: String? = null
    private var clearJob: Job? = null
    private const val CLEAR_DELAY_MS = 3_000L

    private fun unsigned(bytes: ByteArray): Long? {
        if (bytes.isEmpty() || bytes.size > 8) return null
        var value = 0L
        for (b in bytes) value = (value shl 8) or (b.toLong() and 0xff)
        return value.takeIf { it >= 0 }
    }

    fun start(sessionLink: ClusterAutoSdkLink) {
        synchronized(this) {
            stopLocked(sendClear = false)
            link = sessionLink
            sentAny = false
            lastKey = null
            loggedTotals = false
            // Restante da viagem anterior não vale para a sessão nova.
            timeRemainingSec = -1
            distanceRemainingM = -1
            followingAndroidAuto = false
            job = scope.launch {
                CarPlayRouteGuidance.current.collect { snapshot -> onSnapshot(snapshot) }
            }
        }
    }

    private fun onSnapshot(snapshot: Iap2RouteGuidance.Snapshot?): Unit = synchronized(this) {
        val target = link ?: return
        if (suppressed) return
        if (snapshot == null) {
            // O iPhone some com a manobra por instantes ao recalcular (teste55: "rota
            // encerrada" e manobra nova 0,5 s depois, o cartão piscando). Só limpa se
            // continuar sem manobra por [CLEAR_DELAY_MS], como o DiPlay.
            if (sentAny && clearJob == null) {
                clearJob = scope.launch {
                    kotlinx.coroutines.delay(CLEAR_DELAY_MS)
                    synchronized(this@PanelManeuvers) {
                        clearJob = null
                        val current = link ?: return@synchronized
                        if (sentAny) {
                            current.sendNavigation(clearedNaviJson(), emptyLanesJson(), "rota encerrada no iPhone")
                            sentAny = false
                            lastKey = null
                        }
                    }
                }
            }
            return
        }
        clearJob?.cancel()
        clearJob = null
        val turn = neusoftTurn(snapshot.appleType, snapshot.drivingSide)
        val key = turn to snapshot.road
        val now = SystemClock.elapsedRealtime()
        val changed = key != lastKey
        if (!changed && now - lastSentAt < MIN_DISTANCE_INTERVAL_MS) return
        val json = naviJson(turn, snapshot.distanceMeters.toLong(), snapshot.road, timeRemainingSec, distanceRemainingM)
        val reason = if (changed) {
            "manobra Apple ${snapshot.appleType} → Neusoft $turn, ${snapshot.distanceMeters} m, rua=\"${snapshot.road}\"" +
                if (!loggedTotals) " (restante: ${timeRemainingSec}s, ${distanceRemainingM}m)" else ""
        } else null
        if (!loggedTotals && timeRemainingSec >= 0) loggedTotals = true
        target.sendNavigation(json, if (!sentAny) emptyLanesJson() else null, reason)
        sentAny = true
        lastKey = key
        lastSentAt = now
    }

    /**
     * Android Auto: as manobras do NavigationStatus (já lidas para o painel antigo em
     * [com.leaplink.app.cluster.ClusterNavigationState]) no mesmo cartão.
     */
    fun startAndroidAuto(sessionLink: ClusterAutoSdkLink) {
        synchronized(this) {
            stopLocked(sendClear = false)
            link = sessionLink
            sentAny = false
            lastKey = null
            loggedTotals = false
            // Restante da viagem anterior não vale para a sessão nova.
            timeRemainingSec = -1
            distanceRemainingM = -1
            followingAndroidAuto = true
            job = scope.launch {
                com.leaplink.app.cluster.ClusterNavigationState.state.collect { maneuver -> onAndroidAuto(maneuver) }
            }
        }
    }

    private fun onAndroidAuto(maneuver: com.leaplink.app.navigation.ManeuverState?): Unit = synchronized(this) {
        val target = link ?: return
        if (suppressed) return
        if (maneuver == null) {
            scheduleClearLocked("rota encerrada no Android Auto")
            return
        }
        clearJob?.cancel()
        clearJob = null
        val turn = neusoftTurn(maneuver.type)
        val road = maneuver.roadName.orEmpty()
        val key = turn to road
        val now = SystemClock.elapsedRealtime()
        val changed = key != lastKey
        if (!changed && now - lastSentAt < MIN_DISTANCE_INTERVAL_MS) return
        val meters = (maneuver.distanceMeters ?: -1).toLong()
        val timeSec = maneuver.timeToArrivalSeconds ?: -1L
        val totalMeters = (maneuver.destDistanceMeters ?: -1).toLong()
        val reason = if (changed) "manobra AA ${maneuver.type} → Neusoft $turn, $meters m, rua=\"$road\" " +
            "(restante: ${timeSec}s, ${totalMeters}m)" else null
        target.sendNavigation(naviJson(turn, meters, road, timeSec, totalMeters), if (!sentAny) emptyLanesJson() else null, reason)
        sentAny = true
        lastKey = key
        lastSentAt = now
    }

    private fun scheduleClearLocked(reason: String) {
        if (!sentAny || clearJob != null) return
        clearJob = scope.launch {
            kotlinx.coroutines.delay(CLEAR_DELAY_MS)
            synchronized(this@PanelManeuvers) {
                clearJob = null
                val current = link ?: return@synchronized
                if (sentAny) {
                    current.sendNavigation(clearedNaviJson(), emptyLanesJson(), reason)
                    sentAny = false
                    lastKey = null
                }
            }
        }
    }

    /** ManeuverType do Android Auto para o turnstate do Neusoft. */
    internal fun neusoftTurn(type: ManeuverType): Int {
        return when (type) {
            ManeuverType.TURN_LEFT, ManeuverType.ON_RAMP_LEFT, ManeuverType.OFF_RAMP_LEFT, ManeuverType.FORK_LEFT -> TURN_LEFT
            ManeuverType.TURN_RIGHT, ManeuverType.ON_RAMP_RIGHT, ManeuverType.OFF_RAMP_RIGHT, ManeuverType.FORK_RIGHT -> TURN_RIGHT
            ManeuverType.TURN_SLIGHT_LEFT, ManeuverType.KEEP_LEFT, ManeuverType.MERGE_LEFT, ManeuverType.ON_RAMP_SLIGHT_LEFT, ManeuverType.OFF_RAMP_SLIGHT_LEFT -> SLIGHT_LEFT
            ManeuverType.TURN_SLIGHT_RIGHT, ManeuverType.KEEP_RIGHT, ManeuverType.MERGE_RIGHT, ManeuverType.ON_RAMP_SLIGHT_RIGHT, ManeuverType.OFF_RAMP_SLIGHT_RIGHT -> SLIGHT_RIGHT
            ManeuverType.TURN_SHARP_LEFT, ManeuverType.ON_RAMP_SHARP_LEFT -> HARD_LEFT
            ManeuverType.TURN_SHARP_RIGHT, ManeuverType.ON_RAMP_SHARP_RIGHT -> HARD_RIGHT
            ManeuverType.U_TURN_LEFT, ManeuverType.U_TURN_RIGHT, ManeuverType.ON_RAMP_U_TURN_LEFT, ManeuverType.ON_RAMP_U_TURN_RIGHT -> TURN_UTURN
            ManeuverType.ROUNDABOUT_ENTER, ManeuverType.ROUNDABOUT_EXIT, ManeuverType.ROUNDABOUT_ENTER_AND_EXIT_CCW -> ROUNDABOUT_RIGHT
            ManeuverType.ROUNDABOUT_ENTER_AND_EXIT_CW -> ROUNDABOUT_LEFT
            ManeuverType.DESTINATION, ManeuverType.DESTINATION_STRAIGHT -> DESTINATION
            ManeuverType.DESTINATION_LEFT -> DESTINATION_LEFT
            ManeuverType.DESTINATION_RIGHT -> DESTINATION_RIGHT
            ManeuverType.FERRY, ManeuverType.FERRY_TRAIN -> FERRY
            else -> CONTINUE // UNKNOWN, DEPART, STRAIGHT, MERGE_UNSPECIFIED, NAME_CHANGE
        }
    }

    /** Fim do mapa no painel: limpa o cartão e as faixas, se algo foi mandado. */
    fun stop() = synchronized(this) { stopLocked(sendClear = true) }

    private fun stopLocked(sendClear: Boolean) {
        job?.cancel()
        job = null
        clearJob?.cancel()
        clearJob = null
        lastFieldSignature = null
        val target = link
        link = null
        if (sendClear && sentAny && target != null) {
            target.sendNavigation(clearedNaviJson(), emptyLanesJson(), "mapa do painel parado: limpar o cartão")
        }
        sentAny = false
    }

    /** RouteGuidanceManeuverType da Apple (0–53) para o turnstate do Neusoft (NaviInfo.TURN_TYPE_*). */
    internal fun neusoftTurn(appleType: Int, drivingSide: Int): Int {
        val leftHandTraffic = drivingSide == 1
        return when (appleType) {
            1, 20 -> TURN_LEFT
            2, 21 -> TURN_RIGHT
            4, 18, 26 -> TURN_UTURN
            6, in 28..46 -> if (leftHandTraffic) ROUNDABOUT_LEFT else ROUNDABOUT_RIGHT
            19 -> if (leftHandTraffic) LEFT_RING_UTURN else RIGHT_RING_UTURN
            10, 12, 27 -> DESTINATION
            24 -> DESTINATION_LEFT
            25 -> DESTINATION_RIGHT
            13, 22, 49, 52 -> SLIGHT_LEFT
            8, 14, 23, 50, 53 -> SLIGHT_RIGHT
            47 -> HARD_LEFT
            48 -> HARD_RIGHT
            15, 16, 17 -> FERRY
            else -> CONTINUE // 0, 3, 5, 7, 9, 11, 51: seguir
        }
    }

    internal fun naviJson(turn: Int, meters: Long, road: String, timeSec: Long, totalMeters: Long): String =
        JSONObject().apply {
            // Sem distância (-1: o AA não mandou o step_distance) o campo fica vazio;
            // "0m" diria "vire agora".
            val (num, unit) = if (meters >= 0) distanceParts(meters) else "" to ""
            put("distance", meters)
            put("distanceDescription", "$num$unit")
            put("distanceNumDescription", num)
            put("distanceUnitDescription", unit)
            put("turnstate", turn)
            put("road", road)
            put("time", timeSec)
            put("timeDescription", if (timeSec >= 0) timeText(timeSec) else "")
            put("totaldistance", totalMeters)
            if (totalMeters >= 0) {
                val (totalNum, totalUnit) = distanceParts(totalMeters)
                put("totalDistanceDescription", "$totalNum$totalUnit")
                put("totalDistanceNumDescription", totalNum)
                put("totalDistanceUnitDescription", totalUnit)
            } else {
                put("totalDistanceDescription", ""); put("totalDistanceNumDescription", ""); put("totalDistanceUnitDescription", "")
            }
            put("nextturnstate", -1)
            put("nextdistance", -1)
            put("nextDistanceDescription", "")
            put("nextDistanceNumDescription", "")
            put("nextDistanceUnitDescription", "")
        }.toString()

    /** Como o painel mostrou a rota de teste: "120m", "1,3km". */
    internal fun distanceParts(meters: Long): Pair<String, String> = when {
        meters < 1_000 -> ((meters / 10) * 10).toString() to "m"
        else -> String.format(Locale.forLanguageTag("pt-BR"), "%.1f", meters / 1000.0) to "km"
    }

    internal fun timeText(seconds: Long): String {
        val minutes = (seconds + 59) / 60
        return if (minutes < 60) "$minutes min" else "${minutes / 60} h ${minutes % 60} min"
    }

    internal fun clearedNaviJson(): String = JSONObject().apply {
        put("distance", -1); put("distanceDescription", ""); put("distanceNumDescription", "")
        put("distanceUnitDescription", ""); put("turnstate", -1); put("road", "")
        put("time", -1); put("timeDescription", ""); put("totaldistance", -1)
        put("totalDistanceDescription", ""); put("totalDistanceNumDescription", "")
        put("totalDistanceUnitDescription", ""); put("nextturnstate", -1); put("nextdistance", -1)
        put("nextDistanceDescription", ""); put("nextDistanceNumDescription", "")
        put("nextDistanceUnitDescription", "")
    }.toString()

    /** Seis listas vazias apagam as faixas (o iPhone manda faixas à parte; ainda não usadas). */
    internal fun emptyLanesJson(): String = JSONObject().apply {
        listOf("backLane", "frontLane", "optimalLane", "backExtenLane", "frontExtenLane", "extensionLane")
            .forEach { put(it, JSONArray()) }
    }.toString()

    // 0x5201
    private const val STATE = 0x01
    private const val TIME_REMAINING = 0x06
    private const val DISTANCE_REMAINING = 0x07
    private const val MAX_SECONDS = 48L * 3600
    private const val MAX_METERS = 5_000_000L

    // NaviInfo.TURN_TYPE_* do Neusoft.
    private const val TURN_LEFT = 1
    private const val TURN_RIGHT = 2
    private const val SLIGHT_LEFT = 3
    private const val SLIGHT_RIGHT = 4
    private const val HARD_LEFT = 5
    private const val HARD_RIGHT = 6
    private const val TURN_UTURN = 7
    private const val CONTINUE = 8
    private const val DESTINATION = 12
    private const val FERRY = 15
    private const val RIGHT_RING_UTURN = 24
    private const val LEFT_RING_UTURN = 34
    private const val DESTINATION_LEFT = 72
    private const val DESTINATION_RIGHT = 73
    private const val ROUNDABOUT_RIGHT = 75
    private const val ROUNDABOUT_LEFT = 76
}
