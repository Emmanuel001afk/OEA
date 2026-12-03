package com.oea.launcher.miniapps

import android.content.Context
import android.net.Uri
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * A zip reader that works on a Storage Access Framework document.
 *
 * Why this exists
 * ---------------
 * Android ships `java.util.zip.ZipFile`, which needs a `File`. It also ships
 * `ZipInputStream`, which needs a stream that starts at the beginning and can
 * only walk forward. A file the user opened through SAF is neither: it is a URI,
 * and the only thing we can reliably do with it is open a stream at byte zero
 * and skip forward.
 *
 * So this reads the archive the way every zip tool does, from the directory at
 * the end:
 *
 *  1. the last 64 KB is fetched by skipping to `size - 64KB`;
 *  2. the end-of-central-directory record is located in it;
 *  3. the central directory is parsed out of the same window;
 *  4. a member's bytes are fetched by skipping straight to its local header.
 *
 * That means opening a 4 GB archive to list it costs 64 KB of reading, not 4 GB,
 * and extracting one small file costs that file plus a header. The alternative
 * (read the whole thing into memory) is what a demo does, not a file manager.
 *
 * The first window is 64 KB, because that holds about a thousand file names and
 * a zip comment may not exceed 64 KB either. An archive with more entries than
 * that is not refused: the window grows (64 KB, 512 KB, 4 MB, 16 MB) until the
 * directory fits. The ceiling exists so that a file made of nothing but names is
 * eventually declined instead of fought with; 16 MB holds over two hundred
 * thousand entries, which is more than a phone needs to browse.
 *
 * Members are unpacked by streaming: [extractTo] reads the compressed bytes in
 * 64 KB steps and writes the output as it inflates, so peak memory is two
 * buffers whatever the member's size. The running CRC is compared to the
 * directory's at the end, a partial file is deleted on any failure, and a member
 * that inflates to more than the directory promised is stopped at that point,
 * which is what a zip bomb looks like from inside.
 *
 * Ported to Python and tested against archives written by python's `zipfile`
 * (stored, deflated, zip64, encrypted, symlinked, and one carrying a zip comment
 * that contains the end record's own signature) before this file was written.
 */
internal object OeaZip {

    /** The first window, which covers all but the most crowded archives. */
    private const val WINDOW = 64 * 1024

    /**
     * How far the window may grow, in total.
     *
     * 64 KB holds about a thousand file names, and a zip comment may not exceed
     * 64 KB either, so most archives are read from the first window. An archive
     * with more entries than that is read by growing the window until the
     * directory fits, up to this ceiling. The ceiling exists because the whole
     * directory is held in memory to build the member list, and there has to be
     * some point where a 3 GB file of nothing but file names is refused rather
     * than fought with. At 16 MB it holds over two hundred thousand entries.
     */
    private const val MAX_WINDOW = 16 * 1024 * 1024

    private const val SIG_LOCAL = 0x04034B50L
    private const val SIG_CENTRAL = 0x02014B50L
    private const val SIG_EOCD = 0x06054B50L
    private const val SIG_EOCD64 = 0x06064B50L
    private const val SIG_EOCD64_LOCATOR = 0x07064B50L

    /** One entry as the archive's own directory describes it. */
    internal data class Member(
        val name: String,
        val isDirectory: Boolean,
        val size: Long,
        val compressedSize: Long,
        val method: Int,
        val crc: Long,
        val encrypted: Boolean,
        val isSymlink: Boolean,
        /** Absolute offset of the member's local header, usable for a skip. */
        val localHeader: Long
    ) {
        /** True when OEA can actually produce this member's bytes. */
        val readable: Boolean get() = !isDirectory && !encrypted && !isSymlink && (method == 0 || method == 8)

        val reasonUnreadable: String?
            get() = when {
                isDirectory -> "a folder, not a file"
                encrypted -> "password protected"
                isSymlink -> "a symbolic link, which OEA will not follow"
                method == 0 || method == 8 -> null
                else -> "compressed with method $method, which OEA does not implement"
            }
    }

    /** A parsed archive: what is in it, or what went wrong reading it. */
    internal data class Directory(
        val members: List<Member> = emptyList(),
        val comment: String = "",
        val error: String? = null
    ) {
        val isZip: Boolean get() = error == null
        /** Members grouped by their folder, for the browser's folder tree. */
        fun folders(): List<String> =
            members.mapNotNull { m -> m.name.substringBeforeLast('/', "").ifBlank { null } }
                .distinct().sorted()
    }

    // ------------------------------------------------------------- the window

    /**
     * Reads the last [WINDOW] bytes, or the whole file if it is smaller.
     *
     * `skip` is not trusted to skip the whole distance in one call -- a stream
     * over a provider is allowed to return less -- so it loops, which is the
     * bug that makes "zip appears empty" reports.
     */
    private fun tail(context: Context, uri: Uri, size: Long, wanted: Long): ByteArray? {
        val window = if (size < wanted) size else wanted
        if (window <= 0) return null
        val input: InputStream = context.contentResolver.openInputStream(uri) ?: return null
        input.use { stream ->
            var toSkip = size - window
            while (toSkip > 0) {
                val skipped = stream.skip(toSkip)
                if (skipped <= 0) {
                    // skip() may legitimately return 0 for a provider stream that
                    // would rather be read; one byte at a time is slow but correct.
                    if (stream.read() < 0) return null
                    toSkip -= 1
                } else {
                    toSkip -= skipped
                }
            }
            val out = java.io.ByteArrayOutputStream(window.toInt())
            val buffer = ByteArray(8 * 1024)
            var total = 0L
            while (total < window) {
                val want = minOf(buffer.size.toLong(), window - total).toInt()
                val read = stream.read(buffer, 0, want)
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
            return out.toByteArray()
        }
    }

    private fun u16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun u64(b: ByteArray, o: Int): Long =
        u32(b, o) or (u32(b, o + 4) shl 32)

    // ------------------------------------------------------------ the reading

    /**
     * Parses the archive's directory. Never throws: a file that is not a zip, a
     * truncated download, and a password-protected archive all arrive as
     * [Directory.error] with a sentence worth showing.
     */
    fun read(context: Context, uri: Uri, size: Long): Directory {
        if (size <= 0) return Directory(error = "the file is empty")

        // One attempt per window size. A crowded archive that does not fit in the
        // first window is read again with a bigger one rather than refused: the
        // old behaviour said "too many files to list this way", which is not a
        // property of the user's file.
        var window = minOf(WINDOW.toLong(), size)
        while (true) {
            val tail = runCatching { tail(context, uri, size, window) }.getOrNull()
                ?: return Directory(error = "Android would not open the file")
            val attempt = parse(tail, size)
            if (attempt.directory.error == null || !attempt.needsBiggerWindow) return attempt.directory
            if (window >= minOf(MAX_WINDOW.toLong(), size)) return attempt.directory
            window = minOf(window * 8, MAX_WINDOW.toLong(), size)
        }
    }

    /** A parse attempt: the directory, or a reason and whether a bigger window helps. */
    private class Attempt(val directory: Directory, val needsBiggerWindow: Boolean = false)

    private fun parse(tail: ByteArray, size: Long): Attempt {
        val base = size - tail.size

        val eocd = findEocd(tail)
            ?: return Attempt(Directory(error = "not a zip: it has no directory at the end"))

        var total = u16(tail, eocd + 10).toLong()
        var cdSize = u32(tail, eocd + 12)
        var cdOffset = u32(tail, eocd + 16)
        val commentLength = u16(tail, eocd + 20)
        val comment = if (commentLength > 0 && eocd + 22 + commentLength <= tail.size) {
            String(tail, eocd + 22, commentLength, Charsets.UTF_8)
        } else {
            ""
        }

        // zip64 puts 0xFFFF/0xFFFFFFFF in those slots and the true figures in a
        // second record just before the first. A file over 4 GB is the usual reason.
        if (total == 0xFFFFL || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
            val locator = eocd - 20
            if (locator >= 0 && u32(tail, locator) == SIG_EOCD64_LOCATOR) {
                val record = u64(tail, locator + 8) - base
                if (record >= 0 && record + 56 <= tail.size && u32(tail, record.toInt()) == SIG_EOCD64) {
                    total = u64(tail, record.toInt() + 32)
                    cdSize = u64(tail, record.toInt() + 40)
                    cdOffset = u64(tail, record.toInt() + 48)
                } else {
                    // A bigger tail is exactly what would fix this.
                    return Attempt(
                        Directory(error = "this archive keeps its index further back than OEA could read"),
                        needsBiggerWindow = true
                    )
                }
            } else {
                return Attempt(Directory(error = "a zip64 archive missing its locator record"))
            }
        }

        val start = cdOffset - base
        if (start < 0 || start + cdSize > tail.size) {
            // The directory exists but lies before this window. Growing it is the
            // fix, so say so and let read() try again rather than giving up.
            return Attempt(
                Directory(
                    comment = comment,
                    error = "this archive has more file names than OEA could read in one pass"
                ),
                needsBiggerWindow = true
            )
        }

        val members = ArrayList<Member>(total.coerceAtMost(4096L).toInt())
        var at = start.toInt()
        val end = (start + cdSize).toInt()
        while (at + 46 <= end && u32(tail, at) == SIG_CENTRAL) {
            val flags = u16(tail, at + 8)
            val method = u16(tail, at + 10)
            val crc = u32(tail, at + 16)
            var compressed = u32(tail, at + 20)
            var uncompressed = u32(tail, at + 24)
            val nameLength = u16(tail, at + 28)
            val extraLength = u16(tail, at + 30)
            val commentSize = u16(tail, at + 32)
            val external = u32(tail, at + 38)
            var local = u32(tail, at + 42)

            if (at + 46 + nameLength > end) break
            // Bit 11 says the name is UTF-8. Without it the name is CP437, and
            // reading it as UTF-8 would mojibake every accent. Most archives set
            // it; those that do not are mostly ASCII anyway.
            val name = String(
                tail, at + 46, nameLength,
                if (flags and 0x800 != 0) Charsets.UTF_8 else Charsets.ISO_8859_1
            )

            // A member of 4 GB or more cannot state its size in the central
            // directory: the field is 32 bits, so it holds 0xFFFFFFFF and the true
            // figures are in a zip64 extra field (header id 0x0001) appended to the
            // directory entry. Not reading that is why a large member used to be
            // refused as "larger than 512 MB": its size came out as 4294967295,
            // which is both wrong and enormous.
            if (uncompressed == 0xFFFFFFFFL || compressed == 0xFFFFFFFFL || local == 0xFFFFFFFFL) {
                val extraStart = at + 46 + nameLength
                var cursor = extraStart
                val extraEnd = extraStart + extraLength
                while (cursor + 4 <= extraEnd && cursor + 4 <= end) {
                    val headerId = u16(tail, cursor)
                    val size = u16(tail, cursor + 2)
                    val dataAt = cursor + 4
                    if (headerId == 0x0001) {
                        // The fields appear in a fixed order, and only the ones
                        // whose 32-bit slot overflowed are present. Each present
                        // field is 8 bytes, so the cursor only advances for the
                        // ones actually needed.
                        var field = dataAt
                        if (uncompressed == 0xFFFFFFFFL && field + 8 <= dataAt + size) {
                            uncompressed = u64(tail, field); field += 8
                        }
                        if (compressed == 0xFFFFFFFFL && field + 8 <= dataAt + size) {
                            compressed = u64(tail, field); field += 8
                        }
                        if (local == 0xFFFFFFFFL && field + 8 <= dataAt + size) {
                            local = u64(tail, field); field += 8
                        }
                        break
                    }
                    cursor = dataAt + size
                }
            }

            members += Member(
                name = name,
                isDirectory = name.endsWith("/"),
                size = uncompressed,
                compressedSize = compressed,
                method = method,
                crc = crc,
                encrypted = flags and 1 != 0,
                // The upper half of the external attributes carries the Unix mode
                // for archives written on Linux or macOS, and 0xA000 is a symlink.
                isSymlink = ((external shr 16) and 0xF000L) == 0xA000L,
                localHeader = local
            )
            at += 46 + nameLength + extraLength + commentSize
        }

        if (members.isEmpty()) {
            return Attempt(Directory(comment = comment, error = "the archive has no readable entries"))
        }
        return Attempt(Directory(members = members, comment = comment))
    }

    /**
     * The end record's own comment length must run exactly to the end of the file.
     *
     * Searching backwards for the signature alone is not enough: a zip comment may
     * contain the bytes of the signature, and the fake one sits nearer the end
     * than the real record, so it is found first. The comment length is the only
     * thing that separates them, and getting this wrong makes an archive look
     * empty. Tested against exactly that archive.
     */
    private fun findEocd(tail: ByteArray): Int? {
        var i = tail.size - 22
        while (i >= 0) {
            if (u32(tail, i) == SIG_EOCD) {
                val commentLength = u16(tail, i + 20)
                if (i + 22 + commentLength == tail.size) return i
            }
            i--
        }
        return null
    }

    // ---------------------------------------------------------- the extracting

    /**
     * A member name that cannot escape the folder it is extracted into.
     *
     * Member names are attacker-controlled strings and `../../etc/passwd` is legal
     * in the format. Every extractor that forgot this has been exploited, so a
     * name that climbs, that is absolute, or that carries a drive letter returns
     * null and is refused out loud rather than quietly written somewhere worse.
     */
    fun safeRelativePath(name: String): String? {
        val normalised = name.replace('\\', '/')
        if (normalised.startsWith("/")) return null
        if (normalised.length > 1 && normalised[1] == ':') return null
        val parts = normalised.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) return null
        if (parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    /**
     * The member's bytes, or a sentence explaining why not.
     *
     * The size and the CRC are both checked against the directory. A download cut
     * short produces a file that inflates to the wrong length or the wrong
     * checksum, and handing that to the picture viewer produces a broken image
     * instead of an explanation.
     */
    fun extract(context: Context, uri: Uri, member: Member): Result<ByteArray> {
        member.reasonUnreadable?.let { return Result.failure(IllegalStateException(it)) }
        // This is the in-memory path, and it is only used for files that are
        // small *by nature* -- an APK's manifest is a few kilobytes. Anything a
        // user chose to unpack goes through extractTo, which streams and has no
        // size ceiling at all. Keeping this ceiling here is what makes the
        // general claim true: no file the user opens is capped, and the one
        // place bytes are held in memory is guarded rather than left to OOM.
        if (member.size > IN_MEMORY_LIMIT) {
            return Result.failure(
                IllegalStateException(
                    "it is larger than ${IN_MEMORY_LIMIT_LABEL}, so it cannot be read into memory; " +
                        "unpack it instead, which streams to a file"
                )
            )
        }

        val input = context.contentResolver.openInputStream(uri)
            ?: return Result.failure(IllegalStateException("Android would not open the file"))
        input.use { stream ->
            var toSkip = member.localHeader
            while (toSkip > 0) {
                val skipped = stream.skip(toSkip)
                if (skipped <= 0) {
                    if (stream.read() < 0) {
                        return Result.failure(IllegalStateException("the archive ends before this member"))
                    }
                    toSkip -= 1
                } else {
                    toSkip -= skipped
                }
            }

            val header = ByteArray(30)
            if (!readFully(stream, header, 30)) {
                return Result.failure(IllegalStateException("the archive ends before this member"))
            }
            if (u32(header, 0) != SIG_LOCAL) {
                return Result.failure(IllegalStateException("this member's header is missing or damaged"))
            }
            val nameLength = u16(header, 26)
            val extraLength = u16(header, 28)
            // The local extra field is a different length from the central one, so
            // the member's data starts after *this* header's own fields.
            var dataSkip = (nameLength + extraLength).toLong()
            while (dataSkip > 0) {
                val skipped = stream.skip(dataSkip)
                if (skipped <= 0) {
                    if (stream.read() < 0) {
                        return Result.failure(IllegalStateException("the archive ends before this member"))
                    }
                    dataSkip -= 1
                } else {
                    dataSkip -= skipped
                }
            }

            val raw = ByteArray(member.compressedSize.toInt())
            if (!readFully(stream, raw, raw.size)) {
                return Result.failure(IllegalStateException("the member is truncated: the file was cut short"))
            }

            val data = runCatching {
                if (member.method == 0) raw else inflate(raw, member.size.toInt())
            }.getOrElse { return Result.failure(IllegalStateException("the member is damaged and will not unpack")) }

            if (data.size.toLong() != member.size) {
                return Result.failure(IllegalStateException("the member is damaged: it unpacks to the wrong size"))
            }
            val crc = CRC32().apply { update(data) }
            if (crc.value != member.crc) {
                return Result.failure(IllegalStateException("the member is damaged: its checksum does not match"))
            }
            return Result.success(data)
        }
    }

    /**
     * Writes one member straight to a file, without holding it in memory.
     *
     * This is what removes the size ceiling. A 400 MB video inside a zip is
     * unpacked in 64 KB steps: the compressed bytes are read from the provider,
     * pushed through the inflater, and written to the destination as they come
     * out. Peak memory is two buffers, whatever the member's size.
     *
     * The checks are the same as [extract]'s and run *while* writing rather than
     * after: the running checksum is compared to the directory's when the member
     * ends, and a mismatch deletes the partial file instead of leaving a corrupt
     * one behind. A stream that produces more bytes than the directory promised
     * is stopped at that point, which is what stops a zip bomb from filling the
     * phone's storage.
     */
    fun extractTo(
        context: Context,
        uri: Uri,
        member: Member,
        destination: java.io.File,
        onProgress: ((Long, Long) -> Unit)? = null
    ): Result<Long> {
        member.reasonUnreadable?.let { return Result.failure(IllegalStateException(it)) }

        val input = context.contentResolver.openInputStream(uri)
            ?: return Result.failure(IllegalStateException("Android would not open the file"))
        input.use { stream ->
            val notFound = seekToData(stream, member)
            if (notFound != null) return Result.failure(IllegalStateException(notFound))

            destination.parentFile?.mkdirs()
            val crc = CRC32()
            var written = 0L
            val inflater = if (member.method == 8) Inflater(true) else null
            val sink = java.io.BufferedOutputStream(destination.outputStream(), 64 * 1024)
            val carry = ByteArray(64 * 1024)
            val produced = ByteArray(64 * 1024)
            var compressedRead = 0L
            try {
                sink.use { out ->
                    while (compressedRead < member.compressedSize) {
                        val want = minOf(carry.size.toLong(), member.compressedSize - compressedRead).toInt()
                        val read = stream.read(carry, 0, want)
                        if (read <= 0) {
                            return Result.failure(IllegalStateException(
                                "the member is truncated: the file was cut short at $compressedRead bytes"
                            ))
                        }
                        compressedRead += read
                        if (inflater == null) {
                            out.write(carry, 0, read)
                            crc.update(carry, 0, read)
                            written += read
                        } else {
                            inflater.setInput(carry, 0, read)
                            while (!inflater.needsInput()) {
                                val n = inflater.inflate(produced)
                                if (n <= 0) break
                                out.write(produced, 0, n)
                                crc.update(produced, 0, n)
                                written += n
                                if (written > member.size) {
                                    // More bytes than the directory promised. Stop:
                                    // this is what a zip bomb looks like from here.
                                    throw IllegalStateException(
                                        "the member unpacks to more than its stated ${member.size} bytes"
                                    )
                                }
                            }
                        }
                        onProgress?.invoke(written, member.size)
                    }
                    // Whatever the inflater is still holding.
                    if (inflater != null) {
                        while (true) {
                            val n = inflater.inflate(produced)
                            if (n <= 0) break
                            out.write(produced, 0, n)
                            crc.update(produced, 0, n)
                            written += n
                            if (written > member.size) {
                                throw IllegalStateException(
                                    "the member unpacks to more than its stated ${member.size} bytes"
                                )
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                destination.delete()
                val reason = error.message ?: "the member could not be written"
                return Result.failure(IllegalStateException(reason))
            } finally {
                inflater?.end()
            }

            if (written != member.size) {
                destination.delete()
                return Result.failure(IllegalStateException(
                    "the member is damaged: it unpacks to $written bytes, not the ${member.size} the archive states"
                ))
            }
            if (crc.value != member.crc) {
                destination.delete()
                return Result.failure(IllegalStateException("the member is damaged: its checksum does not match"))
            }
            return Result.success(written)
        }
    }

    /**
     * Skips to the member's data, returning a reason when it cannot.
     *
     * The local header repeats the name and extra field with *different* lengths
     * from the central directory's copy, so the data offset has to be taken from
     * this header rather than recomputed from the directory.
     */
    private fun seekToData(stream: InputStream, member: Member): String? {
        var skip = member.localHeader
        while (skip > 0) {
            val moved = stream.skip(skip)
            if (moved <= 0) {
                if (stream.read() < 0) return "the archive ends before this member"
                skip -= 1
            } else {
                skip -= moved
            }
        }
        val header = ByteArray(30)
        if (!readFully(stream, header, 30)) return "the archive ends before this member"
        if (u32(header, 0) != SIG_LOCAL) return "this member's header is missing or damaged"
        var inner = (u16(header, 26) + u16(header, 28)).toLong()
        while (inner > 0) {
            val moved = stream.skip(inner)
            if (moved <= 0) {
                if (stream.read() < 0) return "the archive ends before this member"
                inner -= 1
            } else {
                inner -= moved
            }
        }
        return null
    }

    /**
     * Raw deflate, which is what a zip member holds. `Inflater(true)` is the flag
     * that says so: without it, the bytes are read as zlib with a two byte
     * wrapper that a zip does not write, and every member fails.
     */
    private fun inflate(raw: ByteArray, expected: Int): ByteArray {
        if (expected <= 0) return ByteArray(0)
        val inflater = Inflater(true)
        try {
            inflater.setInput(raw)
            val out = ByteArray(expected)
            var written = 0
            while (written < out.size && !inflater.finished()) {
                val n = inflater.inflate(out, written, out.size - written)
                // Zero bytes moved means no more can come: either the input ran
                // out, a preset dictionary is needed (a zip never has one), or
                // the stream is corrupt in a way that produces nothing. Looping
                // again would spin forever, which is how this kind of code hangs.
                if (n == 0) break
                written += n
            }
            return if (written == out.size) out else out.copyOf(written)
        } finally {
            inflater.end()
        }
    }

    private fun readFully(stream: InputStream, buffer: ByteArray, length: Int): Boolean {
        var read = 0
        while (read < length) {
            val n = stream.read(buffer, read, length - read)
            if (n <= 0) return false
            read += n
        }
        return true
    }

    /**
     * The largest member [extract] will hold in memory.
     *
     * There is no ceiling on what OEA will *unpack*: [extractTo] streams to a file
     * in 64 KB steps, so a 4 GB member costs two buffers and a long wait. This
     * limit exists only on the in-memory convenience path, which reads a whole
     * member into a byte array, and which is used for exactly one thing -- an
     * APK's manifest, which is measured in kilobytes.
     */
    internal const val IN_MEMORY_LIMIT = 16L * 1024 * 1024
    internal const val IN_MEMORY_LIMIT_LABEL = "16 MB"

    /** The largest member [extract] will read into memory, as a sentence. */
    val limitLabel: String get() = IN_MEMORY_LIMIT_LABEL
}
