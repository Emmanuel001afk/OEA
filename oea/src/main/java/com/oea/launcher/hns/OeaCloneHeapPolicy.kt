package com.oea.launcher.hns

import java.io.EOFException
import java.io.File
import java.io.InputStream

/**
 * Bounded-allocation helpers for binary clone entries.
 *
 * ARSCLib 1.4.0's `BlockReader(InputStream)` first copies through a growing
 * ByteArrayOutputStream and then calls toByteArray(). A ZIP central directory
 * already gives us the exact uncompressed size, so production must use the
 * byte[] / BlockReader overload instead: one exact array, no geometric growth
 * and no second whole-file copy.
 */
internal object OeaCloneHeapPolicy {
    private const val COPY_BUFFER = 64 * 1024

    fun readExact(input: InputStream, declaredBytes: Long, label: String): ByteArray {
        require(declaredBytes in 1..Int.MAX_VALUE.toLong()) {
            "$label has an invalid uncompressed size ($declaredBytes)"
        }
        val bytes = ByteArray(declaredBytes.toInt())
        var at = 0
        while (at < bytes.size) {
            val count = input.read(bytes, at, minOf(COPY_BUFFER, bytes.size - at))
            when {
                count > 0 -> at += count
                count == 0 -> {
                    val one = input.read()
                    if (one < 0) throw EOFException("$label ended at $at of $declaredBytes bytes")
                    bytes[at++] = one.toByte()
                }
                else -> throw EOFException("$label ended at $at of $declaredBytes bytes")
            }
        }
        check(input.read() == -1) { "$label is longer than its ZIP central-directory size" }
        return bytes
    }

    /**
     * Cheap conservative gate before constructing a multi-megabyte DEX graph.
     * Every replacement produced by OeaCloneRewritePlan contains either a
     * literal mapping key or oldPackage. Class descriptors use slashes, not
     * dots, so a DEX carrying only `Lcom/example/Main;` is left untouched.
     * Non-ASCII keys return true because DEX uses modified UTF-8.
     */
    fun mayContainDexRewrite(bytes: ByteArray, plan: OeaCloneRewritePlan): Boolean {
        val needles = (plan.literals.keys + plan.oldPackage).map { raw ->
            if (raw.isEmpty() || raw.any { it.code !in 0x20..0x7e }) return true
            raw.toByteArray(Charsets.US_ASCII)
        }.distinctBy { it.contentToString() }
        if (needles.isEmpty()) return false
        val firstBytes = BooleanArray(128)
        needles.forEach { firstBytes[it[0].toInt()] = true }
        outer@ for (at in bytes.indices) {
            val value = bytes[at].toInt() and 0x7f
            if (bytes[at].toInt() < 0 || !firstBytes[value]) continue
            for (needle in needles) {
                if (at + needle.size > bytes.size || bytes[at] != needle[0]) continue
                var offset = 1
                while (offset < needle.size && bytes[at + offset] == needle[offset]) offset++
                if (offset == needle.size) return true
            }
        }
        return false
    }
}

/**
 * Streaming structural/package-name check for resources.arsc.
 *
 * The old production verification parsed the newly written table into a second
 * complete ARSCLib object graph while the writer's graph was still reachable.
 * Package headers are fixed-size little-endian records; checking them needs a
 * few hundred bytes and a small skip buffer, regardless of table size.
 */
internal object OeaResourceTableVerifier {
    private const val RES_TABLE_TYPE = 0x0002
    private const val RES_PACKAGE_TYPE = 0x0200
    private const val MAX_PACKAGE_HEADER = 16 * 1024

    fun packageNames(file: File): List<String> = file.inputStream().buffered(64 * 1024).use { input ->
        val tableHeader = readFully(input, 12, "resources.arsc header")
        check(u16(tableHeader, 0) == RES_TABLE_TYPE) { "resources.arsc has an invalid table chunk" }
        val tableHeaderSize = u16(tableHeader, 2)
        val tableSize = u32(tableHeader, 4)
        val declaredPackages = u32(tableHeader, 8)
        check(tableHeaderSize >= 12 && tableSize >= tableHeaderSize && tableSize <= file.length()) {
            "resources.arsc has inconsistent table bounds"
        }
        check(declaredPackages in 1..65_536L) { "resources.arsc has an invalid package count" }
        skipFully(input, tableHeaderSize - 12L)
        var position = tableHeaderSize.toLong()
        val names = ArrayList<String>()
        while (position + 8 <= tableSize && names.size < declaredPackages) {
            val header = readFully(input, 8, "resources.arsc child header")
            position += 8
            val type = u16(header, 0)
            val headerSize = u16(header, 2)
            val chunkSize = u32(header, 4)
            check(headerSize >= 8 && chunkSize >= headerSize && position - 8 + chunkSize <= tableSize) {
                "resources.arsc contains an invalid child chunk at ${position - 8}"
            }
            if (type == RES_PACKAGE_TYPE) {
                check(headerSize in 268..MAX_PACKAGE_HEADER) {
                    "resources.arsc package header is $headerSize bytes"
                }
                val rest = readFully(input, headerSize - 8, "resources.arsc package header")
                position += rest.size
                // After the 8-byte chunk header: id:u32, then name:char16_t[128].
                val nameChars = CharArray(128)
                var length = 0
                while (length < nameChars.size) {
                    val value = u16(rest, 4 + length * 2)
                    if (value == 0) break
                    nameChars[length] = value.toChar()
                    length++
                }
                check(length > 0) { "resources.arsc contains an unnamed package" }
                names += String(nameChars, 0, length)
                skipFully(input, chunkSize - headerSize)
                position += chunkSize - headerSize
            } else {
                skipFully(input, chunkSize - 8L)
                position += chunkSize - 8L
            }
        }
        check(names.size.toLong() == declaredPackages) {
            "resources.arsc declared $declaredPackages package(s), found ${names.size}"
        }
        names
    }

    private fun readFully(input: InputStream, size: Int, label: String): ByteArray {
        val out = ByteArray(size)
        var at = 0
        while (at < size) {
            val read = input.read(out, at, size - at)
            if (read < 0) throw EOFException("$label was truncated at $at of $size bytes")
            if (read > 0) at += read
        }
        return out
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
                continue
            }
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw EOFException("resources.arsc ended with $remaining byte(s) left in a chunk")
            if (read > 0) remaining -= read
        }
    }

    private fun u16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

    private fun u32(bytes: ByteArray, at: Int): Long = (0 until 4).fold(0L) { value, index ->
        value or ((bytes[at + index].toLong() and 0xff) shl (8 * index))
    }
}
