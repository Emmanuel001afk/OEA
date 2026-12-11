package com.oea.launcher.miniapps

/**
 * Enough JSON to read an API reply.
 *
 * `org.json` is Android's, which means the JVM tests in this project cannot run it
 * — `unitTests.returnDefaultValues = true` makes `JSONObject` methods return null
 * instead of parsing, so a test that "passed" would have proved nothing. The VIP
 * subtitle search is a network feature, so the one part of it that must be right
 * on paper is the part that reads the reply: that is this file.
 *
 * It parses what an API actually sends — objects, arrays, strings with escapes,
 * numbers, booleans, null — into `Map`/`List`/`String`/`Double`/`Boolean`/null.
 * Anything malformed throws [Malformed], and every caller in VIP treats that as
 * "the server said something I do not understand", which is a failure it reports
 * rather than a result it invents.
 */
object OeaJson {

    class Malformed(message: String) : Exception(message)

    /** Parses a whole document, or throws [Malformed]. */
    fun parse(raw: String): Any? {
        val reader = Reader(raw)
        reader.skipSpace()
        val value = reader.value()
        reader.skipSpace()
        if (!reader.done()) throw Malformed("trailing text at ${reader.position}")
        return value
    }

    /** An object, or null when the text is not one. */
    @Suppress("UNCHECKED_CAST")
    fun objectOf(raw: String?): Map<String, Any?>? =
        raw?.let { runCatching { parse(it) as? Map<String, Any?> }.getOrNull() }

    /** An array, or an empty list — an API's missing list is not a crash. */
    fun arrayOf(raw: String?): List<Any?> =
        raw?.let { runCatching { parse(it) as? List<Any?> }.getOrNull() } ?: emptyList()

    // ------------------------------------------------------------- convenience

    @Suppress("UNCHECKED_CAST")
    fun obj(value: Any?): Map<String, Any?> = value as? Map<String, Any?> ?: emptyMap()

    fun list(value: Any?): List<Any?> = value as? List<Any?> ?: emptyList()

    fun string(value: Any?): String? = when (value) {
        is String -> value
        is Double -> if (value == Math.floor(value) && !value.isInfinite()) value.toLong().toString() else value.toString()
        is Boolean, is Long, is Int -> value.toString()
        else -> null
    }

    fun int(value: Any?): Int? = when (value) {
        is Double -> value.toInt()
        is Int -> value
        is Long -> value.toInt()
        is String -> value.trim().toDoubleOrNull()?.toInt()
        else -> null
    }

    fun long(value: Any?): Long? = when (value) {
        is Double -> value.toLong()
        is Int -> value.toLong()
        is Long -> value
        is String -> value.trim().toDoubleOrNull()?.toLong()
        else -> null
    }

    fun double(value: Any?): Double? = when (value) {
        is Double -> value
        is Int -> value.toDouble()
        is Long -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        else -> null
    }

    fun bool(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is String -> when (value.trim().lowercase()) {
            "true", "1", "yes" -> true
            "false", "0", "no" -> false
            else -> null
        }
        is Double -> value != 0.0
        else -> null
    }

    // ---------------------------------------------------------------- the reader

    private class Reader(private val text: String) {
        var position = 0
            private set

        fun done(): Boolean = position >= text.length

        fun skipSpace() {
            while (position < text.length && text[position].let { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) {
                position++
            }
        }

        fun value(): Any? {
            if (done()) throw Malformed("nothing to read at $position")
            return when (val c = text[position]) {
                '{' -> objectValue()
                '[' -> arrayValue()
                '"' -> stringValue()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) numberValue() else throw Malformed("'$c' at $position")
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            if (!text.startsWith(word, position)) throw Malformed("expected $word at $position")
            position += word.length
            return result
        }

        private fun objectValue(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            position++ // {
            skipSpace()
            if (!done() && text[position] == '}') {
                position++
                return out
            }
            while (true) {
                skipSpace()
                if (done() || text[position] != '"') throw Malformed("key expected at $position")
                val key = stringValue()
                skipSpace()
                if (done() || text[position] != ':') throw Malformed("':' expected at $position")
                position++
                skipSpace()
                out[key] = value()
                skipSpace()
                if (done()) throw Malformed("unterminated object")
                when (text[position]) {
                    ',' -> position++
                    '}' -> {
                        position++
                        return out
                    }
                    else -> throw Malformed("',' or '}' expected at $position")
                }
            }
        }

        private fun arrayValue(): List<Any?> {
            val out = ArrayList<Any?>()
            position++ // [
            skipSpace()
            if (!done() && text[position] == ']') {
                position++
                return out
            }
            while (true) {
                skipSpace()
                out.add(value())
                skipSpace()
                if (done()) throw Malformed("unterminated array")
                when (text[position]) {
                    ',' -> position++
                    ']' -> {
                        position++
                        return out
                    }
                    else -> throw Malformed("',' or ']' expected at $position")
                }
            }
        }

        private fun stringValue(): String {
            val out = StringBuilder()
            position++ // opening quote
            while (true) {
                if (done()) throw Malformed("unterminated string")
                when (val c = text[position]) {
                    '"' -> {
                        position++
                        return out.toString()
                    }
                    '\\' -> {
                        position++
                        if (done()) throw Malformed("unterminated escape")
                        when (val esc = text[position]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                val hex = text.substring(position + 1, minOf(position + 5, text.length))
                                if (hex.length != 4) throw Malformed("short \\u escape")
                                out.append(hex.toInt(16).toChar())
                                position += 4
                            }
                            else -> throw Malformed("escape '\\$esc' at $position")
                        }
                        position++
                    }
                    else -> {
                        out.append(c)
                        position++
                    }
                }
            }
        }

        private fun numberValue(): Double {
            val start = position
            if (!done() && text[position] == '-') position++
            while (!done() && text[position].isDigit()) position++
            if (!done() && text[position] == '.') {
                position++
                while (!done() && text[position].isDigit()) position++
            }
            if (!done() && (text[position] == 'e' || text[position] == 'E')) {
                position++
                if (!done() && (text[position] == '+' || text[position] == '-')) position++
                while (!done() && text[position].isDigit()) position++
            }
            val number = text.substring(start, position)
            return number.toDoubleOrNull() ?: throw Malformed("bad number '$number' at $start")
        }
    }
}
