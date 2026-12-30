package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The subtitle reader, which is the one part of VIP that can be checked without a
 * phone: it takes text in and hands cue times out.
 *
 * These are the answers that were wrong before. A file written on Windows starts
 * with a byte-order mark, and the mark was treated as the first character of the
 * cue number, so "1" stopped looking like an index and became the first line of
 * dialogue. The same filter that removed cue numbers also removed any line of
 * dialogue that happened to be a number. WebVTT cue identifiers were painted on
 * screen because everything but the timing line was treated as text.
 */
class OeaSubtitlesTest {

    private val srt = """
        1
        00:00:01,000 --> 00:00:02,500
        Hello

        2
        00:00:03,000 --> 00:00:04,000
        Two
    """.trimIndent()

    @Test fun cueNumbersAreNotDialogue() {
        val track = OeaSubtitles.parse("film.srt", srt)!!
        assertEquals(2, track.count)
        assertEquals("Hello", track.cues[0].text)
        assertEquals("Two", track.cues[1].text)
    }

    @Test fun byteOrderMarkDoesNotBecomeDialogue() {
        val track = OeaSubtitles.parse("film.srt", "\uFEFF" + srt)!!
        assertEquals(2, track.count)
        assertEquals("Hello", track.cues[0].text)
        assertEquals(1_000L, track.cues[0].startMs)
    }

    @Test fun dialogueThatIsOnlyANumberSurvives() {
        val number = """
            1
            00:00:01,000 --> 00:00:02,000
            42

            2
            00:00:03,000 --> 00:00:04,000
            1984
        """.trimIndent()
        val track = OeaSubtitles.parse("film.srt", number)!!
        assertEquals("42", track.cues[0].text)
        assertEquals("1984", track.cues[1].text)
    }

    @Test fun multiLineCueKeepsEveryLine() {
        val track = OeaSubtitles.parse("film.srt", "1\n00:00:01,000 --> 00:00:04,000\nFirst line\nSecond line")!!
        assertEquals("First line\nSecond line", track.cues[0].text)
    }

    @Test fun webVttIsReadAndItsCueIdentifierIsNotText() {
        val vtt = """
            WEBVTT

            cue-1
            00:00:01.000 --> 00:00:02.000
            Hi there
        """.trimIndent()
        val track = OeaSubtitles.parse("film.vtt", vtt)!!
        assertEquals(1, track.count)
        assertEquals("Hi there", track.cues[0].text)
    }

    @Test fun timingIsReadInMilliseconds() {
        val track = OeaSubtitles.parse("film.srt", "1\n00:01:02,345 --> 00:01:04,500\nLong one")!!
        assertEquals(62_345L, track.cues[0].startMs)
        assertEquals(64_500L, track.cues[0].endMs)
    }

    @Test fun shortTimestampsInMinutesAreAccepted() {
        val track = OeaSubtitles.parse("film.srt", "1\n01:30,000 --> 01:32,000\nLate")!!
        assertEquals(90_000L, track.cues[0].startMs)
        assertEquals(92_000L, track.cues[0].endMs)
    }

    @Test fun inlineMarkupIsStripped() {
        val track = OeaSubtitles.parse("film.srt", "1\n00:00:01,000 --> 00:00:02,000\n<i>Whispered</i>")!!
        assertEquals("Whispered", track.cues[0].text)
    }

    @Test fun anOffsetMovesEveryCueAndNeverGoesNegative() {
        val track = OeaSubtitles.parse("film.srt", srt)!!
        val later = OeaSubtitles.shifted(track, 1_000L)
        assertEquals(2_000L, later.cues[0].startMs)
        val earlier = OeaSubtitles.shifted(track, -5_000L)
        assertEquals(0L, earlier.cues[0].startMs)
        assertTrue(earlier.cues[0].endMs >= 1L)
    }

    @Test fun theCueAtATimeIsTheOnePlaying() {
        val track = OeaSubtitles.parse("film.srt", srt)!!
        assertEquals("Hello", track.at(1_500L))
        assertEquals("Two", track.at(3_500L))
    }

    @Test fun silenceIsNotFilledWithAnOldCue() {
        val track = OeaSubtitles.parse("film.srt", srt)!!
        assertNull(track.at(0L))
        assertNull(track.at(20_000L))
    }

    @Test fun filesThatCannotBeRenderedAreRefusedRatherThanGuessed() {
        assertNull(OeaSubtitles.parse("film.ass", "[Script Info]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hello"))
        assertNull(OeaSubtitles.parse("empty.srt", ""))
        assertNull(OeaSubtitles.parse("noise.srt", "this file has no timings at all"))
    }

