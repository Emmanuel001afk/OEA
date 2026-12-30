package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Who decides which language a film is transcribed in.
 *
 * This is the rule the whole subtitle feature turns on. Get it wrong in one
 * direction and a French film is written as mangled English with nothing on
 * screen admitting a guess was made; get it wrong in the other and every film
 * needs a language picker before it can be watched. What is pinned here:
 *
 *  * a correction for this film wins when its metadata is wrong;
 *  * otherwise a global default selects only among tagged tracks, or is a fallback
 *    when metadata is absent; the phone is the final fallback;
 *  * nothing is ever invented — no language means no language, not an English
 *    guess;
 *  * a multi-audio film says so, and the user's own pick wins when the film
 *    carries it;
 *  * tags arrive in every spelling a container uses (`fre`, `fr-FR`, `UND`) and
 *    leave in one shape a recognizer accepts.
 */
class OeaCaptionLanguageTest {

    private fun plan(
        spoken: List<String> = emptyList(),
        chosen: String? = null,
        phone: String? = "en",
        override: String? = null
    ) = OeaCaptionLanguage.plan(spoken, chosen, phone, override)

    @Test
    fun aSingleAudioTrackTagOutranksTheGlobalDefault() {
        val decided = plan(spoken = listOf("fr"), chosen = "en", phone = "en")
        assertEquals("fr", decided.tag)
        assertEquals(OeaCaptionLanguage.Source.FILM, decided.source)
    }

    @Test
    fun theGlobalDefaultSelectsOnlyATaggedTrackThatActuallyExists() {
        val available = plan(spoken = listOf("en", "fr"), chosen = "fr", phone = "en")
        assertEquals("fr", available.tag)
        val unavailable = plan(spoken = listOf("en", "fr"), chosen = "yo", phone = "en")
        assertEquals("en", unavailable.tag)
        assertEquals(OeaCaptionLanguage.Source.FILM, unavailable.source)
    }

    @Test
    fun aPerFilmCorrectionCanOverrideIncorrectSingleTrackMetadata() {
        val decided = plan(spoken = listOf("fr"), chosen = "en", phone = "en", override = "en")
        assertEquals("en", decided.tag)
        assertEquals(OeaCaptionLanguage.Source.FILM_OVERRIDE, decided.source)
        assertTrue(decided.summary().contains("Your correction"))
        assertTrue(decided.summary().contains("French"))
    }

    @Test
    fun theUsersDefaultBeatsThePhonesLanguageWhenMetadataIsAbsent() {
        val decided = plan(spoken = emptyList(), chosen = "yo", phone = "en")
        assertEquals("yo", decided.tag)
        assertEquals(OeaCaptionLanguage.Source.CHOSEN, decided.source)
    }

    @Test
    fun knownNonLanguageMarkersStillUseTheConfiguredFallback() {
        for (marker in listOf("und", "unknown", "mul", "zxx")) {
            val decided = plan(spoken = listOf(marker), chosen = "fr", phone = "en")
            assertEquals(marker, "fr", decided.tag)
            assertEquals(OeaCaptionLanguage.Source.CHOSEN, decided.source)
            assertTrue(decided.unrecognisedTags.isEmpty())
        }
    }

    @Test
    fun aPresentButUnsupportedTagIsNotSilentlyOverriddenByTheGlobalDefault() {
        val decided = plan(spoken = listOf("xyz"), chosen = "en", phone = "fr")
        assertEquals("", decided.tag)
        assertEquals(OeaCaptionLanguage.Source.UNKNOWN, decided.source)
        assertEquals(listOf("xyz"), decided.unrecognisedTags)
        assertTrue(decided.summary().contains("unrecognised audio-language tags"))
    }

    @Test
    fun thePhoneIsOnlyTheLastResortAndIsNamedAsSuch() {
        val decided = plan(spoken = emptyList(), chosen = null, phone = "en")
        assertEquals("en", decided.tag)
        assertEquals(OeaCaptionLanguage.Source.PHONE, decided.source)
        // The wording has to admit it is a fallback, not present it as the film's.
        assertTrue(decided.summary().contains("this phone's language"))
    }

