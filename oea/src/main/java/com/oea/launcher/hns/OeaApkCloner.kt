package com.oea.launcher.hns

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Turns an app's APK (and its split APKs) into a signed clone APK.
 *
 * What "a clone" means here
 * ------------------------
 * Not a copy of the app's data and not a web page — a *second installation* of the
 * same app under a different package name, signed with OEA's own key. That is what
 * makes it a real app Android will run in its own process, and it is the only thing
 * that lets OEA host it: the manifest rewrite adds `android:allowEmbedded`, which is
 * the attribute Android checks before it will place an activity on a display that
 * belongs to another app.
 *
 * Bounded memory for binary rewriting
 * ---------------------------------
 * Archive copying, ZIP rebuilding and signing stream through 64 KiB buffers.
 * resources.arsc and each DEX that actually contains package/authority literals
 * are parsed one at a time into a scratch file (ARSCLib buffers a complete DEX),
 * with a 32 MiB per-DEX fail-closed guard; separate app DEX files are never all
 * retained together. Native libraries and unrelated assets remain streamed.
 *
 * The archive is rebuilt, not re-zipped
 * -------------------------------------
 * `ZipOutputStream` cannot express two things Android requires of an installed APK,
 * so this writes the ZIP itself:
 *
 *   - **Compression is preserved.** `resources.arsc` and the native libraries under
 *     `lib` are stored uncompressed in every APK that targets Android 11 or newer,
 *     because Android mmaps them straight out of the archive. Deflating them —
 *     which is what rebuilding through `ZipInputStream` used to do — produces an
 *     archive the package manager refuses.
 *   - **Stored entries are aligned.** `resources.arsc` must start on a 4-byte
 *     boundary, and a native library that is not extracted at install time must
 *     start on a page boundary so it can be mapped. Alignment is done the way
 *     `zipalign` does it: with padding in the local header's extra field.
 *
 * Deflated entries are re-deflated (the compressed bytes cannot be copied without
 * parsing the original's central directory, and re-deflating a deflated entry
 * changes nothing Android can see). That happens through a scratch file, so a large
 * deflated asset never needs to fit in memory either.
 *
 * Split APKs
 * ----------
 * A modern app is often several APKs: a base plus `config.arm64_v8a`,
 * `config.xxhdpi`, `config.en` and so on. They are not merged — each carries its own
 * manifest and its own resources, and merging them would break the resource IDs the
 * code is compiled against. Each split is patched the same way (same target package,
 * same `allowEmbedded` grant) and all of them are signed with the same key, then
 * handed to one install session. Android treats them as one app, exactly as it does
 * for the original.
 *
 * What is deliberately dropped
 * ----------------------------
 * The `META-INF` signature entries ending in `.SF`, `.RSA`, `.DSA` or `.EC`, plus
 * `MANIFEST.MF` — the original v1 signature. Those files describe the *original*
 * bytes, so leaving them in place would leave a signature that no longer matches
 * anything. The clone is signed with v2 instead, which is what every Android release
 * from 7.0 verifies first.
 *
 * Native libraries and unrelated assets are copied byte for byte. Manifests,
 * resources.arsc package blocks/strings, resource XML package attributes and DEX
 * package/authority literals move together; real class descriptors and class-name
 * literals are protected. Native or server-side signature/package checks that
 * remain in closed-source apps are reported honestly rather than bypassed.
 */
internal object OeaApkCloner {

    /** One APK of an app: the base, or a named split. A file, never a byte array. */
    class Split(val name: String, val file: File)

    /** One patched, signed APK on disk, ready to be written into an install session. */
    class Product(val splitName: String, val file: File)

    /** What happened, in sentences worth showing the user. */
    data class Report(
        val sourcePackage: String,
        val clonePackage: String,
        val splits: List<String>,
        val notes: List<String>
    )

    /** `zipalign`'s padding header id, so the extra field is recognised as padding. */
    private const val ALIGNMENT_HEADER_ID = 0xd935

    /** How much of a file to move at once: small enough to be free, large enough to be quick. */
    private const val BUFFER = 64 * 1024

    private val V1_SIGNATURE = Regex("META-INF/(MANIFEST\\.MF|[^/]+\\.(SF|RSA|DSA|EC))", RegexOption.IGNORE_CASE)

