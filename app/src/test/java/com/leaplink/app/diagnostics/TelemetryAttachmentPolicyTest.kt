package com.leaplink.app.diagnostics

import org.junit.Assert.*
import org.junit.Test

class TelemetryAttachmentPolicyTest {
    @Test fun apksAreExcludedEvenWhenSmallAndWhenOnlyTheArtifactKindRevealsTheirType() {
        assertEquals("apk_disabled_this_version", TelemetryAttachmentPolicy.omissionReason("base.APK", 1))
        assertEquals("apk_disabled_this_version", TelemetryAttachmentPolicy.omissionReason("bundle.apks", 1))
        assertEquals("apk_disabled_this_version", TelemetryAttachmentPolicy.omissionReason("renamed.txt", 1, "split_apk"))
    }

    @Test fun exactlyTwentyMiBIsAllowedButOneExtraByteIsSummaryOnly() {
        for (name in listOf("camera.jpg", "oal.log", "inventory.json")) {
            assertNull(TelemetryAttachmentPolicy.omissionReason(name, TelemetryAttachmentPolicy.MAX_FILE_BYTES))
            assertEquals("file_over_20mb", TelemetryAttachmentPolicy.omissionReason(name,
                TelemetryAttachmentPolicy.MAX_FILE_BYTES + 1))
        }
    }

    @Test fun mediaAndCompiledBinariesAreExcludedRegardlessOfTheirSmallSize() {
        for (name in listOf("camera.mp4", "camera.h264", "capture.wav", "raw.bin", "lib.so", "framework.jar", "code.dex", "backup.zip")) {
            assertEquals(name, "type_disabled_this_version", TelemetryAttachmentPolicy.omissionReason(name, 100))
        }
        assertNull(TelemetryAttachmentPolicy.omissionReason("camera.png", 100))
        assertNull(TelemetryAttachmentPolicy.omissionReason("audio_policy.xml", 100))
        assertNull(TelemetryAttachmentPolicy.omissionReason("init.rc", 100))
        assertNull(TelemetryAttachmentPolicy.omissionReason("basicwhitelist", 100))
    }
}
