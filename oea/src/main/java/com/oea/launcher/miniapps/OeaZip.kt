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
 * The 64 KB window is a real limit and is reported as one: an archive whose
 * central directory does not fit in the tail is refused with a plain sentence
 * rather than half-read. 64 KB holds roughly a thousand file names, and a zip
 * comment may not exceed 64 KB either, so the floor for the end record is exact.
 *
 * Ported to Python and tested against archives written by python's `zipfile`
 * (stored, deflated, zip64, encrypted, symlinked, and one carrying a zip comment
 * that contains the end record's own signature) before this file was written.
 */
internal object OeaZip {

    private const val WINDOW = 64 * 1024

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
    private fun tail(context: Context, uri: Uri, size: Long): ByteArray? {
        val window = if (size < WINDOW) size else WINDOW.toLong()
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
        val tail = runCatching { tail(context, uri, size) }.getOrNull()
            ?: return Directory(error = "Android would not open the file")
        val base = size - tail.size

        val eocd = findEocd(tail) ?: return Directory(error = "not a zip: it has no directory at the end")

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
                    return Directory(error = "a zip64 archive whose directory is outside the reach of a 64 KB tail")
                }
            } else {
                return Directory(error = "a zip64 archive missing its locator record")
            }
        }

        val start = cdOffset - base
        if (start < 0 || start + cdSize > tail.size) {
            return Directory(
                comment = comment,
                error = "this archive's directory is larger than the 64 KB OEA reads at the end; " +
                    "it has too many files to list this way"
            )
        }

        val members = ArrayList<Member>(total.coerceAtMost(4096L).toInt())
        var at = start.toInt()
        val end = (start + cdSize).toInt()
        while (at + 46 <= end && u32(tail, at) == SIG_CENTRAL) {
            val flags = u16(tail, at + 8)
            val method = u16(tail, at + 10)
            val crc = u32(tail, at + 16)
            val compressed = u32(tail, at + 20)
            val uncompressed = u32(tail, at + 24)
            val nameLength = u16(tail, at + 28)
            val extraLength = u16(tail, at + 30)
            val commentSize = u16(tail, at + 32)
            val external = u32(tail, at + 38)
            val local = u32(tail, at + 42)

            if (at + 46 + nameLength > end) break
            // Bit 11 says the name is UTF-8. Without it the name is CP437, and
            // reading it as UTF-8 would mojibake every accent. Most archives set
            // it; those that do not are mostly ASCII anyway.
            val name = String(
                tail, at + 46, nameLength,
                if (flags and 0x800 != 0) Charsets.UTF_8 else Charsets.ISO_8859_1
            )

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
            return Directory(comment = comment, error = "the archive has no readable entries")
        }
        return Directory(members = members, comment = comment)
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
        // A member that claims to be enormous is refused rather than allocated.
        if (member.size > MAX_MEMBER || member.compressedSize > MAX_MEMBER) {
            return Result.failure(IllegalStateException("$MAX_MEMBER_LABEL or larger; OEA will not unpack that"))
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

    private const val MAX_MEMBER = 32L * 1024 * 1024
    private const val MAX_MEMBER_LABEL = "32 MB"

    /** The largest member OEA will unpack, as a sentence for the UI. */
    val limitLabel: String get() = MAX_MEMBER_LABEL
}
