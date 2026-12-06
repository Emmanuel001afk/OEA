package com.oea.launcher.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pieces of the scan history that can be checked without Android.
 *
 * The point of the history is that a stored run never claims to be more than it is:
 * the age is always shown, and a report is never read as having found something it
 * did not. Both of those are pure functions, so they are pinned here.
 */
class OeaScanHistoryTest {

    private val now = 1_700_000_000_000L

    @Test
    fun ageIsRelativeAndNeverABareDate() {
        assertEquals("never", OeaScanHistory.age(0L, now))
        assertEquals("just now", OeaScanHistory.age(now - 10_000, now))
        assertEquals("12 min ago", OeaScanHistory.age(now - 12 * 60_000, now))
        assertEquals("5 h ago", OeaScanHistory.age(now - 5 * 3600_000, now))
        assertEquals("3 days ago", OeaScanHistory.age(now - 3L * 86_400_000, now))
        assertEquals("2 months ago", OeaScanHistory.age(now - 61L * 86_400_000, now))
    }

    @Test
    fun aClockThatWentBackwardsIsNotAFutureScan() {
        // A device whose time was changed should not read "in 3 hours".
        assertEquals("just now", OeaScanHistory.age(now + 3 * 3600_000, now))
    }

    @Test
    fun aCleanReportIsReadAsClean() {
        val body = "Read the code of 214 apps.\n\nNo rule matched.\n\nOEA's own rules over ..."
        val (findings, worst) = OeaScanHistory.analyse(body)
        assertEquals(0, findings)
        assertEquals("", worst)
    }

    @Test
    fun aFindingIsCountedAndNamed() {
        val body = """
            Read the code of 214 apps.

            2 apps worth reading:

            • Example (com.example.app)
              Suspicious — 3 findings
                ◦ Dynamic code loading [High]
                ◦ Literal address [Medium]
              Somebody is doing something.
        """.trimIndent()
        val (findings, worst) = OeaScanHistory.analyse(body)
        assertEquals(2, findings)
        assertTrue("the worst finding should be quoted: '$worst'", worst.startsWith("Example"))
    }

    @Test
    fun aHashScanReportsItsMatches() {
        val body = "Scanned 40 APK files across 12 user apps.\n\n1 match(es) detected:\n\n• Example ..."
        val (findings, worst) = OeaScanHistory.analyse(body)
        assertEquals(1, findings)
        assertTrue("the matched app should be named: '$worst'", worst.startsWith("Example"))
    }

    @Test
    fun anUnrecognisedReportReportsZeroRatherThanGuessing() {
        // If the report shape changes, the card says "nothing found" — an understatement
        // — rather than inventing a count. The report itself is still shown in full.
        val (findings, worst) = OeaScanHistory.analyse("Something entirely different.")
        assertEquals(0, findings)
        assertEquals("", worst)
    }

    @Test
    fun aRunKnowsWhetherItWasClean() {
        val clean = OeaScanHistory.Run("code-apps", "App code scan", now, 214, 0, "")
        val dirty = clean.copy(findings = 2, worst = "Example")
        assertTrue(clean.clean)
        assertTrue(!dirty.clean)
    }
}
