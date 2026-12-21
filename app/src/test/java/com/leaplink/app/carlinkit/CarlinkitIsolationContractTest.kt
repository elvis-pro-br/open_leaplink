package com.leaplink.app.carlinkit

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O pacote `carlinkit/` fica isolado do Android Auto e do CarPlay nativos.
 *
 * - **De dentro para fora:** o pacote só usa do app as peças comuns, como
 *   biblioteca — decoder, áudio, moldura, log, o árbitro de projeção. Nada de
 *   `SessionManager`, `aasdk`, `carplay` ou da tela do AA.
 * - **De fora para dentro:** só as costuras listadas em [SEAMS] chamam o
 *   pacote. O AA e o CarPlay não sabem que ele existe.
 *
 * Acrescentar uma entrada aqui é uma decisão de projeto, não um ajuste de
 * teste: ver `docs/PORTING-CARLINKIT.md`.
 */
class CarlinkitIsolationContractTest {

    private val appRoot by lazy { projectDir("app/src/main/java/com/leaplink/app") }
    private val packageDir by lazy { File(appRoot, "carlinkit") }

    private val reference = Regex("""com\.leaplink\.app\.[A-Za-z0-9_.]+""")

    @Test fun `the carlinkit package uses only the shared pieces`() {
        val offenders = kotlinFiles(packageDir).flatMap { file ->
            reference.findAll(file.readText())
                .map { it.value }
                .filterNot { ref -> ALLOWED.any { ref == it || ref.startsWith("$it.") } }
                .map { "${file.name}: $it" }
                .toList()
        }
        assertTrue(
            "O pacote carlinkit/ usa peças fora da lista permitida:\n" +
                offenders.distinct().joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    @Test fun `only the declared seams call into the carlinkit package`() {
        val callers = kotlinFiles(appRoot)
            .filterNot { it.startsWith(packageDir) }
            .filter { it.readText().contains("com.leaplink.app.carlinkit") }
            .map { it.relativeTo(appRoot).path }
            .toSet()
        val unexpected = callers - SEAMS
        assertTrue(
            "Arquivos fora das costuras chamam o pacote carlinkit/: $unexpected",
            unexpected.isEmpty(),
        )
    }

    @Test fun `the package exists where the seams expect it`() {
        assertTrue(File(packageDir, "CarlinkitEntry.kt").isFile)
    }

    private fun kotlinFiles(dir: File): List<File> =
        dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun projectDir(relativePath: String): File {
        val workingDir = File(checkNotNull(System.getProperty("user.dir")))
        return generateSequence(workingDir) { it.parentFile }
            .map { root -> File(root, relativePath) }
            .firstOrNull(File::isDirectory)
            ?: error("Could not locate $relativePath from $workingDir")
    }

    private companion object {
        /** O que o pacote pode usar do resto do app (classe ou pacote). */
        val ALLOWED = listOf(
            "com.leaplink.app.carlinkit",
            "com.leaplink.app.BuildConfig",
            "com.leaplink.app.R",
            "com.leaplink.app.FeatureFlags",
            "com.leaplink.app.diagnostics.OalLog",
            "com.leaplink.app.diagnostics.DiagnosticLog",
            "com.leaplink.app.diagnostics.CallTrace", // só registra; não decide nada da sessão
            "com.leaplink.app.protocol.ProtocolKind",
            "com.leaplink.app.session.ProjectionArbiter",
            "com.leaplink.app.session.ExternalProjection",
            "com.leaplink.app.session.ExternalProjectionState",
            "com.leaplink.app.session.ExternalProjectionRegistry",
            "com.leaplink.app.devices",
            "com.leaplink.app.media.OalMediaSessionManager",
            "com.leaplink.app.media.PanelThrottle", // só o tempo de publicar no painel
            "com.leaplink.app.transport.usb.CarlinkitUsbGadget",
            "com.leaplink.app.transport.AudioPurpose",
            "com.leaplink.app.audio",
            "com.leaplink.app.video.ProjectionFrame",
            "com.leaplink.app.ui.settings.SettingTitle", // só o título com o (i) das configurações
        )

        /** Os arquivos de fora que podem chamar o pacote, relativos a `com/leaplink/app`. */
        val SEAMS = setOf(
            "transport/usb/UsbConnectionManager.kt",
            "ui/settings/SettingsScreen.kt",
            "OalApplication.kt",
            "MainActivity.kt",
            "session/SessionManager.kt",
        )
    }
}
