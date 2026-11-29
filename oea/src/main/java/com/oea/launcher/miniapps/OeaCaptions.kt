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
        limitMs: Long = Long.MAX_VALUE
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
        return out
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
        return lines.size <= LINES && lines.all { it.length <= LINE_CHARS * 2 }
    }

    /** Breaks one line into at most [LINES] balanced lines of about [maxChars]. */
    fun wrap(text: String, maxChars: Int = LINE_CHARS): String {
        val words = text.split(' ').filter { it.isNotEmpty() }
        if (words.size < 2 || text.length <= maxChars) return text
        val lines = ArrayList<String>(LINES)
        var current = StringBuilder()
        for (word in words) {
            if (current.isNotEmpty() && current.length + 1 + word.length > maxChars && lines.size < LINES - 1) {
                lines.add(current.toString())
                current = StringBuilder()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(word)
        }
        if (current.isNotEmpty()) lines.add(current.toString())
        return lines.joinToString("\n")
    }

    /** What a generated track says about itself, for the sheet. */
    fun provenance(onDevice: Boolean): String = if (onDevice) {
        "Written from the sound by the phone's own recognizer — the audio never leaves the phone. Timings measured from the audio."
    } else {
        "Written from the sound by an online recognizer — the clip's audio left the phone for it. Timings measured from the audio."
    }
}
