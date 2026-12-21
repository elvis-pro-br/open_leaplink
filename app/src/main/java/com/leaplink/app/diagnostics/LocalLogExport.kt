package com.leaplink.app.diagnostics

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * O log da tela de diagnóstico em texto, para o usuário salvar onde quiser
 * (um pen drive, por exemplo) pelo seletor de arquivos do Android.
 *
 * Leva os arquivos de log completos das últimas horas ([recentFiles]); sem
 * eles, o que está na memória, em todos os níveis, sem o filtro da tela. As
 * linhas da memória seguem o formato do [FileLogWriter], com a data na frente.
 */
object LocalLogExport {

    const val MIME_TYPE = "text/plain"

    fun fileName(nowMs: Long): String =
        "leaplink-log_${SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(nowMs))}.txt"

    fun render(entries: List<LocalLogEntry>, header: List<String>): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        return buildString {
            header.forEach { append("# ").append(it).append('\n') }
            append("# ").append(entries.size).append(" entradas\n\n")
            for (entry in entries) {
                append(time.format(Date(entry.timestamp)))
                    .append(' ').append(levelChar(entry.level))
                    .append('/').append(entry.tag)
                    .append(": ").append(entry.message)
                    .append('\n')
            }
        }
    }

    /** Janela dos arquivos de log que a exportação leva. */
    const val FILE_WINDOW_MS = 3 * 60 * 60 * 1000L

    /** Teto do que a exportação leva dos arquivos, para caber num pen drive sem demora. */
    const val FILE_MAX_BYTES = 20L * 1024 * 1024

    /**
     * Os arquivos de log completos ([FileLogWriter]) modificados nas últimas
     * [windowMs], do mais antigo ao mais novo, até [maxBytes] somados (os mais
     * novos têm a vez). Os 500 da memória cobriam segundos: abrir a tela de
     * diagnóstico para exportar já empurrava para fora a tentativa que se
     * queria ver.
     */
    /** Copia até [limit] bytes de [file] (o tamanho visto ao listar). Devolve o copiado. */
    fun copyPrefix(file: java.io.File, limit: Long, out: java.io.OutputStream): Long {
        var left = limit
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) break
                out.write(buffer, 0, n)
                left -= n
            }
        }
        return limit - left
    }

    fun recentFiles(
        dirs: List<java.io.File>,
        nowMs: Long,
        windowMs: Long = FILE_WINDOW_MS,
        maxBytes: Long = FILE_MAX_BYTES,
    ): List<java.io.File> {
        val newestFirst = dirs.flatMap { it.listFiles()?.toList().orEmpty() }
            .filter { it.isFile && it.name.endsWith(".log") && nowMs - it.lastModified() <= windowMs }
            .sortedByDescending { it.lastModified() }
        var total = 0L
        val picked = ArrayList<java.io.File>()
        for (file in newestFirst) {
            if (picked.isNotEmpty() && total + file.length() > maxBytes) break
            picked += file
            total += file.length()
        }
        return picked.reversed()
    }

    private fun levelChar(level: DiagnosticLevel): Char = when (level) {
        DiagnosticLevel.DEBUG -> 'D'
        DiagnosticLevel.INFO -> 'I'
        DiagnosticLevel.WARN -> 'W'
        DiagnosticLevel.ERROR -> 'E'
    }
}
