package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OeaCaptionAccuracyTest {

    private fun cue(start: Long, end: Long, text: String) = OeaSubtitles.Cue(start, end, text)

    private fun track(tag: String, vararg cues: OeaSubtitles.Cue) = OeaSubtitles.Track(
        name = "test.$tag.srt",
        cues = cues.toList(),
        language = OeaSubtitleLanguages.resolve(tag)
    )

    @Test
    fun wordErrorRateIgnoresCasePunctuationAndCueSplits() {
        val reference = listOf(cue(0, 1_000, "Hello, WORLD! We're"), cue(1_000, 2_000, "ready."))
        val generated = listOf(cue(0, 2_000, "hello world we’re ready"))

        val result = OeaCaptionAccuracy.compare(reference, generated)

        assertEquals(OeaCaptionAccuracy.Unit.WORD, result.unit)
        assertEquals(4, result.referenceUnits)
        assertEquals(4, result.generatedUnits)
        assertEquals(0, result.edits)
        assertEquals(0.0, result.errorPercent!!, 0.001)
    }

    @Test
    fun wordErrorRateCountsSubstitutionsAgainstReferenceWords() {
        val result = OeaCaptionAccuracy.compare(
            listOf(cue(0, 2_000, "We saw the ship.")),
            listOf(cue(0, 2_000, "We saw a ship."))
        )

        assertEquals(4, result.referenceUnits)
        assertEquals(1, result.edits)
        assertEquals(25.0, result.errorPercent!!, 0.001)
    }

    @Test
    fun wordErrorRateCountsMissingAndExtraWords() {
        val result = OeaCaptionAccuracy.compare(
            listOf(cue(0, 2_000, "we saw the ship")),
            listOf(cue(0, 2_000, "we saw ship today"))
        )

        assertEquals(4, result.referenceUnits)
        assertEquals(2, result.edits)
        assertEquals(50.0, result.errorPercent!!, 0.001)
    }

    @Test
    fun cjkUsesCharacterErrorRateInsteadOfTreatingASentenceAsOneWord() {
        val result = OeaCaptionAccuracy.compare(
            track("ja", cue(0, 2_000, "東京駅")),
            track("ja", cue(0, 2_000, "東京港"))
        )!!

        assertEquals(OeaCaptionAccuracy.Unit.CHARACTER, result.unit)
        assertEquals(3, result.referenceUnits)
        assertEquals(1, result.edits)
        assertEquals(100.0 / 3.0, result.errorPercent!!, 0.001)
    }

    @Test
    fun thaiUsesCharacterErrorRateBecauseSpacesDoNotMarkEveryWord() {
        val result = OeaCaptionAccuracy.compare(
            track("th", cue(0, 2_000, "ภาษาไทย")),
            track("th", cue(0, 2_000, "ภาษาไทน"))
        )!!

        assertEquals(OeaCaptionAccuracy.Unit.CHARACTER, result.unit)
        assertEquals(7, result.referenceUnits)
        assertEquals(1, result.edits)
    }

    @Test
    fun differentNamedLanguagesCannotBeComparedAsSourceAccuracy() {
        assertNull(
            OeaCaptionAccuracy.compare(
                track("fr", cue(0, 1_000, "Bonjour.")),
                track("en", cue(0, 1_000, "Hello."))
            )
        )
    }

    @Test
    fun noReferenceWordsHasNoDefinedErrorRate() {
        val result = OeaCaptionAccuracy.compare(
            listOf(cue(0, 1_000, "   ")),
            listOf(cue(0, 1_000, "hallucinated words"))
        )

        assertEquals(0, result.referenceUnits)
        assertEquals(2, result.generatedUnits)
        assertNull(result.errorPercent)
    }

    @Test
    fun identicalCueWindowsHaveFullTimingOverlap() {
        val cues = listOf(cue(1_000, 2_000, "first"), cue(3_000, 4_000, "second"))
        val result = OeaCaptionAccuracy.compare(cues, cues)

        assertEquals(2_000L, result.referenceCueMs)
        assertEquals(2_000L, result.generatedCueMs)
        assertEquals(2_000L, result.overlappingCueMs)
        assertEquals(100.0, result.timingOverlapPercent!!, 0.001)
    }

    @Test
    fun timingOverlapMergesOverlappingCuesAndUsesIntersectionOverUnion() {
        val result = OeaCaptionAccuracy.compare(
            listOf(cue(1_000, 2_000, "a"), cue(1_500, 2_500, "b")),
            listOf(cue(1_500, 2_500, "a"), cue(3_000, 3_500, "b"))
        )

        assertEquals(1_500L, result.referenceCueMs)
        assertEquals(1_500L, result.generatedCueMs)
        assertEquals(1_000L, result.overlappingCueMs)
        assertEquals(2_000L, result.unionCueMs)
        assertEquals(50.0, result.timingOverlapPercent!!, 0.001)
    }

    @Test
    fun invalidOrNegativeCueWindowsDoNotInflateTimingOverlap() {
        val result = OeaCaptionAccuracy.compare(
            listOf(cue(-10, 50, "reference"), cue(100, 100, "zero length"), cue(200, 500, "valid")),
            listOf(cue(200, 500, "valid"))
        )

        assertEquals(300L, result.referenceCueMs)
        assertEquals(300L, result.generatedCueMs)
        assertEquals(300L, result.overlappingCueMs)
        assertTrue(result.timingOverlapPercent!! > 99.9)
    }
}
