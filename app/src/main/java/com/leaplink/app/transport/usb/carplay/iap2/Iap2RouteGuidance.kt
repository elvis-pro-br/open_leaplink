package com.leaplink.app.transport.usb.carplay.iap2

// REVERSIVEL(cartao-navegacao-painel): arquivo novo, apagar para reverter.

/**
 * A próxima manobra do iPhone, montada a partir do Route Guidance do iAP2: o
 * RouteGuidanceUpdate (0x5201) diz o estado da rota, a distância até a manobra e qual
 * manobra é a atual; o RouteGuidanceManeuverUpdate (0x5202) descreve cada manobra uma
 * vez, por índice, e não é reenviado.
 *
 * Recorte do `BydHudRouteState` do DiPlay: só o que o cartão do painel usa.
 */
class Iap2RouteGuidance {

    /** A manobra atual. [appleType] é o RouteGuidanceManeuverType da Apple (0–53). */
    data class Snapshot(
        val appleType: Int,
        /** 1 = mão inglesa (dirige-se pela esquerda). */
        val drivingSide: Int,
        val distanceMeters: Int,
        val road: String,
    )

    private data class Maneuver(val type: Int, val drivingSide: Int, val afterRoad: String)

    /** Uma faixa: as direções que ela permite, em graus (0 em frente), e se é a indicada. */
    data class Lane(val anglesDeg: List<Int>, val recommended: Boolean)

    private val maneuvers = mutableMapOf<Int, Maneuver>()
    /** Conjuntos de faixas pelo índice do 0x5204; o 0x5201 diz qual vale agora. */
    private val laneSets = mutableMapOf<Int, List<Lane>>()
    private var laneSetCount = 0
    private var currentLaneSet = -1
    private var lanesShowing = false
    private var lastLaneSignature: String? = null

    /** As faixas da manobra atual, quando o iPhone as mostra; vazio senão. */
    fun lanes(): List<Lane> =
        if (!lanesShowing || currentLaneSet < 0) emptyList() else laneSets[currentLaneSet].orEmpty()
    private var routeActive = false
    private var activeIndex = -1
    private var distanceMeters = 0
    private var currentRoad = ""

    /** O retrato novo, ou `null` se a mensagem não é de rota. [cleared] diz que a rota acabou. */
    fun observe(frame: Iap2Frame): Result? = runCatching {
        when (frame.messageId) {
            ROUTE_GUIDANCE_UPDATE -> parseRouteUpdate(Iap2BodyReader.of(frame))
            ROUTE_GUIDANCE_MANEUVER_UPDATE -> parseManeuverUpdate(Iap2BodyReader.of(frame))
            LANE_GUIDANCE_INFORMATION -> parseLaneUpdate(Iap2BodyReader.of(frame))
            else -> null
        }
    }.getOrNull()

    data class Result(val snapshot: Snapshot?, val cleared: Boolean)

    fun current(): Snapshot? {
        if (!routeActive || activeIndex < 0) return null
        val maneuver = maneuvers[activeIndex] ?: return null
        return Snapshot(
            appleType = maneuver.type,
            drivingSide = maneuver.drivingSide,
            distanceMeters = distanceMeters,
            // A rua para onde se vira é o assunto da manobra; sem ela, a atual.
            road = maneuver.afterRoad.ifEmpty { currentRoad },
        )
    }

    fun clear() {
        maneuvers.clear()
        routeActive = false
        activeIndex = -1
        distanceMeters = 0
        currentRoad = ""
        laneSets.clear()
        laneSetCount = 0
        currentLaneSet = -1
        lanesShowing = false
    }

    private fun parseRouteUpdate(body: Iap2BodyReader): Result {
        // Tamanhos tolerantes em tudo: o Waze no CarPlay não chegava a nenhuma manobra
        // (teste89), e um campo com tamanho diferente do esperado num leitor estrito
        // descartava a mensagem inteira.
        val state = tolerant(body, STATE) { body.optionalUnsigned(STATE)?.toInt() }
        tolerant(body, CURRENT_ROAD) { body.optionalString(CURRENT_ROAD) }?.let { currentRoad = it.trim() }
        tolerant(body, DISTANCE_TO_MANEUVER) { body.optionalUnsigned(DISTANCE_TO_MANEUVER) }?.let {
            distanceMeters = it.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        }
        // Só NoRouteSet (0) e Arrived (2) encerram a rota.
        if (state == 0 || state == 2) {
            clear()
            return Result(null, cleared = true)
        }
        if (state != null) routeActive = true
        // Faixas: lidas sem exigir tamanho e à parte, para um campo diferente do esperado
        // não derrubar a rota (teste89: um u16 estrito no 0x11 apagou todas as manobras).
        runCatching {
            body.optionalUnsigned(LANE_SET_INDEX)?.let { currentLaneSet = it.toInt() }
            body.optionalUnsigned(LANE_SET_COUNT)?.let { count ->
                if (count.toInt() != laneSetCount) laneSets.clear()
                laneSetCount = count.toInt()
            }
            body.optionalUnsigned(LANE_SHOWING)?.let { lanesShowing = it != 0L }
        }
        // A lista vazia aparece por alguns segundos ao recalcular: fica a manobra anterior.
        tolerant(body, MANEUVER_LIST) { maneuverList(body) }?.firstOrNull()?.let { first ->
            activeIndex = first
            routeActive = true
        }
        // Diagnóstico: rota ativa apontando uma manobra que o iPhone ainda não descreveu
        // (0x5202). Sem ela não há o que mostrar; o log diz se é isso.
        if (routeActive && activeIndex >= 0 && maneuvers[activeIndex] == null && missingReported != activeIndex) {
            missingReported = activeIndex
            com.leaplink.app.diagnostics.DiagnosticLog.i("carplay", "rota do iPhone: manobra $activeIndex na lista, sem " +
                "descrição (0x5202); conhecidas=${maneuvers.keys.sorted().take(8)} estado=$state")
        }
        return Result(current(), cleared = false)
    }

