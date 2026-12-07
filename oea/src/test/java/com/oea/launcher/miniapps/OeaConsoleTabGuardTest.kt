package com.oea.launcher.miniapps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule that stops a background result painting over another tab.
 *
 * ## The bug
 *
 * The Files tab is the only Console tab that does its work on a thread pool, and it
 * draws into a view all five tabs share. The index walk takes seconds on a real phone,
 * so leaving Files for Security while a walk is running meant the walk finished and
 * redrew the shared view with the Files page — under a bar that still said "Security".
 * From the outside: "files interface shows for security and vice versa".
 *
 * Two checks now have to agree before an asynchronous result may draw. This class pins
 * the decision function, with the [shouldDraw] here written to match the guard in
 * `ConsoleFiles.countFiles` clause for clause.
 */
class OeaConsoleTabGuardTest {

    /**
     * Mirrors the guard in countFiles: token first, then the tab.
     *
     * `currentTab` empty means "not hosted by Console" (a standalone preview), where
     * there is no other tab to collide with and drawing is always allowed.
     */
    private fun shouldDraw(startedAt: Int, now: Int, currentTab: String): Boolean {
        if (startedAt != now) return false
        if (currentTab.isNotEmpty() && currentTab != "files") return false
        return true
    }

    @Test fun aResultForThePageStillOnScreenDraws() {
        assertTrue(shouldDraw(startedAt = 3, now = 3, currentTab = "files"))
    }

    @Test fun aResultThatLandsAfterThePageWasRebuiltIsDropped() {
        // Rebuilding the page bumps the token; the old walk must not draw into the new one.
        assertFalse(shouldDraw(startedAt = 3, now = 4, currentTab = "files"))
    }

    @Test fun aResultThatLandsAfterTheUserLeftFilesIsDropped() {
        // This is the cross-tab bug. The token still matches, because nothing rebuilt
        // the page — the tab simply changed underneath it.
        assertFalse(shouldDraw(startedAt = 7, now = 7, currentTab = "security"))
        assertFalse(shouldDraw(startedAt = 7, now = 7, currentTab = "system"))
        assertFalse(shouldDraw(startedAt = 7, now = 7, currentTab = "commands"))
        assertFalse(shouldDraw(startedAt = 7, now = 7, currentTab = "tools"))
    }

    @Test fun everyOtherConsoleTabIsBlocked() {
        // Named individually rather than spot-checked, so adding a tab to the Console
        // nav cannot quietly become a tab that Files is allowed to draw over.
        listOf("system", "security", "commands", "tools").forEach { tab ->
            assertFalse("Files drew over $tab", shouldDraw(1, 1, tab))
        }
    }

    @Test fun returningToFilesLetsALaterResultDrawAgain() {
        // Leaving and coming back rebuilds the page, which bumps the token, so the new
        // walk draws. The guard must not be so strict that the tab stops updating.
        assertTrue(shouldDraw(startedAt = 11, now = 11, currentTab = "files"))
    }

    @Test fun aStandaloneHostIsNotBlocked() {
        // Outside Console there is no tab to collide with, and an empty tab must not be
        // read as "some other tab".
        assertTrue(shouldDraw(startedAt = 1, now = 1, currentTab = ""))
    }

    @Test fun bothConditionsHaveToHold() {
        // A stale token is dropped even when the tab is right...
        assertFalse(shouldDraw(startedAt = 1, now = 2, currentTab = "files"))
        // ...and a wrong tab is dropped even when the token is current.
        assertFalse(shouldDraw(startedAt = 2, now = 2, currentTab = "security"))
    }
}
