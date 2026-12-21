package com.leaplink.app.diagnostics

import java.util.Locale

/** Fixed profile for this version: only images and text/log attachments, never APKs. */
internal object TelemetryAttachmentPolicy {
    const val PROFILE = "images_text_logs_max20mb_v1"
    const val MAX_FILE_BYTES = 20L * 1024 * 1024

    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "tif", "tiff", "svg")
    private val textExtensions = setOf("txt", "log", "json", "jsonl", "ndjson", "xml", "md", "csv", "tsv",
        "yaml", "yml", "conf", "cfg", "prop", "properties", "ini", "rc", "sh", "policy", "fstab", "cil", "list")

    /** Stat/metadata only: call before opening, hashing or copying an attachment. */
    fun omissionReason(name: String, bytes: Long, kind: String = ""): String? {
        val basename = name.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.ROOT)
        val extension = basename.substringAfterLast('.', "")
        if (extension in setOf("apk", "apks", "xapk") || kind.lowercase(Locale.ROOT).endsWith("apk")) {
            return "apk_disabled_this_version"
        }
        if (bytes > MAX_FILE_BYTES) return "file_over_20mb"
        if (bytes < 0) return "invalid_file_size"
        val knownTextName = extension.isEmpty() &&
            (basename in setOf("fstab", "basicwhitelist", "imeiinfo", "vininfo", "version") ||
                basename.startsWith("fstab_") || basename.endsWith("_contexts"))
        return if (extension in imageExtensions || extension in textExtensions || knownTextName) null
            else "type_disabled_this_version"
    }
}
