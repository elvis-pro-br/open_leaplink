package com.leaplink.app.diagnostics.apps

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AndroidResearchFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun directoryScanRejectsSymlinksAndStopsBeforeDescendingBeyondDepth() {
        val root = temp.newFolder("public")
        File(root, "init.rc").writeText("on boot")
        val deep = File(root, "a/b").apply { mkdirs() }
        File(deep, "private.sh").writeText("too deep")
        val outside = temp.newFolder("outside")
        File(outside, "secret.sh").writeText("outside")
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "file.sh").toPath(), File(outside, "secret.sh").toPath())
        val scan = ResearchFileWalker.scan(listOf(root), 100, 1, {}) { true }
        assertEquals(listOf("init.rc"), scan.files.map { it.name })
        assertFalse(scan.limited)
    }

    @Test fun directoryEntryBudgetAndCancellationBoundWork() {
        val root = temp.newFolder("many")
        repeat(20) { File(root, "$it.sh").writeText("script") }
        val scan = ResearchFileWalker.scan(listOf(root), 5, 1, {}) { true }
        assertTrue(scan.limited)
        assertEquals(5, scan.entries)
        assertEquals(5, scan.files.size)
        var checks = 0
        assertThrows(CollectionPaused::class.java) {
            ResearchFileWalker.scan(listOf(root), 100, 2, {
                if (++checks == 4) throw CollectionPaused()
            }) { true }
        }
        assertEquals(4, checks)
    }

    @Test fun virtualFileWithZeroStatLengthProducesBoundedRealPayload() {
        val data = "mount data without useful file length".toByteArray()
        val prefix = ResearchSnapshots.readPrefix(ByteArrayInputStream(data), 10, {})
        assertTrue(prefix.truncated)
        assertArrayEquals(data.copyOf(10), prefix.bytes)
        val complete = ResearchSnapshots.readPrefix(ByteArrayInputStream(data), data.size, {})
        assertFalse(complete.truncated)
        assertArrayEquals(data, complete.bytes)
    }

    @Test fun unchangedSnapshotsKeepCheckpointIdentityAndChangedContentIsReplaced() {
        val root = temp.newFolder("snapshots")
        val first = ResearchSnapshots.save(root, "mounts.txt", "mounts".toByteArray())
        assertTrue(first.setLastModified(1_600_000_000_000L))
        val before = AppArtifact("__android_research__", 0, "snapshot", first)
        val again = ResearchSnapshots.save(root, "mounts.txt", "mounts".toByteArray())
        assertEquals(before.id, AppArtifact("__android_research__", 0, "snapshot", again).id)
        ResearchSnapshots.save(root, "mounts.txt", "new mounts".toByteArray())
        assertThrows(SourceChanged::class.java) { before.checkSource() }
        assertEquals("new mounts", first.readText())
        assertFalse(File(root, "mounts.txt.tmp").exists())
    }

    @Test fun researchAndMediaPriorityPreservesStoreAndSettingsBeforeSamplesAndFramework() {
        val ranks = mapOf("store" to 0, "settings" to 1, "spotify" to 2, "oem" to 3)
        fun artifact(pkg: String, kind: String, name: String) = AppArtifact(pkg, 0, kind, File(temp.root, name))
        val files = listOf(artifact("__android_research__", "android_framework", "framework.jar"),
            artifact("spotify", "shared_library", "lib.jar"), artifact("oem", "base_apk", "oem.apk"),
            artifact("spotify", "base_apk", "base.apk"), artifact("settings", "base_apk", "settings.apk"),
            artifact("store", "base_apk", "store.apk"), artifact("__system_policy__", "policy", "whitelist.txt"))
        val sorted = files.sortedBy { AppCollectionPriority.artifactRank(it, ranks) }
        assertEquals(listOf("whitelist.txt", "store.apk", "settings.apk", "base.apk", "lib.jar", "oem.apk", "framework.jar"),
            sorted.map { it.file.name })
    }
}
