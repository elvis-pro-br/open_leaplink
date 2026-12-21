package com.leaplink.app.diagnostics.system

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import com.leaplink.app.diagnostics.OalLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * "A seta de navegação chega ao painel pelo caminho do mapa nativo?" — o teste.
 *
 * O mapa da LeapOS (`com.neusoft.na.navigation`) manda a manobra ao painel como JSON
 * pelo AIDL `IAutoSdkService` do `com.leapmotor.autosdk.server`, que repassa ao
 * CarControl e daí ao painel por SOME/IP (eventos 3001 manobra, 3003 faixas). A
 * permissão do serviço é de nível normal e ele não confere quem chama; ver
 * `docs/CARPLAY-PAINEL-MANOBRAS.md`, passo 3c.
 *
 * Isto liga ao serviço por Binder bruto e toca uma rota de mentira de ~30 s:
 * direita em 300 m, esquerda em 200 m, rotatória, chegada. No fim manda o JSON
 * "sem navegação" (números -1, textos vazios), como o Neusoft faz ao parar. Também
 * manda o mesmo evento à SmartDock, como o Neusoft.
 *
 * Só por botão, com o carro parado. Com o mapa nativo em rota, vale quem escreve
 * por último.
 */
object ClusterNaviProbe {
    private const val TAG = "ClusterNaviProbe"
    private const val PACKAGE = "com.leapmotor.autosdk.server"
    private const val ACTION = "com.leapmotor.autosdk.server.action.AUTOSDK_SERVICE"
    private const val DESCRIPTOR = "com.leapmotor.autosdk.server.IAutoSdkService"
    private const val TX_SET_NAVI_INFO = 14
    private const val TX_SET_LANE_INFO = 15
    private const val SMART_DOCK_ACTION = "com.leapmotor.autonavi.action.SMARTDOCKER"

    // Códigos do `NaviInfo.TURN_TYPE_*` do Neusoft.
    private const val TURN_LEFT = 1
    private const val TURN_RIGHT = 2
    private const val ROUNDABOUT_RIGHT = 75
    private const val DESTINATION = 12

