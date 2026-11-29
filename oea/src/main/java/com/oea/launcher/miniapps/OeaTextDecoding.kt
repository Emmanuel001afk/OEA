package com.oea.launcher.miniapps

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Reads a subtitle file's bytes as text, whatever it was written in.
 *
 * A `.srt` beside a film is not always UTF-8. Files that came with a downloaded
 * film are routinely Windows-1252 (Western Europe), Windows-1251 (Russian),
 * Windows-1254 (Turkish), GBK (Simplified Chinese) or Shift_JIS (Japanese), and
 * reading one of those as UTF-8 does not fail politely — it prints the whole
 * film's dialogue as `Ïðèâåò`. That is the kind of wrong subtitle that is worse
 * than none.
 *
 * So: UTF-8 when it is UTF-8 (most of the time, and the only reading that is
 * never a guess), a byte-order mark when there is one, and otherwise a small,
 * explained decision. The decision looks at the *shape of the bytes* first (are
 * most of the high bytes the lead half of a two-byte character?) and then at
 * which reading produces text that looks like language: letters rather than
 * control characters, full-width kana rather than the half-width kana that
 * misdecoded files produce, and no word that is half Latin and half Cyrillic or
 * ideographic — real words do not do that, and mojibake always does.
 *
 * Where it stops, stated rather than hidden: a Korean EUC-KR file decodes just
 * as plausibly as Chinese GBK, and no analysis of the bytes can tell the two
 * apart; GBK is the reading chosen, because Chinese subtitles are far more
 * common. Legacy encodings outside the list below (ISO-8859-2 for Polish,
 * Greek, Thai, Vietnamese) are read as the nearest Windows code page and may
 * still need a converter on a computer.
 */
object OeaTextDecoding {

    /**
     * The text in [bytes].
     *
     * Never throws and never returns null: a file of bytes is always *something*,
     * and a subtitle that reads oddly can be fixed, where a crash cannot.
     */
    fun decode(bytes: ByteArray): String = read(bytes).text

    /**
     * The encoding the text was read as — "UTF-8", "UTF-16LE", "GBK",
     * "windows-1251" — for tests and for anything that wants to say so.
     */
    fun charsetOf(bytes: ByteArray): String = read(bytes).name

    private class Reading(val name: String, val text: String, val score: Double)

    private fun read(bytes: ByteArray): Reading {
        if (bytes.isEmpty()) return Reading("UTF-8", "", 0.0)
        bom(bytes)?.let { return it }
        // Strict UTF-8 first: if the bytes are valid UTF-8 they are UTF-8, and no
        // amount of scoring is allowed to override that.
        strict(bytes, Charsets.UTF_8)?.let { return Reading("UTF-8", it, 10.0) }
        val doubleByte = looksDoubleByte(bytes)
        val cjk = bestOf(bytes, CJK_CHARSETS)
        val single = bestOf(bytes, SINGLE_BYTE_CHARSETS)
        val chosen = when {
            cjk == null -> single
            single == null -> cjk
            // The shape of the bytes decides when the two readings score alike: a
            // stream of two-byte characters is not a Western European file.
            doubleByte -> if (cjk.score >= single.score - SHAPE_BONUS) cjk else single
            else -> if (single.score >= cjk.score - SHAPE_BONUS) single else cjk
        }
        return chosen ?: Reading("ISO-8859-1", lenient(bytes, Charsets.ISO_8859_1), 0.0)
    }

    /**
     * The double-byte readings, most likely first: the order breaks the ties the
     * scoring cannot (Chinese before Korean, which is the one genuine ambiguity).
     */
    private val CJK_CHARSETS = listOf("GBK", "Big5", "Shift_JIS", "EUC-KR")

    /**
     * The single-byte readings, most likely first. Windows-1251 leads because a
     * Windows-1252 file read as 1251 is exactly what the mixed-word rule catches,
     * and Windows-1254 differs from 1252 only in six letters Turkish actually
     * uses.
     */
    private val SINGLE_BYTE_CHARSETS = listOf("windows-1251", "windows-1254", "windows-1252")

    /** What a two-byte reading gains when the bytes look two-byte. */
    private const val SHAPE_BONUS = 0.15

    private fun bestOf(bytes: ByteArray, names: List<String>): Reading? {
        var best: Reading? = null
        names.forEach { name ->
            val charset = runCatching { Charset.forName(name) }.getOrNull() ?: return@forEach
            val text = lenient(bytes, charset)
            val score = plausibility(text)
            val current = best
            if (current == null || score > current.score) best = Reading(name, text, score)
        }
        return best
    }

