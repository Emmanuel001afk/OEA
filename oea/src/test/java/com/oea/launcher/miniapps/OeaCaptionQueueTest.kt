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
        note: String = ""
    ) = OeaCaptionQueue.Job(uri, title, path, language, state, done, total, cues, note)

    @Test fun aJobSurvivesTheRoundTripThroughStorage() {
        val original = listOf(
            job(),
            job(uri = "file:///mnt/card/Two.mp4", title = "Two.mp4", path = null, language = "yo"),
            job(state = OeaCaptionQueue.State.DONE, done = 40, total = 40, cues = 118, note = "Read on this phone")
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
            "12 of 40 lines (30%)",
            OeaCaptionQueue.progressText(job(state = OeaCaptionQueue.State.RUNNING, done = 12, total = 40))
        )
        assertEquals(
            "Listening to the sound",
            OeaCaptionQueue.progressText(job(state = OeaCaptionQueue.State.RUNNING))
        )
        assertEquals("118 subtitles written", OeaCaptionQueue.progressText(job(state = OeaCaptionQueue.State.DONE, cues = 118)))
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

    @Test fun aBareUriHasExactlyOneIdentity() {
        val uri = "content://media/external/video/42"
        assertEquals(listOf(OeaCaptionQueue.key(uri, null)), OeaCaptionQueue.keyCandidates(uri, null))
        // A blank path is no path: it must not become an identity of its own.
        assertEquals(listOf(OeaCaptionQueue.key(uri, null)), OeaCaptionQueue.keyCandidates(uri, "   "))
    }
}
