package com.oea.launcher.miniapps

import android.content.Context
import android.net.Uri

/**
 * OEA's own PDF reader.
 *
 * Why there is one
 * ----------------
 * The alternative is `Intent.ACTION_VIEW` on a `application/pdf` and hoping the
 * phone has a viewer. Most do not, and the ones that do want an account. A file
 * manager that cannot show you a PDF is a file manager with a hole in it, so OEA
 * reads its own.
 *
 * What it does, and what it does not
 * ----------------------------------
 * It reads the document model: cross-reference data, the object tree, the page
 * tree, and each page's content stream. It extracts the text, in reading order,
 * with line breaks where the content stream moves the text position. It reports
 * the page size so the screen can lay pages out at the right shape.
 *
 * This file reads; [OeaPdfDraw] paints. They are separate because reading is a
 * parser and painting is a graphics job, and mixing them makes both harder to
 * test -- the parser is checked by comparing extracted text, the renderer by
 * looking at pixels.
 *
 * What the pipeline covers: paths and Bezier curves, fills and strokes, device
 * grey/RGB/CMYK colour, the text operators, and glyph positioning from the base-14
 * metrics. What it does not: embedded font programs (glyphs come from a bitmap
 * face, so a document in a serif typeface is drawn in the same face as the rest
 * of the app), and image XObjects, which draw as a labelled placeholder with their
 * measured bounds rather than as nothing.
 *
 * The parts of the format that matter in practice are all here:
 *
 *  - indirect references `N 0 R`, without which every page lookup silently fails;
 *  - object streams (`/Type /ObjStm`), which is where PDF 1.5+ puts most objects,
 *    and without which a modern PDF looks like it has no pages at all;
 *  - compressed streams, through `java.util.zip.Inflater`;
 *  - the page tree, walked to any depth, so pages come out in document order;
 *  - `Tj`, `'`, `"` and `TJ` text operators, with the kerning offsets that decide
 *    whether a gap is a space or just tight tracking;
 *  - escape sequences in literal strings, including octal.
 *
 * Ported to Python first and tested against documents built for each of those
 * cases, because both mistakes above were found that way: the reference parser
 * returned "0 pages" on a valid file until references were parsed as one value.
 */
internal object OeaPdf {

