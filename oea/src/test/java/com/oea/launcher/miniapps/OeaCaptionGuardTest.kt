package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two conditions that make a subtitle run pointless or harmful.
 *
 * Both are plain functions on purpose: the answer must be the same on every phone,
 * it must be available *before* a two-hour job starts, and a run that begins on a
 * phone that cannot do the work is a promise broken slowly.
 */
class OeaCaptionGuardTest {

    @Test fun anOlderAndroidIsToldSoWhenTheButtonIsTapped() {
        assertEquals(
            "Writing subtitles from the sound needs Android 13 or newer",
            OeaCaptionGuard.blocker(sdk = 31, recognizerAvailable = true)
        )
        assertEquals(
            "Writing subtitles from the sound needs Android 13 or newer",
            OeaCaptionGuard.blocker(sdk = 32, recognizerAvailable = false)
        )
    }

    @Test fun aPhoneWithNoRecognizerSaysThatInsteadOfRunningForAnHour() {
        assertEquals(
            "This phone has no speech recognizer installed",
            OeaCaptionGuard.blocker(sdk = 34, recognizerAvailable = false)
        )
    }

    @Test fun aPhoneThatCanDoItIsToldToGoAhead() {
        assertNull(OeaCaptionGuard.blocker(sdk = 33, recognizerAvailable = true))
        assertNull(OeaCaptionGuard.blocker(sdk = 35, recognizerAvailable = true))
    }

    @Test fun theRunOnlyParksWhenThePhoneIsActuallyThrottling() {
        // NONE, LIGHT, MODERATE: warm, and not a reason to stop writing subtitles.
        assertFalse(OeaCaptionGuard.shouldPauseForHeat(0))
        assertFalse(OeaCaptionGuard.shouldPauseForHeat(1))
        assertFalse(OeaCaptionGuard.shouldPauseForHeat(2))
        // SEVERE and above: the recognizer starts dropping sessions.
        assertTrue(OeaCaptionGuard.shouldPauseForHeat(3))
        assertTrue(OeaCaptionGuard.shouldPauseForHeat(4))
        assertTrue(OeaCaptionGuard.shouldPauseForHeat(6))
    }
}
