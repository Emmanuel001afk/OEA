package com.oea.launcher.miniapps

import java.text.Normalizer
import java.util.Locale

/**
 * Compares a generated source-language subtitle with an independent reference.
 *
 * This does not decide whether a reference is correct; it measures how closely
 * the generated text and cue windows agree with the reference the user supplied.
 * Word error rate is used for space-delimited languages, character error rate
 * for CJK and selected scripts that do not reliably separate words with spaces.
 * Timing is reported separately as interval intersection-over-union, so unlike
 * text error it is a broad cue-window check,
 * not word-level forced alignment.
 */
object OeaCaptionAccuracy {

    enum class Unit(val shortName: String, val plural: String) {
        WORD("WER", "words"),
        CHARACTER("CER", "characters")
    }

    data class Result(
        val unit: Unit,
        val referenceUnits: Int,
        val generatedUnits: Int,
        val edits: Int,
        val referenceCueMs: Long,
        val generatedCueMs: Long,
        val overlappingCueMs: Long,
        val unionCueMs: Long
    ) {
        /** Standard error rate: edit distance divided by reference units. Lower is better. */
        val errorPercent: Double?
            get() = referenceUnits.takeIf { it > 0 }
                ?.let { edits * 100.0 / it }

        /** Fraction of the two tracks' visible cue time that overlaps. */
        val timingOverlapPercent: Double?
            get() = unionCueMs.takeIf { it > 0L }
                ?.let { overlappingCueMs * 100.0 / it }
    }

    /**
     * Returns null when both tracks name different languages. A missing language
     * is allowed for callers that have independently confirmed they match.
     */
    fun compare(reference: OeaSubtitles.Track, generated: OeaSubtitles.Track): Result? {
        val referenceTag = OeaCaptionLanguage.normalise(reference.language?.tag)
        val generatedTag = OeaCaptionLanguage.normalise(generated.language?.tag)
        if (referenceTag != null && generatedTag != null && referenceTag != generatedTag) return null
        val language = generated.language ?: reference.language
        val unit = if (language?.primary in CHARACTER_ERROR_LANGUAGES) Unit.CHARACTER else Unit.WORD
        return compare(reference.cues, generated.cues, unit)
    }

    /** Pure comparison entry point used by the player and the JVM regression tests. */
    fun compare(
        reference: List<OeaSubtitles.Cue>,
        generated: List<OeaSubtitles.Cue>,
        unit: Unit = Unit.WORD
    ): Result {
        val expected = tokens(reference, unit)
        val actual = tokens(generated, unit)
        val referenceIntervals = intervals(reference)
        val generatedIntervals = intervals(generated)
        val overlap = intersectionMs(referenceIntervals, generatedIntervals)
        val referenceMs = durationMs(referenceIntervals)
        val generatedMs = durationMs(generatedIntervals)
        return Result(
            unit = unit,
            referenceUnits = expected.size,
            generatedUnits = actual.size,
            edits = editDistance(expected, actual),
            referenceCueMs = referenceMs,
            generatedCueMs = generatedMs,
            overlappingCueMs = overlap,
            unionCueMs = (referenceMs + generatedMs - overlap).coerceAtLeast(0L)
        )
    }

    /** Scripts where spaces do not reliably separate written words. */
    private val CHARACTER_ERROR_LANGUAGES = setOf(
        "zh", "yue", "nan", "hak", "wuu", "ja", "ko", "th", "lo", "km", "my", "bo"
    )

    private val WORD = Regex("""[\p{L}\p{N}]+(?:['’][\p{L}\p{N}]+)*""")

    private fun tokens(cues: List<OeaSubtitles.Cue>, unit: Unit): List<String> {
        val text = Normalizer.normalize(cues.joinToString(" ") { it.text }, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace('’', '\'')
            .replace('‘', '\'')
        if (unit == Unit.WORD) return WORD.findAll(text).map { it.value }.toList()

        // CJK subtitles are commonly written without spaces. Count Unicode
        // letters/numbers as characters instead of treating a whole sentence as
        // one "word". Keep combining marks with their preceding character.
        val out = ArrayList<String>()
        var at = 0
        while (at < text.length) {
            val codePoint = Character.codePointAt(text, at)
            val kind = Character.getType(codePoint)
            if (Character.isLetterOrDigit(codePoint)) {
                out.add(String(Character.toChars(codePoint)))
            } else if (
                kind == Character.NON_SPACING_MARK.toInt() ||
                kind == Character.COMBINING_SPACING_MARK.toInt()
            ) {
                if (out.isNotEmpty()) out[out.lastIndex] = out.last() + String(Character.toChars(codePoint))
            }
            at += Character.charCount(codePoint)
        }
        return out
    }

    /** Linear-memory Levenshtein distance; long subtitle tracks do not allocate an n×m matrix. */
    private fun editDistance(expected: List<String>, actual: List<String>): Int {
        if (expected.isEmpty()) return actual.size
        if (actual.isEmpty()) return expected.size
        val rows = if (expected.size >= actual.size) expected else actual
        val columns = if (expected.size >= actual.size) actual else expected
        var previous = IntArray(columns.size + 1) { it }
        var current = IntArray(columns.size + 1)
        for (row in rows.indices) {
            current[0] = row + 1
            for (column in columns.indices) {
                val substitution = previous[column] + if (rows[row] == columns[column]) 0 else 1
                val deletion = previous[column + 1] + 1
                val insertion = current[column] + 1
                current[column + 1] = minOf(substitution, deletion, insertion)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[columns.size]
    }

    private data class Interval(val start: Long, val end: Long)

    private fun intervals(cues: List<OeaSubtitles.Cue>): List<Interval> {
        val sorted = cues.asSequence()
            .filter { it.startMs >= 0L && it.endMs > it.startMs }
            .map { Interval(it.startMs, it.endMs) }
            .sortedBy { it.start }
            .toList()
        if (sorted.isEmpty()) return emptyList()
        val merged = ArrayList<Interval>()
        var start = sorted.first().start
        var end = sorted.first().end
        for (interval in sorted.drop(1)) {
            if (interval.start <= end) {
                end = maxOf(end, interval.end)
            } else {
                merged.add(Interval(start, end))
                start = interval.start
                end = interval.end
            }
        }
        merged.add(Interval(start, end))
        return merged
    }

    private fun durationMs(intervals: List<Interval>): Long = intervals.sumOf { it.end - it.start }

    private fun intersectionMs(first: List<Interval>, second: List<Interval>): Long {
        var i = 0
        var j = 0
        var total = 0L
        while (i < first.size && j < second.size) {
            val start = maxOf(first[i].start, second[j].start)
            val end = minOf(first[i].end, second[j].end)
            if (end > start) total += end - start
            if (first[i].end <= second[j].end) i++ else j++
        }
        return total
    }
}
