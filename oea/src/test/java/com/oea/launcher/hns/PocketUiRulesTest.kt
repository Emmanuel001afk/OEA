package com.oea.launcher.hns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The model section's rules, as code: one pocket per platform, the float
 * door shows THE pocket from any of its records, and a pocket entry never
 * reaches Home, search or the drawer. These are the user's acceptance
 * criteria for pocket slice 5, pinned where a refactor cannot quietly
 * drop them.
 */
class PocketUiRulesTest {

    private fun real(id: String, pkg: String, installed: String = "") = OeaHnsStore.CloneRecord(
        id = id,
        sourcePackage = pkg,
        sourceClass = "$pkg.Main",
        label = pkg.substringAfterLast('.'),
        installedPackage = installed
    )

    private fun pocket(id: String, pkg: String) = OeaHnsStore.virtualRecord(
        id = id,
        packageName = pkg,
        className = "$pkg.Main",
        label = pkg.substringAfterLast('.'),
        now = 1_000L
    )

    // ------------------------------------------------------- one per platform

    @Test
    fun findVirtualReturnsThePlatformSPocketAndNothingElse() {
        val original = real("c1", "com.whatsapp", installed = "com.oea.hns.whatsapp")
        val clone = real("c2", "com.whatsapp", installed = "com.oea.hns.whatsapp2")
        val other = pocket("v2", "com.telegram")
        val records = listOf(original, clone, other)

        assertNull(OeaHnsStore.findVirtual(records, "com.whatsapp"))
        val found = OeaHnsStore.findVirtual(records, "com.telegram")
        assertSame(other, found)
        // Real records never masquerade as the pocket, whatever their state.
        assertNull(OeaHnsStore.findVirtual(listOf(original), "com.whatsapp"))
    }

    // ------------------------------------------------ float-from-any-record

    @Test
    fun floatingTheOriginalOrAnyCloneOpensThePocketInstance() {
        val original = real("c1", "com.whatsapp", installed = "")
        val clone = real("c2", "com.whatsapp", installed = "com.oea.hns.whatsapp_2")
        val thePocket = pocket("v1", "com.whatsapp")
        val records = listOf(original, clone, thePocket)

        // The rule, from both directions: the original AND any clone resolve
        // to the one pocket — the account lives there.
        assertSame(thePocket, OeaHnsStore.pocketFloatTarget(records, original, flagOn = true))
        assertSame(thePocket, OeaHnsStore.pocketFloatTarget(records, clone, flagOn = true))
        // Floating the pocket itself opens it — no swap through itself.
        assertNull(OeaHnsStore.pocketFloatTarget(records, thePocket, flagOn = true))
        // An app with no pocket floats exactly as it always did.
        assertNull(OeaHnsStore.pocketFloatTarget(records, real("c9", "com.other"), flagOn = true))
        // Switch off: every record floats as itself — existing behavior,
        // byte for byte.
        assertNull(OeaHnsStore.pocketFloatTarget(records, original, flagOn = false))
        assertNull(OeaHnsStore.pocketFloatTarget(records, thePocket, flagOn = false))
    }

    @Test
    fun theWorkspacePanelFloatDoorHonoursThePocketSwitch() {
        val original = real("c1", "com.whatsapp", installed = "com.whatsapp")
        val thePocket = pocket("v1", "com.whatsapp")
        val records = listOf(original, thePocket)
        // Switch on: a panel float of WhatsApp opens THE pocket — this door
        // takes a package, not a record, so it looks the pocket up directly.
        assertSame(thePocket, OeaHnsStore.pocketForFloat(records, "com.whatsapp", flagOn = true))
        // Switch off: the panel floats exactly as it always did.
        assertNull(OeaHnsStore.pocketForFloat(records, "com.whatsapp", flagOn = false))
        // A platform with no pocket, or a package nobody recorded: no swap.
        assertNull(OeaHnsStore.pocketForFloat(records, "com.telegram", flagOn = true))
        assertNull(OeaHnsStore.pocketForFloat(emptyList(), "com.whatsapp", flagOn = true))
    }

    // ----------------------------------------------------- never off-H&S

    @Test
    fun aPocketEntryNeverReachesHomeSearchOrTheDrawer() {
        val entry = pocket("v1", "com.whatsapp")
        // The catalogue, drawer, search and Home all read visibleOnLauncher —
        // false here by construction, not by remembering to hide it later.
        assertFalse(entry.showInLauncher)
        assertFalse(entry.visibleOnLauncher)
        assertFalse(entry.secret) // it is not a secret; it is H&S-only by kind
        assertEquals(OeaHnsStore.Section.POCKET, entry.section)
    }

    // --------------------------------------------------------- record shape

    @Test
    fun aPocketEntryIsVirtualRunsInProcessAndCarriesNoShelfNumbering() {
        val entry = pocket("v1", "com.whatsapp")
        assertTrue(entry.virtual)
        assertEquals(OeaHnsStore.Engine.VIRTUAL, entry.engine)
        // Not installed, nothing to install, and no "#N" suffix — numbering
        // belongs to the Clones shelf, and there is only one pocket per app.
        assertFalse(entry.installed)
        assertEquals("", entry.customLabel)
        assertEquals(0L, entry.lastOpenedAt)
    }
}
