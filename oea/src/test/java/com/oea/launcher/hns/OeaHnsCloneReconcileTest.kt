package com.oea.launcher.hns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Android is authoritative, but only for the exact per-record package OEA signed. */
class OeaHnsCloneReconcileTest {
    private fun record(id: String = "c1", installed: String = "") = OeaHnsStore.CloneRecord(
        id = id,
        sourcePackage = "com.example.app",
        sourceClass = "com.example.app.Main",
        label = "Example",
        installedPackage = installed
    )

    @Test
    fun aCloneThePhoneHasButTheRecordForgotBecomesInstalled() {
        val before = record()
        val after = OeaHnsCloneInstall.reconcileRecord(before, phoneHasClonePackage = true, signedByUs = true)
        assertTrue(after.installed)
        assertEquals(OeaHnsCloneInstall.clonePackageOf(before), after.installedPackage)
    }

    @Test
    fun aCloneThePhoneHasLostStopsBeingInstalled() {
        val after = OeaHnsCloneInstall.reconcileRecord(
            record(installed = "com.oea.hns.app_aabbcc"), false, false
        )
        assertEquals("", after.installedPackage)
        assertFalse(after.installed)
    }

    @Test
    fun aRecordedCloneThatIsNoLongerOursIsClearedRatherThanKept() {
        val after = OeaHnsCloneInstall.reconcileRecord(
            record(installed = "com.oea.hns.app_aabbcc"), true, false
        )
        assertEquals("", after.installedPackage)
    }

    @Test
    fun aPackageSignedBySomeoneElseIsNeverAdoptedAsTheClone() {
        val after = OeaHnsCloneInstall.reconcileRecord(record(), true, false)
        assertEquals("", after.installedPackage)
    }

    @Test
    fun aCloneThatIsAlreadyRightIsLeftAlone() {
        val before = record(installed = "com.oea.hns.app_aabbcc")
        val after = OeaHnsCloneInstall.reconcileRecord(before, true, true)
        assertEquals(before, after)
    }

    @Test
    fun importedApkSourceSurvivesInstallForUpdateAndRepairAll() {
        val imported = record().copy(importedApkPath = "/data/user/0/com.oea.launcher/files/imported.apk")
        val after = OeaHnsCloneInstall.reconcileRecord(imported, true, true)
        assertEquals(imported.importedApkPath, after.importedApkPath)
    }

    @Test
    fun clonePackageIsStablePerRecordAndDifferentForTwoClonesOfOneOriginal() {
        val firstRecord = record("clone-one")
        val secondRecord = record("clone-two")
        val first = OeaHnsCloneInstall.clonePackageOf(firstRecord)
        assertEquals(first, OeaHnsCloneInstall.clonePackageOf(firstRecord))
        assertNotEquals(first, OeaHnsCloneInstall.clonePackageOf(secondRecord))
        assertTrue(first.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT))
        assertTrue(OeaAxmlPatcher.isValidPackageName(first))
    }

    @Test
    fun anExistingLegacyClonePackageStaysStableAcrossRebuilds() {
        val legacy = record(installed = "com.oea.hns.app_abc123")
        assertEquals("com.oea.hns.app_abc123", OeaHnsCloneInstall.clonePackageOf(legacy))
    }
}
