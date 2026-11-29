package com.oea.launcher.miniapps

import java.util.Locale

/**
 * The words a recognizer produced, turned into cues worth drawing.
 *
 * Everything here is pure, because everything here is what makes generated
 * subtitles look generated: a line that starts in the middle of a word, a
 * capital that never arrives, a "[MUSIC]" left on screen for two seconds, a
 * cue that runs past the end of the film. The timing is not decided here — it
 * comes from [OeaSpeechRegions], measured on the audio — so this only has to
 * make the text presentable and honest.
 */
object OeaCaptions {

    /** Two lines is a subtitle; three is a paragraph over somebody's face. */
    const val LINES = 2

    /** Roughly 42 characters fits across a phone in landscape at a readable size. */
    const val LINE_CHARS = 42

    private val NOISE = Regex("""^\s*[\[(（].*?[\])）]\s*$""")
    private val SOUND_MARKS = Regex("""^[\s♪♫\-–—.…]+$""")

    /**
     * The recognizer's line, as a subtitle line.
     *
     * Capitalised, with the spaces a recognizer likes to leave around the edges
     * gone, and with the sounds it reports rather than transcribes — "[MUSIC]",
     * "(applause)", "♪" — dropped instead of shown. Those are notes for a
     * human, and a generated track that displays them is worse than one that
     * stays quiet through the music.
     */
    fun tidy(raw: String?): String {
        val text = raw?.replace('\u00A0', ' ')?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (NOISE.matches(text) || SOUND_MARKS.matches(text)) return ""
        val collapsed = text.replace(Regex("""\s+"""), " ").trim()
        if (collapsed.isEmpty()) return ""
        val first = collapsed.first()
        val spaced = if (first.isLowerCase()) {
            collapsed.replaceFirstChar { it.titlecase(Locale.getDefault()) }
        } else {
            collapsed
        }
        return if (spaced.last().isLetterOrDigit()) "$spaced." else spaced
    }

    /**
     * How fast a line can be read, in columns per second. Twenty is the usual
     * ceiling for adult audiences (subtitling practice runs 17–21); below it a
     * cue that is on screen for a second and a half is comfortable.
     */
    const val CHARS_PER_SECOND = 20

    /** No cue is held on screen longer than this just to be read. */
    const val MAX_READING_MS = 7_000L

    /** A short line still needs a moment on screen. */
    const val MIN_READING_MS = 800L

    /** A pause longer than this is a new utterance, not a sentence in progress. */
    const val CONTINUATION_GAP_MS = 400L

    /** What a recognizer leaves at the end of a sentence it is sure about. */
    private val SENTENCE_END = charArrayOf(
        '.', '!', '?', '…', ':', ';', '"', '\'', ')', ']', '”', '’',
        '。', '！', '？', '；', '：'
    )

    /**
     * Cues from measured regions and the words found in each.
     *
     * A region the recognizer heard nothing in is skipped rather than shown as
     * an empty cue, and the neighbours of a skipped region are not stretched
     * over it: silence on screen during silence in the film is correct.
     *
     * Regions are one *utterance* each, which is not the same thing as one
     * sentence. A recognizer that stops at a breath leaves "the man who" and
     * "walks in" as two regions, and two cues split mid-sentence read as two
     * mistakes rather than one line. When the recognizer gave no closing
     * punctuation and the next region follows within [CONTINUATION_GAP_MS],
     * the two are joined into one cue that ends where the speech ends — the
     * timing still comes from the measured audio, nothing is invented.
     */
    fun cues(
        regions: List<OeaSpeechRegions.Region>,
        told: List<String?>,
        durationMs: Long,
        limitMs: Long = Long.MAX_VALUE,
        pacing: Boolean = true
    ): List<OeaSubtitles.Cue> {
        val out = ArrayList<OeaSubtitles.Cue>(regions.size)
        var lastRaw = ""
        var lastText = ""
        var joinable = false
        regions.forEachIndexed { index, region ->
            val raw = told.getOrNull(index)?.replace('\u00A0', ' ')?.trim().orEmpty()
            val text = tidy(raw)
            if (text.isEmpty() || text == lastText) return@forEachIndexed
            val start = region.startMs.coerceAtLeast(0L)
            // The film's end is a ceiling, not a suggestion: a cue that starts
            // 500 ms before the credits must stop at the credits.
            val ceiling = if (durationMs > 0L) minOf(durationMs, limitMs) else limitMs
            val end = minOf(region.endMs, ceiling)
                .coerceAtLeast(minOf(start + 600L, ceiling))
            if (end - start < 300L) return@forEachIndexed

            val previous = out.lastOrNull()
            if (joinable && previous != null && start - previous.endMs <= CONTINUATION_GAP_MS &&
                continues(lastRaw, raw)
            ) {
                val mergedRaw = "$lastRaw $raw"
                val mergedText = tidy(mergedRaw)
                val merged = wrap(mergedText)
                if (looksLikeOneCue(merged)) {
                    out[out.lastIndex] = previous.copy(endMs = end, text = merged)
                    lastRaw = mergedRaw
                    lastText = mergedText
                    joinable = !endsSentence(mergedRaw)
                    return@forEachIndexed
                }
            }

            out.add(OeaSubtitles.Cue(start, end, wrap(text)))
            lastRaw = raw
            lastText = text
            joinable = !endsSentence(raw)
        }
        // Timing measured from the audio, then given the room it needs to be read.
        // A checkpoint asks for the cues without that last step: they are saved so
        // an interrupted run can carry on, and pacing is applied once, over the
        // whole track, when there finally is one.
        if (!pacing) return out
        return pace(out, if (durationMs > 0L) minOf(durationMs, limitMs) else limitMs)
    }

