package com.leaplink.app.diagnostics.apps

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResearchSnapshotPolicyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun disallowedSnapshotsNeverCreateTelemetryCopies() {
        val cache = temp.newFolder("snapshots")
        for (name in listOf("base.apk", "face-stream.h264", "face-rgb.bin")) {
            assertThrows(IllegalArgumentException::class.java) {
                ResearchSnapshots.save(cache, name, byteArrayOf(1, 2, 3))
            }
            assertFalse(File(cache, name).exists())
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun textAndImageSnapshotsRemainAvailable() {
        val cache = temp.newFolder("eligible")
        assertEquals("status", ResearchSnapshots.save(cache, "status.txt", "status".toByteArray()).readText())
        assertTrue(ResearchSnapshots.save(cache, "photo.jpg", byteArrayOf(0xff.toByte(), 0xd8.toByte())).exists())
    }
}
