# Writing subtitles before you watch, for the whole world's languages

*2026-11-28*

This round answers three requests in one go — the gaps left by the previous
round, the language list, and the delay of waiting for a transcript — without
trading away the thing that matters most: the cues line up with the picture, and
the words are the recognizer's, not a guess.

---

## 1. What was missing, and is now built

| Was | Now |
| --- | --- |
| Subtitles could only be written while the player was on screen; leaving VIP cancelled the run | A **queue** of clips, worked through by a foreground service that keeps going with the player closed, the phone locked, or the app swiped away |
| A film could only be transcribed by opening it and waiting | Clips are added **from the video library** (single film, a folder, or every film in a list) and are waiting — finished — before the film is opened |
| A new recognizer engine was created and destroyed **for every measured region** | **One engine per film**, kept alive across thousands of regions |
| A region that came back empty was silently a missing cue | A bounded **second attempt** on regions that look like speech but produced nothing |
| A sentence the recognizer paused inside became two cues split mid-sentence | **Continuations are joined**, still timed from the audio |
| A transcript was only in memory: the next playback transcribed the film again | Every finished transcript is **stored on disk and loaded instantly**, in any language it was written in |
| 114 languages | **211** — every ISO 639-1 language plus the majors that only carry a 639-3 code |
| Progress was a sheet that died with the player | Progress is a **notification** with a Stop action, and the queue's state survives the process being killed |

---

## 2. The queue, and why it is a queue

Transcribing a feature takes minutes. Doing that inside the player means the
viewer either waits, or watches a progress sheet instead of the film. Doing it in
the background means the film is ready when they sit down.

```
Video library ──► OeaCaptionQueue (persisted)  ◄── player: "Write it for later"
                          │
                          ▼
               OeaCaptionService (foreground, specialUse)
                          │  one film at a time
                          ▼
           OeaAutoCaption(context, clip, language)
                          │  measured regions ──► recognizer ──► cues
                          ▼
       filesDir/captions/<key>.<language>.srt
                          │
                          ▼
       player's subtitle list, instantly, next time
```

* **One film at a time.** The recognizer is a single shared service on the phone.
  Two films at once would make both slower and both wrong — `ERROR_RECOGNIZER_BUSY`
  in the middle of a film is a cue that disappears. The queue is a list, not a
  parallel job.
* **The queue is on disk.** It is written to SharedPreferences on every progress
  update (throttled to one write per 700 ms), so a phone that reboots mid-film
  resumes rather than loses it. A job left marked *running* by a killed process
  goes back to *waiting* on the next start — never to *done*.
* **The key is the file, not the URI.** The library queues a MediaStore row and
  the player opens the same film as a file. Both produce the same key
  (`OeaCaptionQueue.key(uri, path)` prefers the path), which is what makes
  "transcribed once, instant forever" actually hold.
* **The transcript is written after the run, not during it.** A half-written file
  would be loaded as a half-written subtitle track.

### Where it is offered

* **Video library, long-press a film** → *Write subtitles for later* (the row
  shows how far along it is if it is already queued).
* **Video library, long-press a folder** → *Write subtitles for this folder* —
  every film in it, in order.
* **Player → subtitles → From the sound** → *Write it for later, in the
  background*, plus *Subtitle queue* (what is waiting, how far along, start /
  stop / clear finished / remove) and *Queue every film in this list*.
* **The shade** → progress, the film being read, and Stop.

---

## 3. Speed: what changed, and what it is worth

The old run created and destroyed a `SpeechRecognizer` **per measured region**.
A feature-length film has thousands of regions, and each creation costs the
phone a bind to the recognition service plus its model load. That overhead was
paid thousands of times per film.

What this round does:

1. **One engine per film**, reused across regions. It is thrown away and made
   again only when a session ends abnormally (timeout, cancel, `ERROR_CLIENT`,
   `ERROR_RECOGNIZER_BUSY`), because a recognizer that was cancelled mid-utterance
   is not fit for the next region.