    private data class Step(val turn: Int, val meters: Int, val road: String, val lanes: IntArray?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    val running: Boolean get() = job?.isActive == true

    /** Começa a rota de teste. [onStatus] é chamado na thread de IO a cada passo. */
    fun start(context: Context, onStatus: (String) -> Unit) {
        if (running) return
        val app = context.applicationContext
        job = scope.launch {
            OalLog.i(TAG, "probe_version=1 event=start")
            val connection = bind(app)
            if (connection == null) {
                OalLog.w(TAG, "probe_version=1 event=bind_failed")
                onStatus("Painel: não ligou ao AutoSdk")
                return@launch
            }
            val (binder, conn) = connection
            var sent = 0
            var failed = 0
            try {
                for (step in route()) {
                    val ok = sendStep(app, binder, step)
                    if (ok) sent++ else failed++
                    onStatus("Painel: turn=${step.turn} ${step.meters} m · ok=$sent erro=$failed")
                    delay(1_000)
                }
            } finally {
                val cleared = transactString(binder, TX_SET_NAVI_INFO, clearedNaviJson())
                transactString(binder, TX_SET_LANE_INFO, laneJson(null))
                sendSmartDock(app, null)
                OalLog.i(TAG, "probe_version=1 event=end sent=$sent failed=$failed cleared=$cleared")
                onStatus("Painel: fim · ok=$sent erro=$failed${if (cleared) "" else " · limpar falhou"}")
                runCatching { app.unbindService(conn) }
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    private fun route(): List<Step> = buildList {
        for (m in 300 downTo 0 step 30) add(Step(TURN_RIGHT, m, "Rua LeapLink", intArrayOf(0, 0, 2)))
        for (m in 200 downTo 0 step 25) add(Step(TURN_LEFT, m, "Avenida Teste", intArrayOf(1, 0, 0)))
        for (m in 150 downTo 0 step 30) add(Step(ROUNDABOUT_RIGHT, m, "Rotatória", null))
        for (m in 50 downTo 0 step 25) add(Step(DESTINATION, m, "Destino", null))
    }

    private fun sendStep(context: Context, binder: IBinder, step: Step): Boolean {
        val navi = naviJson(step)
        val ok = transactString(binder, TX_SET_NAVI_INFO, navi)
        val laneOk = transactString(binder, TX_SET_LANE_INFO, laneJson(step.lanes))
        sendSmartDock(context, step)
        OalLog.i(TAG, "probe_version=1 event=step turn=${step.turn} m=${step.meters} navi=$ok lane=$laneOk json=$navi")
        return ok
    }

    private fun naviJson(step: Step): String {
        val totalMeters = step.meters + 1_200
        val minutes = (totalMeters / 500).coerceAtLeast(1)
        return JSONObject().apply {
            put("distance", step.meters.toLong())
            put("distanceDescription", "${step.meters}m")
            put("distanceNumDescription", step.meters.toString())
            put("distanceUnitDescription", "m")
            put("turnstate", step.turn)
            put("road", step.road)
            put("time", minutes * 60L)
            put("timeDescription", "$minutes min")
            put("totaldistance", totalMeters.toLong())
            put("totalDistanceDescription", "%.1fkm".format(totalMeters / 1000.0))
            put("totalDistanceNumDescription", "%.1f".format(totalMeters / 1000.0))
            put("totalDistanceUnitDescription", "km")
            put("nextturnstate", -1)
            put("nextdistance", -1)
            put("nextDistanceDescription", "")
            put("nextDistanceNumDescription", "")
            put("nextDistanceUnitDescription", "")
        }.toString()
    }

    private fun clearedNaviJson(): String = JSONObject().apply {
        put("distance", -1); put("distanceDescription", ""); put("distanceNumDescription", "")
        put("distanceUnitDescription", ""); put("turnstate", -1); put("road", "")
        put("time", -1); put("timeDescription", ""); put("totaldistance", -1)
        put("totalDistanceDescription", ""); put("totalDistanceNumDescription", "")
        put("totalDistanceUnitDescription", ""); put("nextturnstate", -1); put("nextdistance", -1)
        put("nextDistanceDescription", ""); put("nextDistanceNumDescription", "")
        put("nextDistanceUnitDescription", "")
    }.toString()

    /** Mesmo formato do Neusoft: seis listas de `{lanestate}`; vazias apagam as faixas. */
    private fun laneJson(lanes: IntArray?): String {
        fun list(values: IntArray?) = JSONArray().apply {
            values?.forEach { put(JSONObject().put("lanestate", it)) }
        }
        return JSONObject().apply {
            put("backLane", list(lanes))
            put("frontLane", list(lanes))
            put("optimalLane", list(lanes))
            put("backExtenLane", list(null))
            put("frontExtenLane", list(null))
            put("extensionLane", list(null))
        }.toString()
    }

    private fun sendSmartDock(context: Context, step: Step?) {
        runCatching {
            val data = JSONObject().apply {
                put("isNavi", step != null)
                put("turnId", step?.turn ?: -1)
                put("nextCrossTurnId", -1)
                put("segmentRemainDist", step?.let { "${it.meters}m" } ?: "")
                put("nextRouteName", step?.road ?: "")
                put("nextCrossToSegmentDist", "")
                put("nextCrossRouteName", "")
                put("totalDist", step?.let { "%.1fkm".format((it.meters + 1_200) / 1000.0) } ?: "")
                put("totalTime", if (step != null) "3 min" else "")
                put("arriveTime", if (step != null) "3 min" else "")
            }
            val message = JSONObject().apply {
                put("api", "onEvent")
                put("origin", "com.leapmotor.adapter.navi.group")
                put("data", JSONObject().put("name", "EVENT_NAVI_INFO").put("data", data))
            }
            context.sendBroadcast(Intent(SMART_DOCK_ACTION).apply {
                putExtra("message", message.toString())
                putExtra("type", "response")
                putExtra("result", 0)
                putExtra("errorMessage", "")
                addFlags(352321536)
            })
        }.onFailure { OalLog.w(TAG, "probe_version=1 event=smartdock_failed error=${it.javaClass.simpleName}") }
    }

    private fun transactString(binder: IBinder, code: Int, value: String): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeString(value)
            binder.transact(code, data, reply, 0)
            reply.readException()
            true
        } catch (error: Exception) {
            OalLog.w(TAG, "probe_version=1 event=transact_failed code=$code error=${error.javaClass.simpleName}: ${error.message}")
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private suspend fun bind(context: Context): Pair<IBinder, ServiceConnection>? =
        withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine { cont ->
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        OalLog.i(TAG, "probe_version=1 event=connected component=$name")
                        if (service != null && cont.isActive) cont.resume(service to this)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        OalLog.w(TAG, "probe_version=1 event=disconnected")
                    }
                }
                val bound = try {
                    context.bindService(Intent(ACTION).setPackage(PACKAGE), connection, Context.BIND_AUTO_CREATE)
                } catch (error: SecurityException) {
                    OalLog.w(TAG, "probe_version=1 event=bind_denied error=${error.message}")
                    false
                }
                OalLog.i(TAG, "probe_version=1 event=bind bound=$bound")
                if (!bound) {
                    runCatching { context.unbindService(connection) }
                    cont.resume(null)
                }
                cont.invokeOnCancellation { runCatching { context.unbindService(connection) } }
            }
        }
}
