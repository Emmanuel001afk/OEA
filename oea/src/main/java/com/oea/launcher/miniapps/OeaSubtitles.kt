package com.oea.launcher.miniapps

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.Locale
import java.util.regex.Pattern

/**
 * Subtitles VIP can actually render, in every language it is handed.
 *
 * The player used to say "detect sidecar .srt … show placeholder". A placeholder
 * in a video player is the worst kind of promise, so this parses the formats
 * people really have next to their files — SubRip (`.srt`), WebVTT (`.vtt`) and
 * the `[Events]` dialogue of ASS/SSA scripts, which is what most Asian film
 * releases ship — into cues the player draws, with the inline tags and ASS styling
 * stripped and a timing offset the user can dial in while watching. The bytes are
 * decoded (`OeaTextDecoding`), because not every file is UTF-8.
 *
 * It is also where a track learns what language it is: from its file name when
 * that says so ([OeaSubtitleFiles.languageIn]), from the writing system only
 * when it reliably identifies the language, and otherwise null. Arabic script,
 * for example, cannot tell Arabic from Persian, Urdu or Pashto; VIP shows
 * "language not named" rather than selecting the wrong preference or source.
 *
 * A [Track] is plain data — language, flags and where it came from included — so
 * the player can hold several of them at once, draw two at a time, and put the
 * one the viewer picked back under the same clip next time.
 */
object OeaSubtitles {

    data class Cue(val startMs: Long, val endMs: Long, val text: String)

    /**
     * A track as it is named on screen and in the subtitles sheet.
     *
     * Two things have to be true for a written transcript to be *usable*: its
     * language has to come from its own file name (`Movie.fr.srt`, which
     * [parse] reads), and its name has to be unique among the clip's tracks,
     * because that name is what the sheet compares to know which one is chosen
     * and what the player remembers. The name passed in is a label for the user —
     * "Film • FR written" — so a second written language used to land on the same
     * name and take the first one's place in the list.
     */
    fun trackName(base: String, language: OeaSubtitleLanguages.Language?, translated: Boolean): String {
        val named = language?.english ?: "language not named"
        val head = base.substringBeforeLast('.').ifBlank { "This clip" }
        // "French" and "Translated (French)" are different claims about the words:
        // one is what was said, the other is what a model made of it.
        return if (translated) "$head • translated ($named)" else "$head • $named, written from the sound"
    }

    /**
     * A clip's name as a file name.
     *
     * A transcript is copied out beside the user's other downloads, named after the
     * clip, so the name has to survive the trip: `/`, `:` and the rest of the
     * characters a title picks up ("Spider-Man: No Way Home", "8/10") are legal in
     * a file name on no system at all, and a title ending in a dot cannot be created
     * on most of them. What is left is still recognisably the film.
     */
    fun safeFileName(title: String): String {
        // Not a regular expression: a range of control characters is the one thing
        // Kotlin strings and Java regexes spell differently, and a wrong escape in a
        // regex literal is a compile error rather than a small bug. A filter says
        // exactly what it means and cannot be got wrong.
        val cleaned = title
            .map { if (it in UNUSABLE_IN_A_FILE_NAME) ' ' else it }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.')
            .trim()
        // 120 is short enough for every filesystem VIP runs on, and long enough that
        // a title is not cut down to nothing recognisable.
        return cleaned.take(120).ifBlank { "subtitles" }
    }

    /** The characters no file name on this phone can contain, and the control ones. */
    private val UNUSABLE_IN_A_FILE_NAME: Set<Char> =
        setOf('\\', '/', ':', '*', '?', '"', '<', '>', '|') + (0..31).map { it.toChar() }

