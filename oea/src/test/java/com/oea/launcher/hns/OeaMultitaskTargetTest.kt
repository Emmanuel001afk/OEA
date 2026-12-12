package com.oea.launcher.hns

import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.multitask.OeaMultitaskTarget
import com.oea.launcher.pocket.PocketStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pocket/OEA targets are typed independently of genuine installed clone records. */
class OeaMultitaskTargetTest {
    @Test
    fun pocketTargetsUsePocketIdsAndNeverClaimAnInstalledPackage() {
        val record = PocketStore.PocketRecord(
            id = "p1", sourcePackage = "com.whatsapp", sourceClass = "com.whatsapp.Main", label = "WhatsApp"
        )
        val target = OeaMultitaskTarget.fromPocket(record)
        assertEquals("pocket:p1", target.id)
        assertEquals(OeaMultitaskTarget.Kind.POCKET, target.kind)
        assertTrue(target.pocket)
        assertEquals("com.whatsapp", target.sourcePackage)
        assertFalse(target.id.startsWith("com.oea.hns."))
    }

    @Test
    fun nativeOeaTargetsAreComponentDistinct() {
        val notes = OeaMultitaskTarget.fromOea(
            OeaAppInfo("com.oea.launcher", "com.oea.launcher.miniapps.OeaNotesActivity", "Notes")
        )
        val clock = OeaMultitaskTarget.fromOea(
            OeaAppInfo("com.oea.launcher", "com.oea.launcher.miniapps.OeaClockActivity", "Clock")
        )
        assertEquals(OeaMultitaskTarget.Kind.OEA_VIEW, notes.kind)
        assertFalse(notes.pocket)
        assertTrue(notes.id.startsWith("oea:"))
        assertFalse(notes.id == clock.id)
    }
}
