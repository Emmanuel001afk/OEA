package com.oea.launcher.hns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H&S and Android must agree about whether a clone is installed.
 *
 * They did not. A clone removed from H&S left its installed package on the phone,
 * and an install whose result never came back left the package there with the
 * record still blank. H&S then showed "Not installed yet" while Android refused to
 * install over the copy it was still holding — "An app with this clone's package is
 * already installed and was signed differently" — which reads as Android
 * contradicting itself over a clone the user had just deleted.
 *
 * The rule is that Android is the authority, but only about packages OEA signed.
 */
class OeaHnsCloneReconcileTest {

    private fun record(installed: String = "") = OeaHnsStore.CloneRecord(
        id = "c1",
        sourcePackage = "com.example.app",
        sourceClass = "com.example.app.Main",
        label = "Example",
        installedPackage = installed
    )

    /**
     * An installed clone must never be shown the "not installed" notice.
     *
     * Reported from screenshots: a clone that had just installed successfully still
     * opened on "This clone is not installed on the phone yet" with an Install
     * button, in a floating window over Home. The runtime answered the question
     * "should I mount an OEA View?" and, when the answer was no, assumed "not
     * installed" — a distinction the record could have settled and nobody asked it.
     *
     * The whole point of a clone is that it is a real app, so "installed" is not the
     * same state as "drawable here": it goes on a display OEA owns.
     */
    @Test
    fun anInstalledCloneIsHostedAsARealAppAndNotAsANotice() {
        val installed = record(installed = "com.oea.hns.app_a1b2c3")
        assertEquals(OeaHnsRuntime.Hosted.REAL_APP, OeaHnsRuntime.howToShow(installed))
        // Not yet installed: nothing to draw, so the honest notice is correct.
        assertEquals(OeaHnsRuntime.Hosted.NOT_INSTALLED, OeaHnsRuntime.howToShow(record()))
        // OEA's own apps are Views, installable or not.
        val own = record().copy(ownApp = true)
        assertEquals(OeaHnsRuntime.Hosted.OEA_VIEW, OeaHnsRuntime.howToShow(own))
        // An OEA app is a View even when a package name is present, because the
        // package is OEA itself.
        val ownInstalled = record(installed = "com.oea.launcher").copy(ownApp = true)
        assertEquals(OeaHnsRuntime.Hosted.OEA_VIEW, OeaHnsRuntime.howToShow(ownInstalled))
    }

    @Test
    fun aCloneThePhoneHasButTheRecordForgotBecomesInstalled() {
        val before = record()
        val after = OeaHnsCloneInstall.reconcileRecord(
            before, phoneHasClonePackage = true, signedByUs = true
        )
        assertTrue("the record still says not installed", after.installed)
        assertEquals(OeaAxmlPatcher.suggestedClonePackage("com.example.app"), after.installedPackage)
    }

    @Test
    fun aCloneThePhoneHasLostStopsBeingInstalled() {
        val after = OeaHnsCloneInstall.reconcileRecord(
            record(installed = "com.oea.hns.app_aabbcc"),
            phoneHasClonePackage = false,
            signedByUs = false
        )
        assertEquals("", after.installedPackage)
    }

    @Test
    fun aRecordedCloneThatIsNoLongerOursIsClearedRatherThanKept() {
        // Present on the phone, but signed with another key. Keeping the record would
        // leave OEA launching an app it did not build.
        val after = OeaHnsCloneInstall.reconcileRecord(
            record(installed = "com.oea.hns.app_aabbcc"),
            phoneHasClonePackage = true,
            signedByUs = false
        )
        assertEquals("", after.installedPackage)
    }

    @Test
    fun aPackageSignedBySomeoneElseIsNeverAdoptedAsTheClone() {
        // The name fits, but the key does not. Adopting it would make OEA launch an
        // app it did not build, and would hide the very conflict that needs fixing.
        val after = OeaHnsCloneInstall.reconcileRecord(
            record(), phoneHasClonePackage = true, signedByUs = false
        )
        assertEquals("an unsigned-by-us package must not be recorded", "", after.installedPackage)
    }

    @Test
    fun aCloneThatIsAlreadyRightIsLeftAlone() {
        val before = record(installed = "com.oea.hns.app_aabbcc")
        val after = OeaHnsCloneInstall.reconcileRecord(
            before, phoneHasClonePackage = true, signedByUs = true
        )
        assertEquals("the record should not be rewritten", before, after)
    }

    @Test
    fun oeasOwnAppsAreNeverTouched() {
        val own = record().copy(ownApp = true)
        val after = OeaHnsCloneInstall.reconcileRecord(
            own, phoneHasClonePackage = false, signedByUs = false
        )
        assertEquals("OEA's own apps need no install", own, after)
    }

    @Test
    fun anImportedApkIsForgottenOnceTheCloneIsInstalled() {
        val imported = record().copy(importedApkPath = "/data/tmp/imported.apk")
        val after = OeaHnsCloneInstall.reconcileRecord(
            imported, phoneHasClonePackage = true, signedByUs = true
        )
        assertEquals("the imported copy is no longer needed", "", after.importedApkPath)
    }

    @Test
    fun aRealClonePackageIsNeverAdoptedByTheSameAppsPocketRecord() {
        val pocket = OeaHnsStore.virtualRecord(
            id = "v1",
            packageName = "com.example.app",
            className = "com.example.app.Main",
            label = "Example",
            now = 1L
        )
        val after = OeaHnsCloneInstall.reconcileRecord(
            pocket, phoneHasClonePackage = true, signedByUs = true
        )
        assertTrue(after.virtual)
        assertFalse(after.installed)
        assertEquals("", after.installedPackage)
        assertEquals(OeaHnsRuntime.Hosted.VIRTUAL, OeaHnsRuntime.howToShow(after))
    }

    @Test
    fun reconcileScrubsAClonePackageWrittenOntoAPocketByAnOlderBuild() {
        val stale = record(installed = "com.oea.hns.app_aabbcc").copy(
            id = "v1",
            engine = OeaHnsStore.Engine.VIRTUAL,
            section = OeaHnsStore.Section.POCKET
        )
        val clean = OeaHnsCloneInstall.reconcileRecord(
            stale, phoneHasClonePackage = true, signedByUs = true
        )
        assertEquals("", clean.installedPackage)
        assertFalse(clean.installed)
        assertEquals(OeaHnsRuntime.Hosted.VIRTUAL, OeaHnsRuntime.howToShow(clean))
    }

    @Test
    fun theClonePackageIsTheSameOnEveryAttempt() {
        // This determinism is why a stale package collides at all, and why removing
        // it is the fix rather than picking a new name each time: the clone of an app
        // has to keep its identity across reinstalls.
        val first = OeaHnsCloneInstall.clonePackageOf(record())
        val second = OeaHnsCloneInstall.clonePackageOf(record())
        assertEquals(first, second)
        assertTrue(first.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT))
    }
}