    /**
     * One subtitle track.
     *
     * [origin] is the path or URI the cues were read from, kept so a choice can
     * be remembered for the clip it was made on; [forced] and [sdh] are the
     * filename flags that say this file is only part of a film's dialogue.
     */
    data class Track(
        val name: String,
        val cues: List<Cue>,
        val language: OeaSubtitleLanguages.Language? = null,
        val forced: Boolean = false,
        val sdh: Boolean = false,
        val origin: String? = null
    ) {
        val isEmpty: Boolean get() = cues.isEmpty()
        val count: Int get() = cues.size

        /** "French · Français", or an honest "language not named". */
        val languageLabel: String get() = language?.label ?: "Language not named"

        /**
         * The cue to show at [timeMs], or null when nothing is on screen.
         *
         * Cues are sorted by start but they *overlap*: a sign that stays up for
         * two minutes, a song lyric, a chapter card, a narrator over dialogue.
         * That breaks the obvious binary search, and it broke the old one here in
         * the worst possible way -- the search would reject the candidate, then
         * the "nearest preceding cue" fallback looked at the cue before the one
         * that was still on screen, found it had ended, and returned null. So the
         * subtitle vanished in the middle of a card that was still showing, which
         * reads as a broken subtitle system rather than as a lookup bug.
         *
         * The fix is order-dependent, not arithmetic: find the last cue that has
         * started, then walk back over the ones still open. The walk is bounded by
         * how many cues can overlap at one instant, which is one or two in every
         * real file, so this stays fast enough for a 60 fps tick.
         */
        fun at(timeMs: Long): String? {
            if (cues.isEmpty()) return null
            // Last index whose cue has started at or before this instant.
            var low = 0
            var high = cues.size - 1
            var last = -1
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (cues[mid].startMs <= timeMs) {
                    last = mid
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            if (last < 0) return null
            // Walk back to the first of the cues still open, and take the *longest*
            // running one: a card that is up for two minutes should not be
            // interrupted by a one-word caption that starts inside it.
            var index = last
            var best: Cue? = null
            while (index >= 0 && index >= last - OVERLAP_SCAN) {
                val cue = cues[index]
                if (cue.endMs >= timeMs) {
                    if (best == null || cue.endMs - cue.startMs > best.endMs - best.startMs) best = cue
                } else if (best != null) {
                    // Everything before this one ended even earlier than the one
                    // that just ended, so nothing further back can still be open.
                    break
                }
                index--
            }
            return best?.text
        }
    }

    /**
     * How far back the overlap walk may go. A file with more than this many cues
     * stacked at one instant is not a subtitle file, and the bound keeps a
     * pathological one from turning a per-frame lookup into a scan.
     */
    private const val OVERLAP_SCAN = 32

    private val TIME = Pattern.compile("""(\d{1,2}):(\d{2}):(\d{2})[.,](\d{1,3})""")
    private val SHORT_TIME = Pattern.compile("""(\d{1,3}):(\d{2})[.,](\d{1,3})""")
    private val TAGS = Pattern.compile("""(?s)<[^>]+>|\{[^}]*\}""")

    val SUBTITLE_EXTENSIONS = listOf("srt", "vtt", "ass", "ssa")

    /**
     * Reads a subtitle file the user picked (or one OEA found beside the video).
     *
     * A `file:` URI is opened as a file and anything else through the content
     * resolver, because the track VIP remembers for a clip is stored as a URI and
     * a file found beside a film has no content provider behind it.
     */
    fun load(context: Context, uri: Uri, name: String): Track? = runCatching {
        val file = if (uri.scheme == "file") uri.path?.let(::File)?.takeIf { it.isFile } else null
        val stream = if (file != null) file.inputStream() else context.contentResolver.openInputStream(uri)
        val bytes = stream?.use { it.readBytes() } ?: return@runCatching null
        // The bytes are decoded, not assumed to be UTF-8: a Windows-1251 file read
        // as UTF-8 is a whole film of `Ïðèâåò`.
        parse(name, OeaTextDecoding.decode(bytes))?.copy(origin = uri.toString())
    }.getOrNull()

    fun loadFile(file: File): Track? = try {
        // A file that cannot be read is simply no subtitles, the same quiet answer
        // [load] gives, because VIP asks about this one in passing and a dialog in the
        // middle of a film would be worse than none at all.
        parse(file.name, OeaTextDecoding.decode(file.readBytes()))?.copy(origin = Uri.fromFile(file).toString())
    } catch (error: Throwable) {
        null
    }

    /**
     * Parses a subtitle file: SRT, WebVTT, or the `[Events]` dialogue of an
     * ASS/SSA script (whose styling is dropped and whose words are kept).
     *
     * The language is taken from [language] when a caller already knows it, from
     * the file name otherwise, and from the text only when its script gives a
     * sufficiently distinctive fallback; a shared script remains unknown.
     * The format is decided by the name first and by the content when the name
     * cannot say — a fansub renamed to `.srt` is still an ASS script.
     */
    fun parse(
        name: String,
        raw: String,
        language: OeaSubtitleLanguages.Language? = null
    ): Track? {
        // A byte-order mark is not text: left in place it glued the first cue's index
        // ("1") onto the first line of dialogue, because that line no longer looked
        // like a number. Subtitle files written on Windows carry one routinely.
        val normalised = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        // The cue list and the track have to be built in one place: the old shape put
        // `?.let` on the last branch only, so a WebVTT file returned a bare cue list
        // and the caller never saw a track at all.
        val lower = name.lowercase(Locale.getDefault())
        val cues = when {
            lower.endsWith(".vtt") || normalised.startsWith("WEBVTT") -> parseVtt(normalised)
            // ASS/SSA: the styling is dropped, the dialogue is kept. Its timings are
            // in the file's own `[Events]` table, so nothing here is guessed either.
            lower.endsWith(".ass") || lower.endsWith(".ssa") || looksAss(normalised) -> parseAss(normalised)
            else -> parseSrt(normalised)
        } ?: return null
        if (cues.isEmpty()) return null
        val named = language
            ?: OeaSubtitleFiles.languageIn(name)
            ?: OeaSubtitleLanguages.scriptOf(cues.take(120).joinToString(" ") { it.text })
        return Track(
            name = name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.'),
            cues = cues,
            language = named,
            forced = OeaSubtitleFiles.forcedIn(name),
            sdh = OeaSubtitleFiles.sdhIn(name)
        )
    }

    /** ASS's own dialogue fields, used until the script's `Format:` line says otherwise. */
    private val ASS_FIELDS = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")

    private fun parseSrt(text: String): List<Cue> {
        val cues = ArrayList<Cue>(256)
        val blocks = text.split(Regex("\\n{2,}"))
        for (raw in blocks) {
            val lines = raw.trim().split('\n')
            if (lines.isEmpty()) continue
            val timeAt = lines.indexOfFirst { TIME.matcher(it).find() || SHORT_TIME.matcher(it).find() }
            if (timeAt < 0) continue
            val span = parseSpan(lines[timeAt]) ?: continue
            // Everything before the timing line is a cue number (or an id); everything
            // after it is dialogue. The old filter also dropped dialogue that happened
            // to be a number — "1984", "42" — because it removed every numeric line.
            val body = lines.drop(timeAt + 1)
                .joinToString("\n") { clean(it) }
                .trim()
            if (body.isEmpty()) continue
            cues.add(Cue(span.first, span.second, body))
        }
        return cues.sortedBy { it.startMs }
    }

    private fun parseVtt(text: String): List<Cue> {
        val cues = ArrayList<Cue>(256)
        val body = text.substringAfter("WEBVTT", text)
        body.split(Regex("\\n{2,}")).forEach { block ->
            val trimmed = block.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("NOTE") || trimmed.startsWith("STYLE") || trimmed.startsWith("REGION")) return@forEach
            val lines = trimmed.lines()
            val timeAt = lines.indexOfFirst { it.contains("-->") }
            if (timeAt < 0) return@forEach
            val span = parseSpan(lines[timeAt]) ?: return@forEach
            // WebVTT lets a cue carry an identifier line above its timing. Everything
            // before the timing is a label for the file, not words on the screen.
            val caption = lines.drop(timeAt + 1).joinToString("\n") { clean(it) }.trim()
            if (caption.isEmpty()) return@forEach
            cues.add(Cue(span.first, span.second, caption))
        }
        return cues.sortedBy { it.startMs }
    }

