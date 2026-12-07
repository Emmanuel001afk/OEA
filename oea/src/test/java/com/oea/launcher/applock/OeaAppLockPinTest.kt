package com.oea.launcher.applock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The App Lock PIN policy.
 *
 * This is the only thing standing between someone holding an unlocked phone and the
 * user's private apps, so both halves of it are pinned: what a PIN may be, and how much
 * guessing the lockout actually permits.
 */
class OeaAppLockPinTest {

    // ------------------------------------------------------------------ validation

    @Test fun aShortPinIsRefused() {
        assertEquals("PIN must be at least 4 digits", OeaAppLockPin.validate("123"))
    }

    @Test fun aLongPinIsRefused() {
        assertEquals("PIN must be at most 8 digits", OeaAppLockPin.validate("123456789"))
    }

    @Test fun lettersAreRefused() {
        assertEquals("PIN must be digits only", OeaAppLockPin.validate("12a4"))
    }

    @Test fun aRepeatedDigitIsRefused() {
        // 0000 is the first thing anyone tries.
        assertEquals("PIN cannot be the same digit repeated", OeaAppLockPin.validate("0000"))
        assertEquals("PIN cannot be the same digit repeated", OeaAppLockPin.validate("777777"))
    }

    @Test fun aRunIsRefusedInBothDirections() {
        // The second thing anyone tries.
        assertEquals("PIN cannot be a run like 1234 or 4321", OeaAppLockPin.validate("1234"))
        assertEquals("PIN cannot be a run like 1234 or 4321", OeaAppLockPin.validate("4321"))
        assertEquals("PIN cannot be a run like 1234 or 4321", OeaAppLockPin.validate("6789"))
    }

    @Test fun aRunThatWrapsPastNineIsStillARun() {
        // 7890 wraps, and is no harder to guess than 6789.
        assertEquals("PIN cannot be a run like 1234 or 4321", OeaAppLockPin.validate("7890"))
        assertEquals("PIN cannot be a run like 1234 or 4321", OeaAppLockPin.validate("2109"))
    }

    @Test fun anOrdinaryPinIsAccepted() {
        assertEquals(null, OeaAppLockPin.validate("1948"))
        assertEquals(null, OeaAppLockPin.validate("73519"))
        assertEquals(null, OeaAppLockPin.validate("26041985"))
    }

    @Test fun twoDigitsInARowIsNotARun() {
        // "12" appears inside 1948 only as a coincidence of two digits, and a rule that
        // rejected any pair in sequence would reject most good PINs.
        assertEquals(null, OeaAppLockPin.validate("2912"))
        assertEquals(null, OeaAppLockPin.validate("9124"))
    }

    // --------------------------------------------------------------------- storage

    @Test fun aStoredPinVerifiesOnlyWithTheRightPin() {
        val record = OeaAppLockPin.create("1948")
        assertTrue(OeaAppLockPin.matches("1948", record))
        assertFalse(OeaAppLockPin.matches("1949", record))
        assertFalse(OeaAppLockPin.matches("", record))
    }

    @Test fun theSamePinGetsADifferentRecordEachTime() {
        // A salt that is not random per record would let one rainbow table cover every
        // phone running OEA.
        val a = OeaAppLockPin.create("1948")
        val b = OeaAppLockPin.create("1948")
        assertNotEquals(a.salt, b.salt)
        assertNotEquals(a.digest, b.digest)
    }

    @Test fun theRecordDoesNotContainThePin() {
        val record = OeaAppLockPin.create("1948")
        assertFalse(record.digest.contains("1948"))
        assertFalse(record.salt.contains("1948"))
    }

    @Test fun aTamperedDigestDoesNotVerify() {
        val record = OeaAppLockPin.create("1948")
        assertFalse(OeaAppLockPin.matches("1948", record.copy(digest = "00")))
        // A salt that is not valid hex must fail closed, not throw.
        assertFalse(OeaAppLockPin.matches("1948", record.copy(salt = "zz")))
    }

    @Test fun stretchingIsConfiguredToCostSomething() {
        assertTrue("iterations must be a real stretch", OeaAppLockPin.create("1948").iterations >= 10_000)
    }

    // --------------------------------------------------------------------- lockout

