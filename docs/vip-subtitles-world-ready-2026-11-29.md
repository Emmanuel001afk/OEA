# Subtitles for the world's films: ASS, encodings, wide scripts, reading speed

*2026-11-29*

Four things stood between VIP's subtitle reader and films that are not American.
None of them were visible in a demo and all of them were obvious on a real
phone with a real download: the wrong file format, the wrong character encoding,
the wrong line width, and lines that flash by too fast to read.

---

## 1. ASS/SSA is read now — dialogue, not styling

`.ass` and `.ssa` were refused on purpose in the last round, and the reason was
honest: their dialogue is wrapped in styling, and guessing at it would put the
wrong words under the picture. But refusing them meant VIP found *nothing* beside
a film that had four perfect subtitle files, because **almost every Asian film
download and fansub release ships ASS**. That trade was wrong.

What is read now:

* the `[Events]` table, using the script's own `Format:` line for field order —
  SSA's field order differs from ASS's, and scripts in the wild add columns;
* `Dialogue:` lines only, so `Comment:` lines (notes to the translator, not
  dialogue) are not shown over the film;
* the `Text` field with its commas intact (the field is last, and the split is
  limited to the declared field count);
* `\N` / `\n` as line breaks, `\h` as a space, `{\an8}` / `{\pos(...)}` /
  `{\fad(...)}` styling removed, `&amp;` `&lt;` `&gt;` `&nbsp;` unescaped.

The timings come from the script's own `Start`/`End` fields (centiseconds, and
milliseconds if a writer used three digits). Nothing is estimated.

ASS is also detected **by content**, so a fansub that was renamed to `.srt` or
`.txt` is still read. The Matroska reader, which already pulled the ninth field
out of an embedded ASS track, now uses the same cleaner — one implementation
instead of two that can drift.

---

## 2. A subtitle file is not always UTF-8

`OeaTextDecoding` (new) reads the bytes as text:

| Bytes | Read as |
| --- | --- |
| Valid UTF-8 | UTF-8 — always, and never second-guessed |
| A byte-order mark | UTF-16LE/BE (or UTF-8 with BOM), believed outright |
| Two-byte characters (GBK, Big5, Shift_JIS) | the reading that scores best as language |
| Single-byte high characters | Windows-1251, Windows-1254 or Windows-1252, by the same scoring |

The scoring looks at the characters the encoding actually decided — not at the
timestamps, which are ASCII in every encoding and would drown the signal — and
penalises control characters, half-width kana (what a misread Chinese file fills
up with), and any **word that is half Latin and half Cyrillic or ideographic**,
which is the signature of a file read in the wrong encoding.

Tested against real-world cases in `OeaTextDecodingTest`: Hindi UTF-8, Yoruba
UTF-8, Russian Windows-1251, Russian UTF-16 with a BOM, French and German
Windows-1252, Turkish Windows-1254, Simplified Chinese GBK, Japanese Shift_JIS —
and each of those inside a real `.srt` with timestamps.

**Where it stops, said plainly:** a Korean EUC-KR file decodes just as plausibly
as Chinese GBK and no byte analysis tells them apart, so GBK is chosen; Polish
(ISO-8859-2), Greek, Thai and Vietnamese files are read as the nearest Windows
code page and may need converting on a computer.

---

## 3. Wide scripts are measured in columns, not characters

`OeaCaptions.wrap` counted characters, so a line of 42 Chinese characters was
drawn twice as wide as a line of 42 Latin ones — a wall of text across a third of
the picture. Wrapping now counts **columns**: an ideograph, a full-width kana or a
Hangul syllable is two, everything else is one. A run with no spaces to break at
(which is what Chinese dialogue is) is broken by width.

The same measure is used for reading speed below, so a Chinese cue is not held on
screen twice as long as an English one with the same number of characters.

---

## 4. A cue gets the time it needs to be read

The measured region says how long somebody spoke; it does not say whether the
line can be *read* that fast. `OeaCaptions.pace` now gives a cue room for its
text at 20 columns per second — the usual ceiling for adult audiences, with 17–21
the standard range — and a floor of 800 ms for a very short line.

The rules, which are what keep this from becoming a way to break timing:

* it only ever **extends**, never shortens and never moves a start;
* a cue is extended into the **silence after it**, never over the next cue
  (one millisecond before it at most);
* it never passes the end of the film, and never exceeds **7 seconds** on screen;
* a cue that is already readable is not touched at all;
* the *start* of every cue is still the measured moment somebody began speaking.

---

## 5. Tests

New and extended, all on the JVM:

* `OeaTextDecodingTest` (10 tests): every encoding above, plus an empty file, a
  pure-ASCII file, and a whole `.srt` with timestamps in GBK and Windows-1251.
* `OeaSubtitlesTest` (+3): an ASS file read with its styling dropped and its
  `Comment:` line ignored; an ASS script renamed `.srt` read by content; the
  shared cleaner's rules.
* `OeaCaptionsTest` (+7): columns for mixed text; a Chinese line wrapped to two
  lines of ≤ 42 columns; a too-fast cue given the silence after it but not the
  next cue's time; a readable cue left exactly as it was; pacing stopping at the
  end of the film and at 7 seconds; the 20-column reading time.
* `OeaSubtitleFilesTest` (+1): `.ass`/`.ssa` found beside a film, with their
  languages read from the name, and `Film.Trailer.ass` still rejected.

Subtitle suite: **144 tests**. The VIP guard step grew by 14 checks (144 total).

---

## 6. What this looks like on a phone

1. A Hindi or Tamil film with no subtitles: transcribed in the queue (previous
   round), read in Hindi, written into English.
2. A Japanese anime film with `[Group] Film [1080p].ass` beside it: found, its
   dialogue shown, its karaoke styling ignored, its language read from the name.
3. A Russian `.srt` from 2009 in Windows-1251: Cyrillic, not `Ïðèâåò`.
4. A Chinese film whose only subtitles are GBK: read as Chinese, wrapped at 21
   characters per line instead of 42, and held long enough to read.