    @Test fun theDialogueOfAnAssFileIsReadAndItsStylingIsNot() {
        val ass = listOf(
            "[Script Info]",
            "ScriptType: v4.00+",
            "",
            "[V4+ Styles]",
            "Format: Name, Fontname, Fontsize",
            "Style: Default,Arial,20",
            "",
            "[Events]",
            "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text",
            "Dialogue: 0,0:00:01.00,0:00:03.50,Default,,0,0,0,,{\\an8}Bonsoir, mon ami.",
            "Dialogue: 0,0:00:04.00,0:00:06.00,Default,,0,0,0,,Deux lignes\\Nsur deux rangs",
            "Comment: 0,0:00:07.00,0:00:08.00,Default,,0,0,0,,This is a note, not dialogue"
        ).joinToString("\n")
        val track = OeaSubtitles.parse("Film.fr.ass", ass)!!
        assertEquals(2, track.cues.size)
        assertEquals("Bonsoir, mon ami.", track.cues[0].text)
        assertEquals(1_000L, track.cues[0].startMs)
        assertEquals(3_500L, track.cues[0].endMs)
        assertEquals("Deux lignes\nsur deux rangs", track.cues[1].text)
        assertEquals("fr", track.language?.tag)
    }

    @Test fun anAssScriptIsReadByItsContentWhenTheNameSaysSomethingElse() {
        val ass = listOf(
            "[Script Info]",
            "[Events]",
            "Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text",
            "Dialogue: Marked=0,0:00:02.00,0:00:04.00,Default,,0,0,0,,A line from an SSA script"
        ).joinToString("\n")
        val track = OeaSubtitles.parse("movie.srt", ass)!!
        assertEquals("A line from an SSA script", track.cues.single().text)
        assertEquals(2_000L, track.cues.single().startMs)
    }

    @Test fun assMarkupIsNotDialogue() {
        assertEquals("Line one\nLine two", OeaSubtitles.cleanAss("{\\an8}Line one\\NLine two{\\fad(100,200)}"))
        assertEquals("Tom & Jerry", OeaSubtitles.cleanAss("Tom &amp; Jerry"))
        assertEquals("a b", OeaSubtitles.cleanAss("a\\hb"))
    }

    // ------------------------------------------------------------ multi-language

    @Test fun theTrackKnowsItsLanguageFromTheFileName() {
        assertEquals("fr", OeaSubtitles.parse("Movie.fr.srt", srt)!!.language?.tag)
        assertEquals("yo", OeaSubtitles.parse("Movie.Yoruba.srt", srt)!!.language?.tag)
        assertEquals("pt-BR", OeaSubtitles.parse("Movie.pt-BR.srt", srt)!!.language?.tag)
        assertEquals("en", OeaSubtitles.parse("Movie.eng.vtt", srt)!!.language?.tag)
    }

    @Test fun aFileWithoutLanguageMetadataDoesNotGuessFromASharedScript() {
        val arabic = "1\n00:00:01,000 --> 00:00:02,000\nمرحبا بكم في البيت"
        val cyrillic = "1\n00:00:01,000 --> 00:00:02,000\nПривет, как дела"
        val persian = "1\n00:00:01,000 --> 00:00:02,000\nفارسی زبان زیبا است"

        assertNull(OeaSubtitles.parse("subtitles.srt", arabic)!!.language)
        assertNull(OeaSubtitles.parse("subtitles.srt", cyrillic)!!.language)
        assertNull(OeaSubtitles.parse("subtitles.srt", persian)!!.language)
        // Explicit metadata remains authoritative, even for an ambiguous script.
        assertEquals("fa", OeaSubtitles.parse("subtitles.fa.srt", persian)!!.language?.tag)
        // Latin letters cannot name a language, so the track says so instead.
        assertNull(OeaSubtitles.parse("subtitles.srt", srt)!!.language)
    }

    @Test fun aTrackWithoutALanguageSaysSoInWords() {
        assertEquals("Language not named", OeaSubtitles.parse("subtitles.srt", srt)!!.languageLabel)
        assertEquals("Français · French", OeaSubtitles.parse("Movie.fr.srt", srt)!!.languageLabel)
    }

    @Test fun theFileFlagsSurviveParsing() {
        val forced = OeaSubtitles.parse("Movie.en.forced.srt", srt)!!
        assertTrue(forced.forced)
        assertFalse(forced.sdh)
        assertTrue(OeaSubtitles.parse("Movie.en.sdh.srt", srt)!!.sdh)
    }

    @Test fun anOffsetKeepsTheLanguageTheFlagsAndTheSource() {
        val track = OeaSubtitles.parse("Movie.en.forced.srt", srt)!!
            .copy(origin = "file:///films/Movie.en.forced.srt")
        val later = OeaSubtitles.shifted(track, 750L)
        assertEquals("en", later.language?.tag)
        assertTrue(later.forced)
        assertEquals("file:///films/Movie.en.forced.srt", later.origin)
        assertEquals(1_750L, later.cues[0].startMs)
        assertEquals(2, later.count)
    }

    @Test fun rightToLeftCuesAreIsolatedAndOthersAreNot() {
        val arabic = "مرحبا"
        assertEquals("\u202B$arabic\u202C", OeaSubtitles.display(arabic))
        assertEquals("Hello", OeaSubtitles.display("Hello"))
        assertTrue(OeaSubtitles.isRightToLeft(arabic))
        assertTrue(OeaSubtitles.isRightToLeft("שלום"))
        assertFalse(OeaSubtitles.isRightToLeft("Hello مرحبا"))
        assertFalse(OeaSubtitles.isRightToLeft("1984"))
        // A line already isolated is not isolated twice.
        assertEquals("\u202B$arabic\u202C", OeaSubtitles.display(OeaSubtitles.display(arabic)))
    }