    // ------------------------------------------------------------------ the BOM

    /** A byte-order mark says exactly what the file is, so it is believed outright. */
    private fun bom(bytes: ByteArray): Reading? = when {
        bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
            Reading("UTF-8", String(bytes, 3, bytes.size - 3, Charsets.UTF_8), 10.0)
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
            Reading("UTF-16LE", lenient(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16LE), 10.0)
        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
            Reading("UTF-16BE", lenient(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16BE), 10.0)
        else -> null
    }

    // ---------------------------------------------------------------- the shape

    /**
     * True when most of the non-ASCII bytes are the lead half of a two-byte
     * character rather than standing on their own.
     *
     * A Windows-1251 letter is one byte and is followed by the next word's first
     * letter, which is ASCII; a GBK character is two bytes of which the second is
     * almost never ASCII punctuation. That difference is what this counts.
     */
    private fun looksDoubleByte(bytes: ByteArray): Boolean {
        var high = 0
        var pairs = 0
        var index = 0
        while (index < bytes.size) {
            val byte = bytes[index].toInt() and 0xFF
            if (byte < 0x80) {
                index++
                continue
            }
            high++
            val trail = if (index + 1 < bytes.size) bytes[index + 1].toInt() and 0xFF else 0
            if (byte in 0x81..0xFE && trail in 0x40..0xFE && trail != 0x7F) {
                pairs++
                index += 2
                continue
            }
            index++
        }
        return high > 2 && pairs * 100 / high >= 60
    }

    // --------------------------------------------------------------- the scoring

    /**
     * How much a reading looks like language.
     *
     * The score is taken over the non-ASCII characters only — those are the ones
     * the encoding decided — while the mixed-script check looks at whole words
     * across the whole text, because that is where a wrong reading shows.
     */
    private fun plausibility(text: String): Double {
        if (text.isEmpty()) return Double.NEGATIVE_INFINITY
        var good = 0.0
        var bad = 0.0
        var total = 0
        for (ch in text) {
            val code = ch.code
            if (code <= 0x7F) continue
            total++
            when {
                Character.isLetter(ch) -> {
                    good += 1.0
                    if (isKana(ch)) good += 0.6
                    if (isOddCjk(ch)) bad += 1.0
                }
                ch == '\u00A0' -> good += 0.8
                ch in PUNCTUATION || code in 0x3000..0x303F || code in 0xFF01..0xFF0F -> good += 0.9
                // C1 controls never appear in a subtitle: a reading that produces
                // them has misinterpreted the bytes.
                code in 0x80..0x9F -> bad += 3.0
                ch == '\uFFFD' -> bad += 6.0
                else -> good += 0.1
            }
        }
        if (total == 0) return 0.0
        var mixed = 0
        var wordLatin = false
        var wordOther = false
        for (ch in text + ' ') {
            if (Character.isLetter(ch)) {
                if (isLatinLetter(ch)) wordLatin = true else wordOther = true
            } else {
                if (wordLatin && wordOther) mixed++
                wordLatin = false
                wordOther = false
            }
        }
        return ((good - bad - mixed * 2.0) / total).coerceIn(-10.0, 10.0)
    }

    private val PUNCTUATION = ".,!?;:'\"-–—…()[]{}<>/\\&*#%+=~_|@^`".toSet()

    private fun isLatinLetter(ch: Char): Boolean =
        (ch.code < 0x250 && Character.isLetter(ch)) || ch.code in 0x1E00..0x1EFF

    /** Full-width hiragana and katakana: real Japanese, and never produced by a wrong reading. */
    private fun isKana(ch: Char): Boolean = ch.code in 0x3041..0x30FF

    /**
     * Half-width kana, bopomofo, radicals and the compatibility forms: what a
     * misread Chinese file fills up with, and what real subtitles rarely use.
     */
    private fun isOddCjk(ch: Char): Boolean {
        val code = ch.code
        return code in 0xFF00..0xFFEF || code in 0x3100..0x312F ||
            code in 0x31F0..0x31FF || code in 0x2E80..0x2EFF
    }

    // ------------------------------------------------------------- the decoders

    private fun strict(bytes: ByteArray, charset: Charset): String? = runCatching {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()

    private fun lenient(bytes: ByteArray, charset: Charset): String = runCatching {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrDefault(String(bytes, charset))
}
