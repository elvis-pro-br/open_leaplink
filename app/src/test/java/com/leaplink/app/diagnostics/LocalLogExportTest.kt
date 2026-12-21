package com.leaplink.app.diagnostics

import java.text.SimpleDateFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalLogExportTest {

    private val t0 = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).parse("2026-10-15 08:49:21.042")!!.time

    @Test fun `each entry becomes one dated line`() {
        val text = LocalLogExport.render(
            listOf(
                LocalLogEntry(t0, DiagnosticLevel.INFO, "lifecycle", "MainActivity.onResume", seq = 1),
                LocalLogEntry(t0 + 1_000, DiagnosticLevel.WARN, "carplay-handshake", "ENUMERATED FAILED", seq = 2),
            ),
            header = listOf("LeapLink 0.3.9p"),
        )
        val lines = text.lines()
        assertEquals("# LeapLink 0.3.9p", lines[0])
        assertEquals("# 2 entradas", lines[1])
        assertEquals("2026-10-15 08:49:21.042 I/lifecycle: MainActivity.onResume", lines[3])
        assertEquals("2026-10-15 08:49:22.042 W/carplay-handshake: ENUMERATED FAILED", lines[4])
    }

    @Test fun `file name carries the time and a text extension`() {
        val name = LocalLogExport.fileName(t0)
        assertEquals("leaplink-log_2026-10-15_08-49-21.txt", name)
        assertTrue(name.none { it == ':' || it == '/' })
    }

    @get:Rule val temp = TemporaryFolder()

    private fun log(name: String, ageMs: Long, bytes: Int, now: Long) =
        java.io.File(temp.root, name).apply { writeBytes(ByteArray(bytes)); setLastModified(now - ageMs) }

    @Test fun `recent full logs go oldest first and old ones stay out`() {
        val now = 1_800_000_000_000L
        log("oal_old.log", 5 * 3_600_000L, 10, now)
        log("oal_a.log", 2 * 3_600_000L, 10, now)
        log("oal_b.log", 60_000L, 10, now)
        log("notes.txt", 0, 10, now)
        val names = LocalLogExport.recentFiles(listOf(temp.root, java.io.File(temp.root, "missing")), now).map { it.name }
        assertEquals(listOf("oal_a.log", "oal_b.log"), names)
    }

    @Test fun `the size cap keeps the newest`() {
        val now = 1_800_000_000_000L
        log("oal_a.log", 120_000L, 600, now)
        log("oal_b.log", 60_000L, 600, now)
        val names = LocalLogExport.recentFiles(listOf(temp.root), now, maxBytes = 1_000).map { it.name }
        assertEquals(listOf("oal_b.log"), names)
    }

    @Test fun `a log still being written is copied only up to its size when listed`() {
        val file = temp.newFile("logcat_x.log")
        file.writeText("0123456789")
        val out = java.io.ByteArrayOutputStream()
        val copied = LocalLogExport.copyPrefix(file, 4, out)
        file.appendText("mais")
        assertEquals(4L, copied)
        assertEquals("0123", out.toString(Charsets.UTF_8.name()))
    }

    @Test fun `export forces the data to the stick and checks the saved size`() {
        var dir = java.io.File(System.getProperty("user.dir")!!)
        var vm: java.io.File? = null
        repeat(8) {
            val c = java.io.File(dir, "app/src/main/java/com/leaplink/app/ui/diagnostics/DiagnosticsViewModel.kt")
            if (vm == null && c.isFile) vm = c
            dir = dir.parentFile ?: return@repeat
        }
        val export = vm!!.readText().substringAfter("fun exportLogs(").substringBefore("// ── Debug Probe")
        assertTrue(export.contains("descriptor.fileDescriptor.sync()"))
        assertTrue(export.contains("LocalLogExport.copyPrefix(file, file.length(), stream)"))
        assertTrue(export.contains("onDisk in 0 until written"))
    }
}