    private fun parseManeuverUpdate(body: Iap2BodyReader): Result {
        val index = tolerant(body, MANEUVER_INDEX) { body.optionalUnsigned(MANEUVER_INDEX)?.toInt() }
        val type = tolerant(body, MANEUVER_TYPE) { body.optionalUnsigned(MANEUVER_TYPE)?.toInt() }
        if (index != null && type != null) {
            maneuvers[index] = Maneuver(
                type = type,
                drivingSide = tolerant(body, MANEUVER_DRIVING_SIDE) { body.optionalUnsigned(MANEUVER_DRIVING_SIDE)?.toInt() } ?: 0,
                afterRoad = tolerant(body, MANEUVER_AFTER_ROAD) { body.optionalString(MANEUVER_AFTER_ROAD) }?.trim().orEmpty(),
            )
        }
        return Result(current(), cleared = false)
    }

    /** A lista de manobras (u16 em sequência); vazia é válida (recalculando). */
    private fun maneuverList(body: Iap2BodyReader): List<Int>? = body.optionalRaw(MANEUVER_LIST)?.let { raw ->
        raw.toList().chunked(2).filter { it.size == 2 }.map { (hi, lo) -> ((hi.toInt() and 0xff) shl 8) or (lo.toInt() and 0xff) }
    }

    private val reportedFields = mutableSetOf<Int>()
    private var missingReported = -1

    /** Lê um campo sem deixar um formato inesperado derrubar o resto; registra a primeira falha. */
    private fun <T> tolerant(body: Iap2BodyReader, id: Int, read: () -> T?): T? = runCatching(read).getOrElse { error ->
        if (reportedFields.add(id)) {
            com.leaplink.app.diagnostics.DiagnosticLog.w("carplay", "rota do iPhone: campo 0x%02x ignorado (%s, %d bytes)".format(
                id, error.javaClass.simpleName, body.optionalRaw(id)?.size ?: -1))
        }
        null
    }

    /**
     * LaneGuidanceInformation (0x5204): um conjunto de faixas por mensagem, pelo índice
     * (campo 1), com um grupo por faixa (campo 2). Cada grupo, visto no carro com o Waze
     * (teste89, 23/10/2026): 0 = posição da faixa, 1 = estado (2 na faixa indicada, 0 nas
     * outras), 2 e 3 = direções em graus como int16 (0 em frente, 90 à direita, -90 à
     * esquerda, -180 retorno). O cru de cada combinação nova continua no log.
     */
    private fun parseLaneUpdate(body: Iap2BodyReader): Result {
        val present = (0..8).filter { body.has(it) }
        val signature = present.joinToString(",") { id -> "$id:${body.all(id).joinToString("/") { it.payload.size.toString() }}" }
        if (signature != lastLaneSignature) {
            lastLaneSignature = signature
            com.leaplink.app.diagnostics.DiagnosticLog.i("carplay", "faixas do iPhone (0x5204): " +
                present.joinToString(" ") { id ->
                    "$id=" + body.all(id).joinToString("/") { p -> p.payload.joinToString("") { "%02x".format(it) } }
                })
        }
        val index = body.optionalUnsigned(LANE_SET)?.toInt() ?: return Result(current(), cleared = false)
        val lanes = body.groups(LANE_ENTRY).mapNotNull { lane ->
            runCatching {
                val position = lane.optionalUnsigned(ENTRY_POSITION)?.toInt() ?: 0
                val angles = (lane.signedShorts(ENTRY_ANGLE) + lane.signedShorts(ENTRY_EXTRA_ANGLE))
                    .filter { it in -180..180 }.distinct()
                position to Lane(angles.ifEmpty { listOf(0) }, recommended = (lane.optionalUnsigned(ENTRY_STATUS) ?: 0L) > 0L)
            }.getOrNull()
        }.sortedBy { it.first }.map { it.second }
        laneSets[index] = lanes
        return Result(current(), cleared = false)
    }

    companion object {
        const val ROUTE_GUIDANCE_UPDATE = 0x5201
        const val LANE_GUIDANCE_INFORMATION = 0x5204

        // 0x5201: faixas
        private const val LANE_SET_INDEX = 0x10
        private const val LANE_SET_COUNT = 0x11
        private const val LANE_SHOWING = 0x12

        // 0x5204
        private const val LANE_SET = 0x01
        private const val LANE_ENTRY = 0x02
        // Dentro de cada faixa (grupo 0x02)
        private const val ENTRY_POSITION = 0x00
        private const val ENTRY_STATUS = 0x01
        private const val ENTRY_ANGLE = 0x02
        private const val ENTRY_EXTRA_ANGLE = 0x03
        const val ROUTE_GUIDANCE_MANEUVER_UPDATE = 0x5202

        // 0x5201
        private const val STATE = 0x01
        private const val CURRENT_ROAD = 0x03
        private const val DISTANCE_TO_MANEUVER = 0x0a
        private const val MANEUVER_LIST = 0x0d

        // 0x5202
        private const val MANEUVER_INDEX = 0x01
        private const val MANEUVER_TYPE = 0x03
        private const val MANEUVER_AFTER_ROAD = 0x04
        private const val MANEUVER_DRIVING_SIDE = 0x08
    }
}
