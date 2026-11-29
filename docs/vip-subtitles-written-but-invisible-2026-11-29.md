# "Written to 100%" and nothing on the screen

*2026-11-29*

The question was "is it false claiming?" The honest answer is: **the number was a
claim about the wrong thing, and the lookup could not always agree with the writer
about which film it was looking at.** Both are fixed, and the second one is the
reason nothing appeared.

---

## 1. "1,187 subtitles written" was a claim about memory

The row said how many cues were in memory when the run finished. Whether the file
that was written could be read back as subtitles was never checked — the write
returned a `File`, and a `File` was taken as proof.

`OeaCaptionQueue.storeVerified` now writes, **reads the file back, parses it with
the same parser the player uses**, and only then reports:

```
Read on this phone • 1,187 lines, 0:02–2:41:58
```

If the file cannot be read back as subtitles, the row fails with that sentence
instead of claiming a success. The number in the row is now the number of lines the
player will actually draw.

## 2. The film had up to three identities, and the lookup knew one

A film reaches VIP as:

* a **content URI** (`content://media/external/video/42`) from the library;
* a **file path** (`/storage/emulated/0/Movies/Film.mkv`) when the player or the
  library resolved one;
* a **`file:` URI** (`file:///storage/…`) when it comes from a file manager or a
  "open with".

A transcript is filed under a key derived from whichever of those the *queue* had.
The player looks it up with whichever the *player* has — and the two are not always
the same, because the player only learns the path when the library hands it one
(`EXTRA_QUEUE_PATHS`), and gets nothing at all from a file-manager intent.

So a film queued with a path, opened from a file manager, produced exactly this:
**a transcript written to 100% and invisible in the picture.**

Fixed in three places:

* `keyCandidates` offers every identity a clip can have, including the path a
  `file:` URI carries inside itself;
* `tracksFor` also consults the **job rows**, which store both the URI and the path
  — they are the bridge between the two identities;
* the player **reloads subtitles on resume** when a clip's transcripts have changed
  (`stamp`), so a run that finishes while the film is paused behind the player is
  no longer invisible by omission.

## 3. The row can now answer the question itself

A finished job has **"Check the file"**: the file's name and size, how many cues it
holds, the span they cover, and — the line that matters — **whether the player,
holding this film's URI and no path at all, would find it**. If it would not, the
sheet says so plainly and offers to run it again.

Nothing in this document is a promise that every failure is now understood. What is
true is that the two mechanisms which produce "written, but nothing shows" are
handled, and the check screen will say which one it was on a particular phone
instead of leaving the user to guess whether the app lied.

---

## Tests

`OeaCaptionQueueTest` (+3): a film arriving as a content URI and as a path yields
both identities; a `file:` URI yields the path inside it as a third; a blank path is
not an identity, and identities never repeat.
