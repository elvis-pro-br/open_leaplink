package com.leaplink.app.diagnostics.apps

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LeapOsInstallPolicyTest {
    @Test fun collectsOemWhitelistAndPublicPrivilegedPermissionDeclarations() {
        assertTrue(LeapOsInstallPolicy.isPolicyFile(File("/system/etc/permissions/privapp-permissions-oem.xml")))
        assertTrue(LeapOsInstallPolicy.isPolicyFile(File("/product/etc/sysconfig/leapmotor.xml")))
        assertTrue(LeapOsInstallPolicy.isPolicyFile(File("/vendor/etc/usb_app_whitelist.json")))
        assertFalse(LeapOsInstallPolicy.isPolicyFile(File("/vendor/etc/wifi/passwords.conf")))
    }
    @Test fun capturesInstallationWhitelistSettingsWithoutUnrelatedUserSettings() {
        assertTrue(LeapOsInstallPolicy.isPolicySetting("package_verifier_enable"))
        assertTrue(LeapOsInstallPolicy.isPolicySetting("LEAP_USB_WHITELIST"))
        assertFalse(LeapOsInstallPolicy.isPolicySetting("wifi_password"))
        assertFalse(LeapOsInstallPolicy.isPolicySetting("user_account"))
    }

    @Test fun researchPathsUseActualUserAndIncludeSourcesObservedInOemApks() {
        val paths = LeapOsInstallPolicy.knownResearchPaths(LeapOsInstallPolicy.userIdForUid(1010082))
        assertTrue("/data/system/users/10/package-restrictions.xml" in paths)
        assertFalse("/data/system/users/0/package-restrictions.xml" in paths)
        assertTrue("/system/basicwhitelist" in paths)
        assertTrue("/persist/leapmotor/whitelistUdisk.txt" in paths)
        assertTrue("/system/etc/ipconfig/ipSourcefile.txt" in paths)
        assertEquals(0, LeapOsInstallPolicy.userIdForUid(1000))
        assertThrows(IllegalArgumentException::class.java) { LeapOsInstallPolicy.userIdForUid(-1) }
    }

    @Test fun whitelistAndOemConfigurationPrecedePermissionXmlAndLargeStateFiles() {
        val xml = File("/system/etc/permissions/privapp-permissions-appstore.xml")
        val whitelist = File("/system/basicwhitelist")
        val config = File("/system/etc/ipconfig/ipSourcefile.txt")
        assertEquals(listOf(whitelist, config, xml), LeapOsInstallPolicy.orderResearchFiles(listOf(xml, config, whitelist)))
        assertEquals("oem_configuration", LeapOsInstallPolicy.artifactKind(config))
        assertEquals("installation_policy", LeapOsInstallPolicy.artifactKind(whitelist))
    }

    @Test fun vehicleConfigurationPrecedesApksAndKeepsConfigurationArtifactKind() {
        val whitelist = File("/system/basicwhitelist")
        val config = File("/vendor/etc/vsomeip/someip.json")
        val xml = File("/system/etc/permissions/oem.xml")
        assertTrue(LeapOsInstallPolicy.isPolicyFile(config))
        assertEquals("oem_configuration", LeapOsInstallPolicy.artifactKind(config))
        assertEquals(listOf(whitelist, config, xml), LeapOsInstallPolicy.orderResearchFiles(listOf(xml, config, whitelist)))
    }
}
