package com.leaplink.app.diagnostics

import android.content.Context
import com.leaplink.app.data.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Dono da gravação em arquivo (`oal_` e `logcat_`), no escopo do processo.
 *
 * Antes era a tela de projeção (`ProjectionViewModel`) que ligava e, ao ser
 * destruída, desligava. No teste35 (carro, 17/10) o app foi para segundo plano às
 * 10:12, a gravação parou, e o processo novo das 10:46 subiu sem a tela: o resto da
 * viagem ficou só nas 500 linhas da memória. Agora o processo liga ao iniciar (com o
 * "gravar sempre" ligado), a tela só pede ligar ou desligar, e nada para quando a tela
 * some.
 */
object ProcessFileLogging {
    private const val TAG = "ProcessFileLogging"
    /** Fora do lote de linhas: o que ficou no buffer chega ao disco em até isto. */
    const val FLUSH_INTERVAL_MS = 5_000L

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var writer: FileLogWriter? = null
    private var logcat: LogcatCapture? = null
    private var flushJob: Job? = null
    private var path: String? = null

    val activePath: String? get() = synchronized(lock) { path }
    /** O arquivo que o logcat tem aberto agora, para a limpeza não apagá-lo ([TelemetryJanitor]). */
    val activeLogcatPath: String? get() = synchronized(lock) { logcat?.filePath }

    /** Liga, se ainda não está ligada. Devolve o caminho do arquivo, ou null. */
    fun start(context: Context, requireRemovable: Boolean, reason: String): String? = synchronized(lock) {
        path?.let { return it }
        val app = context.applicationContext
        val fileWriter = FileLogWriter(app)
        // A gravação contínua fica na memória interna; o pen drive só recebe a exportação
        // (ou a gravação "só no pen drive", que pede requireRemovable).
        val started = fileWriter.start(requireRemovable, internalOnly = !requireRemovable) ?: return null
        writer = fileWriter
        path = started
        DiagnosticLog.fileLogWriter = fileWriter
        val dir = File(started).parentFile
        // O que já estava na memória entra no arquivo, para dar contexto.
        fileWriter.writeExistingLogs(DiagnosticLog.localLogs.value)
        OalLog.i(TAG, "file logging on reason=$reason path=$started")

        // Sondagem só de leitura do próprio túnel VPN do CarPlay, uma vez por processo.
        com.leaplink.app.diagnostics.carplay.CarPlayVpnProbe.onLoggingStarted(app)
        flushJob = scope.launch {
            while (isActive) {
                delay(FLUSH_INTERVAL_MS)
                writer?.flush()
            }
        }
        scope.launch {
            val captureEnabled = runCatching { AppPreferences.getInstance(app).logcatCaptureEnabled.first() }
                .getOrDefault(false)
            if (captureEnabled && dir != null) synchronized(lock) {
                if (writer === fileWriter && logcat == null) {
                    logcat = LogcatCapture().also { it.start(dir) }
                }
            }
        }
        started
    }

    fun stop(reason: String) = synchronized(lock) {
        if (path == null) return
        OalLog.i(TAG, "file logging off reason=$reason")
        flushJob?.cancel()
        flushJob = null
        logcat?.stop()
        logcat = null
        writer?.stop()
        DiagnosticLog.fileLogWriter = null
        writer = null
        path = null
    }

    /**
     * Desde 28/10/2026 a gravação é sempre ligada (sem botão nem preferência): o processo apaga
     * a telemetria antiga ([TelemetryJanitor.wipeAtStart]), começa a gravar na memória interna e
     * liga a varredura que apaga o que passou de 5 minutos.
     */
    fun startAlways(context: Context) {
        val app = context.applicationContext
        scope.launch {
            TelemetryJanitor.wipeAtStart(app)
            start(app, requireRemovable = false, reason = "process-start")
            TelemetryJanitor.startSweeping(app)
        }
    }
}
