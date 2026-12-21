package com.leaplink.app.diagnostics

import android.content.Context
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Limpeza da telemetria local (28/10/2026, pedido do dono). A gravação fica sempre ligada, e o
 * que fica no carro é só o recente:
 *
 * - no início do app, tudo é apagado ([wipeAtStart], antes de a gravação abrir o arquivo novo);
 * - a cada minuto, o que não é tocado há mais de [MAX_AGE_MS] ([sweep]);
 * - depois de um envio confirmado, tudo ([wipeAfterUpload]).
 *
 * Vale para as pastas de log em todo volume (memória interna e pendrive). Nunca apaga os dois
 * arquivos que ficam abertos — o do gravador e o do logcat: apagar arquivo aberto não falha no
 * Android, e o log seguiria para um arquivo que não existe mais. Os outros gravadores (EV,
 * sondagens, painel) abrem e fecham a cada registro e recriam o arquivo se ele sumiu.
 */
object TelemetryJanitor {
    private const val TAG = "TelemetryJanitor"
    const val MAX_AGE_MS = 5 * 60_000L
    private const val SWEEP_INTERVAL_SECONDS = 60L
    /** As pastas de log. */
    private val DIR_NAMES = listOf(FileLogWriter.DIR_NAME, FileLogWriter.LEGACY_DIR_NAME, "diagnostics")
    private val sweeping = AtomicBoolean(false)

    private fun files(context: Context): List<File> = context.getExternalFilesDirs(null)
        .filterNotNull()
        .flatMap { base -> DIR_NAMES.map { File(base, it) } }
        .flatMap { dir -> dir.walkBottomUp().filter { it.isFile }.toList() }

    private fun inUse(file: File): Boolean =
        file.absolutePath == FileLogWriter.activeFilePath ||
            file.absolutePath == ProcessFileLogging.activeLogcatPath

    /** Chamado no início do processo, antes de a gravação começar: nada está aberto ainda. */
    fun wipeAtStart(context: Context) = delete(context, "início do app") { _, _ -> true }

    /** Depois de um envio confirmado: tudo o que não está aberto. */
    fun wipeAfterUpload(context: Context): Int = delete(context, "envio") { file, _ -> !inUse(file) }

    /** O que não é tocado há mais de [MAX_AGE_MS]. */
    fun sweep(context: Context): Int = delete(context, "mais de 5 min") { file, now ->
        now - file.lastModified() > MAX_AGE_MS && !inUse(file)
    }

    /** Liga a varredura de um em um minuto (idempotente). */
    fun startSweeping(context: Context) {
        if (!sweeping.compareAndSet(false, true)) return
        val app = context.applicationContext
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "telemetry-janitor").apply { isDaemon = true } }
            .scheduleWithFixedDelay({ runCatching { sweep(app) } },
                SWEEP_INTERVAL_SECONDS, SWEEP_INTERVAL_SECONDS, TimeUnit.SECONDS)
    }

    private fun delete(context: Context, reason: String, select: (File, Long) -> Boolean): Int {
        val now = System.currentTimeMillis()
        var removed = 0
        var bytes = 0L
        for (file in runCatching { files(context) }.getOrDefault(emptyList())) {
            if (!select(file, now)) continue
            val size = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                removed++
                bytes += size
            }
        }
        if (removed > 0) OalLog.i(TAG, "telemetria apagada ($reason): $removed arquivo(s), ${bytes / 1024} KB")
        return removed
    }
}
