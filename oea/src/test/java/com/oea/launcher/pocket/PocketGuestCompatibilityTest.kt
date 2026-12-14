package com.oea.launcher.pocket

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the rule this was written for: a guest that dies at startup twice in a
 * row without ever drawing a frame is not "try again" territory, and the panel
 * must stop pretending it is. See the CRASH_NATIVE/SIGSEGV case in
 * docs/pocket-process-surface-isolation-2026-12-13.md.
 */
class PocketGuestCompatibilityTest {

    private val now = 1_000_000L

    @After
    fun cleanUp() = PocketGuestCompatibilityRegistry.resetForTests()

    @Test
    fun oneStartupDeathIsStillWorthRetrying() {
        val first = PocketGuestCompatibility.afterStartupDeath(
            PocketGuestCompatibility.History(), "guest-startup-after-bind", now
        )
        assertFalse(first.isUnsupported())
        assertTrue(PocketGuestCompatibility.retryIsPrimary(first))
        assertNull(PocketGuestCompatibility.verdictLine(first, "AEM Store"))
    }

    @Test
    fun twoInARowWithoutAFrameIsASupportVerdict() {
        var history = PocketGuestCompatibility.History()
        history = PocketGuestCompatibility.afterStartupDeath(history, "guest-startup-after-bind", now)
        history = PocketGuestCompatibility.afterStartupDeath(history, "guest-startup-after-bind", now + 5_000)
        assertTrue(history.isUnsupported())
        assertFalse(PocketGuestCompatibility.retryIsPrimary(history))
        val line = PocketGuestCompatibility.verdictLine(history, "AEM Store")
        assertNotNull(line)
        // It must say what happened, that Pocket cannot change it, and that the
        // app still works installed -- the three facts the user needs.
        assertTrue(line!!.contains("failed to start in Pocket 2 times"))
        assertTrue(line.contains("Pocket cannot change"))
        assertTrue(line.contains("still works as the installed app"))
    }

    @Test
    fun aFrameResetsTheHistoryBecauseTheEnvironmentProvedItWorks() {
        var history = PocketGuestCompatibility.afterStartupDeath(
            PocketGuestCompatibility.History(), "guest-bind-startup", now
        )
        history = PocketGuestCompatibility.afterFrameDrawn()
        assertTrue(history.startupDeaths == 0)
        // The death after a successful frame is a new event, not a pattern.
        val next = PocketGuestCompatibility.afterStartupDeath(history, "after-first-frame", now + 60_000)
        assertFalse(next.isUnsupported())
    }

    @Test
    fun deathsFromHoursAgoAreNotCountedAsConsecutive() {
        val stale = PocketGuestCompatibility.History(
            startupDeaths = 1,
            lastDeathAt = now - (PocketGuestCompatibility.MAX_HISTORY_AGE_MS + 1)
        )
        val next = PocketGuestCompatibility.afterStartupDeath(stale, "guest-bind-startup", now)
        assertEquals(1, next.startupDeaths)
        assertFalse(next.isUnsupported())
    }

    @Test
    fun theCountIsBoundedSoAFlappingGuestCannotGrowAReport() {
        var history = PocketGuestCompatibility.History()
        repeat(50) {
            history = PocketGuestCompatibility.afterStartupDeath(history, "guest-bind-startup", now + it)
        }
        assertTrue(history.startupDeaths <= PocketGuestCompatibility.STARTUP_DEATHS_BEFORE_UNSUPPORTED + 3)
        assertTrue(history.isUnsupported())
    }

    @Test
    fun theRegistryScopesHistoryToOneRecordAndClearsOnAFrame() {
        PocketGuestCompatibilityRegistry.recordStartupDeath("pmxone", "guest-bind-startup", now)
        PocketGuestCompatibilityRegistry.recordStartupDeath("pmxone", "guest-bind-startup", now + 1)
        assertTrue(PocketGuestCompatibilityRegistry.of("pmxone").isUnsupported())
        // A different app is untouched by this one's history.
        assertFalse(PocketGuestCompatibilityRegistry.of("pmxtwo").isUnsupported())

        PocketGuestCompatibilityRegistry.recordFrameDrawn("pmxone")
        assertFalse(PocketGuestCompatibilityRegistry.of("pmxone").isUnsupported())
    }
}