    /** One page: its size, and the text on it. */
    internal data class Page(
        val number: Int,
        val widthPt: Float,
        val heightPt: Float,
        val text: String,
        /**
         * The page's content stream, decompressed, for the renderer.
         *
         * It is kept rather than re-read from the file because the file is a SAF
         * document and reading it again costs another full pass; a document of
         * forty pages would be forty reads to page through.
         */
        val content: ByteArray = ByteArray(0)
    ) {
        // A ByteArray in a data class needs these written out, or two pages with
        // identical streams compare as different and every equals() is a lie.
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Page) return false
            return number == other.number && widthPt == other.widthPt &&
                heightPt == other.heightPt && text == other.text && content.contentEquals(other.content)
        }

        override fun hashCode(): Int =
            (((number * 31 + widthPt.hashCode()) * 31 + heightPt.hashCode()) * 31 + text.hashCode()) * 31 +
                content.contentHashCode()
    }

    /** A parsed document, or the reason there is not one. */
    internal data class Document(
        val pages: List<Page> = emptyList(),
        val title: String = "",
        val error: String? = null
    ) {
        val isPdf: Boolean get() = error == null
        val pageCount: Int get() = pages.size
        /** The whole document as one string, for search and for copying out. */
        fun allText(): String = pages.joinToString("\n\n") { it.text }
    }

    /** A reference to an object that has not been looked up yet. */
    private class Ref(val num: Int)

    /** A name, `/Foo`, written without its slash. */
    private class Name(val text: String)

    /** A stream: a dictionary plus the bytes after the `stream` keyword. */
    private class Stream(val dict: Map<String, Any?>, val raw: ByteArray)

    private const val MAX_DEPTH = 64
    private const val MAX_PAGES = 2000

    // ------------------------------------------------------------------ reading

    /**
     * Reads a document from a SAF URI.
     *
     * Never throws: a file that is not a PDF, a truncated download, and a
     * password-protected document all arrive as [Document.error] with a sentence
     * worth showing.
     */
    fun read(context: Context, uri: Uri): Document {
        val bytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull() ?: return Document(error = "Android would not open the file")

        if (bytes.size < 8 || !String(bytes, 0, 5, Charsets.ISO_8859_1).startsWith("%PDF")) {
            return Document(error = "not a PDF: it does not start with %PDF")
        }
        if (bytes.size > MAX_BYTES) {
            return Document(
                error = "this PDF is ${bytes.size / (1024 * 1024)} MB; OEA reads documents up to " +
                    "${MAX_BYTES / (1024 * 1024)} MB into memory"
            )
        }
        return readBytes(bytes)
    }

    /** The same reader over bytes, which is what the tests exercise. */
    fun readBytes(bytes: ByteArray): Document {
        if (bytes.size < 8) return Document(error = "the file is too small to be a PDF")
        val objects = LinkedHashMap<Int, Any?>()
        try {
            findObjects(bytes, objects)
            expandObjectStreams(objects)
            val (pages, title) = pageTree(objects)
            if (pages.isEmpty()) {
                return Document(title = title, error = "this PDF has no pages OEA can find, or it is encrypted")
            }
            val out = pages.take(MAX_PAGES).mapIndexed { index, page ->
                val box = mediaBox(objects, page)
                Page(
                    number = index + 1,
                    widthPt = box.first,
                    heightPt = box.second,
                    text = pageText(objects, page),
                    content = pageContent(objects, page)
                )
            }
            return Document(pages = out, title = title)
        } catch (error: Throwable) {
            // A damaged PDF must not take the Console down with it.
            return Document(error = "this PDF is damaged: ${error.javaClass.simpleName}")
        }
    }

    // ------------------------------------------------------------------- objects

    /**
     * Finds every `N 0 obj` block and parses its value.
     *
     * A damaged object is skipped rather than aborting the document: real files
     * have junk in them, and the pages around it are usually still good.
     */
    private fun findObjects(bytes: ByteArray, out: MutableMap<Int, Any?>) {
        val pattern = Regex("""(\d+)\s+(\d+)\s+obj""")
        val text = String(bytes, Charsets.ISO_8859_1)
        for (match in pattern.findAll(text)) {
            val num = match.groupValues[1].toIntOrNull() ?: continue
            val value = runCatching {
                val lexer = Lexer(bytes, match.range.last + 1)
                val parsed = lexer.value()
                lexer.skip()
                if (parsed is Map<*, *> && startsWith(bytes, lexer.pos, "stream")) {
                    @Suppress("UNCHECKED_CAST")
                    val dict = parsed as Map<String, Any?>
                    var at = lexer.pos + 6
                    if (at < bytes.size && bytes[at] == '\r'.code.toByte()) at++
                    if (at < bytes.size && bytes[at] == '\n'.code.toByte()) at++
                    val declared = dict["Length"]
                    val raw = if (declared is Int && at + declared <= bytes.size) {
                        bytes.copyOfRange(at, at + declared)
                    } else {
                        val end = indexOf(bytes, at, "endstream")
                        bytes.copyOfRange(at, if (end >= 0) end else bytes.size)
                    }
                    Stream(dict, raw)
                } else {
                    parsed
                }
            }.getOrNull() ?: continue
            out[num] = value
        }
    }

    /**
     * Unpacks `/Type /ObjStm` containers.
     *
     * Since PDF 1.5 most objects live packed inside a compressed stream, and the
     * cross-reference table is itself a stream. A parser that only scans for
     * `obj` keywords therefore sees a modern PDF as having no pages -- which is
     * exactly what the reference implementation did before this existed.
     */
    private fun expandObjectStreams(objects: MutableMap<Int, Any?>) {
        val added = LinkedHashMap<Int, Any?>()
        for (value in objects.values.toList()) {
            if (value !is Stream) continue
            if (name(value.dict["Type"]) != "ObjStm") continue
            val body = decode(objects, value) ?: continue
            val count = (resolve(objects, value.dict["N"]) as? Int) ?: 0
            val first = (resolve(objects, value.dict["First"]) as? Int) ?: 0
            val header = Lexer(body, 0)
            repeat(count) {
                val number = (runCatching { header.value() }.getOrNull() as? Int) ?: return@repeat
                val offset = (runCatching { header.value() }.getOrNull() as? Int) ?: return@repeat
                if (objects.containsKey(number) || added.containsKey(number)) return@repeat
                added[number] = runCatching { Lexer(body, first + offset).value() }.getOrNull()
            }
        }
        objects.putAll(added)
    }

    /** Follows references until a real value appears. */
    private fun resolve(objects: Map<Int, Any?>, value: Any?, depth: Int = 0): Any? {
        var current = value
        var steps = 0
        while (current is Ref && steps < MAX_DEPTH) {
            current = objects[current.num]
            steps++
        }
        return current
    }

    private fun name(value: Any?): String = when (value) {
        is Name -> value.text
        is String -> value
        else -> ""
    }

    // ---------------------------------------------------------------- the pages

    /** Walks the page tree and returns the pages in document order, plus a title. */
    private fun pageTree(objects: Map<Int, Any?>): Pair<List<Map<String, Any?>>, String> {
        var catalog: Map<String, Any?>? = null
        var title = ""
        for (value in objects.values) {
            val dict = when (value) {
                is Stream -> value.dict
                is Map<*, *> -> @Suppress("UNCHECKED_CAST") (value as Map<String, Any?>)
                else -> null
            } ?: continue
            if (name(dict["Type"]) == "Catalog") catalog = dict
            if (name(dict["Type"]) == "Info" || dict["Title"] != null) {
                val info = resolve(objects, dict)
                if (info is Map<*, *>) {
                    val declared = info["Title"]
                    if (declared is ByteArray) title = decodeTextString(declared)
                }
            }
        }
        if (catalog == null) return emptyList<Map<String, Any?>>() to title

        val out = ArrayList<Map<String, Any?>>()
        fun walk(node: Any?, depth: Int) {
            if (depth > MAX_DEPTH || out.size >= MAX_PAGES) return
            val dict = resolve(objects, node) as? Map<*, *> ?: return
            @Suppress("UNCHECKED_CAST")
            val page = dict as Map<String, Any?>
            if (name(page["Type"]) == "Page") {
                out += page
                return
            }
            val kids = resolve(objects, page["Kids"]) as? List<*> ?: return
            for (kid in kids) walk(kid, depth + 1)
        }
        walk(catalog["Pages"], 0)
        return out to title
    }

    /** The page's size in points, from its own box or an ancestor's. */
    private fun mediaBox(objects: Map<Int, Any?>, page: Map<String, Any?>): Pair<Float, Float> {
        var node: Map<String, Any?>? = page
        var depth = 0
        while (node != null && depth < MAX_DEPTH) {
            val box = resolve(objects, node["MediaBox"]) as? List<*>
            if (box != null && box.size >= 4) {
                val numbers = box.mapNotNull { (resolve(objects, it) as? Number)?.toFloat() }
                if (numbers.size >= 4) {
                    // abs, not absoluteValue: Float has no such property, and the
                    // box may be given as [x0 y0 x1 y1] or in either direction.
                    val width = kotlin.math.abs(numbers[2] - numbers[0])
                    val height = kotlin.math.abs(numbers[3] - numbers[1])
                    if (width > 1f && height > 1f) return width to height
                }
            }
            // Bind the cast first, then scope it. Writing `as? Map<*, *>?.let { }`
            // parses as a safe cast to a nullable function type, which is not what
            // it looks like and does not compile.
            val parent = resolve(objects, node["Parent"])
            @Suppress("UNCHECKED_CAST")
            node = if (parent is Map<*, *>) parent as Map<String, Any?> else null
            depth++
        }
        return 595f to 842f   // A4, which is what a missing page box looks like
    }

    // ---------------------------------------------------------- the content

    /** All the text on a page, in the order it is drawn. */
    private fun pageText(objects: Map<Int, Any?>, page: Map<String, Any?>): String =
        extractText(pageContent(objects, page))

    /** The page's content stream, concatenated and decompressed. */
    private fun pageContent(objects: Map<Int, Any?>, page: Map<String, Any?>): ByteArray {
        val contents = resolve(objects, page["Contents"])
        val streams = when (contents) {
            is List<*> -> contents
            null -> emptyList<Any?>()
            else -> listOf(contents)
        }
        val builder = java.io.ByteArrayOutputStream()
        for (entry in streams) {
            val stream = resolve(objects, entry) as? Stream ?: continue
            val decoded = decode(objects, stream) ?: continue
            builder.write(decoded)
            builder.write('\n'.code)
        }
        return builder.toByteArray()
    }

    /**
     * Runs the text operators of a content stream.
     *
     * The line breaks are the ones the document asked for: `Td`, `TD` and `T*`
     * move the text position, and `ET` ends a block. A viewer that ignored those
     * would run every paragraph into one.
     */
    private fun extractText(content: ByteArray): String {
        val out = StringBuilder()
        val operands = ArrayList<Any?>()
        val lexer = Lexer(content, 0)
        while (true) {
            val value = runCatching { lexer.value() }.getOrNull() ?: break
            val operator = value as? String
            if (operator == null || operator !in TEXT_OPERATORS) {
                operands += value
                continue
            }
            when (operator) {
                "Tj" -> (operands.lastOrNull() as? ByteArray)?.let { out.append(decodeTextString(it)) }
                "'", "\"" -> {
                    out.append('\n')
                    (operands.lastOrNull() as? ByteArray)?.let { out.append(decodeTextString(it)) }
                }
                "TJ" -> {
                    val parts = operands.lastOrNull() as? List<*>
                    parts?.forEach { part ->
                        when (part) {
                            is ByteArray -> out.append(decodeTextString(part))
                            // A move of more than a quarter of a space is a word
                            // gap in every generator that matters; a small one is
                            // kerning and must not become a space.
                            is Number -> if (part.toDouble() < -250) out.append(' ')
                        }
                    }
                }
                "Td", "TD", "T*" -> out.append('\n')
                "ET" -> out.append('\n')
            }
            operands.clear()
        }
        return out.toString()
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    // ------------------------------------------------------------- the bytes

    /**
     * A PDF string is bytes, and its encoding is decided by the font, which is a
     * whole other subsystem. The useful approximation is: PDFDocEncoding and
     * WinAnsi are both Latin-1 for the printable range, so Latin-1 shows the
     * words correctly and mis-shows only typographic quotes and dashes, which is
     * a far better failure than mojibake.
     */
    private fun decodeTextString(bytes: ByteArray): String {
        // UTF-16BE with a byte order mark is unambiguous.
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return String(bytes, Charsets.ISO_8859_1)
    }

    /** Applies the stream's filters, or null when one is not implemented. */
    private fun decode(objects: Map<Int, Any?>, stream: Stream): ByteArray? {
        val declared = resolve(objects, stream.dict["Filter"])
        val filters = when (declared) {
            is List<*> -> declared
            null -> return stream.raw
            else -> listOf(declared)
        }
        var data = stream.raw
        for (entry in filters) {
            when (name(resolve(objects, entry))) {
                "FlateDecode", "Fl" -> data = inflate(data) ?: return null
                // Uncompressed is the only other filter a content stream uses in
                // practice; the image filters are for images, which are not shown.
                else -> return null
            }
        }
        return data
    }

    private fun inflate(data: ByteArray): ByteArray? = runCatching {
        val inflater = java.util.zip.Inflater()
        try {
            inflater.setInput(data)
            val out = java.io.ByteArrayOutputStream(data.size * 4)
            val buffer = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }.getOrNull()

    private fun indexOf(haystack: ByteArray, from: Int, needle: String): Int {
        val bytes = needle.toByteArray(Charsets.ISO_8859_1)
        var i = from
        while (i + bytes.size <= haystack.size) {
            var hit = true
            for (j in bytes.indices) {
                if (haystack[i + j] != bytes[j]) { hit = false; break }
            }
            if (hit) return i
            i++
        }
        return -1
    }

    private fun startsWith(bytes: ByteArray, at: Int, text: String): Boolean {
        if (at + text.length > bytes.size) return false
        for (j in text.indices) {
            if (bytes[at + j] != text[j].code.toByte()) return false
        }
        return true
    }

    private const val MAX_BYTES = 48 * 1024 * 1024

    private val TEXT_OPERATORS = setOf("Tj", "'", "\"", "TJ", "Td", "TD", "T*", "ET")

    // ---------------------------------------------------------------- the lexer

    /**
     * A reader for PDF's small object language.
     *
     * The one rule that matters most is the reference: `2 0 R` is a single value,
     * not an integer, an integer and a keyword. A parser that misses it builds an
     * object tree full of `[2, 0, "R"]` and every page lookup fails silently.
     */
    /** A lexer over content-stream bytes, for the renderer. */
    fun lexer(content: ByteArray) = Lexer(content, 0)

    internal class Lexer(private val data: ByteArray, var pos: Int) {

        private fun atEnd() = pos >= data.size
        private fun current(): Int = data[pos].toInt() and 0xFF

        private fun isWhitespace(c: Int) = c == 0 || c == 9 || c == 10 || c == 12 || c == 13 || c == 32
        private fun isDelimiter(c: Int) =
            c == '('.code || c == ')'.code || c == '<'.code || c == '>'.code ||
                c == '['.code || c == ']'.code || c == '{'.code || c == '}'.code ||
                c == '/'.code || c == '%'.code

        /** Skips whitespace and `%` comments. */
        fun skip() {
            while (!atEnd()) {
                val c = current()
                if (isWhitespace(c)) {
                    pos++
                } else if (c == '%'.code) {
                    while (!atEnd() && current() != 10 && current() != 13) pos++
                } else {
                    return
                }
            }
        }

        fun value(): Any? {
            skip()
            if (atEnd()) throw IllegalStateException("end of data")
            return when (val c = current()) {
                '/'.code -> readName()
                '('.code -> readLiteralString()
                '['.code -> readArray()
                '<'.code -> if (pos + 1 < data.size && data[pos + 1] == '<'.code.toByte()) readDictionary() else readHexString()
                ']'.code, '>'.code, '}'.code -> { pos++; null }
                else -> readToken()
            }
        }

        private fun readName(): Name {
            pos++
            val out = StringBuilder()
            while (!atEnd() && !isWhitespace(current()) && !isDelimiter(current())) {
                val c = current()
                if (c == '#'.code && pos + 2 < data.size) {
                    val hex = String(data, pos + 1, 2, Charsets.ISO_8859_1)
                    val decoded = hex.toIntOrNull(16)
                    if (decoded != null) {
                        out.append(decoded.toChar())
                        pos += 3
                        continue
                    }
                }
                out.append(c.toChar())
                pos++
            }
            return Name(out.toString())
        }

        private fun readLiteralString(): ByteArray {
            pos++
            val out = java.io.ByteArrayOutputStream()
            var depth = 1
            while (!atEnd() && depth > 0) {
                val c = current()
                when {
                    c == '\\'.code -> {
                        pos++
                        if (atEnd()) break
                        when (val escaped = current()) {
                            'n'.code -> { out.write(10); pos++ }
                            'r'.code -> { out.write(13); pos++ }
                            't'.code -> { out.write(9); pos++ }
                            'b'.code -> { out.write(8); pos++ }
                            'f'.code -> { out.write(12); pos++ }
                            '('.code, ')'.code, '\\'.code -> { out.write(escaped); pos++ }
                            '\r'.code -> { pos++; if (!atEnd() && current() == '\n'.code) pos++ }
                            '\n'.code -> pos++
                            in '0'.code..'7'.code -> {
                                var octal = 0
                                var digits = 0
                                while (digits < 3 && !atEnd() && current() in '0'.code..'7'.code) {
                                    octal = octal * 8 + (current() - '0'.code)
                                    pos++
                                    digits++
                                }
                                out.write(octal and 0xFF)
                            }
                            else -> { out.write(escaped); pos++ }
                        }
                    }
                    c == '('.code -> { depth++; out.write(c); pos++ }
                    c == ')'.code -> {
                        depth--
                        if (depth > 0) out.write(c)
                        pos++
                    }
                    else -> { out.write(c); pos++ }
                }
            }
            return out.toByteArray()
        }

        private fun readHexString(): ByteArray {
            pos++
            val digits = StringBuilder()
            while (!atEnd() && current() != '>'.code) {
                val c = current().toChar()
                if (c.isLetterOrDigit()) digits.append(c)
                pos++
            }
            pos++
            if (digits.length % 2 == 1) digits.append('0')
            val out = ByteArray(digits.length / 2)
            for (i in out.indices) {
                out[i] = digits.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0
            }
            return out
        }

        private fun readArray(): List<Any?> {
            pos++
            val out = ArrayList<Any?>()
            while (true) {
                skip()
                if (atEnd()) break
                if (current() == ']'.code) { pos++; break }
                out += value()
            }
            return out
        }

        private fun readDictionary(): Map<String, Any?> {
            pos += 2
            val out = LinkedHashMap<String, Any?>()
            while (true) {
                skip()
                if (atEnd()) break
                if (pos + 1 < data.size && data[pos] == '>'.code.toByte() && data[pos + 1] == '>'.code.toByte()) {
                    pos += 2
                    break
                }
                val key = value()
                val entry = value()
                if (key is Name) out[key.text] = entry
            }
            return out
        }

        private fun readToken(): Any? {
            val start = pos
            while (!atEnd() && !isWhitespace(current()) && !isDelimiter(current())) pos++
            if (pos == start) { pos++; return null }
            val text = String(data, start, pos - start, Charsets.ISO_8859_1)
            val asInt = text.toIntOrNull()
            if (asInt != null) {
                // "2 0 R" is one reference. This lookahead is the difference
                // between a working page tree and a silent zero pages.
                val saved = pos
                skip()
                val second = StringBuilder()
                while (!atEnd() && current() in '0'.code..'9'.code) {
                    second.append(current().toChar())
                    pos++
                }
                skip()
                if (second.isNotEmpty() && !atEnd() && current() == 'R'.code &&
                    (pos + 1 >= data.size || isWhitespace(data[pos + 1].toInt() and 0xFF) ||
                        isDelimiter(data[pos + 1].toInt() and 0xFF))
                ) {
                    pos++
                    return Ref(asInt)
                }
                pos = saved
                return asInt
            }
            text.toDoubleOrNull()?.let { return it }
            if (text == "true") return true
            if (text == "false") return false
            if (text == "null") return null
            return text
        }
    }
}
