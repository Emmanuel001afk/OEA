package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The queue that makes "transcribe it before I watch" work.
 *
 * The service, the notification and the SharedPreferences write are Android's
 * job and are exercised on a phone; what is pinned here is the part that
 * decides which film is next, what a row says, and — the one that costs people
 * a whole transcription if it is wrong — that the same film arriving under a
 * different URI still finds the transcript written for it earlier.
 */
class OeaCaptionQueueTest {

    private fun job(
        uri: String = "content://media/external/video/42",
        title: String = "Film.mkv",
        path: String? = "/storage/emulated/0/Movies/Film.mkv",
        language: String = "en",
        state: OeaCaptionQueue.State = OeaCaptionQueue.State.QUEUED,
        done: Int = 0,
        total: Int = 0,
        cues: Int = 0,
        note: String = "",
        targetLanguage: String? = null
    ) = OeaCaptionQueue.Job(uri, title, path, language, state, done, total, cues, note, targetLanguage)

    @Test fun aJobSurvivesTheRoundTripThroughStorage() {
        val original = listOf(
            job(),
            job(uri = "file:///mnt/card/Two.mp4", title = "Two.mp4", path = null, language = "yo", targetLanguage = ""),
            job(uri = "partial", path = "/partial", state = OeaCaptionQueue.State.PARTIAL, cues = 118, note = "Translation failed"),
            job(state = OeaCaptionQueue.State.DONE, done = 40, total = 40, cues = 118, note = "Read on this phone", targetLanguage = "fr")
        )
        val decoded = OeaCaptionQueue.decode(OeaCaptionQueue.encode(original))
        assertEquals(original, decoded)
    }

    @Test fun nothingStoredMeansNoJobs() {
        assertTrue(OeaCaptionQueue.decode("").isEmpty())
        assertTrue(OeaCaptionQueue.decode("   ").isEmpty())
        assertTrue(OeaCaptionQueue.decode("garbage").isEmpty())
    }

    @Test fun aTitleWithABreakInItCannotBecomeTwoBrokenRows() {
        val rows = listOf(job(title = "Part one\nPart two"))
        val decoded = OeaCaptionQueue.decode(OeaCaptionQueue.encode(rows))
        assertEquals(1, decoded.size)
        assertEquals("Part one Part two", decoded[0].title)
    }

    @Test fun theNextFilmIsTheOldestOneStillWaiting() {
        val rows = listOf(
            job(uri = "a", state = OeaCaptionQueue.State.DONE),
            job(uri = "b", state = OeaCaptionQueue.State.QUEUED),
            job(uri = "c", state = OeaCaptionQueue.State.RUNNING),
            job(uri = "d", state = OeaCaptionQueue.State.QUEUED)
        )
        assertEquals("b", OeaCaptionQueue.nextOf(rows)?.uri)
    }

    @Test fun writeNowMovesAJobToTheFirstWaitingPositionWithoutInterruptingTheRun() {
        val rows = listOf(
            job(uri = "done", path = "/done", state = OeaCaptionQueue.State.DONE),
            job(uri = "running", path = "/running", state = OeaCaptionQueue.State.RUNNING),
            job(uri = "first", path = "/first"),
            job(uri = "later", path = "/later", done = 8, total = 10, note = "Retry", targetLanguage = "fr")
        )
        val moved = OeaCaptionQueue.prioritized(rows, job(uri = "later", path = "/later").key)!!
        assertEquals(listOf("done", "running", "later", "first"), moved.map { it.uri })
        assertEquals("later", OeaCaptionQueue.nextOf(moved)?.uri)
        assertEquals(0, moved[2].done)
        assertEquals("", moved[2].note)
        assertEquals("fr", moved[2].targetLanguage)
        assertNull(OeaCaptionQueue.prioritized(rows, job(uri = "running", path = "/running", state = OeaCaptionQueue.State.RUNNING).key))
    }

    @Test fun aJobCanUseTheGlobalTargetOrExplicitlyTurnTranslationOff() {
        val inherit = job(targetLanguage = null)
        val off = job(uri = "off", path = "/off", targetLanguage = "")
        val custom = job(uri = "custom", path = "/custom", targetLanguage = "fr")
        assertEquals("en", OeaCaptionQueue.targetTag(inherit, "en"))
        assertNull(OeaCaptionQueue.targetTag(off, "en"))
        assertEquals("fr", OeaCaptionQueue.targetTag(custom, "en"))
        // The serialization distinguishes the old/inherited value from explicit off.
        val roundTrip = OeaCaptionQueue.decode(OeaCaptionQueue.encode(listOf(inherit, off, custom)))
        assertEquals(listOf(null, "", "fr"), roundTrip.map { it.targetLanguage })
    }

