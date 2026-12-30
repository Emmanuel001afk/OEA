# VIP subtitle accuracy and workingness checks

## What the checks can prove

The automated JVM tests cover deterministic parts of the caption pipeline: audio
region detection, cue timing bounds, cue formatting, SRT parsing/writing, and
translation/caption rules. `OeaCaptionAccuracyTest` additionally pins the text
comparison and timing-overlap metrics.

They cannot prove that an Android/OEM speech recognizer heard the right words.
That service, its language pack, the audio, accent, noise and network vary by
phone. The player therefore has an on-device comparison against a reference
subtitle, rather than claiming an absolute accuracy score with no ground truth.

## In-app accuracy comparison

1. Use a short clip with clear speech and a **trusted subtitle for the same cut
   and spoken language**. Prefer dialogue-only subtitles; SDH sound descriptions
   count as text differences. Do not compare a dub, a translated subtitle, or a
   different edit of the film.
2. Open the clip in VIP and generate its source-language subtitles. For a quick
   check, use a short clip and transcribe that whole clip; bounded sections are
   intentionally kept as partial work and are not scored as full-track output.
   For a release check, transcribe the whole film.
3. In the subtitle queue, open that job → **Check the source file**. Confirm VIP
   reports that the source SRT is present and that the player finds it.
4. Under **Test transcript accuracy**, load a reference subtitle or choose an
   already loaded same-language track, then compare.
5. Read both metrics:
   - **WER** (space-delimited languages) or **CER** (Chinese, Japanese,
     Korean and selected scripts without dependable word spaces): edit distance
     divided by reference words/characters. Lower is
     better; zero means the text matches after case, punctuation and spacing
     normalization. It is a relative measurement, not proof that the reference
     is right.
   - **Cue-window overlap**: intersection-over-union of the time spans when the
     two tracks display text. It is a broad sync check, not word-level forced
     alignment; different subtitle timing conventions can lower it even when
     the captions look acceptable.

There is intentionally no universal pass threshold. For a repeatable device
regression, keep the same short reference clip and set a threshold for that
language, recognizer and phone model. The score is not comparable across
unrelated films or reference files.

## Playback smoke test

From **Check the source file**, use **Preview the first generated cue**. VIP seeks
to that cue, selects the generated track and checks that the overlay is actually
drawn. Then play across a few later cues and a silent gap: text should follow the
picture, disappear in the gap, and the video should keep playing.

The same check sheet verifies the private SRT is parseable, reports whether the
player can find it, checks for a verified Downloads copy, and reports whether a
requested translation is present. The preview tests the live overlay path; the
file checks test persistence and discovery.

## Diagnosing a queue that reports no words

The in-player **Write from sound** path and the background queue use the same
video-audio decoder and speech recognizer. The queue adds ordering, persistence
and foreground-service work; it is not a separate transcription model. A
microphone permission is an Android recognizer prerequisite, but VIP feeds the
recognizer PCM decoded from the selected audio track—it does not record the room.

The queue's `4 of 292` means four speech-like audio sections processed out of
292, not four subtitle cues. The saved-line count is separate and advances only
after a checkpoint SRT has been read back. The queue panel refreshes while open,
and a verified transcript that finishes while the same film is still open is
loaded into the player automatically.

If VIP reports that the recognizer returned no text, **no finished subtitle
file was saved**. That result is not automatically retried across the whole film:
replaying it unchanged cannot fix a wrong spoken-language choice or a missing
speech pack. Check **Film audio / recognition language** against what is spoken;
for Japanese dialogue with English captions, Japanese is the recognition language
and English is the separate subtitle output/translation language. A network/server
error remains eligible for one automatic retry.

## CI

The `VIP subtitle and cover-art regression tests` step runs
`OeaCaptionAccuracyTest`, `OeaCaptionGuardTest`, `OeaCaptionLanguageTest` and
`OeaCaptionQueueTest` with the existing audio, speech-region, cue, subtitle-format,
container and translation tests. The separate workflow guards check the player
wiring. CI does
not invoke the device speech recognizer, because its results are phone- and
service-dependent.
