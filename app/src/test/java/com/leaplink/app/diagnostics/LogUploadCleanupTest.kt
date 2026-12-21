package com.leaplink.app.diagnostics

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Depois do envio confirmado, a telemetria local é apagada (toda, desde 28/10/2026).
 *
 * O servidor arquiva, então manter a cópia local só enche o armazenamento da
 * central — e o seletor do pacote descarta arquivo velho, de modo que uma
 * cópia que ninguém apaga nunca mais é enviada e fica ocupando espaço à toa.
 */
class LogUploadCleanupTest {
    @get:Rule val temp = TemporaryFolder()

    private lateinit var base: File
    private lateinit var logs: File
    private lateinit var context: Context
    private val wire = ByteArrayOutputStream()
    private var response = 200

    @Before fun setUp() {
        base = temp.newFolder("volume")
        logs = File(base, FileLogWriter.DIR_NAME).apply { mkdirs() }
        val cache = temp.newFolder("cache")
        context = mockk<Context>()
        every { context.getExternalFilesDirs(null) } returns arrayOf(base)
        every { context.cacheDir } returns cache
        mockkObject(OalLog)
        every { OalLog.w(any(), any()) } returns Unit
        every { OalLog.i(any(), any()) } returns Unit
        every { OalLog.e(any(), any()) } returns Unit
        mockkObject(FileLogWriter.Companion)
        every { FileLogWriter.activeFilePath } returns null
    }

    @After fun cleanup() = unmockkAll()

    private fun log(name: String, text: String = "linha de teste\n"): File =
        File(logs, name).apply { writeText(text) }

    private fun upload(): UploadResult {
        val conn = object : HttpURLConnection(URL("https://leapbrasil.club/leaplog/ingest")) {
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() = Unit
            override fun getOutputStream() = wire
            override fun getResponseCode() = response
        }
        return LogUploader(context, { conn }, { false })
            .upload("https://leapbrasil.club/leaplog/ingest", "token-de-teste", "C10-teste")
    }

    @Test fun `a confirmed upload removes the files it carried`() {
        val a = log("oal_2026-10-07_20-00-00.log")
        val b = log("oal_2026-10-07_21-00-00.log")

        val result = upload()

        assertTrue(result is UploadResult.Success)
        assertEquals(2, (result as UploadResult.Success).deletedFiles)
        assertFalse(a.exists())
        assertFalse(b.exists())
    }

    @Test fun `the file the writer still has open is never removed`() {
        // Apagar um arquivo em uso nao falha no Android: o inode sobrevive
        // para quem o segura e o log em curso some ao parar a gravacao.
        val open = log("oal_em_uso.log")
        val closed = log("oal_fechado.log")
        every { FileLogWriter.activeFilePath } returns open.absolutePath

        val result = upload()

        assertEquals(1, (result as UploadResult.Success).deletedFiles)
        assertTrue(open.exists())
        assertFalse(closed.exists())
    }

    @Test fun `a rejected upload keeps everything`() {
        response = 503
        val a = log("oal_2026-10-07_20-00-00.log")

        val result = upload()

        assertTrue(result is UploadResult.Failure)
        assertTrue(a.exists())
    }

    @Test fun `a confirmed upload also removes what was left out of the package`() {
        // 28/10/2026: depois do envio a central fica limpa (TelemetryJanitor.wipeAfterUpload).
        val sent = log("oal_recente.log")
        val old = log("oal_antigo.log").apply {
            setLastModified(System.currentTimeMillis() - 7L * 24 * 3600 * 1000)
        }

        val result = upload()

        assertEquals(2, (result as UploadResult.Success).deletedFiles)
        assertFalse(sent.exists())
        assertFalse(old.exists())
    }
}