    @Test fun nothingWaitingMeansTheQueueIsFinished() {
        assertNull(
            OeaCaptionQueue.nextOf(
                listOf(job(state = OeaCaptionQueue.State.DONE), job(state = OeaCaptionQueue.State.FAILED))
            )
        )
        assertNull(OeaCaptionQueue.nextOf(emptyList()))
    }

    @Test fun aQueuedRowSaysWhatIsHappeningToIt() {
        assertEquals("Waiting", OeaCaptionQueue.progressText(job()))
        assertTrue(OeaCaptionQueue.progressText(job(note = "Interrupted")).contains("Interrupted"))
        assertEquals(
            "Recognizing 12 of 40 speech sections (30%)",
            OeaCaptionQueue.progressText(job(state = OeaCaptionQueue.State.RUNNING, done = 12, total = 40))
        )
        assertEquals(
            "Reading the soundtrack",
            OeaCaptionQueue.progressText(job(state = OeaCaptionQueue.State.RUNNING))
        )
        assertEquals(
            "Recognizing 4 of 292 speech sections (1%) • 182 subtitle lines saved",
            OeaCaptionQueue.progressText(
                job(state = OeaCaptionQueue.State.RUNNING, done = 4, total = 292, cues = 182)
            )
        )
        assertEquals(
            "Reading the soundtrack • 1 subtitle line saved",
            OeaCaptionQueue.progressText(
                job(state = OeaCaptionQueue.State.RUNNING, cues = 1)
            )
        )
        // The language is part of the claim: "written" is only useful if you know
        // in what, and a queue held several films in different ones.
        assertEquals("118 source subtitles saved in EN", OeaCaptionQueue.progressText(job(state = OeaCaptionQueue.State.DONE, cues = 118)))
        assertEquals(
            "118 source subtitles saved in FR",
            OeaCaptionQueue.progressText(job(state = OeaCaptionQueue.State.DONE, cues = 118, language = "fr"))
        )
        assertTrue(
            OeaCaptionQueue.progressText(job(state = OeaCaptionQueue.State.PARTIAL, note = "Source saved; EN translation failed"))
                .contains("EN translation failed")
        )
        // Done with nothing on disk is not a clean result, and must not read like one.
        val empty = OeaCaptionQueue.progressText(job(state = OeaCaptionQueue.State.DONE))
        assertTrue(empty, empty.contains("no lines are on disk"))
        assertEquals(
            "The phone's offline recognizer found no words.",
            OeaCaptionQueue.progressText(
                job(state = OeaCaptionQueue.State.FAILED, note = "The phone's offline recognizer found no words.")
            )
        )
    }

    @Test fun aRowWithoutATitleFallsBackToItsFileName() {
        assertEquals(
            "Film.mkv",
            OeaCaptionQueue.titleOf(job(title = "", path = "/storage/emulated/0/Movies/Film.mkv"))
        )
        assertEquals("This clip", OeaCaptionQueue.titleOf(job(title = "", path = null)))
    }

    /**
     * The property that matters most: the library queues a MediaStore row and
     * the player opens the same film as a file. If those two produce different
     * keys, the film is transcribed twice and the second run is pure delay.
     */
    @Test fun theSameFilmIsTheSameKeyHoweverItIsOpened() {
        val fromLibrary = OeaCaptionQueue.key("content://media/external/video/42", "/storage/emulated/0/Movies/Film.mkv")
        val fromPlayer = OeaCaptionQueue.key("file:///storage/emulated/0/Movies/Film.mkv", "/storage/emulated/0/Movies/Film.mkv")
        assertEquals(fromLibrary, fromPlayer)
    }

    @Test fun twoDifferentFilmsNeverShareAKey() {
        val one = OeaCaptionQueue.key("content://media/external/video/42", "/storage/emulated/0/Movies/One.mkv")
        val two = OeaCaptionQueue.key("content://media/external/video/43", "/storage/emulated/0/Movies/Two.mkv")
        assertNotEquals(one, two)
        val unpathed = OeaCaptionQueue.key("content://media/external/video/42", null)
        assertNotEquals(one, unpathed)
    }

    @Test fun aKeyIsSafeToUseAsAFileName() {
        val key = OeaCaptionQueue.key("content://media/external/video/42", "/storage/emulated/0/Films/Ünïcode & spaces (2024).mkv")
        assertTrue(key, key.matches(Regex("[a-z0-9-]+")))
    }

    @Test fun aTranscriptAndATranslationOfItAreDifferentFiles() {
        val key = OeaCaptionQueue.key("content://media/external/video/42", "/storage/emulated/0/Movies/Film.mkv")
        val written = OeaCaptionQueue.name(key, "hi")
        val translated = OeaCaptionQueue.name(key, "en", translated = true)
        // What the film says in Hindi, and what it was put into on the phone, are
        // different claims: they must not overwrite each other.
        assertTrue(written, written.endsWith(".hi.srt"))
        assertTrue(translated, translated.endsWith(".en.tr.srt"))
        assertNotEquals(written, translated)
        assertTrue(OeaCaptionQueue.name(key, "zh-Hans"), OeaCaptionQueue.name(key, "zh-Hans").endsWith(".zh-hans.srt"))
    }

