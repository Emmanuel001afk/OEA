package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reading a film's name off its file name, and choosing between the results.
 *
 * This is the part of the internet feature that can be wrong without anyone
 * noticing until a download lands: a query for "Way Home" finds nothing, a query
 * for "A Space Odyssey" finds a different film, and a result list sorted badly
 * hands the viewer someone else's cut. Everything here is a plain function; the
 * network is not involved.
 */
class OeaSubtitleSearchTest {

    @Test fun aReleaseNameBecomesTheTitleAndYearADatabaseKnows() {
        val matrix = OeaSubtitleSearch.parse("The.Matrix.1999.1080p.BluRay.x264-GROUP.mkv")
        assertEquals("The Matrix", matrix.title)
        assertEquals(1999, matrix.year)
        assertEquals("The Matrix 1999", matrix.query)
        assertEquals("The Matrix (1999)", matrix.display)

        val remux = OeaSubtitleSearch.parse(
            "The.Matrix.1999.2160p.UHD.BluRay.REMUX.HDR.HEVC.Atmos-TRiToN.mkv"
        )
        // The release group is not part of the film's name, and neither is the
        // codec — a query that keeps them finds nothing.
        assertEquals("The Matrix", remux.title)
        assertEquals(1999, remux.year)
    }

    @Test fun aTitleThatStartsWithAYearKeepsIt() {
        // The year is the *last* year-shaped number in the name. Taking the first
        // one turned this film into "A Space Odyssey" and searched for another one.
        val odyssey = OeaSubtitleSearch.parse("2001.A.Space.Odyssey.1968.720p.mkv")
        assertEquals("2001 A Space Odyssey", odyssey.title)
        assertEquals(1968, odyssey.year)

        // A number that is part of the title, with the year after it.
        val blade = OeaSubtitleSearch.parse("Blade.Runner.2049.2017.1080p.mkv")
        assertEquals("Blade Runner 2049", blade.title)
        assertEquals(2017, blade.year)
    }

    @Test fun anEpisodeIsRecognisedInEitherSpelling() {
        val spaced = OeaSubtitleSearch.parse("Breaking.Bad.S05E14.720p.HDTV.x264-KILLERS.mkv")
        assertEquals("Breaking Bad", spaced.title)
        assertEquals(5, spaced.season)
        assertEquals(14, spaced.episode)
        assertTrue(spaced.isEpisode)
        assertNull(spaced.year)

        val compact = OeaSubtitleSearch.parse("Breaking.Bad.5x14.mkv")
        assertEquals("Breaking Bad", compact.title)
        assertEquals(5, compact.season)
        assertEquals(14, compact.episode)
    }

    @Test fun aNameSomebodyChoseIsKeptAsItIs() {
        // No year, no episode, no release noise: this is a title, not a release.
        val rené = OeaSubtitleSearch.parse("Amelie.mkv")
        assertEquals("Amelie", rené.title)
        assertNull(rené.year)

        // A hyphen in a title is not a release group.
        val spider = OeaSubtitleSearch.parse("Spider-Man.No.Way.Home.mkv")
        assertEquals("Spider Man No Way Home", spider.title)
    }

    @Test fun aYearInTheMiddleOfTheNameKeepsItsPlace() {
        // "Yoruba" must not be eaten as a language tag: it is the film's name.
        val wedding = OeaSubtitleSearch.parse("Yoruba_Wedding_2024_HD.mkv")
        assertEquals("Yoruba Wedding", wedding.title)
        assertEquals(2024, wedding.year)
    }

