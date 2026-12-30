package com.oea.launcher.hns

import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.multitask.OeaFloatingWindows
import com.oea.launcher.multitask.OeaMultitaskTarget
import com.oea.launcher.pocket.PocketStore
import com.oea.launcher.split.OeaSplitLauncher
import org.junit.Assert.assertEquals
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

    @Test
    fun guestCloseFollowsTheAppAfterPanesAreSwapped() {
        // Before Swap: A is top and B is bottom. After Swap the live controllers
        // are reused as B/top and A/bottom. Each close must keep its peer.
        assertEquals("pocket:b", OeaSplitLauncher.remainingPaneId("pocket:a", "pocket:b", "pocket:a"))
        assertEquals("pocket:a", OeaSplitLauncher.remainingPaneId("pocket:a", "pocket:b", "pocket:b"))
        assertEquals("pocket:a", OeaSplitLauncher.remainingPaneId("pocket:b", "pocket:a", "pocket:b"))
        assertEquals("pocket:b", OeaSplitLauncher.remainingPaneId("pocket:b", "pocket:a", "pocket:a"))
        assertEquals(null, OeaSplitLauncher.remainingPaneId("pocket:b", "pocket:a", "pocket:old"))
    }

    @Test
    fun dividerRatioRebasesOntoThePaddedContentBoxAndTracksTheFinger() {
        // 1000px root with a 48px status bar and a 26px fixed divider: the
        // panes share only (1000 - 48) - 26 = 926px, measured from y=48.
        // A finger at content top + 463 must become exactly half that span.
        // Measuring against the outer bounds reported 511/1000 instead and
        // left the divider under the finger by roughly the top inset.
        val ratio = OeaSplitLauncher.paneRatioForTouch(
            rawPosition = 48f + 463f,
            viewSize = 1000,
            contentStart = 48,
            contentEnd = 0,
            dividerSize = 26
        )
        assertEquals(0.5f, ratio, 0.001f)
        // The rendered divider top (contentStart + ratio * span) sits under
        // the finger (rawPosition), not below it by the status bar.
        assertEquals(48f + 463f, 48f + ratio * 926f, 0.01f)
    }

    @Test
    fun dividerRatioClampsToTheResizeLimitsAndSurvivesBadBounds() {
        assertEquals(0.20f, OeaSplitLauncher.paneRatioForTouch(0f, 1000, 0, 0, 26), 0.001f)
        assertEquals(0.80f, OeaSplitLauncher.paneRatioForTouch(5000f, 1000, 0, 0, 26), 0.001f)
        // Zero/degenerate view bounds must never divide by zero or invert.
        assertEquals(0.20f, OeaSplitLauncher.paneRatioForTouch(-5f, 0, 0, 0, 0), 0.001f)
        assertEquals(0.80f, OeaSplitLauncher.paneRatioForTouch(10f, 0, 0, 0, 0), 0.001f)
    }

    @Test
    fun missingPairMemberIsNamedInsteadOfOpeningNothing() {
        val one = OeaSplitLauncher.pairUnavailableMessage(listOf("com.instagram.android"))
        assertTrue(one.contains("com.instagram.android is no longer available"))
        val both = OeaSplitLauncher.pairUnavailableMessage(listOf("com.a.app", "com.b.app"))
        assertTrue(both.contains("com.a.app, com.b.app are no longer available"))
        // The member can be gone while its package still resolves (hidden or
        // an OEA screen turned off): the message must still say so.
        assertTrue(
            OeaSplitLauncher.pairUnavailableMessage(emptyList())
                .contains("one of its two apps is no longer available")
        )
    }

    @Test
    fun targetRejectionsNameTheRealCauseNotAlwaysAClone() {
        val host = "com.oea.launcher"
        val clone = OeaAppInfo("com.oea.hns.c_abc_whatsapp", "com.whatsapp.Main", "WhatsApp #1")
        val home = OeaAppInfo(host, "com.oea.launcher.OeaLauncherActivity", "OEA Home")
        val virtual = OeaAppInfo(host, OeaHnsStore.VIRTUAL_CLASS_PREFIX + "c1", "WhatsApp #1")
        assertTrue(OeaFloatingWindows.unavailableReason(host, clone).contains("real installed clone"))
        assertTrue(OeaFloatingWindows.unavailableReason(host, virtual).contains("real installed clone"))
        // An Activity-only OEA screen is not a clone: telling the user to
        // "choose its original app" would be a wrong answer.
        val reason = OeaFloatingWindows.unavailableReason(host, home)
        assertTrue(reason.contains("Activity-only OEA screen"))
        assertFalse(reason.contains("real installed clone"))
    }
}
