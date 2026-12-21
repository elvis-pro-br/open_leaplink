package com.leaplink.app.diagnostics.apps

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CollectedArtifactIndexTest {
    @Test fun scopedMatchesRequireTheExactOwnerVersionAndContent() {
        val artifact = AppArtifact("com.spotify.music", 12, "base_apk", File("source.apk"), 100, 1)
        val hash = "a".repeat(64)
        val index = CollectedArtifactIndex.parse("# comment\ncom.spotify.music\t12\t$hash\n")
        assertTrue(index.contains(artifact, hash))
        assertFalse(index.contains(artifact.copy(packageName = "tunein.player"), hash))
        assertFalse(index.contains(artifact.copy(versionCode = 13), hash))
        assertFalse(index.contains(artifact, "b".repeat(64)))
    }

    @Test fun globalContentEntriesStillRejectMalformedHashesAndVersions() {
        val hash = "a".repeat(64)
        val artifact = AppArtifact("com.spotify.music", 12, "base_apk", File("source.apk"), 100, 1)
        assertTrue(CollectedArtifactIndex.parse("\t\t$hash\n").contains(artifact, hash))
        assertEquals(0, CollectedArtifactIndex.parse("pkg\t-1\t$hash\npkg\tx\t$hash\n\t\tbad\n").size)
        assertEquals(0, CollectedArtifactIndex.parse("x".repeat(128 * 1024 + 1)).size)
    }
}
