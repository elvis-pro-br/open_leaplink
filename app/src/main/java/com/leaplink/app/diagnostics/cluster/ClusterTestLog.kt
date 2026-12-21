package com.leaplink.app.diagnostics.cluster

import android.content.Context
import android.os.SystemClock
import com.leaplink.app.diagnostics.FileLogWriter
import com.leaplink.app.diagnostics.OalLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/**
 * O registro de cada tentativa do "Testar imagem no cluster".
 *
 * Cada tentativa tem um identificador e um arquivo próprio
 * (`cluster_test_<data>_<id>.log`) na pasta dos logs, que a exportação do
 * diagnóstico já leva junto. Cada linha traz a hora, o tempo desde o início da
 * tentativa e desde a etapa anterior. As mesmas linhas vão para o log do app
 * (tag `ClusterTest`).
 *
 * Os quatro resultados ficam separados de propósito, porque são coisas diferentes:
 * a solicitação aceita pelo Android, a Activity aberta no display escolhido, a
 * imagem desenhada pelo app e a imagem vista no painel, que só o usuário confirma.
 *
 * Nada de VIN, contas, tokens ou outro dado pessoal entra aqui.
 */
object ClusterTestLog {
    private const val TAG = "ClusterTest"
    private const val LAST_FILE = "cluster_test_last.json"

    /** O que o usuário viu no painel. */
    enum class Observation(val label: String) {
        APPEARED("Imagem apareceu"),
        NOT_APPEARED("Não apareceu"),
        OTHER_DISPLAY("Apareceu em outro display"),
    }

    data class Summary(
        val id: String,
        val startedAtMs: Long,
        val displayId: Int? = null,
        val displayReason: String = "",
        /** Resultado de isActivityStartAllowedOnDisplay, em texto. */
        val authorization: String? = null,
        /** startActivity voltou sem exceção. Não prova nada sobre a tela. */
        val launchAccepted: Boolean? = null,
        /** Display em que a Activity foi criada de fato. */
        val openedDisplayId: Int? = null,
        /** A view da imagem passou por onDraw: evidência de desenho no Android, não de imagem no painel. */
        val drawn: Boolean? = null,
        val drawDetail: String? = null,
        val closed: Boolean? = null,
        /** Teste C: estado da ligação ao AutoSDK; null quando o teste não a usa. */
        val autoSdk: String? = null,
        val observation: String? = null,
        val lastConfirmedStage: String = "início",
        val failure: String? = null,
    ) {
        val openedOnChosenDisplay: Boolean?
            get() = openedDisplayId?.let { displayId != null && it == displayId }
    }

