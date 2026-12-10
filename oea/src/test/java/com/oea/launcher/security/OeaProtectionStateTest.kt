package com.oea.launcher.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the Security tab's status card says.
 *
 * The card is the first thing on the tab and the only thing most people will read, so
 * its wording is a claim about their phone and is pinned here. The rule the whole file
 * is built on: a clean result is *not* a statement that the phone is safe, and a
 * verdict never rounds down to "all clear" when something was flagged.
 */
class OeaProtectionStateTest {

    private fun snapshot(
        verdict: OeaThreatEngine.Verdict,
        high: Int = 0,
        review: Int = 0,
        low: Int = 0,
        checked: Int = 120,
        trigger: String = "manual"
    ) = OeaProtectionState.Snapshot(
        at = 1_700_000_000_000L,
        verdict = verdict,
        checked = checked,
        high = high,
        review = review,
        low = low,
        trigger = trigger
    )

    @Test
    fun aCleanResultSaysNothingStoodOutRatherThanSafe() {
        val card = snapshot(OeaThreatEngine.Verdict.CLEAN)
        assertEquals("Nothing stood out", card.headline())
        // The card must never claim the phone is safe: absence of a rule match is not
        // proof of absence of malware.
        assertFalse(card.headline().contains("safe", ignoreCase = true))
        assertTrue(card.clean)
    }

    /**
     * The finding has to name the app, or the screen is a dead end.
     *
     * The Security tab said "1 app is worth checking" and there was no way anywhere to
     * find out *which* app: the record kept four counts and threw the assessments away
     * with the sheet that showed them. A person reading it could not act on it, and
     * could not even confirm the scan had looked at anything.
     */
    @Test
    fun theSnapshotCarriesTheAppsThatWereFlagged() {
        val card = snapshot(OeaThreatEngine.Verdict.REVIEW, review = 1).copy(
            findings = listOf(
                OeaProtectionState.Flagged(
                    packageName = "com.example.reader",
                    label = "Example Reader",
                    severity = "MEDIUM",
                    reason = "Reads messages and can send them",
                    findings = 2,
                )
            )
        )
        // The headline is still a count; the *record* is what names the app.
        assertEquals("1 app is worth checking", card.headline())
        assertEquals(1, card.findings.size)
        assertEquals("Example Reader", card.findings.single().label)
        assertEquals("com.example.reader", card.findings.single().packageName)
        // The reason travels with it, so the row can say why without being opened.
        assertEquals("Reads messages and can send them", card.findings.single().reason)
    }

    /**
     * The sentence and the list underneath it have to count the same apps.
     *
     * A real report said "1 app needs attention" on the card and "15 to review" in the
     * line beneath it, because the headline names one severity at a time and the
     * subheading summed the other two. Neither was wrong and together they were
     * nonsense: nothing on the screen could account for the difference. With the
     * assessments kept, both now come from the list.
     */
    @Test
    fun theHeadlineAndTheListNameTheSameApps() {
        val apps = List(16) { index ->
            OeaProtectionState.Flagged(
                packageName = "com.example.app$index",
                label = "Example $index",
                severity = if (index == 0) "HIGH" else "MEDIUM",
                reason = "Reason $index",
                findings = 1,
            )
        }
        val card = snapshot(OeaThreatEngine.Verdict.HIGH, high = 1, review = 15).copy(findings = apps)
        // The list is what the screen shows, so it is what both counts report.
        assertEquals(16, card.named)
        assertEquals(16, card.findings.size)
        assertTrue(card.summary().contains("16"))
        // And the severity is still said, rather than flattened into a bare number.
        assertTrue(card.summary().contains("urgent"))
        // A record with no stored list still falls back to the counts it always had,
        // so an older record does not claim zero flagged apps.
        assertEquals(16, snapshot(OeaThreatEngine.Verdict.HIGH, high = 1, review = 15).named)
    }

    @Test
    fun aHighFindingIsCountedInTheHeadline() {
        val card = snapshot(OeaThreatEngine.Verdict.HIGH, high = 2)
        assertEquals("2 apps need attention", card.headline())
        assertFalse(card.clean)
    }

    @Test
    fun oneFindingUsesTheSingular() {
        assertEquals("1 app needs attention", snapshot(OeaThreatEngine.Verdict.HIGH, high = 1).headline())
        assertEquals("1 app is worth checking", snapshot(OeaThreatEngine.Verdict.REVIEW, review = 1).headline())
    }

    @Test
    fun reviewAndLowAreBothCountedAsFlagged() {
        val card = snapshot(OeaThreatEngine.Verdict.REVIEW, high = 0, review = 2, low = 3)
        assertEquals(5, card.flagged)
        assertFalse(card.clean)
    }

    @Test
    fun aVerdictOfReviewIsNeverReportedAsClean() {
        // The bug this protects against: a summary that keys only off `high` would call
        // two "needs review" apps clean.
        val card = snapshot(OeaThreatEngine.Verdict.REVIEW, review = 2)
        assertFalse(card.clean)
        assertTrue(card.headline().contains("worth checking"))
    }

    @Test
    fun anAutomaticCheckSaysThatItWasAutomatic() {
        // A user who did not press anything must not be shown a result as though they
        // remember running it.
        assertEquals("ran automatically", OeaProtectionState.triggerNote(snapshot(OeaThreatEngine.Verdict.CLEAN, trigger = "scheduled")))
        assertEquals("ran when an app was installed", OeaProtectionState.triggerNote(snapshot(OeaThreatEngine.Verdict.CLEAN, trigger = "install")))
        // A manual check needs no explanation and gets none.
        assertEquals(null, OeaProtectionState.triggerNote(snapshot(OeaThreatEngine.Verdict.CLEAN, trigger = "manual")))
    }

    @Test
    fun anUnknownTriggerIsTreatedAsManualRatherThanInventingOne() {
        assertEquals(null, OeaProtectionState.triggerNote(snapshot(OeaThreatEngine.Verdict.CLEAN, trigger = "something-else")))
    }

    @Test
    fun theCheckedCountIsCarriedThroughSoTheCardCanStateIt() {
        assertEquals(217, snapshot(OeaThreatEngine.Verdict.CLEAN, checked = 217).checked)
    }
}