    @Test fun twoLanguagesAreDrawnUnderEachOther() {
        val english = OeaSubtitles.parse("Movie.en.srt", srt)!!
        val french = OeaSubtitles.parse(
            "Movie.fr.srt",
            "1\n00:00:01,000 --> 00:00:02,500\nBonjour\n\n2\n00:00:03,000 --> 00:00:04,000\nDeux"
        )!!
        assertEquals("Hello\nBonjour", OeaSubtitles.together(english, french, 1_500L))
        // Either line can be drawn first: the player hands the on-top track
        // first when the second language is chosen to sit above the first.
        assertEquals("Bonjour\nHello", OeaSubtitles.together(french, english, 1_500L))
        assertEquals("Two\nDeux", OeaSubtitles.together(english, french, 3_500L))
        // One language alone still draws.
        assertEquals("Hello", OeaSubtitles.together(english, null, 1_500L))
        // The same file is not painted twice.
        assertEquals("Hello", OeaSubtitles.together(english, english, 1_500L))
        // Silence is silence, not the last line held on screen.
        assertNull(OeaSubtitles.together(english, french, 2_900L))
        assertNull(OeaSubtitles.together(null, null, 1_500L))
    }

    @Test fun aTrackCanBeWrittenBackOutAndReadAgain() {
        val track = OeaSubtitles.parse("Movie.en.srt", srt)!!
        val written = OeaSubtitles.toSrt(track)
        assertTrue(written.startsWith("1\n00:00:01,000 --> 00:00:02,500\nHello\n"))
        assertTrue(written.contains("\n\n2\n00:00:03,000 --> 00:00:04,000\nTwo\n"))
        val again = OeaSubtitles.parse("Movie.en.srt", written)!!
        assertEquals(track.cues, again.cues)
        assertEquals(track.count, again.count)
    }
    // ------------------------------------------------- overlapping cues, fixed

    /**
     * A cue that is still on screen must never read as nothing.
     *
     * This is the regression test for the bug that made subtitles look broken:
     * a chapter card up for a minute, with one line of narration starting inside
     * it, used to come back null a second into the card and stay null until the
     * next cue -- so the picture had a caption, and VIP drew none of it.
     */
    @Test fun aLongCueIsNotBlankedByAShortOneInsideIt() {
        val cues = listOf(
            OeaSubtitles.Cue(0L, 60_000L, "CHAPTER ONE"),
            OeaSubtitles.Cue(1_000L, 2_000L, "narration"),
            OeaSubtitles.Cue(3_000L, 4_000L, "more")
        )
        val track = OeaSubtitles.Track("test.srt", cues)
        // Every instant inside the card has something to show.
        listOf(500L, 1_500L, 2_500L, 3_500L, 30_000L, 59_999L).forEach { at ->
            assertTrue("nothing drawn at ${at}ms", track.at(at) != null)
        }
        // And the card is what is drawn where it is the longer cue, because a
        // heading that vanishes for a one-word caption reads as a glitch.
        assertEquals("CHAPTER ONE", track.at(2_500L))
        assertEquals("CHAPTER ONE", track.at(30_000L))
    }

    @Test fun aCueOutsideEverySpanIsStillNothing() {
        // The fix must not become "always show the last cue".
        val cues = listOf(
            OeaSubtitles.Cue(1_000L, 2_000L, "a"),
            OeaSubtitles.Cue(5_000L, 6_000L, "b")
        )
        val track = OeaSubtitles.Track("test.srt", cues)
        assertNull(track.at(2_500L))
        assertNull(track.at(6_001L))
        assertNull(track.at(0L))
    }

    @Test fun theFurthestCueBeforeTheFirstIsNothing() {
        val track = OeaSubtitles.Track("test.srt", listOf(OeaSubtitles.Cue(10_000L, 11_000L, "late")))
        assertNull(track.at(0L))
        assertNull(track.at(9_999L))
        assertEquals("late", track.at(10_000L))
    }

    @Test fun aCueEndsExactlyWhenItSaysItDoes() {
        val track = OeaSubtitles.Track("test.srt", listOf(OeaSubtitles.Cue(1_000L, 2_000L, "x")))
        assertEquals("x", track.at(1_000L))
        assertEquals("x", track.at(2_000L))
        assertNull(track.at(2_001L))
    }

    @Test fun anOutOfOrderFileIsStillRead() {
        // parse() sorts; at() depends on that ordering, so it is asserted here
        // rather than assumed.
        val text = """
            1
            00:00:05,000 --> 00:00:06,000
            Later

            2
            00:00:01,000 --> 00:00:02,000
            Earlier
        """.trimIndent()
        val track = OeaSubtitles.parse("film.srt", text)!!
        assertEquals("Earlier", track.cues[0].text)
        assertEquals("Earlier", track.at(1_500L))
        assertEquals("Later", track.at(5_500L))
    }
}