    @Test fun theFractionIsBoundedEvenWhenTheCountsAreNonsense() {
        assertEquals(0f, job().fraction, 0.0001f)
        assertEquals(0.5f, job(state = OeaCaptionQueue.State.RUNNING, done = 5, total = 10).fraction, 0.0001f)
        assertEquals(1f, job(state = OeaCaptionQueue.State.RUNNING, done = 99, total = 10).fraction, 0.0001f)
    }

    // ---------------------------------------------- correcting and continuing

    @Test fun askingForAnotherLanguagePutsTheFilmBackInLine() {
        val done = job(state = OeaCaptionQueue.State.DONE, done = 900, total = 900, cues = 900)
        val again = OeaCaptionQueue.retargeted(done, "hi")
        // A finished transcript is in the old language, so this is a new job: the
        // row must not claim 900 cues of a film that has not been written yet.
        assertEquals(OeaCaptionQueue.State.QUEUED, again.state)
        assertEquals("hi", again.language)
        assertEquals(0, again.cues)
        assertEquals(0, again.done)
        assertEquals(0, again.total)
        assertEquals("", again.note)
        // Everything that identifies the film stays.
        assertEquals(done.uri, again.uri)
        assertEquals(done.path, again.path)
    }

    @Test fun aResumedRunCarriesOnWhereTheLastKeptLineEnded() {
        val kept = listOf(
            OeaSubtitles.Cue(1_000L, 2_000L, "First."),
            OeaSubtitles.Cue(2_400L, 3_600L, "Second.")
        )
        assertEquals(3_600L, OeaCaptionQueue.resumeFrom(kept))
        // Nothing kept means nothing to resume from: the film starts at the top.
        assertEquals(0L, OeaCaptionQueue.resumeFrom(emptyList()))
    }

    @Test fun aStoppedJobSaysHowMuchItKept() {
        assertEquals("Stopped at 62% — 1240 lines kept; it carries on from there",
            OeaCaptionQueue.stoppedNote(1240, 620, 1000))
        // Stopped before the first checkpoint: there is nothing to promise.
        assertEquals("Stopped at 4%", OeaCaptionQueue.stoppedNote(0, 40, 1000))
        assertEquals("Stopped", OeaCaptionQueue.stoppedNote(0, 0, 0))
    }

    @Test fun anUnfinishedTranscriptIsNotMistakenForATrack() {
        val key = OeaCaptionQueue.key("content://media/external/video/42", null)
        val partial = OeaCaptionQueue.partialName(key, "hi")
        assertEquals("$key.hi.part.srt", partial)
        assertTrue(partial.endsWith(OeaCaptionQueue.PARTIAL_SUFFIX))
        // It is a different file from the finished transcript, so finishing the
        // job cannot be mistaken for having written one, or the other way round.
        assertNotEquals(OeaCaptionQueue.name(key, "hi"), partial)
    }

    // ------------------------------------- the same film under different identities

    @Test fun aFilmArrivingAsAContentUriFindsWhatTheQueueFiledByItsPath() {
        val key = OeaCaptionQueue.key("content://media/external/video/42", "/storage/emulated/0/Movies/Film.mkv")
        // The queue knew the path; the player opening it later may know only the URI.
        val candidates = OeaCaptionQueue.keyCandidates("content://media/external/video/42", null)
        assertFalse(candidates.contains(key))
        // ...and that is exactly why the lookup also consults the job rows, which
        // remember both. What must hold here is that both identities are offered.
        assertTrue(candidates.contains(OeaCaptionQueue.key("content://media/external/video/42", null)))
        assertTrue(
            OeaCaptionQueue.keyCandidates("content://media/external/video/42", "/storage/emulated/0/Movies/Film.mkv")
                .contains(key)
        )
    }

    @Test fun aFileUriCarriesItsOwnPathAsAThirdIdentity() {
        val uri = "file:///storage/emulated/0/Movies/Film.mkv"
        val candidates = OeaCaptionQueue.keyCandidates(uri, null)
        // The derived path and the bare URI are both tried: one of them is what the
        // queue used, and a transcript filed under the other used to be invisible.
        assertEquals(2, candidates.size)
        assertTrue(candidates.contains(OeaCaptionQueue.key(uri, "/storage/emulated/0/Movies/Film.mkv")))
        assertTrue(candidates.contains(OeaCaptionQueue.key(uri, null)))
        // Identities never repeat, however many shapes a clip arrives in.
        assertEquals(
            OeaCaptionQueue.keyCandidates(uri, "/storage/emulated/0/Movies/Film.mkv"),
            candidates
        )
    }