2. **No per-region `destroy()`/`create()` on the normal path** — the fixed cost
   per cue is now the recognition itself, not the bookkeeping around it.
3. **A run that does not compete with playback**: the queue runs while the player
   is closed, which is the biggest wall-clock win of all, because the user is no
   longer waiting for it.

Honest limits, stated rather than implied:

* A number for "minutes of film per minute of wall clock" cannot be produced in
  this repository — it depends on the recognizer, the language pack and whether
  the online recognizer is in use. What is guaranteed is the structural change:
  engine creation went from once per region to once per film.
* Films are transcribed **sequentially**. That is deliberate, and it is why the
  queue is measured in films rather than speed.
* A second attempt is spent only on regions that produced nothing, and only
  `MAX_RETRIES` (60) times per run, so a music-heavy soundtrack cannot turn the
  retry into a second pass over the film.

---

## 4. Accuracy: the rules that did not change, and the ones that got better

The invariants of the earlier rounds still hold, and are still enforced by tests:

* **Timing comes from the audio.** Every cue's start and end is a measured
  region; the recognizer is never asked when something was said.
* **Words come from the recognizer.** Nothing is inferred, corrected, or written
  from a language model.
* **No silent downgrade.** A run that cannot work says why: below Android 13,
  with no recognizer, with no language pack, with no permission, with no sound.

New in this round:

* **Continuation joining.** One measured region is one *utterance*, not one
  sentence. When the recognizer gave no closing punctuation and the next region
  starts within 400 ms with a word, the two become one cue whose end is the end
  of the second region. Two cues split mid-sentence read as two mistakes; one
  line reads as one. The joined text is capped at two lines.
* **Retry on an empty region.** A recognizer that drops one utterance in the
  middle of a film is a missing cue, so an empty region of at least 320 ms is
  asked once more, with a fresh engine and 6 extra seconds of patience.
* **The transcript is reused, which is also an accuracy property**: the film you
  watched last week is the same transcript this week, not a different guess.

---

## 5. Languages: 211 entries, and an honest account of what that means

The catalogue now covers **every ISO 639-1 language** (184 codes) plus the major
languages that only have a 639-3 code and a film industry of their own:

| Added this round (examples) | Tag |
| --- | --- |
| Nigerian Pidgin | `pcm` |
| Cantonese, Min Nan, Hakka, Wu Chinese | `yue`, `nan`, `hak`, `wuu` |
| Cebuano, Ilocano, Hawaiian, Hmong | `ceb`, `ilo`, `haw`, `hmn` |
| Kabyle, Syriac, Dari, South Azerbaijani | `kab`, `syr`, `prs`, `azb` |
| Moroccan and Egyptian Arabic | `ary`, `arz` |
| Northern Sotho, Nyankole, Krio, Bemba | `nso`, `nyn`, `kri`, `bem` |
| Neapolitan, Sicilian, Venetian, Asturian | `nap`, `scn`, `vec`, `ast` |
| Swiss German, Bavarian, Low German | `gsw`, `bar`, `nds` |
| Kashmiri, Sanskrit, Tongan, Turkmen, Luganda | `ks`, `sa`, `to`, `tk`, `lg` |
| The rest of ISO 639-1 (Afar … Zhuang) | `aa` … `za` |

Every entry is reachable by its tag, its two 639-2 codes, its region subtag and
its English and native names, and two entries never claim the same tag or alias —
both are asserted in `OeaSubtitleLanguagesTest`.

**What the catalogue does not promise.** Naming a language is not the same as
being able to hear it:

* **Recognition** depends on the recognizer installed on the phone and the
  language packs it has. Google's on-device and online recognizers support a
  large but finite set; a language in this catalogue that has no pack will come
  back with the recognizer's "no words" answer, and VIP says so instead of
  substituting English guesses.
* **Translation** is on-device ML Kit, which is a separate, smaller set (~58
  languages, pivoting through English). `OeaTranslate.supports(tag)` is what the
  UI asks; a language that is not in it is not offered, rather than silently
  translated badly.