    /**
     * True when the text is an ASS/SSA script rather than a SubRip file.
     *
     * A file named `.txt` or `.srt` that is really an ASS script exists in the
     * wild, and the two formats have nothing in common, so the content decides
     * when the name cannot.
     */
    private fun looksAss(text: String): Boolean {
        val head = text.take(2_000)
        return head.contains("[Script Info]", ignoreCase = true) || head.contains("[Events]", ignoreCase = true)
    }

    /**
     * Reads the dialogue out of an ASS or SSA script.
     *
     * The styling is dropped and the words are kept: `{\an8}` and
     * `{\pos(320,240)}` say where a line is drawn and are not dialogue, `\N` is
     * the format's own line break, and `&amp;` is a character entity. What is
     * *not* dropped is anything the reader would miss — a line with styling on
     * half of it keeps all of its words.
     *
     * Fields are taken from the script's own `Format:` line rather than assumed,
     * because SSA's field order differs from ASS's and scripts in the wild add
     * columns of their own.
     */
    fun parseAss(text: String): List<Cue> {
        val cues = ArrayList<Cue>(256)
        var inEvents = false
        var fields: List<String> = ASS_FIELDS
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.startsWith("[")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                if (inEvents) fields = ASS_FIELDS
                return@forEach
            }
            if (!inEvents || line.isEmpty()) return@forEach
            if (line.startsWith("Format:", ignoreCase = true)) {
                val declared = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
                if (declared.contains("start") && declared.contains("text")) fields = declared
                return@forEach
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) return@forEach
            val parts = splitFields(line.substringAfter(':'), fields.size)
            val startIndex = fields.indexOf("start")
            val endIndex = fields.indexOf("end")
            val textIndex = fields.indexOf("text")
            if (startIndex < 0 || endIndex < 0 || textIndex < 0) return@forEach
            val start = assTime(parts.getOrNull(startIndex)) ?: return@forEach
            val end = assTime(parts.getOrNull(endIndex)) ?: return@forEach
            if (end <= start) return@forEach
            val spoken = cleanAss(parts.getOrNull(textIndex).orEmpty())
            if (spoken.isBlank()) return@forEach
            cues.add(Cue(start, end, spoken))
        }
        return cues.sortedBy { it.startMs }
    }

    /**
     * One ASS dialogue line split into its fields.
     *
     * The text field is last and may itself contain commas, so the split is
     * limited to the number of fields the script declared; a script that puts
     * text in the middle is split plainly and trusted to have no commas there.
     */
    private fun splitFields(body: String, count: Int): List<String> {
        val pieces = body.split(",", limit = count)
        if (pieces.size >= count) return pieces.map { it.trim() }
        return body.split(",").map { it.trim() }
    }

    /** `0:00:01.00` — hours, minutes, seconds and centiseconds — as milliseconds. */
    private fun assTime(raw: String?): Long? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val parts = value.split(':')
        if (parts.size < 3) return null
        val hours = parts[0].trim().toLongOrNull() ?: return null
        val minutes = parts[1].trim().toLongOrNull() ?: return null
        val seconds = parts[2].trim().replace(',', '.')
        val whole = seconds.substringBefore('.').toLongOrNull() ?: return null
        val fractionText = seconds.substringAfter('.', "").filter { it.isDigit() }
        // Centiseconds in ASS, but a writer that used milliseconds is read too.
        val fraction = when (fractionText.length) {
            0 -> 0L
            1 -> fractionText.toLong() * 100L
            2 -> fractionText.toLong() * 10L
            else -> fractionText.take(3).padEnd(3, '0').toLong()
        }
        return hours * 3_600_000L + minutes * 60_000L + whole * 1_000L + fraction
    }

    /**
     * The words of one ASS/SSA dialogue field, with its markup removed.
     *
     * Shared with the Matroska reader, which finds the same kind of field inside a
     * film's own subtitle track and has to clean it the same way.
     */
    fun cleanAss(raw: String): String = raw
        .replace("\\N", "\n")
        .replace("\\n", "\n")
        .replace("\\h", " ")
        .let { TAGS.matcher(it).replaceAll("") }
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .trim()

    private fun parseSpan(line: String): Pair<Long, Long>? {
        val times = ArrayList<Long>(2)
        val full = TIME.matcher(line)
        while (full.find() && times.size < 2) {
            times.add(
                full.group(1)!!.toLong() * 3_600_000L + full.group(2)!!.toLong() * 60_000L +
                    full.group(3)!!.toLong() * 1_000L + full.group(4)!!.padEnd(3, '0').toLong()
            )
        }
        if (times.size < 2) {
            times.clear()
            val short = SHORT_TIME.matcher(line)
            while (short.find() && times.size < 2) {
                times.add(
                    short.group(1)!!.toLong() * 60_000L + short.group(2)!!.toLong() * 1_000L +
                        short.group(3)!!.padEnd(3, '0').toLong()
                )
            }
        }
        if (times.size < 2) return null
        val start = times[0]
        val end = if (times[1] > start) times[1] else start + 4_000L
        return start to end
    }

    /** Drops `<i>`/`{\an8}` style markup and the `{\pos(...)}` leftovers. */
    private fun clean(line: String): String =
        TAGS.matcher(line).replaceAll("").replace("&nbsp;", " ").replace("&amp;", "&").trim()

    /** Rewrites every cue by [offsetMs] — the "subtitles are late" fix. */
    fun shifted(track: Track, offsetMs: Long): Track {
        if (offsetMs == 0L) return track
        return track.copy(
            cues = track.cues.map {
                Cue(
                    (it.startMs + offsetMs).coerceAtLeast(0L),
                    (it.endMs + offsetMs).coerceAtLeast(1L),
                    it.text
                )
            }
        )
    }

    // ------------------------------------------------------------------- drawing

    /**
     * True when the first strong character in [text] reads right to left.
     *
     * Decided from the words rather than from the track's label on purpose: a
     * file called `Movie.ar.srt` and a file called `subs.srt` that happens to be
     * Arabic both have to put their full stop on the left.
     */
    fun isRightToLeft(text: String): Boolean {
        for (ch in text) {
            if (ch.isWhitespace() || ch.isDigit()) continue
            when (Character.getDirectionality(ch)) {
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
                Character.DIRECTIONALITY_RIGHT_TO_LEFT,
                Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
            }
        }
        return false
    }

    /**
     * The cue as it should be drawn: a right-to-left line is wrapped in an
     * isolate so trailing punctuation and any Latin name inside it land where a
     * reader of that language expects, not at the "end" of a left-to-right run.
     */
    fun display(text: String): String {
        if (text.isEmpty() || text.startsWith('\u202B')) return text
        return if (isRightToLeft(text)) "\u202B$text\u202C" else text
    }

    /**
     * Two languages at once — the picture's own dialogue and the one you read it
     * in. Returns null when neither has anything to say at [timeMs], which is the
     * answer that hides the bar instead of leaving an empty bubble on screen.
     */
    fun together(first: Track?, second: Track?, timeMs: Long): String? {
        val primary = first?.takeIf { !it.isEmpty }?.at(timeMs)
        val other = second?.takeIf { !it.isEmpty && it !== first }?.at(timeMs)
        if (primary == null && other == null) return null
        return listOfNotNull(primary, other).joinToString("\n") { display(it) }
    }

    // ------------------------------------------------------------------ writing

    /**
     * Writes a track back out as SubRip — the format every other player reads.
     * Used when a language picked in VIP has to leave VIP (a download with one
     * track, a phone that needs the file in another app).
     */
    fun toSrt(track: Track): String = buildString {
        track.cues.forEachIndexed { index, cue ->
            append(index + 1).append('\n')
            append(stamp(cue.startMs)).append(" --> ").append(stamp(cue.endMs)).append('\n')
            append(cue.text.trim()).append('\n')
            if (index != track.cues.lastIndex) append('\n')
        }
    }

    private fun stamp(milliseconds: Long): String {
        val at = milliseconds.coerceAtLeast(0L)
        return String.format(
            Locale.ROOT,
            "%02d:%02d:%02d,%03d",
            at / 3_600_000L,
            (at / 60_000L) % 60L,
            (at / 1_000L) % 60L,
            at % 1_000L
        )
    }
}
