# No microphone, no playback: what the permission is for, and what the phone can actually do

*2026-11-29*

Two suspicions, both reasonable, both answered in the app rather than in a comment:
the feature asks for the microphone, and the phone's recognizer is someone else's
system service that may be missing, limited or simply absent for the language.

---

## "It uses the mic permission"

It does, and it cannot avoid it. A phone's speech service refuses to run without
`RECORD_AUDIO` **even when it is handed audio instead of a microphone** — the
check happens when the recognizer is created, not when a microphone opens. That is
the service's contract, not OEA's choice.

What OEA does under that permission:

* the film's own audio track is decoded to 16 kHz PCM **in OEA's process**;
* those bytes go into a pipe that is handed to the recognizer as
  `EXTRA_AUDIO_SOURCE`;
* nothing is captured from the room, and nothing is stored as a recording.

And, the part that mattered most: **the film does not have to be playing.** The
decode reads the file, not the playback pipeline, so a paused film works, and the
queue works with the film closed, the screen off and the phone locked.

Before this change the permission was only *reported* after a run had already
started, in the words `ERROR_INSUFFICIENT_PERMISSIONS` turned into. Now:

* the player asks for it **at the button** and carries on with the action that was
  waiting once it is granted (`withMicPermission` → `onRequestPermissionsResult` →
  the same tap continues);
* the video library asks for it before queueing a film, and says why;
* a refusal is explained in one sentence that names the misreading: the recognizer
  needs it, OEA reads the film's own track.

---

## "The mic system is defaulted, not working or limited"

That is a fair description of what a phone's recognizer is: a system service with
its own language packs, which the user has never been shown. Android 13 exposes
which languages are **installed**, **waiting to download**, **supported offline**
and **known online** — so the sheet now asks, and says, before a job starts.

`OeaSpeechSupport` asks the service and turns the answer into one sentence:

| The phone says | The sheet says |
| --- | --- |
| pack installed | "Offline Hindi is installed: the words are heard on this phone and the audio never leaves it." |
| pack downloading | "Offline Hindi is queued for download on this phone." |
| offline supports it, no pack | "…supports Hindi, but its language pack is not installed. Install it in Settings → System → Languages → Voice input, or let the online recognizer do it (the audio then leaves the phone)." |
| only the online one knows it | "The offline recognizer has no Hindi pack, but the online one knows Hindi — so the audio is sent off the phone." |
| neither knows it | "Neither the offline nor the online recognizer on this phone knows Hindi. A run in this language would come back empty, which VIP reports rather than guessing." |
| the service did not answer | "…did not say whether it knows Hindi." — unknown is never reported as "no". |

When the phone **supports** a language but has no pack for it, the line becomes a
tap: `SpeechRecognizer.triggerModelDownload` asks Android to fetch the pack, and the
sheet says so ("Android is downloading the Hindi pack. VIP uses it as soon as it is
installed."). The download itself belongs to the phone's speech service and shows
its own progress notification; what OEA reports is only that the request was sent —
or, when Android refuses, the Settings path.

A service that does not answer within two seconds is reported as unknown rather
than leaving the sheet saying "checking" for ever.

---

## What this means for a three-hour film

1. Tap "Write subtitles from the sound" — the sheet immediately says what this
   phone can do with the chosen language, and asks for the permission if it is
   missing.
2. If the language is not on the phone at all, you learn it **before** the run, not
   after an hour of silence.
3. The film can be paused, or closed: in the queue the work does not depend on
   playback at all.

Still true, and unchanged by any of this: a pack that does not exist cannot be
invented. Malayalam, Punjabi, Sinhala, Nepali, Khmer, Burmese, Lao, Odia, Assamese
and Cantonese have no ML Kit translation model, and the on-device recognizer packs
depend on the phone — the sheet now tells you which case you are in.

---

## Tests

`OeaSpeechSupportTest` (new, 9); the download request itself is Android's and is
exercised on a phone, not here: region tags match their base language; the
permission sentence names what the permission is for and says the film need not be
playing; an installed pack, a pending download, a supported-but-uninstalled
language, online-only, an unknown language, and a service that did not answer are
each pinned to the sentence they produce — including that "did not answer" is never
turned into "does not know". The ninth covers the case where no language was named
at all: the phone's own recognizer, and whose audio that is.
