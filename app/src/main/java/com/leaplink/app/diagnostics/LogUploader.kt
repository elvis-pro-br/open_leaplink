package com.leaplink.app.diagnostics

import android.content.Context
import android.os.Build
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Result of a manual upload, explicitly distinguishing retained EV coverage from other logs. */
sealed class UploadResult {
    data class Success(
        val storedBytes: Int,
        val fileCount: Int,
        val coverage: String,
        /** Arquivos locais apagados depois do envio confirmado. */
        val deletedFiles: Int = 0,
    ) : UploadResult()
    data class Failure(val reason: String) : UploadResult()
}

/** Maintainer credentials must never be sent over cleartext or non-HTTP schemes. */
object UploadEndpointPolicy {
    fun isAllowed(raw: String): Boolean = try {
        val uri = URI(raw.trim())
        uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrBlank() &&
            uri.userInfo == null
    } catch (_: Exception) {
        false
    }
}

/** Manual, maintainer-only uploader; caller owns the logUploadEnabled authorization gate. */
class LogUploader(
    private val context: Context,
    private val openConnection: (URL) -> HttpURLConnection = { TelemetryNetworkConnection.open(context, it) },
    private val flushTelemetry: () -> Boolean = { true }
) {
    companion object {
        private const val TAG = "LogUploader"
        private val DIR_NAMES = listOf(FileLogWriter.DIR_NAME, FileLogWriter.LEGACY_DIR_NAME)
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000
    }

    private fun allDiagnosticFiles(): List<File> = context.getExternalFilesDirs(null)
        .filterNotNull()
        .flatMap { base -> DIR_NAMES.map { File(base, it) } }
        .flatMap { it.listFiles()?.toList().orEmpty() }
        .filter { it.isFile }

    private fun deviceLabel(explicit: String): String =
        explicit.ifBlank { "${Build.MANUFACTURER}-${Build.MODEL}".take(64) }

    /** Blocking disk/network operation: invoke only from Dispatchers.IO on a manual action. */
    fun upload(url: String, token: String, deviceLabelPref: String): UploadResult {
        if (url.isBlank() || token.isBlank()) return UploadResult.Failure("upload not configured")
        if (!UploadEndpointPolicy.isAllowed(url)) return UploadResult.Failure("HTTPS upload URL required")

        val archive = try {
            val flushed = try { flushTelemetry() } catch (_: Exception) { false }
            val plan = LogUploadArchive.select(allDiagnosticFiles(), System.currentTimeMillis())
            if (plan.selected.isEmpty() && plan.skipped.isEmpty()) return UploadResult.Failure(
                "no eligible log files; none available"
            )
            LogUploadArchive.create(plan, context.cacheDir, flushed)
        } catch (_: Exception) {
            // Do not leak filesystem paths, credentials, or URL query strings through exception text.
            return UploadResult.Failure("log snapshot failed; source logs retained, retry upload")
        }

        return archive.use { payload ->
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            var conn: HttpURLConnection? = null
            try {
                conn = openConnection(URL(url.trim())).apply {
                    requestMethod = "POST"
                    instanceFollowRedirects = false
                    doOutput = true
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("Content-Type", "application/zip")
                    setRequestProperty("X-Upload-Token", token)
                    setRequestProperty("X-Device-Label", deviceLabel(deviceLabelPref))
                    setRequestProperty("X-Orig-Name", "oal_car_$stamp.zip")
                    setFixedLengthStreamingMode(payload.file.length())
                }
                conn.outputStream.use { output -> payload.file.inputStream().use { it.copyTo(output, 32 * 1024) } }
                val code = conn.responseCode
                if (code in 200..299) {
                    // Toda a telemetria que não está aberta, não só o pacote (28/10/2026).
                    val deleted = TelemetryJanitor.wipeAfterUpload(context)
                    OalLog.i(TAG, "Uploaded ${payload.plan.selected.size} files; " +
                            "${payload.summary}; $deleted local file(s) removed")
                    UploadResult.Success(
                        storedBytes = payload.file.length().toInt(),
                        fileCount = payload.plan.selected.size,
                        coverage = payload.summary,
                        deletedFiles = deleted,
                    )
                } else {
                    OalLog.w(TAG, "Upload rejected: HTTP $code; source logs retained")
                    UploadResult.Failure("server HTTP $code; source logs retained")
                }
            } catch (e: Exception) {
                // Só as classes: a mensagem pode trazer URL com token.
                OalLog.e(TAG, "Upload failed: ${e.javaClass.simpleName}" +
                    (e.cause?.let { " cause=${it.javaClass.simpleName}" } ?: "") + "; source logs retained")
                UploadResult.Failure("network upload failed; source logs retained")
            } finally {
                conn?.disconnect()
            }
        }
    }
}
