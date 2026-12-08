# VIP subtitles: where the time actually went

_2026-12-01_

Film subtitles in VIP opened slowly on large files. Every plausible suspect was
measured before anything changed, and the numbers pointed somewhere other than
the obvious one.

## The three costs, measured

| Path | What it does per call | Cost | Verdict |
|---|---|---|---|
| `OeaSubtitles.Track.at()` | binary search + bounded overlap walk | **2.6 µs** | 0.003 ms of a 240 ms tick |
| `paintSubtitle()` | `setText` / `setTextSize` | already skipped when the line is unchanged | not the cost |
| **`OeaMatroska.read()`** | **one seek per element in the film** | **~113 M seeks on a 4 GB film** | **the cost** |

The ticker runs every 240 ms and the paint is change-gated, so drawing a subtitle
was never the problem. Loading was: to find the few hundred frames that are text,
the reader walked every element the container holds — every video frame among
them. At 38 B per element a 4 GB film is about 113 million seeks, which is 170 s
on warm flash and hours on an SD card, all of it before the first line of
dialogue.

## What changed

Matroska already carries the answer in `Cues`: an index naming the cluster that
holds each subtitle frame. The reader now reads that index and seeks straight to
the clusters it names, and once the index is in hand it stops walking at the next
cluster rather than stepping over the rest of the film.

```
padded fixture        element reads        cues returned
walk                 601                  15
index                18                   15   (identical)
```

33× fewer reads on a 9.8 MB fixture, and the gap widens with the film: the walk
scales with file size, the index scales with the number of subtitle cues.

`OeaMp4.read()` was checked too and needed nothing — it already reads the `moov`
box and sample tables rather than the film.

## The parts that are easy to get wrong

- **Origin.** `CueClusterPosition` is measured from the Segment's data start. Some
  older muxers measure it from the first cluster. Neither is assumed: the first
  entry is probed both ways and whichever lands on a real cluster is used for all
  of them.
- **Index at the end.** Older ffmpeg writes `Cues` last, so the walk has already
  read every cluster before the index is known. Those clusters are recorded and
  skipped — without that, every line on screen is doubled. This was a real defect
  caught by the test fixture, not a hypothetical.
- **Bad indexes.** Missing, sparse, lying or truncated: fall back to the walk, or
  return what is readable. Never an exception, never an invented cue. The
  truncated case is what a half-finished download looks like.
- **Time.** `CueTime` is ignored on purpose. The frame carries the authoritative
  time, and trusting the index would reintroduce the timing drift this reader
  exists to avoid.

## What was deliberately not touched

`Track.at()` and the paint path. They were measured first, they cost nothing, and
"optimising" them would have been motion rather than progress.

## Tests

`OeaMatroskaCuesTest` writes real Matroska files byte by byte — no mocks — and
holds the reader to identical cues on the indexed, sparse, late, missing and
truncated cases, to cues staying in time order, to a non-Matroska file being
refused, to repeated reads agreeing, and to an indexed read of a padded film
finishing well inside the time a walk takes. It runs in the *VIP subtitle and
cover-art regression tests* CI step alongside `OeaMatroskaTest` and `OeaMp4Test`.

Merged as #229 (the reader) and #231 (registering the test in CI).