* Cantonese, Min Nan, Hakka and Wu are named as their own languages because a
  track or a filename may say so; the recognizer may treat them as Chinese.

---

## 5b. A film in Hindi, subtitles in English

This is the case worth spelling out, because it is the one people ask for.

**The pipeline:** the dialogue is measured and *heard in Hindi* by the phone's
recognizer, each cue is then *written into English* by ML Kit's on-device
translation model, and the two hang off the same measured timings. Nothing in
the timing comes from either model.

**Two changes this round made it work out of the box:**

1. **The offline recognizer no longer decides the outcome.** VIP prefers the
   on-device recognizer (nothing leaves the phone). On a phone that has the
   English pack but not the Hindi one, every region came back empty and the run
   failed. Now, when a run hears *nothing at all* from the offline engine and the
   microphone permission was not refused, VIP asks the **online** recognizer once
   for a second pass — and says so: the finished track is labelled as one whose
   audio left the phone, and the failure message (when both come back empty) names
   the language pack to install.
2. **The translation is part of the queue.** *Also write it in another language*
   (subtitles → From the sound) is remembered, and the background service writes
   the translated track straight after the transcript, cue by cue. Opening the
   film afterwards needs nothing at all — not the transcript, not the
   translation. A translated track is stored as `<key>.<language>.tr.srt`, beside
   the transcript rather than on top of it, and every translated track is kept for
   the next playback.

**What the phone can actually do, by language** (this is the honest matrix; it is
asserted in `OeaTranslateTest`, not estimated):

| Language | Heard by the recognizer | Written into English on the phone |
| --- | --- | --- |
| Hindi `hi` | yes (offline pack, or online) | **yes** |
| Bengali `bn`, Gujarati `gu`, Kannada `kn`, Marathi `mr`, Tamil `ta`, Telugu `te`, Urdu `ur` | yes (online; packs vary) | **yes** |
| Punjabi `pa`, Malayalam `ml`, Odia `or`, Assamese `as`, Sinhala `si`, Nepali `ne`, Khmer `km`, Burmese `my`, Lao `lo` | depends on the phone's recognizer | **no** — ML Kit has no model, so VIP does not offer it |
| Cantonese `yue`, Min Nan `nan`, Hakka `hak`, Wu `wuu` | the recognizer may treat them as Chinese | **no** as Cantonese (Chinese `zh` is offered) |
| Japanese `ja`, Korean `ko`, Thai `th`, Vietnamese `vi`, Indonesian `id`, Malay `ms`, Chinese `zh`, Filipino `tl` | yes | **yes** |

For a language in the third and fourth rows, VIP still transcribes the film if the
phone's recognizer can hear it — the cues are simply in that language, exported as
`.srt`, and can be translated elsewhere. That is a real answer, not a silent
downgrade.

**A note on quality, since the question is about wanting correct subtitles.**
Hindi-to-English machine translation of film dialogue is good enough to follow a
plot and to catch most of the sense of a line; it will lose idioms, songs,
wordplay and honorifics, and it will not read like a professional subtitle. The
timings, on the other hand, are exact, because they were measured from the audio
rather than guessed by a model.

## 6. Files

| File | What it is |
| --- | --- |
| `OeaCaptionQueue.kt` (new) | The persisted queue: jobs, states, progress text, the clip key, and the stored transcripts |
| `OeaCaptionService.kt` (new) | The foreground service: one film at a time, progress in the shade, Stop, wake lock, crash recovery |
| `OeaAutoCaption.kt` | Now takes a `Context` (so the player and the service share one path), reuses one engine per film, retries empty regions |
| `OeaCaptions.kt` | Adds continuation joining and `endsSentence` |
| `OeaSubtitleLanguages.kt` | 211 languages; `wideGlyphs` covers Cantonese/Min Nan/Hakka/Wu |
| `OeaVipPlayerActivity.kt` | Loads stored transcripts as tracks, saves what it just wrote, offers the queue |
| `OeaVideoApp.kt` | *Write subtitles for later* on a film, and on a folder |
| `AndroidManifest.xml` | `OeaCaptionService`, `specialUse` foreground type |

