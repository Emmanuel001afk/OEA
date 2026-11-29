package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a written-from-sound track looks like once the recognizer has answered.
 *
 * The timing is somebody else's job (OeaSpeechRegions); this pins the text: the
 * capital that has to arrive, the "[MUSIC]" that has to leave, the line that has
 * to break in two, and the cue that must not be invented for a stretch where
 * nobody spoke.
 */
class OeaCaptionsTest {

    private fun region(start: Long, end: Long) = OeaSpeechRegions.Region(start, end)

    @Test fun aRecognisersSentenceBecomesASentence() {
        assertEquals("Nobody tells me anything.", OeaCaptions.tidy("  nobody tells me anything  "))
    }

    @Test fun punctuationThatIsAlreadyThereIsLeftAlone() {
        assertEquals("Where were you?", OeaCaptions.tidy("Where were you?"))
        assertEquals("Hello.", OeaCaptions.tidy("hello."))
    }

    @Test fun theSoundsARecognizerReportsAreNotDialogue() {
        assertEquals("", OeaCaptions.tidy("[MUSIC]"))
        assertEquals("", OeaCaptions.tidy("(applause)"))
        assertEquals("", OeaCaptions.tidy("♪ ♪"))
        assertEquals("", OeaCaptions.tidy("   "))
        assertEquals("", OeaCaptions.tidy(null))
    }

    @Test fun aLongLineIsBrokenInTwoRatherThanAcrossTheWholePicture() {
        val wrapped = OeaCaptions.wrap("I have been waiting for you since the day the boats came in", 30)
        val lines = wrapped.split("\n")
        assertEquals(2, lines.size)
        lines.forEach { assertTrue(it, it.length <= 34) }
        assertEquals("I have been waiting for you since the day the boats came in", lines.joinToString(" "))
    }

    @Test fun aShortLineIsNotBrokenAtAll() {
        assertEquals("Come here.", OeaCaptions.wrap("Come here.", 42))
    }

    @Test fun aCueTakesItsTimingFromTheMeasuredRegion() {
        val cues = OeaCaptions.cues(
            listOf(region(1000, 2200), region(3000, 4100)),
            listOf("nobody tells me anything", "where were you"),
            60_000
        )
        assertEquals(2, cues.size)
        assertEquals(1000L, cues[0].startMs)
        // Measured to 2200 ms, but "Nobody tells me anything." needs 1250 ms to be
        // read at 20 columns a second: pacing takes the missing 50 ms from the
        // silence after the cue, which is only 50 ms, and no more.
        assertEquals(2250L, cues[0].endMs)
        assertEquals(3000L, cues[1].startMs)
        // A recognizer reports the words, not the intent: what it gives back is a
        // statement unless the service punctuated it itself.
        assertEquals("Where were you.", cues[1].text)
    }

    @Test fun aRegionNobodySpokeInDoesNotBecomeACue() {
        val cues = OeaCaptions.cues(
            listOf(region(1000, 2000), region(3000, 4000)),
            listOf("first line", null),
            60_000
        )
        assertEquals(1, cues.size)
        assertEquals("First line.", cues[0].text)
    }

    @Test fun theSameLineHeardTwiceIsDrawnOnce() {
        val cues = OeaCaptions.cues(
            listOf(region(1000, 1800), region(2000, 2800)),
            listOf("run", "Run."),
            60_000
        )
        assertEquals(1, cues.size)
    }

    @Test fun aCueNeverRunsPastTheEndOfTheFilm() {
        val cues = OeaCaptions.cues(listOf(region(59_500, 61_000)), listOf("the end"), 60_000)
        assertEquals(1, cues.size)
        assertTrue(cues[0].endMs <= 60_000L)
    }

    @Test fun aCueMeasuredBeforeTheFilmStartsIsClampedToZero() {
        val cues = OeaCaptions.cues(listOf(region(-140, 900)), listOf("opening line"), 60_000)
        assertEquals(0L, cues[0].startMs)
    }

    @Test fun aSentenceTheRecogniserStoppedHalfwayIsOneCueNotTwo() {
        // Two regions, because the recognizer paused for breath; no closing
        // punctuation on the first, so it is the same sentence continuing.
        val cues = OeaCaptions.cues(
            listOf(region(1_000, 2_000), region(2_120, 3_200)),
            listOf("the man who", "walks in"),
            60_000
        )
        assertEquals(1, cues.size)
        assertEquals("The man who walks in.", cues[0].text)
        assertEquals(1_000L, cues[0].startMs)
        assertEquals(3_200L, cues[0].endMs)
    }

    @Test fun aFinishedSentenceIsNotGluedToTheNextOne() {
        val cues = OeaCaptions.cues(
            listOf(region(1_000, 2_000), region(2_120, 3_200)),
            listOf("Nobody tells me anything.", "Goodbye."),
            60_000
        )
        assertEquals(2, cues.size)
        assertEquals("Nobody tells me anything.", cues[0].text)
    }