    @Test
    fun nothingIsInventedWhenTheFilmAndThePhoneSayNothing() {
        val decided = plan(spoken = emptyList(), chosen = null, phone = null)
        assertEquals("", decided.tag)
        assertEquals(OeaCaptionLanguage.Source.UNKNOWN, decided.source)
        assertTrue(decided.summary().contains("choose the language spoken"))
    }

    @Test
    fun aDualAudioFilmNamesEveryLanguageAndPicksTheOneTheUserChose() {
        val decided = plan(spoken = listOf("en", "fr"), chosen = "fr", phone = "en")
        // The user picked French and the film carries French, so that is the track
        // to listen to — not the first one just because it plays first.
        assertEquals("fr", decided.tag)
        assertTrue(decided.ambiguous)
        assertEquals(listOf("en", "fr"), decided.spoken)
    }

    @Test
    fun aDualAudioFilmNobodyChoseForFallsBackToTheTrackThatPlaysFirst() {
        val decided = plan(spoken = listOf("en", "fr"), chosen = null, phone = "yo")
        assertEquals("en", decided.tag)
        assertEquals(OeaCaptionLanguage.Source.FILM, decided.source)
    }

    @Test
    fun theDecoderCanChooseTheAudioStreamMatchingTheSpokenLanguage() {
        assertEquals(1, OeaCaptionLanguage.preferredAudioTrackIndex(listOf("eng", "fre"), "fr"))
        assertEquals(0, OeaCaptionLanguage.preferredAudioTrackIndex(listOf("en-US", "fr-FR"), "en"))
        assertNull(OeaCaptionLanguage.preferredAudioTrackIndex(listOf("und", null), "fr"))
        assertNull(OeaCaptionLanguage.preferredAudioTrackIndex(listOf("en", "fr"), "yo"))
    }

    @Test
    fun aRepeatedLanguageIsNotTreatedAsADualAudioFilm() {
        val decided = plan(spoken = listOf("fr", "fr", "FR"))
        assertFalse(decided.ambiguous)
        assertEquals(listOf("fr"), decided.spoken)
    }

    @Test
    fun everySpellingAContainerUsesLandsOnOneTag() {
        // `fre` is the ISO-639-2/B spelling Matroska writes, `fr-FR` is what an MP4
        // carries when it carries a region, `fr` is the plain form.
        for (spelling in listOf("fr", "FR", "fre", "fr-FR", "fr_FR", " French ")) {
            assertEquals(spelling, "fr", OeaCaptionLanguage.normalise(spelling))
        }
        // A region on a language the catalogue knows by its base tag still resolves.
        assertEquals("pt", OeaCaptionLanguage.normalise("pt-BR"))
        // Chinese script variants are distinct speech-recognition locales.
        assertEquals("zh-hant", OeaCaptionLanguage.normalise("zh-TW"))
    }

    @Test
    fun anUnmarkedTrackIsNotALanguage() {
        // This is the important one: `und` means "the muxer did not say", and turning
        // that into a plan would be inventing a language out of a shrug.
        for (blank in listOf(null, "", "  ", "und", "UND", "unknown", "mul", "zxx", "auto")) {
            assertNull("'$blank' must not become a language", OeaCaptionLanguage.normalise(blank))
        }
    }

    @Test
    fun aJobInTheWrongLanguageIsCaughtBeforeItRuns() {
        assertTrue(OeaCaptionLanguage.mismatch("en", listOf("fr")))
        // Nothing known about the film is not a mismatch: there is nothing to correct.
        assertFalse(OeaCaptionLanguage.mismatch("en", emptyList()))
        assertFalse(OeaCaptionLanguage.mismatch("fr-FR", listOf("fr")))
        assertFalse(OeaCaptionLanguage.mismatch(null, listOf("fr")))
        // A dual-audio film that carries the job's language is not wrong.
        assertFalse(OeaCaptionLanguage.mismatch("fr", listOf("en", "fr")))
    }

    @Test
    fun theSourceCodeSurvivesBeingWrittenDown() {
        // The plan is shown to the user and, on a queue row, remembered; the codes
        // round-trip so a stored one still says the same thing.
        OeaCaptionLanguage.Source.entries.forEach { source ->
            assertEquals(source, OeaCaptionLanguage.Source.of(source.code))
        }
        assertEquals(OeaCaptionLanguage.Source.UNKNOWN, OeaCaptionLanguage.Source.of("nonsense"))
    }
}
