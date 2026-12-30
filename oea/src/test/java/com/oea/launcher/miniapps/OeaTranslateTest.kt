package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The parts of translation that must not depend on a phone having Play services:
 * which languages can be offered, what code each becomes, and — the one that
 * matters most — that translating a track never moves a cue.
 */
class OeaTranslateTest {

    private fun track(vararg lines: String): OeaSubtitles.Track = OeaSubtitles.Track(
        name = "Movie.en",
        cues = lines.mapIndexed { index, line ->
            OeaSubtitles.Cue(index * 2000L, index * 2000L + 1800L, line)
        },
        language = OeaSubtitleLanguages.byTag("en")
    )

    @Test fun everyLanguageVIPOffersCanBeNamed() {
        val languages = OeaTranslate.languages()
        assertTrue("${languages.size}", languages.size >= 50)
        languages.forEach { language ->
            assertTrue(language.label, language.english.isNotBlank())
            assertTrue(language.tag, OeaTranslate.supports(language.tag))
        }
    }

    @Test fun aChineseTagBecomesTheOneChineseModel() {
        assertEquals("zh", OeaTranslate.code("zh-Hans"))
        assertEquals("zh", OeaTranslate.code("zh-Hant"))
        assertEquals("zh", OeaTranslate.code("zh-TW"))
    }

    @Test fun legacyCodesBecomeTheOnesTheModelsKnow() {
        assertEquals("he", OeaTranslate.code("iw"))
        assertEquals("id", OeaTranslate.code("in"))
        assertEquals("no", OeaTranslate.code("nb"))
        assertEquals("no", OeaTranslate.code("nn"))
        assertEquals("tl", OeaTranslate.code("fil"))
    }

    @Test fun aLanguageWithNoModelIsNotOffered() {
        assertNull(OeaTranslate.code("yo"))
        assertFalse(OeaTranslate.supports("yo"))
        assertFalse(OeaTranslate.supports(null))
        assertFalse(OeaTranslate.supports(""))
    }

    @Test fun theTargetsNeverIncludeTheLanguageItIsAlreadyIn() {
        val english = OeaSubtitleLanguages.byTag("en")
        val targets = OeaTranslate.targets(english)
        assertTrue(targets.none { OeaTranslate.code(it.tag) == "en" })
        assertTrue(targets.any { OeaTranslate.code(it.tag) == "fr" })
    }

    @Test fun aTranslationKeepsEveryCueWhereItWas() {
        val original = track("Hello there.", "Nobody tells me anything.", "Where were you?")
        val french = OeaSubtitleLanguages.byTag("fr")!!
        val translated = OeaTranslate.translated(
            original,
            french,
            listOf("Bonjour.", "Personne ne me dit rien.", "Où étiez-vous ?")
        )
        assertEquals(original.cues.size, translated.cues.size)
        original.cues.zip(translated.cues).forEach { (before, after) ->
            assertEquals(before.startMs, after.startMs)
            assertEquals(before.endMs, after.endMs)
        }
        assertEquals("Bonjour.", translated.cues[0].text)
        assertEquals(french, translated.language)
    }

    @Test fun aCueTheModelReturnedNothingForKeepsItsWords() {
        val original = track("Hello there.", "Second line.")
        val german = OeaSubtitleLanguages.byTag("de")!!
        val translated = OeaTranslate.translated(original, german, listOf("Hallo.", ""))
        assertEquals("Hallo.", translated.cues[0].text)
        assertEquals("Second line.", translated.cues[1].text)
    }

    @Test fun translationQualityFindsUnchangedAndMissingSourceLines() {
        val source = track("Hello there.", "Second line.", "Last line.")
        val german = OeaSubtitleLanguages.byTag("de")!!
        val output = OeaTranslate.translated(source, german, listOf("Hallo.", "", ""))
        val quality = OeaTranslate.quality(source.cues, output.cues)
        assertEquals(2, quality.unchangedLines)
        assertEquals(0, quality.missingLines)
        assertEquals(0, quality.extraLines)
        assertFalse(quality.complete)

        val short = OeaTranslate.quality(source.cues, output.cues.take(2))
        assertEquals(1, short.missingLines)
        assertFalse(short.complete)
    }

    @Test fun aTranslatedTrackDoesNotPretendToBeAFile() {
        val translated = OeaTranslate.translated(
            track("Hello."), OeaSubtitleLanguages.byTag("es")!!, listOf("Hola.")
        )
        assertNull(translated.origin)
        assertTrue(translated.name, translated.name.contains("ES"))
    }

    @Test fun aHindiFilmCanBeWrittenIntoEnglish() {
        // The pipeline a Hindi film takes: heard in Hindi, written into English.
        assertTrue(OeaTranslate.canTranslate("hi", "en"))
        assertTrue(OeaTranslate.canTranslate("hi-IN", "en-GB"))
        assertTrue(OeaTranslate.canTranslate("en", "hi"))
    }

    @Test fun theIndianAndAsianLanguagesMLKitHasNoModelForAreNotClaimed() {
        // Named honestly rather than offered and then failing: ML Kit has no
        // Malayalam, Punjabi, Sinhala, Nepali, Khmer, Burmese, Lao, Odia, Assamese
        // or Cantonese model, so a film in those cannot be machine-translated
        // on the phone.
        listOf("ml", "pa", "si", "ne", "km", "my", "lo", "or", "as", "yue").forEach { tag ->
            assertFalse(tag, OeaTranslate.canTranslate(tag, "en"))
            assertFalse(tag, OeaTranslate.supports(tag))
        }
        // The ones it does have models for.
        listOf("hi", "bn", "gu", "kn", "mr", "ta", "te", "ur", "th", "vi", "id", "ms", "ja", "ko", "zh", "tl")
            .forEach { tag -> assertTrue(tag, OeaTranslate.canTranslate(tag, "en")) }
    }

    @Test fun translatingIntoItselfIsNotATranslation() {
        assertFalse(OeaTranslate.canTranslate("hi", "hi"))
        assertFalse(OeaTranslate.canTranslate("hi", "hi-IN"))
        assertFalse(OeaTranslate.canTranslate("", "en"))
        assertFalse(OeaTranslate.canTranslate(null, "en"))
        assertFalse(OeaTranslate.canTranslate("hi", null))
    }

    @Test fun translatingIntoTheSameLanguageIsRefusedRatherThanDuplicated() {
        val english = OeaSubtitleLanguages.byTag("en")!!
        assertNull(OeaTranslate.translate(track("Hello."), english))
    }

    @Test fun aTrackInALanguageWithNoModelHasNoTargetsToOffer() {
        // A film heard in Yoruba is written from the sound perfectly well; it
        // just cannot be put into another language on this phone. Offering
        // targets anyway produced a sheet of rows that could only fail.
        val yoruba = OeaSubtitleLanguages.byTag("yo")!!
        assertTrue(OeaTranslate.targets(yoruba).isEmpty())
        assertTrue(OeaTranslate.targets(null).isEmpty())
    }

    @Test fun aCancelledTranslationStopsBeforeItStarts() {
        val french = OeaSubtitleLanguages.byTag("fr")!!
        assertNull(OeaTranslate.translate(track("Hello."), french, cancelled = { true }))
    }
}