    private class Attempt(val id: String, val file: File?, val startElapsed: Long) {
        @Volatile var lastElapsed = startElapsed
    }

    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "ClusterTestLog").apply { isDaemon = true } }
    private val attempts = HashMap<String, Attempt>()
    private val lock = Any()
    private var appContext: Context? = null

    private val mutableLast = MutableStateFlow<Summary?>(null)
    /** A última tentativa, inclusive de uma execução anterior do app. */
    val last: StateFlow<Summary?> = mutableLast.asStateFlow()

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        mutableLast.value = runCatching { File(context.filesDir, LAST_FILE).takeIf { it.isFile }?.readText()?.let(::fromJson) }
            .getOrNull()
    }

    /** Começa uma tentativa: cria o arquivo e devolve o identificador. */
    fun begin(context: Context): String {
        init(context)
        val id = UUID.randomUUID().toString().substring(0, 8)
        val dir = context.getExternalFilesDir(null)?.let { File(it, FileLogWriter.DIR_NAME) }
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val file = dir?.takeIf { it.isDirectory || it.mkdirs() }?.let { File(it, "cluster_test_${stamp}_$id.log") }
        synchronized(lock) { attempts[id] = Attempt(id, file, SystemClock.elapsedRealtime()) }
        update(Summary(id = id, startedAtMs = System.currentTimeMillis()))
        event(id, "tentativa", "início; arquivo=${file?.name ?: "(sem pasta de logs: só no log do app)"}")
        return id
    }

    /**
     * A Activity de teste pode rodar depois de o processo ter perdido a tentativa da
     * memória; com o arquivo e o início recebidos no Intent, ela continua no mesmo arquivo.
     */
    fun adopt(id: String, filePath: String?, startElapsed: Long) {
        synchronized(lock) {
            if (attempts.containsKey(id)) return
            attempts[id] = Attempt(id, filePath?.let(::File), if (startElapsed > 0) startElapsed else SystemClock.elapsedRealtime())
        }
        event(id, "tentativa", "retomada pela Activity de teste (processo sem a tentativa na memória)")
    }

    fun filePath(id: String): String? = synchronized(lock) { attempts[id]?.file?.absolutePath }
    fun startElapsed(id: String): Long = synchronized(lock) { attempts[id]?.startElapsed ?: 0L }

    /** Uma linha no arquivo da tentativa e no log do app. */
    /** Registra a falha de [stage] e a guarda no resumo, se ainda não houver outra. */
    fun fail(id: String, stage: String, reason: String) {
        event(id, "falha", "$stage: $reason")
        summary(id) { if (it.failure == null) it.copy(failure = "$stage: $reason") else it }
    }

    fun event(id: String, stage: String, detail: String) {
        val now = SystemClock.elapsedRealtime()
        val attempt = synchronized(lock) { attempts[id] }
        val sinceStart = attempt?.let { now - it.startElapsed }
        val sincePrev = attempt?.let { now - it.lastElapsed }
        attempt?.lastElapsed = now
        val timing = if (attempt != null) "+${sinceStart}ms (etapa ${sincePrev}ms)" else "+?ms"
        OalLog.i(TAG, "id=$id $timing [$stage] $detail")
        val file = attempt?.file ?: return
        val line = "${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())} | id=$id | $timing | $stage | $detail\n"
        writer.execute { runCatching { file.appendText(line) }.onFailure { OalLog.w(TAG, "id=$id falha ao gravar ${file.name}: ${it.message}") } }
    }

    /** Exceção completa: tipo, mensagem, pilha e causas encadeadas. */
    fun error(id: String, stage: String, error: Throwable) {
        event(id, stage, "EXCEÇÃO ${error.javaClass.name}: ${error.message}\n${error.stackTraceToString().trimEnd()}")
    }

    /** Atualiza o resumo da tentativa [id], se ela ainda for a última. */
    fun summary(id: String, change: (Summary) -> Summary) {
        val current = mutableLast.value?.takeIf { it.id == id } ?: return
        update(change(current))
    }

    /** A observação do usuário, ligada à tentativa. Pode ser corrigida depois. */
    fun observe(id: String, observation: Observation) {
        event(id, "observação do usuário", observation.label)
        summary(id) { it.copy(observation = observation.label) }
    }

    private fun update(summary: Summary) {
        mutableLast.value = summary
        val context = appContext ?: return
        val json = toJson(summary)
        writer.execute { runCatching { File(context.filesDir, LAST_FILE).writeText(json) } }
    }

    private fun toJson(s: Summary): String = JSONObject().apply {
        put("id", s.id); put("startedAtMs", s.startedAtMs)
        s.displayId?.let { put("displayId", it) }; put("displayReason", s.displayReason)
        s.authorization?.let { put("authorization", it) }
        s.launchAccepted?.let { put("launchAccepted", it) }
        s.openedDisplayId?.let { put("openedDisplayId", it) }
        s.drawn?.let { put("drawn", it) }; s.drawDetail?.let { put("drawDetail", it) }
        s.closed?.let { put("closed", it) }; s.observation?.let { put("observation", it) }
        s.autoSdk?.let { put("autoSdk", it) }
        put("lastConfirmedStage", s.lastConfirmedStage); s.failure?.let { put("failure", it) }
    }.toString()

    private fun fromJson(text: String): Summary = JSONObject(text).let { o ->
        Summary(
            id = o.getString("id"), startedAtMs = o.getLong("startedAtMs"),
            displayId = o.optIntOrNull("displayId"), displayReason = o.optString("displayReason"),
            authorization = o.optStringOrNull("authorization"),
            launchAccepted = o.optBooleanOrNull("launchAccepted"),
            openedDisplayId = o.optIntOrNull("openedDisplayId"),
            drawn = o.optBooleanOrNull("drawn"), drawDetail = o.optStringOrNull("drawDetail"),
            closed = o.optBooleanOrNull("closed"), observation = o.optStringOrNull("observation"),
            autoSdk = o.optStringOrNull("autoSdk"),
            lastConfirmedStage = o.optString("lastConfirmedStage", "início"),
            failure = o.optStringOrNull("failure"),
        )
    }

    private fun JSONObject.optIntOrNull(key: String) = if (has(key)) getInt(key) else null
    private fun JSONObject.optBooleanOrNull(key: String) = if (has(key)) getBoolean(key) else null
    private fun JSONObject.optStringOrNull(key: String) = if (has(key)) getString(key) else null
}
