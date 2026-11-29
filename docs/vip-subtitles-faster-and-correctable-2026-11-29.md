# Faster, unkillable, and correctable: the subtitle queue after the first real complaint

*2026-11-29*

Four things came back from the first honest look at a three-hour film: it takes too
long, it has to work when VIP is closed, the queue cannot be corrected, and the
things that were admitted to be annoying should stop being annoying. Each answer
below says what was done and what is still true.

---

## 1. Faster

Two of the three stages were doing work nobody asked for.

**The decode now covers only what was asked for.** `OeaAutoCaption` used to decode
the film's *entire* soundtrack to 16 kHz PCM before transcribing a single line. So
"from here for 20 minutes" of a three-hour film decoded three hours of audio to
work on twenty minutes of it, and a *resumed* run — which is by definition a slice
— paid the same price every time. The extractor now seeks to the requested point
(`SEEK_TO_PREVIOUS_SYNC`), drops every sample before it, and stops as soon as it
has the audio it was asked for. A failed seek is reported rather than silently
starting at zero, because starting at zero and calling it "from here" would put
every cue in the wrong place.

**The recognizer is asked to stop listening for its own trailing silence.** Every
region ends for a reason — the pipe closes when its bytes run out — so the
`EXTRA_SPEECH_INPUT_*_SILENCE_LENGTH_MILLIS` hints are now set to 300 ms instead of
leaving the service on its default. Services that honour the hints shave a fraction
of a second off *every* cue, which across two thousand cues is minutes; services
that ignore them behave exactly as before.

**"Listening to the sound" is now a percentage.** The decode pass reports its
progress against the container's own duration, so the first minutes of a feature
look like work rather than a hang.

**What deliberately did not change.** One recognizer session per measured region is
the design, and it is the reason cues land where speech happens. Merging regions to
cut sessions would mean guessing which words belong to which stretch of audio —
inventing timing, which is the one thing this system refuses to do. So the honest
answer to "make it faster" is: the wasted work is gone, the accuracy is untouched.

Still true: on a recent phone a feature costs roughly a third of its own runtime,
more when the phone throttles.

---

## 2. It runs with VIP closed

That part already worked: `OeaCaptionService` is a foreground service with its own
wake lock, so transcription continues with the player closed, the screen off and the
phone locked, and the shade shows how far along it is.

What was added:

* **`START_STICKY`.** If Android killed the process for memory, the queue comes back
  by itself and continues from the last checkpoint. Before, it only came back the
  next time someone opened VIP.
* **A tap on the notification opens OEA**, so "how far along is it" does not require
  remembering where the queue was.
* **Stopping no longer loses the film** — see below.

Still true, and not something an app can promise away: aggressive battery
optimisers on some phones will kill a foreground service anyway. The defence is the
checkpoint, which turns a kill into a pause.

---

## 3. The queue can be corrected

A film queued as Yoruba — because the phone's locale was Yoruba — for a film that is
actually Hindi had no way back. The only correction was to remove it and queue it
again, losing everything already written.

Each row can now be asked for in another language ("Language — Hindi" in the row's
sheet). What that does, exactly:

* a **waiting** or **failed** job keeps its place and changes language;
* a **finished** job becomes a new job in the new language — the transcript that
  exists is in the old language and is not relabelled;
* the lines already written for the old language are deleted, and the sheet says so
  before the tap, because a Hindi transcript filed under Yoruba is worse than none;
* a **running** job refuses and says to stop it first, rather than changing meaning
  under a run that is already listening.

---

## 4. The annoyances, answered one by one

**"A stop at 80% throws away 80% of an hour."** There is now a checkpoint: every 40
regions the cues written so far are saved, in the same SRT format the finished track
uses, as `<key>.<language>.part.srt`. A stop, a crash, a flat battery or a killed
process keeps everything up to the last checkpoint. The next run reads it back and
resumes **from the end of the last kept line** — not from the beginning — and the
queue row says "Stopped at 62% — 1,240 lines kept; it carries on from there". The
unfinished file is never listed as a track: a part of a subtitle shown as if it were
the whole film is a lie told with subtitles.

**"Android 13 or newer" arrives twenty minutes later.** It now arrives when the
button is tapped: the player and the video library both ask first and say why,
instead of queueing a film that cannot be written.

**"The phone gets hot and the run crawls."** The run now reads
`PowerManager.getCurrentThermalStatus()` before each region. At
`THERMAL_STATUS_SEVERE` it parks, the notification says "Paused — the phone is hot;
it carries on when it cools", and it resumes when the reading drops. The park is
capped at twenty minutes, because a phone in a hot car may never cool and a queue
that waits for ever is a queue that never finishes.

**"Twenty minutes is not the film's subtitles."** A bounded run in the player
("from here for 20 minutes") used to be filed as the clip's transcript, so the film
played twenty minutes of subtitles and then went silent with no explanation. It is
now kept as unfinished work and says so ("Kept 214 lines — queue the film to carry
on from here"). Only a run over the whole clip is filed as the film's subtitles.

---

## 5. Tests

* `OeaCaptionGuardTest` (new, 4): the version and recognizer refusals, and that the
  run parks at `SEVERE` but not at `MODERATE`.
* `OeaCaptionQueueTest` (+4): retargeting resets the counts and keeps the identity;
  resume starts at the last kept line's end; a stopped row says how much it kept; an
  unfinished transcript is a different file from a finished one.
* `OeaCaptionsTest` (+1): a checkpoint is built without the reading-speed pass so it
  can be resumed, and the finished track still applies it.

Suite: **153 tests**. The VIP guard step grew by 20 checks.