    @Test fun fiveMistakesAreAllowedFreely() {
        // A person fat-fingering a PIN should not meet a wait on the first few tries.
        (1..OeaAppLockPin.FREE_ATTEMPTS).forEach { assertTrue(OeaAppLockPin.waitAfter(it) == 0L) }
    }

    @Test fun theSixthMistakeImposesAWait() {
        assertTrue(OeaAppLockPin.waitAfter(OeaAppLockPin.FREE_ATTEMPTS + 1) > 0L)
    }

    @Test fun theWaitGrowsAndThenStops() {
        val first = OeaAppLockPin.waitAfter(6)
        val second = OeaAppLockPin.waitAfter(7)
        assertTrue(second > first)
        // The cap is the point: an uncapped exponential locks a legitimate user out of
        // their own phone.
        assertEquals(OeaAppLockPin.MAX_WAIT_MS, OeaAppLockPin.waitAfter(50))
        assertTrue(OeaAppLockPin.waitAfter(1_000_000) <= OeaAppLockPin.MAX_WAIT_MS)
    }

    @Test fun aHugeAttemptCountDoesNotOverflowIntoNoWaitAtAll() {
        // The bug this guards: shifting a Long by 60+ wraps and produces a negative or
        // zero wait, which silently disables the lockout.
        (40..80).forEach { attempts ->
            assertTrue("attempts=$attempts", OeaAppLockPin.waitAfter(attempts) > 0L)
        }
    }

    @Test fun theWaitMessageReadsAsSecondsUnderAMinute() {
        assertEquals("Too many attempts. Try again in 30 s.", OeaAppLockPin.waitMessage(30_000))
        assertEquals("Too many attempts. Try again in 1 s.", OeaAppLockPin.waitMessage(1))
    }

    @Test fun theWaitMessageReadsAsMinutesOverOneMinute() {
        assertEquals("Too many attempts. Try again in 2 min.", OeaAppLockPin.waitMessage(61_000))
        assertEquals("Too many attempts. Try again in 5 min.", OeaAppLockPin.waitMessage(5 * 60_000))
    }

    // ------------------------------------------------------------------- attempts

    @Test fun theFirstAttemptsAreAllowed() {
        var record = OeaAppLockAttempts.Record()
        repeat(OeaAppLockPin.FREE_ATTEMPTS) {
            assertTrue(OeaAppLockAttempts.check(record, 10_000L) is OeaAppLockAttempts.Verdict.Allowed)
            record = OeaAppLockAttempts.failed(record, 10_000L)
        }
    }

    @Test fun theWaitBlocksUntilItExpires() {
        var record = OeaAppLockAttempts.Record()
        repeat(OeaAppLockPin.FREE_ATTEMPTS + 1) { record = OeaAppLockAttempts.failed(record, 1_000L) }
        val blocked = OeaAppLockAttempts.check(record, 2_000L)
        assertTrue(blocked is OeaAppLockAttempts.Verdict.Wait)
        // Once the wait has passed, attempts are allowed again without the counter
        // having to be reset by hand.
        val after = OeaAppLockAttempts.check(record, 1_000L + OeaAppLockPin.waitAfter(record.failures) + 1)
        assertTrue(after is OeaAppLockAttempts.Verdict.Allowed)
    }

    @Test fun aCorrectPinClearsTheCount() {
        var record = OeaAppLockAttempts.Record()
        repeat(4) { record = OeaAppLockAttempts.failed(record, 1_000L) }
        assertEquals(0, OeaAppLockAttempts.passed().failures)
    }

    @Test fun attemptsLeftNeverGoesNegative() {
        var record = OeaAppLockAttempts.Record()
        repeat(20) { record = OeaAppLockAttempts.failed(record, 1_000L) }
        assertEquals(0, OeaAppLockAttempts.attemptsLeft(record))
    }

    @Test fun aClockThatWentBackwardsDoesNotEraseTheWait() {
        // A device whose clock is moved back must not get its lockout cancelled: the
        // elapsed time clamps at zero rather than going negative.
        var record = OeaAppLockAttempts.Record()
        repeat(OeaAppLockPin.FREE_ATTEMPTS + 1) { record = OeaAppLockAttempts.failed(record, 50_000L) }
        assertTrue(OeaAppLockAttempts.check(record, 10_000L) is OeaAppLockAttempts.Verdict.Wait)
    }
}