    /**
     * Clones [splits] into [workDir].
     *
     * The base APK (the one whose manifest carries the package and no `split`
     * attribute) decides the target package; every other split is rewritten to the
     * same package so the install session accepts them as one app.
     */
    fun clone(
        splits: List<Split>,
        identity: OeaApkV2Signer.Identity,
        workDir: File,
        requestedClonePackage: String? = null,
        secret: Boolean = false,
        budget: OeaCloneMemoryBudget.Plan = OeaCloneMemoryBudget.plan(OeaCloneMemoryBudget.runtimeMaxBytes())
    ): Pair<List<Product>, Report> {
        require(splits.isNotEmpty()) { "no APKs to clone" }
        workDir.mkdirs()

        // Pre-pass every manifest before touching any DEX/resource: mappings in a
        // config split must also govern literals in the base APK.
        val patchedSplits = splits.map { split ->
            val manifest = readManifest(split.file)
                ?: throw IllegalArgumentException("${split.name} has no AndroidManifest.xml")
            split to (manifest to OeaAxmlPatcher.packageName(manifest))
        }
        val from = patchedSplits.firstOrNull { it.second.second != null }?.second?.second
            ?: throw IllegalArgumentException("none of the APKs carries a usable AndroidManifest.xml")
        require(from != "com.oea.launcher" && !from.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)) {
            "OEA itself and generated clone packages cannot be cloned"
        }
        val clonePackage = requestedClonePackage ?: OeaAxmlPatcher.suggestedClonePackage(from)
        require(OeaAxmlPatcher.isValidPackageName(clonePackage) &&
            clonePackage.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT) && clonePackage != from) {
            "Invalid independent clone package $clonePackage"
        }

        val patched = patchedSplits.map { (split, pair) ->
            val result = OeaAxmlPatcher.patch(pair.first, clonePackage, secret)
                ?: throw IllegalArgumentException(
                    "${split.name}'s manifest is not in a shape OEA can rewrite safely " +
                        "(for example, a provider authority must be a compiled string, not an unresolved reference)"
                )
            require(result.oldPackage == from) {
                "${split.name} belongs to ${result.oldPackage}, not $from"
            }
            check(OeaAxmlPatcher.packageName(result.bytes) == clonePackage) {
                "${split.name} manifest read-back kept the wrong package"
            }
            split to result
        }
        val plan = OeaCloneRewritePlan.from(patched.map { it.second })

        val notes = ArrayList<String>()
        val products = ArrayList<Product>(splits.size)
        for ((split, manifest) in patched) {
            notes += "[${split.name}] " + manifest.notes.joinToString("; ")
            val rebuilt = File(workDir, "${split.name}.unsigned.apk")
            val binaryNotes = rebuild(split.file, manifest.bytes, plan, rebuilt, workDir, budget)
            notes += binaryNotes.map { "[${split.name}] $it" }
            val signed = File(workDir, "${split.name}.apk")
            OeaApkV2Signer.signFile(rebuilt, signed, identity)
            rebuilt.delete()
            products += Product(split.name, signed)
        }

        val report = Report(
            sourcePackage = from,
            clonePackage = clonePackage,
            splits = splits.map { it.name },
            notes = notes
        )
        return products to report
    }

    // ------------------------------------------------------------ zip work

    private fun readManifest(apk: File): ByteArray? {
        ZipFile(apk).use { zip ->
            val entry = zip.getEntry("AndroidManifest.xml") ?: return null
            // The manifest is a few kilobytes, so this is the one thing worth
            // holding in memory.
            return zip.getInputStream(entry).use { it.readBytes() }
        }
    }

    /**
     * Rebuilds the archive with the patched manifest and without the original's v1
     * signature, streaming each entry and keeping its compression method and
     * alignment.
     */
    private fun rebuild(
        source: File,
        manifest: ByteArray,
        plan: OeaCloneRewritePlan,
        out: File,
        workDir: File,
        budget: OeaCloneMemoryBudget.Plan
    ): List<String> {
        val notes = ArrayList<String>()
        ZipFile(source).use { zip ->
            ZipWriter(BufferedOutputStream(FileOutputStream(out), BUFFER), workDir).use { target ->
                target.addDeflated("AndroidManifest.xml", time = 1L) { sink -> sink.write(manifest) }

                val written = HashSet<String>()
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || entry.name == "AndroidManifest.xml") continue
                    if (V1_SIGNATURE.matches(entry.name)) continue
                    if (!written.add(entry.name)) continue

                    val method = if (entry.method == ZipEntry.STORED) ZipEntry.STORED else ZipEntry.DEFLATED
                    val entryTime = if (entry.time < 0L) 0L else entry.time
                    val rootDex = Regex("classes[0-9]*\\.dex").matches(entry.name)
                    val isTable = entry.name == "resources.arsc"
                    val isResourceXml = entry.name.endsWith(".xml") &&
                        (entry.name.startsWith("res/") || entry.name.startsWith("r/"))

                    if (isTable || rootDex || isResourceXml) {
                        val transformed = File.createTempFile("oea-entry", ".bin", workDir)
                        try {
                            var useTransformed = false
                            zip.getInputStream(entry).use { input ->
                                when {
                                    isTable -> {
                                        val result = OeaCloneBinaryRewriter.rewriteResources(
                                            input, transformed, entry.size, plan, budget
                                        )
                                        notes += "resources.arsc: ${result.renamedPackages} package block(s) renamed, " +
                                            "${result.changedStrings} package/authority string(s) updated"
                                        useTransformed = true
                                    }
                                    rootDex -> {
                                        val result = OeaCloneBinaryRewriter.rewriteDex(
                                            input, transformed, entry.size, plan, budget
                                        )
                                        if (result.changedStrings > 0) {
                                            notes += "${entry.name}: ${result.changedStrings} package/authority literal(s) updated; " +
                                                "${result.protectedClassNames} real class descriptor(s) protected"
                                            useTransformed = true
                                        }
                                    }
                                    else -> {
                                        // Resource XML is small (paths, authenticator and sync-adapter
                                        // declarations); cap defensive reads even for a malformed ZIP.
                                        require(entry.size in 0..(4L * 1024L * 1024L)) {
                                            "${entry.name} is too large to be a compiled XML resource"
                                        }
                                        val raw = input.readBytes()
                                        val patchedXml = OeaAxmlPatcher.patchResourceXml(raw, plan)
                                        if (patchedXml == null) {
                                            notes += "${entry.name}: unsupported styled/custom XML left unchanged"
                                        }
                                        val (patched, count) = patchedXml ?: (raw to 0)
                                        if (count > 0) {
                                            transformed.writeBytes(patched)
                                            notes += "${entry.name}: $count package/account/authority attribute(s) updated"
                                            useTransformed = true
                                        }
                                    }
                                }
                            }
                            if (useTransformed) {
                                if (method == ZipEntry.STORED) {
                                    target.addStoredFile(entry.name, entryTime, transformed, alignmentFor(entry.name))
                                } else {
                                    target.addDeflated(entry.name, entryTime) { sink ->
                                        transformed.inputStream().use { it.copyTo(sink, BUFFER) }
                                    }
                                }
                                continue
                            }
                        } finally {
                            transformed.delete()
                        }
                    }

                    if (method == ZipEntry.STORED) {
                        target.addStored(entry.name, entryTime, entry.crc, entry.size, alignmentFor(entry.name)) { sink ->
                            zip.getInputStream(entry).use { it.copyTo(sink, BUFFER) }
                        }
                    } else {
                        target.addDeflated(entry.name, entryTime) { sink ->
                            zip.getInputStream(entry).use { it.copyTo(sink, BUFFER) }
                        }
                    }
                }
            }
        }
        return notes
    }

    /**
     * The alignment a stored entry needs.
     *
     * `resources.arsc` must be 4-byte aligned for an app targeting Android 11, and a
     * native library that is mapped rather than extracted must be page aligned —
     * 16 KiB covers both the 4 KiB pages most phones use and the 16 KiB pages newer
     * devices do. Every other stored entry gets 4 bytes, which is what `zipalign`
     * does and costs nothing.
     */
    private fun alignmentFor(name: String): Int = when {
        name == "resources.arsc" -> 4
        name.startsWith("lib/") && name.endsWith(".so") -> 16 * 1024
        else -> 4
    }

    /** Removes the intermediates of a failed clone, so nothing large is left behind. */
    fun cleanUp(workDir: File) {
        runCatching { workDir.listFiles()?.forEach { it.delete() } }
    }

    // ------------------------------------------------------------ the writer

    /**
     * A ZIP writer that can place stored entries on a boundary.
     *
     * `ZipOutputStream` is not usable here: it cannot align an entry, and alignment
     * is not cosmetic for an APK — `resources.arsc` and the native libraries are
     * mapped directly out of the file at offsets the archive dictates.
     */
    private class ZipWriter(private val out: OutputStream, private val scratch: File) : Closeable {

        private class Record(
            val name: String,
            val method: Int,
            val time: Int,
            val date: Int,
            val crc: Long,
            val compressed: Long,
            val size: Long,
            val offset: Long,
            val utf8: Boolean
        )

        private val records = ArrayList<Record>()
        private var offset = 0L

        /**
         * Writes a stored entry whose data begins on a [alignment]-byte boundary.
         * [size] and [crc] come from the source's central directory, which is why
         * `ZipFile` is used rather than a streaming reader.
         */
        fun addStored(
            name: String,
            time: Long,
            crc: Long,
            size: Long,
            alignment: Int,
            produce: (OutputStream) -> Unit
        ) {
            val utf8 = !isAscii(name)
            val extra = paddingFor(name, alignment, utf8)
            val at = offset
            writeLocalHeader(name, ZipEntry.STORED, time, crc, size, size, extra, utf8)
            val counted = CountingOutputStream(out)
            produce(counted)
            require(counted.count == size) {
                "$name declared $size bytes but produced ${counted.count}"
            }
            offset += counted.count
            records += Record(name, ZipEntry.STORED, dosTime(time), dosDate(time),
                crc, size, size, at, utf8)
        }

        /** Streams a transformed stored entry, computing its new size and CRC first. */
        fun addStoredFile(name: String, time: Long, file: File, alignment: Int) {
            val crc = CRC32()
            file.inputStream().buffered(BUFFER).use { input ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    crc.update(buffer, 0, read)
                }
            }
            addStored(name, time, crc.value, file.length(), alignment) { sink ->
                file.inputStream().use { it.copyTo(sink, BUFFER) }
            }
        }

        /**
         * Writes a deflated entry. The bytes are deflated into a scratch file first,
         * because a ZIP local header must state the compressed size up front and the
         * only alternative — a data descriptor after the fact — is a shape Android's
         * own tooling avoids.
         */
        fun addDeflated(name: String, time: Long, produce: (OutputStream) -> Unit) {
            val utf8 = !isAscii(name)
            val temp = File.createTempFile("entry", ".def", scratch)
            try {
                // The CRC is over the *uncompressed* bytes, so it wraps the stream
                // the caller writes into, not the one the deflater writes to.
                val crc = CRC32()
                val compressed = CountingOutputStream(FileOutputStream(temp))
                val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
                val stream = DeflaterOutputStream(compressed, deflater, 32 * 1024)
                val plain = CountingOutputStream(CheckedOutputStream(stream, crc))
                produce(plain)
                stream.finish()
                stream.flush()
                stream.close()

                val at = offset
                writeLocalHeader(name, ZipEntry.DEFLATED, time, crc.value,
                    compressed.count, plain.count, ByteArray(0), utf8)
                temp.inputStream().use { it.copyTo(out, BUFFER) }
                offset += compressed.count
                records += Record(name, ZipEntry.DEFLATED, dosTime(time), dosDate(time),
                    crc.value, compressed.count, plain.count, at, utf8)
            } finally {
                temp.delete()
            }
        }

        /**
         * The extra field that puts the entry's data on a boundary.
         *
         * Data starts at `offset + 30 + nameLength + extraLength`, so the padding is
         * whatever makes that a multiple of [alignment]. The padding is wrapped in a
         * well-formed header with `zipalign`'s id, because a parser that walks the
         * extra field would otherwise read past the end of it.
         */
        private fun paddingFor(name: String, alignment: Int, utf8: Boolean): ByteArray {
            val nameLength = name.toByteArray(if (utf8) Charsets.UTF_8 else Charsets.ISO_8859_1).size
            val base = offset + 30 + nameLength + 4
            val pad = ((alignment - (base % alignment)) % alignment).toInt()
            val extra = ByteArray(4 + pad)
            extra[0] = (ALIGNMENT_HEADER_ID and 0xFF).toByte()
            extra[1] = ((ALIGNMENT_HEADER_ID shr 8) and 0xFF).toByte()
            extra[2] = (pad and 0xFF).toByte()
            extra[3] = ((pad shr 8) and 0xFF).toByte()
            return extra
        }

        private fun writeLocalHeader(
            name: String,
            method: Int,
            time: Long,
            crc: Long,
            compressed: Long,
            size: Long,
            extra: ByteArray,
            utf8: Boolean
        ) {
            val nameBytes = name.toByteArray(if (utf8) Charsets.UTF_8 else Charsets.ISO_8859_1)
            val header = ByteArray(30)
            put32(header, 0, 0x04034b50)
            put16(header, 4, 20)                       // version needed to extract
            put16(header, 6, if (utf8) 0x0800 else 0)   // general purpose flags
            put16(header, 8, method)
            put16(header, 10, dosTime(time))
            put16(header, 12, dosDate(time))
            put32(header, 14, crc)
            put32(header, 18, compressed)
            put32(header, 22, size)
            put16(header, 26, nameBytes.size)
            put16(header, 28, extra.size)
            out.write(header)
            out.write(nameBytes)
            out.write(extra)
            offset += 30 + nameBytes.size + extra.size
        }

        override fun close() {
            val centralStart = offset
            for (record in records) {
                val nameBytes = record.name.toByteArray(
                    if (record.utf8) Charsets.UTF_8 else Charsets.ISO_8859_1
                )
                val entry = ByteArray(46)
                put32(entry, 0, 0x02014b50)
                put16(entry, 4, 20)   // version made by
                put16(entry, 6, 20)   // version needed to extract
                put16(entry, 8, if (record.utf8) 0x0800 else 0)
                put16(entry, 10, record.method)
                put16(entry, 12, record.time)
                put16(entry, 14, record.date)
                put32(entry, 16, record.crc)
                put32(entry, 20, record.compressed)
                put32(entry, 24, record.size)
                put16(entry, 28, nameBytes.size)
                put16(entry, 30, 0)   // no extra field in the central directory
                put16(entry, 32, 0)   // no comment
                put16(entry, 34, 0)   // disk number
                put16(entry, 36, 0)   // internal attributes
                put32(entry, 38, 0)   // external attributes
                put32(entry, 42, record.offset)
                out.write(entry)
                out.write(nameBytes)
                offset += 46 + nameBytes.size
            }
            val centralSize = offset - centralStart

            val end = ByteArray(22)
            put32(end, 0, 0x06054b50)
            put16(end, 4, 0)
            put16(end, 6, 0)
            put16(end, 8, records.size)
            put16(end, 10, records.size)
            put32(end, 12, centralSize)
            put32(end, 16, centralStart)
            put16(end, 20, 0)
            out.write(end)
            out.flush()
        }

        private fun isAscii(text: String): Boolean = text.all { it.code in 0..0x7F }

        private fun dosTime(millis: Long): Int {
            val calendar = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"))
            calendar.timeInMillis = millis
            return ((calendar.get(java.util.Calendar.HOUR_OF_DAY) shl 11) or
                (calendar.get(java.util.Calendar.MINUTE) shl 5) or
                (calendar.get(java.util.Calendar.SECOND) shr 1)) and 0xFFFF
        }

        private fun dosDate(millis: Long): Int {
            val calendar = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"))
            calendar.timeInMillis = millis
            val year = calendar.get(java.util.Calendar.YEAR).coerceIn(1980, 2107)
            return (((year - 1980) shl 9) or
                ((calendar.get(java.util.Calendar.MONTH) + 1) shl 5) or
                calendar.get(java.util.Calendar.DAY_OF_MONTH)) and 0xFFFF
        }

        private fun put16(target: ByteArray, at: Int, value: Int) {
            target[at] = (value and 0xFF).toByte()
            target[at + 1] = ((value shr 8) and 0xFF).toByte()
        }

        private fun put32(target: ByteArray, at: Int, value: Long) {
            target[at] = (value and 0xFF).toByte()
            target[at + 1] = ((value shr 8) and 0xFF).toByte()
            target[at + 2] = ((value shr 16) and 0xFF).toByte()
            target[at + 3] = ((value shr 24) and 0xFF).toByte()
        }
    }

    /** Counts the bytes that pass through, without holding any of them. */
    private class CountingOutputStream(private val target: OutputStream) : OutputStream() {
        var count = 0L
            private set

        override fun write(value: Int) {
            target.write(value)
            count++
        }

        override fun write(buffer: ByteArray, from: Int, length: Int) {
            target.write(buffer, from, length)
            count += length
        }

        override fun flush() = target.flush()
    }
}