    @Test fun aTitleIsNotTreatedLikeAReleaseName() {
        // A typed title must never be cut down: this is the bug that searched for
        // "Blade Runner" and returned the 1982 film's subtitles.
        assertFalse(OeaSubtitleSearch.looksLikeAFileName("Blade Runner 2049"))
        assertFalse(OeaSubtitleSearch.looksLikeAFileName("2001: A Space Odyssey"))
        assertFalse(OeaSubtitleSearch.looksLikeAFileName("Yoruba Wedding"))
        assertTrue(OeaSubtitleSearch.looksLikeAFileName("Blade.Runner.2049.2017.1080p.mkv"))
        assertTrue(OeaSubtitleSearch.looksLikeAFileName("Breaking.Bad.S05E14.720p.mkv"))
        assertTrue(OeaSubtitleSearch.looksLikeAFileName("Film.2021.BluRay.mkv"))
    }

    @Test fun theWantedLanguageComesFirstThenTheClosestRelease() {
        val wanted = OeaSubtitleSearch.Hit("1", "fr", "French", downloads = 90_000, url = "a", fileName = "a.srt")
        val rightCut = OeaSubtitleSearch.Hit(
            "2", "en", "English", releases = listOf("The.Matrix.1999.1080p.BluRay.x264-GROUP"),
            downloads = 10, url = "b", fileName = "b.srt"
        )
        val popularButWrongCut = OeaSubtitleSearch.Hit(
            "3", "en", "English", releases = listOf("The.Matrix.1999.HDRip.XviD"), downloads = 1_000_000,
            url = "c", fileName = "c.srt"
        )
        val ranked = OeaSubtitleSearch.rank(
            listOf(popularButWrongCut, rightCut, wanted),
            wantedLanguage = "en",
            releaseTags = OeaSubtitleSearch.releaseTags("The.Matrix.1999.1080p.BluRay.x264-GROUP.mkv")
        )
        // English (asked for) before French, and within English the release that
        // matches this file beat a million downloads that will not line up.
        assertEquals("2", ranked[0].id)
        assertEquals("3", ranked[1].id)
        assertEquals("1", ranked[2].id)
    }

    @Test fun whenNoLanguageIsAskedForTheMostDownloadedWins() {
        val big = OeaSubtitleSearch.Hit("1", "en", "x", downloads = 500, url = "a", fileName = "a.srt")
        val bigger = OeaSubtitleSearch.Hit("2", "fr", "y", downloads = 5_000, url = "b", fileName = "b.srt")
        assertEquals("2", OeaSubtitleSearch.rank(listOf(big, bigger), wantedLanguage = null).first().id)
    }

    @Test fun aMachineTranslationSaysSoAndIsNotHidden() {
        val machine = OeaSubtitleSearch.Hit(
            "1", "yo", "Yoruba", machine = true, downloads = 40, url = "a", fileName = "Film.yo.srt"
        )
        val summary = machine.summary()
        // A translation is sometimes the only thing that exists for a film. It is
        // offered — but never as if a person wrote it.
        assertTrue(summary, summary.contains("machine translation"))
        assertTrue(summary, summary.contains("40 downloads"))
    }

    @Test fun theLanguagesPresentAreCounted() {
        val hits = listOf(
            OeaSubtitleSearch.Hit("1", "en", "x", url = "a", fileName = "a.srt"),
            OeaSubtitleSearch.Hit("2", "eng", "y", url = "b", fileName = "b.srt"),
            OeaSubtitleSearch.Hit("3", "fr", "z", url = "c", fileName = "c.srt")
        )
        val languages = OeaSubtitleSearch.languagesIn(hits)
        // "en" and "eng" are one language, and the count says how many files.
        assertEquals(listOf("en" to 2, "fr" to 1), languages)
    }

    @Test fun aReleaseTagIsOnlyAReleaseTag() {
        val tags = OeaSubtitleSearch.releaseTags("The.Matrix.1999.1080p.BluRay.x264-GROUP.mkv")
        assertTrue(tags.contains("1080p"))
        assertTrue(tags.contains("bluray"))
        // Words of the title are not release tags.
        assertFalse(tags.contains("matrix"))
        assertFalse(tags.contains("1999"))
    }
}