    @Test fun aFinishedTranscriptIsGivenANameAUserCanFindAndOpen() {
        // The copy that goes to Downloads is named after the film, not after the
        // queue's internal key: `c18a2f.fr.srt` beside `Film.mkv` is a file nobody
        // can connect to anything.
        val name = OeaCaptionQueue.publicName("Film.mkv", "fr")
        // The extension of the film is not carried over — the copy is a subtitle.
        assertTrue(name.endsWith(".fr.srt"))
        assertFalse(name.contains("mkv"))
        assertEquals("Film (2024).fr.srt", OeaCaptionQueue.publicName("Film (2024).mkv", "fr"))
    }

    @Test fun aTranscriptWrittenFromTheSoundSaysSoInItsName() {
        // The source VIP wrote carries its origin beside the film, still ending
        // in .srt so every player matches it to the clip; a translation keeps
        // the plain subtitle name.
        assertEquals(
            "Moonlight.ja.vip.src.srt",
            OeaCaptionQueue.publicName("Moonlight.mkv", "ja", written = true)
        )
        assertEquals(
            "Moonlight.en.srt",
            OeaCaptionQueue.publicName("Moonlight.mkv", "en")
        )
        assertEquals(
            "Moonlight.en.srt",
            OeaCaptionQueue.publicName("Moonlight.mkv", "en", written = false)
        )
    }

    @Test fun aCopyKeepsATitleThatOnlyLooksLikeAnExtension() {
        // The film's media extension is dropped so a player matches the subtitle to
        // the clip; a title that merely contains a dot keeps every word of it.
        assertEquals("Mr. Nobody.fr.srt", OeaCaptionQueue.publicName("Mr. Nobody", "fr"))
        assertEquals("Film.fr.srt", OeaCaptionQueue.publicName("/storage/emulated/0/Movies/Film.MKV", "fr"))
        assertEquals("Film.fr.srt", OeaCaptionQueue.publicName("Film.mp4", "fr"))
        // A path is never carried into the name.
        assertFalse(OeaCaptionQueue.publicName("/a/b/c/Film.mkv", "fr").contains("/"))
        // A title is a title, even when it contains a separator or a dot: only a
        // name ending in a media extension is treated as a clip's file name.
        // A slash in a title is still illegal in a file name, so it is cleaned —
        // but the "10" is not mistaken for an extension and cut off.
        assertEquals("8 10.fr.srt", OeaCaptionQueue.publicName("8/10", "fr"))
    }

    @Test fun aTitleThatCannotBeAFileNameStillBecomesOne() {
        // `:` and `/` are legal in a film title on no filesystem at all, and a title
        // ending in a dot cannot be created on most of them.
        assertEquals("Spider-Man No Way Home", OeaSubtitles.safeFileName("Spider-Man: No Way Home"))
        assertEquals("8 10", OeaSubtitles.safeFileName("8/10"))
        assertEquals("Trailing", OeaSubtitles.safeFileName("Trailing..."))
        assertEquals("subtitles", OeaSubtitles.safeFileName("   "))
        assertEquals("subtitles", OeaSubtitles.safeFileName("///"))
        // A long title is cut, but never to nothing and never to a leading space.
        val long = OeaSubtitles.safeFileName("A".repeat(400))
        assertEquals(120, long.length)
        assertFalse(OeaSubtitles.safeFileName("  Manged  title  ").startsWith(" "))
    }

    @Test fun theStampChangesWhenAFinishedTranscriptAppears() {
        // The token the open player watches. It used to be the newest modification
        // time alone, which does not move when a transcript is *added* to a clip
        // that already had one — so a second language finished behind an open player
        // was never noticed, and the picture kept showing the first.
        val one = OeaCaptionQueue.stampOf(listOf(1_000L))
        val two = OeaCaptionQueue.stampOf(listOf(1_000L, 1_000L))
        assertNotEquals(one, two)
        assertNotEquals(one, OeaCaptionQueue.stampOf(listOf(2_000L)))
        // No transcripts at all is its own value, and a stable one.
        assertEquals(0L, OeaCaptionQueue.stampOf(emptyList()))
        assertEquals(one, OeaCaptionQueue.stampOf(listOf(1_000L)))
    }

    @Test fun aBareUriHasExactlyOneIdentity() {
        val uri = "content://media/external/video/42"
        assertEquals(listOf(OeaCaptionQueue.key(uri, null)), OeaCaptionQueue.keyCandidates(uri, null))
        // A blank path is no path: it must not become an identity of its own.
        assertEquals(listOf(OeaCaptionQueue.key(uri, null)), OeaCaptionQueue.keyCandidates(uri, "   "))
    }
}
