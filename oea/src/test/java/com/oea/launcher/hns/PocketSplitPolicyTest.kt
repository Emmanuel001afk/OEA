package com.oea.launcher.hns

import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.multitask.OeaMultitaskTarget
import com.oea.launcher.pocket.PocketStore
import com.oea.launcher.split.OeaSplitLauncher
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketSplitPolicyTest {
    private fun target(id: String, pkg: String) = OeaMultitaskTarget.fromPocket(
        PocketStore.PocketRecord(id, pkg, "$pkg.Main", pkg)
    )

    @Test
    fun twoDifferentOriginalAppsCanSplitAsDistinctPockets() {
        val whatsapp = target("p1", "com.whatsapp")
        val telegram = target("p2", "org.telegram.messenger")
        assertFalse(OeaSplitLauncher.isDuplicatePlatform(whatsapp, telegram, "com.oea.launcher"))
    }

    @Test
    fun oneOriginalPackageCannotOccupyBothPocketPanes() {
        val first = target("p1", "com.whatsapp")
        val duplicate = target("p2", "com.whatsapp")
        val other = target("p3", "com.instagram.android")
        assertTrue(OeaSplitLauncher.isDuplicatePlatform(first, duplicate, "com.oea.launcher"))
        assertFalse(OeaSplitLauncher.isDuplicatePlatform(first, other, "com.oea.launcher"))
    }

    @Test
    fun distinctMountableOeaMiniAppsMayShareTheHostPackageAndStillSplit() {
        val notes = OeaMultitaskTarget.fromOea(
            OeaAppInfo("com.oea.launcher", "com.oea.launcher.miniapps.OeaNotesActivity", "Notes")
        )
        val clock = OeaMultitaskTarget.fromOea(
            OeaAppInfo("com.oea.launcher", "com.oea.launcher.miniapps.OeaClockActivity", "Clock")
        )
        assertFalse(OeaSplitLauncher.isDuplicatePlatform(notes, clock, "com.oea.launcher"))
    }
}
