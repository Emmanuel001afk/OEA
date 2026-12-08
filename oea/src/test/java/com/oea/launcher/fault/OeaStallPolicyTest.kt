package com.oea.launcher.fault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When a silent UI thread is a stutter and when it is a freeze.
 *
 * This arithmetic decides what the launcher records about its own hangs and what it
 * does about them. It was wrong twice before it was extracted here, and both mistakes
 * were the kind that leave no trace on the device:
 *
 * * the sampler advanced its token after a long stall, so a ten second freeze was
 *   written down as six seconds;
 * * the cooldown that stops a stutter flooding the log also dropped a freeze that
 *   happened shortly after a stutter.
 *
 * The user-visible symptom of both is identical: "my phone froze and there is nothing
 * in the diagnostics list". These tests are the only way to know that is fixed.
 */
class OeaStallPolicyTest {

    private val tick = OeaStallPolicy.TICK_MS
    private val stallTicks = OeaStallPolicy.STALL_TICKS

    // ------------------------------------------------------------------ verdict

    @Test fun aServedTokenIsFine() {
        assertEquals(OeaStallPolicy.Verdict.FINE, OeaStallPolicy.verdict(0))
        assertEquals(OeaStallPolicy.Verdict.FINE, OeaStallPolicy.verdict(1))
        assertEquals(OeaStallPolicy.Verdict.FINE, OeaStallPolicy.verdict(stallTicks - 1))
    }

    @Test fun theFirstTickAtTheThresholdIsAStall() {
        assertEquals(OeaStallPolicy.Verdict.STALL, OeaStallPolicy.verdict(stallTicks))
    }

    @Test fun aLongEnoughSilenceIsAFreeze() {
        val frozenTicks = OeaStallPolicy.FROZEN_MS / tick
        assertEquals(OeaStallPolicy.Verdict.FROZEN, OeaStallPolicy.verdict(frozenTicks))
        assertEquals(OeaStallPolicy.Verdict.FROZEN, OeaStallPolicy.verdict(frozenTicks * 5))
    }

    @Test fun aFreezeIsAlsoAStallSoItMustBeTestedFirst() {
        // The stronger condition has to win, or a freeze is recorded as a stutter and
        // nothing escalates. This is the whole reason `verdict` orders its branches.
        val frozenTicks = OeaStallPolicy.FROZEN_MS / tick
        assertTrue(frozenTicks >= stallTicks)
        assertEquals(OeaStallPolicy.Verdict.FROZEN, OeaStallPolicy.verdict(frozenTicks))
    }

    @Test fun justUnderAFreezeIsStillOnlyAStall() {
        val almost = OeaStallPolicy.FROZEN_MS / tick - 1
        assertEquals(OeaStallPolicy.Verdict.STALL, OeaStallPolicy.verdict(almost))
    }

    // ----------------------------------------------------------------- duration

    @Test fun theDurationIsTheWholeSilence() {
        // A ten second freeze must be reported as ten seconds, not as the six-tick
        // threshold. Losing the duration is losing the diagnosis.
        assertEquals(10_000L, OeaStallPolicy.blockedMs(10))
        assertEquals(OeaStallPolicy.FROZEN_MS, OeaStallPolicy.blockedMs(OeaStallPolicy.FROZEN_MS / tick))
    }

    @Test fun zeroTicksIsZeroMilliseconds() {
        assertEquals(0L, OeaStallPolicy.blockedMs(0))
    }

    // ----------------------------------------------------------------- recording

    @Test fun aFineSampleIsNeverRecorded() {
        assertFalse(OeaStallPolicy.shouldRecord(OeaStallPolicy.Verdict.FINE, Long.MAX_VALUE))
    }

    @Test fun aStallRespectsTheCooldown() {
        // Two stutters ten seconds apart are one entry, not two: the log is small and
        // a burst would push out the incident that matters.
        assertFalse(OeaStallPolicy.shouldRecord(OeaStallPolicy.Verdict.STALL, 10_000L))
        assertFalse(OeaStallPolicy.shouldRecord(OeaStallPolicy.Verdict.STALL, OeaStallPolicy.COOLDOWN_MS - 1))
        assertTrue(OeaStallPolicy.shouldRecord(OeaStallPolicy.Verdict.STALL, OeaStallPolicy.COOLDOWN_MS))
    }

    @Test fun aFreezeIgnoresTheCooldown() {
        // The bug this pins. A freeze one second after a recorded stutter used to be
        // suppressed, leaving the freeze out of the log entirely.
        assertTrue(OeaStallPolicy.shouldRecord(OeaStallPolicy.Verdict.FROZEN, 0))
        assertTrue(OeaStallPolicy.shouldRecord(OeaStallPolicy.Verdict.FROZEN, 1_000L))
    }

    @Test fun everyFreezeIsRecordedHoweverLongTheGap() {
        listOf(0L, 500L, 29_999L, 30_000L, 600_000L).forEach { gap ->
            assertTrue(
                "a freeze after a ${gap}ms gap must be recorded",
                OeaStallPolicy.shouldRecord(OeaStallPolicy.Verdict.FROZEN, gap)
            )
        }
    }

    // --------------------------------------------------------------- thresholds

    @Test fun theFreezeThresholdIsWellPastAndroidAnr() {
        // Android's own ANR dialog fires at five seconds for a foreground app, so a
        // "freeze" threshold below that would call ordinary slowness a freeze.
        assertTrue(OeaStallPolicy.FROZEN_MS > 5_000L)
        assertTrue(OeaStallPolicy.FROZEN_MS >= stallTicks * tick)
    }

    @Test fun aFreezeTakesSeveralSamplesToDetect() {
        // If the threshold were a single tick, every frame drop would escalate to a
        // Home rebuild.
        assertTrue(OeaStallPolicy.FROZEN_MS / tick > stallTicks)
    }
}