    /** True when [raw] stops mid-sentence and the next region opens a new word. */
    private fun continues(lastRaw: String, raw: String): Boolean =
        lastRaw.isNotBlank() && raw.isNotBlank() && raw.first().isLetterOrDigit()

    /** True when the recognizer itself closed the sentence. */
    fun endsSentence(raw: String): Boolean {
        val trimmed = raw.trimEnd()
        if (trimmed.isEmpty()) return true
        return SENTENCE_END.contains(trimmed.last())
    }

    /** One cue, not a paragraph: at most [LINES] lines of about [LINE_CHARS]. */
    private fun looksLikeOneCue(text: String): Boolean {
        val lines = text.split('\n')
        return lines.size <= LINES && lines.all { columns(it) <= LINE_CHARS * 2 }
    }

    /**
     * Breaks one line into at most [LINES] balanced lines of about [maxChars]
     * *columns*.
     *
     * Columns rather than characters, because a Chinese, Japanese or Korean
     * character is drawn twice as wide as a Latin one: a line of 42 ideographs is
     * twice the line of 42 letters, and wrapping both at 42 would put a wall of
     * text across a third of the picture. A run with no spaces to break at — which
     * is what Chinese dialogue is — is broken by width instead.
     */
    fun wrap(text: String, maxChars: Int = LINE_CHARS): String {
        if (columns(text) <= maxChars) return text
        val lines = ArrayList<String>(LINES)
        val current = StringBuilder()
        var width = 0
        fun push() {
            if (current.isNotEmpty()) {
                lines.add(current.toString())
                current.setLength(0)
                width = 0
            }
        }
        text.split(' ').filter { it.isNotEmpty() }.forEach { word ->
            val wordWidth = columns(word)
            if (width > 0 && width + 1 + wordWidth > maxChars && lines.size < LINES - 1) push()
            if (width > 0 && current.isNotEmpty() && current.last() != ' ') {
                current.append(' ')
                width++
            }
            if (wordWidth > maxChars) {
                word.forEach { ch ->
                    val cell = cellWidth(ch)
                    // At most [LINES] lines: what still does not fit stays on the
                    // last one, exactly as the word path already does.
                    if (width + cell > maxChars && lines.size < LINES - 1) push()
                    current.append(ch)
                    width += cell
                }
            } else {
                current.append(word)
                width += wordWidth
            }
        }
        push()
        return lines.joinToString("\n")
    }

    /**
     * How wide [text] is drawn, in columns: a Latin letter is one, an ideograph or
     * a full-width kana is two.
     */
    fun columns(text: String): Int {
        var total = 0
        for (ch in text) total += cellWidth(ch)
        return total
    }

    /** The Unicode East Asian Wide/Fullwidth ranges that subtitles actually use. */
    private fun cellWidth(ch: Char): Int = when (ch.code) {
        in 0x1100..0x115F, in 0x2E80..0x303E, in 0x3041..0x33FF,
        in 0x3400..0x4DBF, in 0x4E00..0x9FFF, in 0xA000..0xA4CF,
        in 0xAC00..0xD7A3, in 0xF900..0xFAFF, in 0xFE30..0xFE4F,
        in 0xFF00..0xFF60, in 0xFFE0..0xFFE6 -> 2
        else -> 1
    }

    /**
     * Gives a cue the time a viewer needs to read it.
     *
     * The measured region says how long somebody was speaking; it does not say
     * whether the line can be read that fast. A cue whose text needs longer than
     * it is on screen is extended into the silence *after* it — never before it,
     * never over the next cue, never past the end of the film, and never beyond
     * seven seconds. Nothing is moved: a cue that is already readable is untouched,
     * and no cue ever gets shorter.
     */
    fun pace(cues: List<OeaSubtitles.Cue>, ceilingMs: Long = Long.MAX_VALUE): List<OeaSubtitles.Cue> {
        if (cues.isEmpty()) return cues
        return cues.mapIndexed { index, cue ->
            val needed = readingMs(cue.text)
            val duration = cue.endMs - cue.startMs
            if (duration >= needed) return@mapIndexed cue
            val next = cues.getOrNull(index + 1)?.startMs ?: Long.MAX_VALUE
            val limit = minOf(cue.startMs + needed, cue.startMs + MAX_READING_MS, ceilingMs, next - 1)
            if (limit <= cue.endMs) cue else cue.copy(endMs = limit)
        }
    }

    /** How long [text] takes to read at a comfortable speed, with a floor. */
    fun readingMs(text: String): Long {
        val cells = columns(text.replace("\n", " "))
        val bySpeed = cells * 1000L / CHARS_PER_SECOND
        return maxOf(bySpeed, MIN_READING_MS)
    }

    /** What a generated track says about itself, for the sheet. */
    fun provenance(onDevice: Boolean): String = if (onDevice) {
        "Written from the sound by the phone's own recognizer — the audio never leaves the phone. Timings measured from the audio."
    } else {
        "Written from the sound by an online recognizer — the clip's audio left the phone for it. Timings measured from the audio."
    }
}
