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

    @Test fun aHiccupIsRetriedButAPropertyOfThePhoneIsNot() {
        // Things that can be different a second later: worth one more attempt.
        assertTrue(OeaCaptionGuard.isTransient("The working audio went missing while it was being read"))
        assertTrue(OeaCaptionGuard.isTransient("The online recognizer could not reach its network service"))
        assertTrue(OeaCaptionGuard.isTransient("The soundtrack could not be read (IOException)"))
        // Repeating a whole film after a clear no-text result only wastes time;
        // the viewer needs to correct the spoken-language/model choice instead.
        assertFalse(OeaCaptionGuard.isTransient("The recognizer heard no words it could transcribe"))
        assertFalse(OeaCaptionGuard.isTransient("No speech was found in that part of the clip"))
        assertFalse(OeaCaptionGuard.isTransient("The recognizer returned no text for Japanese"))
        // Things that cannot: retrying them is noise, and hides the real answer.
        assertFalse(OeaCaptionGuard.isTransient("Writing subtitles from the sound needs Android 13 or newer."))
        assertFalse(OeaCaptionGuard.isTransient("This phone has no speech recognizer installed."))
        assertFalse(OeaCaptionGuard.isTransient("The recognizer refused to run: it wants the microphone permission"))
        assertFalse(OeaCaptionGuard.isTransient("This clip has no sound to read."))
        assertFalse(OeaCaptionGuard.isTransient("Not enough free space for the working audio: this run needs about 340 MB"))
    }

    @Test fun aPathAndAnErrnoAreNotAnExplanation() {
        val enoent = java.io.FileNotFoundException(
            "/data/user/0/com.oea.launcher/cache/vip-caption-80250364554638.pcm: open failed: ENOENT (No such file or directory)"
        )
        val line = OeaCaptionGuard.friendlyFailure(enoent)
        // The row said the path; it must say the cause and what to do instead.
        assertFalse(line, line.contains("/data/user/"))
        assertTrue(line, line.contains("Free some space"))
        assertTrue(line, line.contains("anything already written is kept"))

        val full = java.io.IOException("write failed: ENOSPC (No space left on device)")
        assertTrue(OeaCaptionGuard.friendlyFailure(full).contains("ran out of space"))

        val denied = SecurityException("Permission Denial")
        assertTrue(OeaCaptionGuard.friendlyFailure(denied).contains("refused access"))

        // Anything else keeps its type rather than inventing a cause.
        assertEquals(
            "The soundtrack could not be read (IllegalStateException).",
            OeaCaptionGuard.friendlyFailure(IllegalStateException("boom"))
        )
    }
}
