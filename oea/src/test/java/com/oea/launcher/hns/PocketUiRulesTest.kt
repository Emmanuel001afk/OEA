package com.oea.launcher.hns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pocket's standing model rules: one virtual Pocket per platform, every
 * original/clone Float targets that Pocket, Clones remain real, and Pocket
 * entries never reach Home/search/drawer.
 */
class PocketUiRulesTest {

    private fun real(
        id: String,
        pkg: String,
        installed: String = "",
        ownApp: Boolean = false
    ) = OeaHnsStore.CloneRecord(
        id = id,
        sourcePackage = pkg,
        sourceClass = "$pkg.Main",
        label = pkg.substringAfterLast('.'),
        installedPackage = installed,
        ownApp = ownApp
    )

    private fun pocket(id: String, pkg: String) = OeaHnsStore.virtualRecord(
        id = id,
        packageName = pkg,
        className = "$pkg.Main",
        label = pkg.substringAfterLast('.'),
        now = 1_000L
    )

    @Test
    fun findVirtualReturnsThePlatformSPocketAndNothingElse() {
        val original = real("c1", "com.whatsapp", installed = "com.oea.hns.whatsapp")
        val clone = real("c2", "com.whatsapp", installed = "com.oea.hns.whatsapp2")
        val other = pocket("v2", "com.telegram")
        val records = listOf(original, clone, other)

        assertNull(OeaHnsStore.findVirtual(records, "com.whatsapp"))
        assertSame(other, OeaHnsStore.findVirtual(records, "com.telegram"))
        assertNull(OeaHnsStore.findVirtual(listOf(original), "com.whatsapp"))
    }

    @Test
    fun floatingTheOriginalOrAnyCloneAlwaysResolvesThePocketInstance() {
        val original = real("c1", "com.whatsapp")
        val clone = real("c2", "com.whatsapp", installed = "com.oea.hns.whatsapp_2")
        val thePocket = pocket("v1", "com.whatsapp")
        val records = listOf(original, clone, thePocket)

        assertSame(thePocket, OeaHnsStore.pocketFloatTarget(records, original))
        assertSame(thePocket, OeaHnsStore.pocketFloatTarget(records, clone))
        // The Pocket is already the target; null tells the context resolver
        // not to add another layer of indirection.
        assertNull(OeaHnsStore.pocketFloatTarget(records, thePocket))
        // No existing Pocket means ensurePocket/floatTarget provisions one;
        // it never means "fall back to this clone's projection".
        assertNull(OeaHnsStore.pocketFloatTarget(records, real("c9", "com.other")))
        // OEA mini-apps are already in-process and are not virtualised.
        val own = real("own1", "com.oea.launcher", ownApp = true)
        assertNull(OeaHnsStore.pocketFloatTarget(records + pocket("vOwn", own.sourcePackage), own))
    }

    @Test
    fun packageOnlyFloatLookupFindsOnlyAVirtualPocket() {
        val original = real("c1", "com.whatsapp", installed = "com.whatsapp")
        val thePocket = pocket("v1", "com.whatsapp")
        val records = listOf(original, thePocket)

        assertSame(thePocket, OeaHnsStore.pocketForFloat(records, "com.whatsapp"))
        assertNull(OeaHnsStore.pocketForFloat(records, "com.telegram"))
        assertNull(OeaHnsStore.pocketForFloat(listOf(original), "com.whatsapp"))
    }

    @Test
    fun legacyRealRecordsMoveBackToClonesAndNeverChangeCloneNumbering() {
        val legacyReal = real("c1", "com.whatsapp").copy(section = OeaHnsStore.Section.POCKET)
        val migrated = OeaHnsStore.normaliseRecord(legacyReal)
        assertFalse(migrated.virtual)
        assertEquals(OeaHnsStore.Section.GENERAL, migrated.section)

        val pocket = pocket("v1", "com.whatsapp")
        val firstReal = real("c2", "com.whatsapp")
        val secondReal = real("c3", "com.whatsapp")
        val lines = OeaHnsStore.shelfLinesOf(listOf(pocket, firstReal, secondReal))
        assertEquals(0, lines.getValue(firstReal.id))
        assertEquals(1, lines.getValue(secondReal.id))
        assertFalse(lines.containsKey(pocket.id))
        assertFalse(OeaHnsStore.shelfLinesOf(listOf(pocket.copy(shelfLine = 4))).containsKey(pocket.id))
    }

    @Test
    fun aPocketEntryNeverReachesHomeSearchOrTheDrawerEvenIfMovedOrPolluted() {
        val entry = pocket("v1", "com.whatsapp")
        assertFalse(entry.showInLauncher)
        assertFalse(entry.visibleOnLauncher)
        assertFalse(entry.secret)
        assertEquals(OeaHnsStore.Section.POCKET, entry.section)

        val normalised = OeaHnsStore.normaliseRecord(
            entry.copy(
                showInLauncher = true,
                section = OeaHnsStore.Section.GENERAL,
                installedPackage = "com.oea.hns.whatsapp"
            )
        )
        assertFalse(normalised.visibleOnLauncher)
        assertEquals(OeaHnsStore.Section.POCKET, normalised.section)
        assertEquals("", normalised.installedPackage)
    }

    @Test
    fun aPocketEntryIsVirtualRunsInProcessAndCarriesNoShelfNumbering() {
        val entry = pocket("v1", "com.whatsapp")
        assertTrue(entry.virtual)
        assertEquals(OeaHnsStore.Engine.VIRTUAL, entry.engine)
        assertFalse(entry.installed)
        assertEquals("", entry.customLabel)
        assertEquals(0L, entry.lastOpenedAt)
        assertEquals(OeaHnsRuntime.Hosted.VIRTUAL, OeaHnsRuntime.howToShow(entry))
    }
}
