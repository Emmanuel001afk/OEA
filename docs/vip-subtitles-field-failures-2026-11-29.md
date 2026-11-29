# Two rows in a real queue: ENOENT, and "heard nothing" — both diagnosed, both fixed

*2026-11-29*

A screenshot of a real queue, three films, two failures:

```
Baby.John.2024.540p.x265.AAC.mkv
  The soundtrack could not be read: /data/user/0/com.oea.launcher/cache/
  vip-caption-80250364554638.pcm: open failed: ENOENT (No such file or directory)

Hmlt-IsexM8cm0glUIG3Wuh30eOANfsbID6KYXBT4B0.mp4
  The recognizer heard nothing it could transcribe.
```

Both are real, and one of them is a design fault of mine.

---

## 1. `open failed: ENOENT` — the working audio was in a folder that is meant to be emptied

The run decodes the film's soundtrack to 16 kHz mono PCM and keeps it in a file so
each measured region can be read back. That file lived in **`cacheDir`**.

`cacheDir` is the one folder Android is entitled to empty whenever it wants, and it
is the folder OEA's own **Storage & Cleanup → Cache → Clear** deletes with
`deleteRecursively()`. And the file is not small: 16 kHz mono is 32 KB per second,
so **a three-hour film is about 340 MB of working audio** — exactly the kind of
thing a phone under storage pressure reclaims.

So the row was honest and useless at once: the path, the errno, and nothing a
person could do about it.

Fixed:

* the working audio lives in **`filesDir/caption-work/`**, which neither Android's
  cache trimming nor OEA's cleaner touches;
* leftovers from a killed run are **swept at the start of every run** (anything
  older than a day was nobody's), and the file is deleted when the run ends;
* before decoding, the run **checks free space**: if the film needs more working
  audio than the phone can spare (plus 150 MB of headroom), it refuses up front —
  *"Not enough free space for the working audio: this run needs about 340 MB and the
  phone has 210 MB. Free some space and start it again."* — instead of filling the
  disk and dying halfway;
* immediately before transcribing, the run **verifies the file is still there**, so
  a vanished file is reported as what it is;
* a raw error never reaches the row again: `OeaCaptionGuard.friendlyFailure` turns
  `ENOENT`, `ENOSPC` and a permission denial into a cause and an action, and
  anything rarer into its type (`IOException`) rather than a path.

## 2. "The recognizer heard nothing it could transcribe" — my optimisation broke it

The previous round added three `EXTRA_SPEECH_INPUT_*_SILENCE_LENGTH_MILLIS` hints to
the recognizer, to stop it waiting out its own end-of-speech silence on every
region. It looked like free speed.

On a real phone it was not free: asking a service to end a session after 300 ms of
silence ended sessions **at the start of the pipe, before the audio had arrived**,
and the film came back as "heard nothing". The hints are **gone**, with a comment
saying why, and a guard fails the build if they come back as an optimisation. The
speed work that *does* pay — decoding only the span that was asked for — is
untouched.

## 3. A hiccup no longer needs the user

A failure that could have changed by itself is retried **once, automatically**, from
the checkpoint: the audio went missing, the recognizer was busy, the network dropped.
The row says `Tried again — …` while it does. A failure that is a property of the
phone is not retried, because retrying it is noise that hides the real answer:

* Android 13 or newer;
* no speech recognizer installed;
* the microphone permission was refused;
* the clip has no sound;
* not enough free space;
* no speech found in the part asked for.

`OeaCaptionGuard.isTransient` decides, and is tested.

---

## Still true

* Working audio is still proportional to the film: about 115 MB per hour. The next
  honest architectural step is to stop writing the whole soundtrack at all and
  transcribe region by region in one pass over the decoder; that is a bigger change
  than this one and is not pretended to be done.
* "Heard nothing" can still happen honestly: a stretch of music, or dialogue in a
  language the recognizer was not told to listen for. The row now says that, and
  points at the language, instead of sounding like a bug.

## Tests

`OeaCaptionGuardTest` (+2): every transient and permanent reason classified, and the
sentences for `ENOENT`, `ENOSPC`, a permission denial and an unknown exception —
including that no path ever appears in a row.
