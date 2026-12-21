package com.leaplink.app.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Teste35 (carro, 17/10): a gravação parou com a tela e não voltou no processo novo. */
class ProcessFileLoggingContractTest {
    @Test fun `the process starts file logging without the projection screen`() {
        val app = projectFile("app/src/main/java/com/leaplink/app/OalApplication.kt").readText()
        assertTrue(app.contains("ProcessFileLogging.startAlways(this)"))
    }

    @Test fun `the projection screen no longer stops file logging when it goes away`() {
        val vm = projectFile("app/src/main/java/com/leaplink/app/ui/projection/ProjectionViewModel.kt").readText()
        val cleared = vm.substringAfter("override fun onCleared()").substringBefore("\n    }\n")
        assertFalse(cleared.contains("ProcessFileLogging.stop"))
        assertFalse(cleared.contains("fileLogWriter?.stop()"))
        assertTrue(vm.contains("ProcessFileLogging.start("))
    }

    @Test fun `buffered lines reach the disk on a timer`() {
        val owner = projectFile("app/src/main/java/com/leaplink/app/diagnostics/ProcessFileLogging.kt").readText()
        assertTrue(owner.contains("delay(FLUSH_INTERVAL_MS)"))
        assertTrue(owner.contains("writer?.flush()"))
    }

    @Test fun `filler frames are marked on their way to the AAC decoder`() {
        val stream = projectFile("app/src/main/java/com/leaplink/app/transport/usb/carplay/airplay/AudioStream.kt").readText()
        val conceal = stream.substringAfter("private fun conceal(").substringBefore("private fun describeUnanswered(")
        assertTrue(conceal.contains("AacConcealment.marked(count - i, count)"))
        val decoder = projectFile("app/src/main/java/com/leaplink/app/audio/AacDecoder.kt").readText()
        assertTrue(decoder.contains("AacConcealment.currentMark()"))
        assertTrue(decoder.contains("pendingMarks.remove(bufferInfo.presentationTimeUs)"))
    }

    private fun projectFile(path: String): File {
        var dir = File(System.getProperty("user.dir") ?: error("user.dir unavailable"))
        repeat(8) {
            val candidate = File(dir, path)
            if (candidate.isFile) return candidate
            dir = dir.parentFile ?: return@repeat
        }
        error("Could not locate $path")
    }
}