    @Test fun aLongPauseSplitsEvenWithoutPunctuation() {
        val cues = OeaCaptions.cues(
            listOf(region(1_000, 2_000), region(3_400, 4_200)),
            listOf("the man who", "walks in"),
            60_000
        )
        assertEquals(2, cues.size)
    }

    @Test fun aQuestionMarkClosesTheSentenceWithoutADot() {
        assertTrue(OeaCaptions.endsSentence("Where were you?"))
        assertTrue(OeaCaptions.endsSentence("Right."))
        assertTrue(OeaCaptions.endsSentence("Stop!"))
        assertTrue(OeaCaptions.endsSentence("Really…"))
        assertTrue(OeaCaptions.endsSentence("谁说？"))
        assertFalse(OeaCaptions.endsSentence("谁说"))
        assertFalse(OeaCaptions.endsSentence("the man who"))
        assertFalse(OeaCaptions.endsSentence("and then"))
    }

    @Test fun twoJoinedRegionsStillBecomeOneReadableCue() {
        val first = "I have been waiting for you since the day the boats came in"
        val cues = OeaCaptions.cues(
            listOf(region(0, 3_000), region(3_050, 4_000)),
            listOf(first, "and nobody told me why"),
            60_000
        )
        assertEquals(1, cues.size)
        assertTrue(cues[0].text, cues[0].text.split("\n").size <= OeaCaptions.LINES)
    }

    @Test fun ideographsAreTwiceAsWideAsLetters() {
        assertEquals(4, OeaCaptions.columns("你好"))
        assertEquals(2, OeaCaptions.columns("ab"))
        assertEquals(3, OeaCaptions.columns("a你"))
    }

    @Test fun aChineseLineBreaksAtHalfTheCharactersBecauseTheyDrawTwiceAsWide() {
        val text = "今天天气很好我们一起去看电影吧今天天气很好我们一起去看电影吧"
        val lines = OeaCaptions.wrap(text).split("\n")
        assertEquals(2, lines.size)
        lines.forEach { line -> assertTrue(line, OeaCaptions.columns(line) <= OeaCaptions.LINE_CHARS) }
    }

    @Test fun aCueTooFastToReadIsGivenTheSilenceAfterIt() {
        val cues = OeaCaptions.cues(
            listOf(region(0, 1_000), region(9_000, 10_000)),
            listOf("This line is far too long to read in one second", "Fine."),
            60_000
        )
        assertEquals(2, cues.size)
        assertTrue("${cues[0].endMs}", cues[0].endMs > 1_000L)
        // Never over the next cue.
        assertTrue("${cues[0].endMs}", cues[0].endMs < 9_000L)
        assertEquals(0L, cues[0].startMs)
    }

    @Test fun aCueThatIsAlreadyReadableIsNotTouched() {
        val cue = OeaSubtitles.Cue(1_000L, 3_000L, "Short.")
        assertEquals(cue, OeaCaptions.pace(listOf(cue), 60_000).single())
    }

    @Test fun pacingStopsAtTheEndOfTheFilm() {
        val late = OeaSubtitles.Cue(59_000L, 59_500L, "This line cannot be read in half a second, not even close.")
        assertTrue(OeaCaptions.pace(listOf(late), 60_000).single().endMs <= 60_000L)
    }

    @Test fun pacingNeverHoldsACueOnScreenForEver() {
        val late = OeaSubtitles.Cue(0L, 100L, "word ".repeat(400).trim())
        assertTrue(OeaCaptions.pace(listOf(late)).single().endMs <= OeaCaptions.MAX_READING_MS)
    }

    @Test fun aCheckpointIsWrittenWithoutTheReadingSpeedPassSoItCanBeResumed() {
        val unpaced = OeaCaptions.cues(
            listOf(region(0, 1_000)),
            listOf("This line is far too long to read in one second"),
            60_000,
            pacing = false
        )
        // Measured only: a resumed run carries on from this time, and a cue that had
        // been extended here would have been extended twice by the finished track.
        assertEquals(1_000L, unpaced.single().endMs)
        // The finished track still gives the cue the room it needs.
        val paced = OeaCaptions.cues(
            listOf(region(0, 1_000)),
            listOf("This line is far too long to read in one second"),
            60_000
        )
        // 48 columns (tidy keeps the full stop) is 2.4 seconds at 20 a second.
        assertEquals(2_400L, paced.single().endMs)
    }

    @Test fun readingTimeFollowsTheTwentyColumnCeiling() {
        // 40 columns is two seconds at 20 columns a second.
        assertEquals(2_000L, OeaCaptions.readingMs("a".repeat(40)))
        // A very short line still gets the floor, not nothing.
        assertEquals(OeaCaptions.MIN_READING_MS, OeaCaptions.readingMs("Hi."))
    }

    @Test fun theCuesSayWhoWroteThemAndWhetherTheAudioLeftThePhone() {
        assertTrue(OeaCaptions.provenance(true).contains("never leaves"))
        assertTrue(OeaCaptions.provenance(false).contains("audio left the phone"))
    }
}