---

## 7. Tests

The queue round added **20** tests — `OeaCaptionQueueTest` 11, `OeaCaptionsTest`
5, `OeaSubtitleLanguagesTest` 4 — taking the subtitle suite to **119**. The Hindi
round adds four more (`OeaTranslateTest` ×3, `OeaCaptionQueueTest` ×1) for
**123**, including every cell of the matrix in section 5b and the rule that a
transcript and a translation of it are different files:

* the queue round-trips through storage, including a title with a newline;
* the next film is the oldest one still waiting, and a finished queue has no next;
* every row says what is happening to it (waiting, 12 of 40 (30%), 118 written, failed reason);
* **the same film produces the same key whether it arrives as a MediaStore row or
  as a file**, and two films never share one;
* a key is safe as a file name even for `Ünïcode & spaces (2024).mkv`;
* two regions without closing punctuation become one cue, and a finished sentence
  is not glued to the next;
* a long pause splits even without punctuation;
* `endsSentence` accepts `. ! ? …` and CJK finals, and rejects a bare word;
* the catalogue has at least 200 entries, no entry is unreachable, no two share a
  tag, and new right-to-left languages read right-to-left.

The CI guard step for the VIP work runs **130 checks**, including:

* `class OeaCaptionEngine`, `run.forget()` — the engine is reused, and replaced
  only when a session ended badly;
* `MAX_RETRIES` / `MIN_RETRY_MS` — the retry is bounded;
* `object OeaCaptionQueue`, `fun nextOf(`, `fun key(uri: String, path: String?)` —
  the queue and its identity rule exist;
* `class OeaCaptionService : Service()`, `startForeground(NOTIFICATION_ID`,
  `OeaCaptionQueue.recover(this)` — it is a real foreground service that survives
  a kill;
* `foregroundServiceType="specialUse"` and the manifest entry;
* `OeaCaptionQueue.tracks(app` in the player and
  `OeaCaptionQueue.key(entry.uri, clip?.absolutePath)` — a stored transcript is
  found again;
* `"pcm"`, `"yue"`, `"ceb"` in the catalogue — the world, not a shortlist;
* `heard == 0 && onDevice` and `fellBack` — the offline recognizer's one online
  second pass exists and is recorded;
* `fun canTranslate(`, `fun captionTargetTag(`, `fun name(key: String, language:
  String, translated: Boolean = false)`, `translate(job, result, target)` — the
  Hindi pipeline: transcribe, translate, keep both.

---

## 8. What to try on a phone

1. Long-press a film in the video library → **Write subtitles for later**. The
   shade shows "Writing subtitles — 1 film left".
2. Lock the phone. Come back in a few minutes: the notification says how far it
   got, then it disappears when the queue is empty.
3. Open the film. The subtitle sheet lists **Written from the sound (English)**
   and it is already open — no transcription, no wait.
4. Long-press a folder → **Write subtitles for this folder**, then open the first
   film while the rest are being written.
5. Reverse: open a film that has never been transcribed → subtitles → **From the
   sound** → **Subtitle queue** to watch the film being read line by line.

## 9. Still not possible, and said plainly

* **Bitmap subtitles** (PGS, VobSub, `c608`) are still not read. OCR of a
  subtitle bitmap is a different project, and guessing would be worse than
  saying so.
* **Android 12 and older** cannot hand a recognizer audio from a file at all
  (`EXTRA_AUDIO_SOURCE` is Android 13+), so the whole feature refuses below 13
  rather than falling back to the microphone.
* **A recognizer with no language pack** for the chosen language produces no
  words. VIP reports that instead of returning English-sounding guesses.
* **Two films at once** is not offered: the recognizer is one engine, and a busy
  error is a lost cue.
