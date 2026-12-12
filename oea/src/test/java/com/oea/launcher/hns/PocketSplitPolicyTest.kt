package com.oea.launcher.hns

import com.oea.launcher.split.OeaSplitLauncher
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketSplitPolicyTest {
    private fun real(id: String, pkg: String) = OeaHnsStore.CloneRecord(
        id = id, sourcePackage = pkg, sourceClass = "$pkg.Main", label = pkg
    )

    private fun virtual(id: String, pkg: String) = OeaHnsStore.virtualRecord(
        id = id, packageName = pkg, className = "$pkg.Main", label = pkg, now = 1L
    )

    @Test
    fun mixedCloneAndPocketSelectionResolvesBothSidesToDistinctPockets() {
        val clone = real("clone", "com.whatsapp")
        val whatsapp = virtual("vWhatsApp", "com.whatsapp")
        val telegram = virtual("vTelegram", "org.telegram.messenger")
        val records = listOf(clone, whatsapp, telegram)

        val first = OeaHnsStore.pocketFloatTarget(records, clone)!!
        val second = OeaHnsStore.pocketFloatTarget(records, real("otherTelegramRecord", telegram.sourcePackage))!!

        assertSame(whatsapp, first)
        assertSame(telegram, second)
        assertTrue(first.virtual && second.virtual)
        assertFalse(OeaSplitLauncher.isDuplicatePlatform(first, second, "com.oea.launcher"))
    }

    @Test
    fun onePlatformCannotOccupyBothPocketPanes() {
        val first = virtual("v1", "com.whatsapp")
        val duplicate = virtual("v2", "com.whatsapp")
        val other = virtual("v3", "com.instagram.android")
        assertTrue(OeaSplitLauncher.isDuplicatePlatform(first, duplicate, "com.oea.launcher"))
        assertFalse(OeaSplitLauncher.isDuplicatePlatform(first, other, "com.oea.launcher"))
    }

    @Test
    fun distinctOeaMiniAppsMayShareTheHostPackageAndStillSplit() {
        val notes = real("own1", "com.oea.launcher").copy(
            sourceClass = "com.oea.launcher.miniapps.OeaNotesActivity", ownApp = true
        )
        val clock = real("own2", "com.oea.launcher").copy(
            sourceClass = "com.oea.launcher.miniapps.OeaClockActivity", ownApp = true
        )
        assertFalse(OeaSplitLauncher.isDuplicatePlatform(notes, clock, "com.oea.launcher"))
    }
}
