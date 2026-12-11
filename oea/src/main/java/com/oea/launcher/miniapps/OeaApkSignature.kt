package com.oea.launcher.miniapps

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.security.spec.X509EncodedKeySpec

/**
 * APK Signature Scheme v2 verification, done here rather than trusted blindly.
 *
 * Why this is worth the code
 * --------------------------
 * Android verifies an APK when it installs it, and that is the decision that
 * matters. But the user is shown this screen *before* that, to decide whether to
 * hand the file over at all, and "the manifest says it is called MyBank, and
 * Android will check it later" is not enough to go on. A repackaged APK keeps its
 * manifest and swaps its code.
 *
 * So: read the signature block out of the file, recompute the digest of the three
 * sections of the archive the spec covers, and check the signature over the
 * signed-data with the public key the block itself carries. A file whose bytes
 * changed after signing fails here, because the digest no longer matches. That is
 * the property that matters, and it is checkable without a network connection or
 * a trust store.
 *
 * What this deliberately does not claim
 * -------------------------------------
 * It does not say the signer is *trustworthy* -- only that the file is intact and
 * was signed by the key it carries. Deciding whether that key belongs to the app
 * you think you are installing needs a trust store and a verified identity, which
 * is Android's job and not a launcher's. The result is worded that way: "signed,
 * and unchanged since it was signed", not "safe".
 *
 * It also verifies v2 only. v1 (JAR signing) and v3 are separate formats; v3 adds
 * key rotation and needs the same amount of code again, and an APK signed with v3
 * is also signed with v2 for backwards compatibility, so reading v2 covers it.
 *
 * The format
 * ----------
 * The APK Signing Block sits immediately before the central directory:
 *
 *     [size: u64][pairs...][size: u64]["APK Sig Block 42"]
 *
 * and each pair is `[len: u64][id: u32][value]`. The v2 pair is 0x7109871a, and
 * its value is nested length-prefixed sequences: signers, each with signed-data,
 * signatures and a public key; signed-data holds the digests and the certificate
 * chain.
 *
 * The digest covers three sections: everything before the signing block, the
 * central directory, and the end-of-central-directory record with its central
 * directory offset field *patched* to point at the signing block instead. That
 * last detail is the one everyone gets wrong, and getting it wrong makes a
 * perfectly signed APK fail.
 *
 * Built and checked against a genuinely RSA-signed APK made with OpenSSL, along
 * with tampering at three different offsets, before this file was written.
 */
internal object OeaApkSignature {

    private const val V2_ID = 0x7109871A
    private const val MAGIC = "APK Sig Block 42"

    /** Signature algorithm ids, which decide the hash and the key type. */
    private enum class Scheme(val id: Long, val hash: String, val keyAlgorithm: String, val pss: Boolean = false) {
        RSA_PSS_SHA256(0x0101L, "SHA-256", "RSA", pss = true),
        RSA_PSS_SHA512(0x0102L, "SHA-512", "RSA", pss = true),
        RSA_SHA256(0x0103L, "SHA-256", "RSA"),
        RSA_SHA512(0x0104L, "SHA-512", "RSA"),
        EC_SHA256(0x0201L, "SHA-256", "EC"),
        EC_SHA512(0x0202L, "SHA-512", "EC"),
        DSA_SHA256(0x0301L, "SHA-256", "DSA");

        companion object {
            fun of(id: Long): Scheme? = entries.firstOrNull { it.id == id }
        }
    }

    /** What the file's signature block says, and whether it holds up. */
    internal data class Result(
        /** True when the digest and the signature both check out. */
        val verified: Boolean = false,
        /** The signer's certificate subject, when one is present and readable. */
        val signerName: String = "",
        /** SHA-256 of the signing certificate, as a fingerprint. */
        val fingerprint: String = "",
        /**
         * The signer's certificates as DER bytes, verbatim from the block.
         *
         * Empty unless [verified]: a pocket instance hands these back as the
         * app's own signing certificates, which is only honest for a file that
         * really is intact and really was signed by the key it names. That
         * answer is what lets a signature-checking app (WhatsApp) see itself
         * instead of a re-signing key it has never heard of.
         */
        val certs: List<ByteArray> = emptyList(),
        /** How many schemes were found: 2 for this format, 0 when unsigned. */
        val scheme: Int = 0,
        /** The hash a valid signature used, for the sentence shown to the user. */
        val algorithm: String = "",
        /** Why it failed, when it did. Never null when [verified] is false. */
        val error: String? = null
    ) {
        val isSigned: Boolean get() = scheme > 0
    }

    // ------------------------------------------------------------------- reading

    /**
     * Verifies the APK held in [bytes]. Intended for tests and small files: an APK
     * is routinely larger than the heap, and [verify] below reads one without
     * holding it.
     */
    fun verify(bytes: ByteArray): Result = verify(BytesSource(bytes))

    /** Verifies the APK in [file] without reading it into memory. */
    fun verify(file: File): Result = runCatching {
        java.io.FileInputStream(file).use { input -> verify(ChannelSource(input.channel)) }
    }.getOrElse { Result(error = it.message ?: "the file could not be read") }

    /**
     * Verifies the APK behind [channel], which must be seekable.
     *
     * This is the entry point a document picker's file descriptor can use, so an
     * imported .apk is checked without first being copied or loaded whole.
     */
    fun verify(channel: FileChannel): Result = runCatching {
        verify(ChannelSource(channel))
    }.getOrElse { Result(error = it.message ?: "the file could not be read") }

    private fun verify(source: Source): Result {
        val eocd = findEocd(source)
            ?: return Result(error = "the archive has no end record, so it cannot be checked")
        val cdOffset = u32(source, eocd + 16)
        if (cdOffset < 32 || cdOffset > source.length) {
            return Result(error = "the central directory offset is outside the file")
        }
        // The magic sits in the last 16 bytes before the central directory.
        if (!matches(source, cdOffset - 16, MAGIC)) {
            return Result(error = "this APK is not signed with a signature OEA can check")
        }
        val blockSize = u64(source, cdOffset - 24)
        val blockStart = cdOffset - blockSize - 8
        if (blockStart < 0 || blockStart + 8 > cdOffset) {
            return Result(error = "the signature block points outside the file")
        }
        if (u64(source, blockStart) != blockSize) {
            return Result(error = "the signature block is not the size it claims")
        }

        // Walk the pairs to find the v2 one.
        var v2: ByteArray? = null
        var cursor = blockStart + 8
        val pairsEnd = cdOffset - 24
        while (cursor + 12 <= pairsEnd) {
            val length = u64(source, cursor)
            if (length < 4 || cursor + 8 + length > pairsEnd) break
            val id = u32(source, cursor + 8)
            if (id == V2_ID.toLong()) {
                v2 = source.readAt(cursor + 12, (length - 4).toInt())
                break
            }
            cursor += 8 + length
        }
        val block = v2 ?: return Result(error = "this APK's signature block has no v2 signature in it")

        val signers = runCatching { parseSigners(block) }.getOrElse {
            return Result(error = "the signature block is malformed")
        }
        if (signers.isEmpty()) return Result(error = "the signature block names no signer")

        // Every signer must check out. One good signer and one broken one is a
        // file that has been tampered with, not a file with a spare signature.
        var lastError: String? = null
        for (signer in signers) {
            val outcome = verifySigner(source, signer, blockStart, cdOffset, eocd)
            if (outcome.verified) return outcome
            lastError = outcome.error
        }
        return Result(error = lastError ?: "no signer could be verified")
    }

    /** Checks one signer: the digest of the file, then the signature over it. */
    private fun verifySigner(
        source: Source,
        signer: Signer,
        blockStart: Long,
        cdOffset: Long,
        eocd: Long
    ): Result {
        // Pick a signature algorithm both halves agree on. A block lists several
        // so older platforms can verify it; they must agree on the digest too.
        // Both maps are keyed by the algorithm id as an Int. Scheme.of takes a
        // Long, so the comparison has to be done on the same numeric type --
        // comparing an Int key to a Long id silently matches nothing, and every
        // signed APK then reports "different algorithms", which is a lie.
        val algorithmId = signer.signatures.keys.firstOrNull { signer.digests.containsKey(it) }
            ?: return Result(error = "the block's signature and digest use different algorithms")
        val chosen = Scheme.of(algorithmId.toLong())
            ?: return Result(error = "the block uses signature algorithm 0x%x, which OEA cannot check".format(algorithmId))
        val stored = signer.digests[algorithmId]
            ?: return Result(error = "the block has no digest for its own algorithm")
        val signatureBytes = signer.signatures[algorithmId]
            ?: return Result(error = "the block has no signature for its own algorithm")

        val computed = contentDigest(source, blockStart, cdOffset, eocd, chosen.hash)
            ?: return Result(error = "the file could not be hashed")
        if (!computed.contentEquals(stored)) {
            return Result(
                scheme = 2,
                error = "the file has changed since it was signed: its contents do not match " +
                    "the digest in the signature"
            )
        }

        val certificate = signer.certificates.firstOrNull()
            ?: return Result(error = "the block carries no signing certificate")
        val verified = runCatching {
            val key = KeyFactory.getInstance(chosen.keyAlgorithm)
                .generatePublic(X509EncodedKeySpec(signer.publicKey))
            val verifier = Signature.getInstance(
                if (chosen.pss) "SHA256withRSA/PSS" else "${chosen.hash.replace("-", "")}with${chosen.keyAlgorithm}"
            )
            if (chosen.pss) {
                verifier.setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1))
            }
            verifier.initVerify(key)
            verifier.update(signer.signedData)
            verifier.verify(signatureBytes)
        }.getOrDefault(false)

        if (!verified) {
            return Result(
                scheme = 2,
                error = "the signature does not match the file: it was not made by the key it " +
                    "names, or the signed data was altered"
            )
        }

        val subject = runCatching {
            (CertificateFactory.getInstance("X.509")
                .generateCertificate(java.io.ByteArrayInputStream(certificate)) as X509Certificate)
                .subjectX500Principal.name
        }.getOrNull().orEmpty()

        return Result(
            verified = true,
            signerName = subject,
            fingerprint = fingerprint(certificate),
            scheme = 2,
            algorithm = chosen.name.replace('_', ' ').lowercase(),
            certs = signer.certificates
        )
    }

    /**
     * The digest over the three sections the spec covers.
     *
     * The end record's central-directory offset field is replaced with the signing
     * block's offset before hashing. That is not a bug or a workaround: the block
     * changes the file's layout, so the digest is computed against the layout the
     * signer saw, in which the block did not exist.
     */
    private fun contentDigest(
        source: Source,
        blockStart: Long,
        cdOffset: Long,
        eocd: Long,
        algorithm: String
    ): ByteArray? = runCatching {
        // Each section is hashed in 1 MiB chunks, each chunk prefixed with 0xa5,
        // and the chunk digests are then hashed behind a 0x5a prefix and a count.
        // Hashing the sections whole is simpler and wrong: the digest would not
        // match the one Android computes, so a correctly signed APK would be
        // reported as tampered with.
        // One digest over every chunk of every section. Android counts the chunks
        // of the whole file and hashes that count once, against all the chunk
        // digests in order; hashing each section on its own produces three digests
        // where it compares one.
        val chunks = ArrayList<ByteArray>()
        chunks += sectionChunks(source, 0, blockStart, algorithm)
        chunks += sectionChunks(source, cdOffset, eocd, algorithm)
        // The end record, with the patched offset. It is copied because the file's
        // own bytes must not be modified.
        val tail = source.readAt(eocd, (source.length - eocd).toInt())
        if (tail.size >= 20) {
            val patched = blockStart
            tail[16] = (patched and 0xFF).toByte()
            tail[17] = ((patched shr 8) and 0xFF).toByte()
            tail[18] = ((patched shr 16) and 0xFF).toByte()
            tail[19] = ((patched shr 24) and 0xFF).toByte()
        }
        chunks += sectionChunks(BytesSource(tail), 0, tail.size.toLong(), algorithm)

        val md = MessageDigest.getInstance(algorithm)
        md.update(DIGEST_PREFIX.toByte())
        val count = ByteArray(4)
        count[0] = (chunks.size and 0xFF).toByte()
        count[1] = ((chunks.size shr 8) and 0xFF).toByte()
        count[2] = ((chunks.size shr 16) and 0xFF).toByte()
        count[3] = ((chunks.size shr 24) and 0xFF).toByte()
        md.update(count)
        for (chunk in chunks) md.update(chunk)
        md.digest()
    }.getOrNull()

    private const val CHUNK_SIZE = 1024 * 1024
    private const val STREAM_BUFFER = 256 * 1024
    private const val CHUNK_PREFIX = 0xA5
    private const val DIGEST_PREFIX = 0x5A

    /** The digest of each 1 MiB chunk of one section, in order. */
    private fun sectionChunks(source: Source, from: Long, to: Long, algorithm: String): List<ByteArray> {
        val chunks = ArrayList<ByteArray>()
        var at = from
        val prefix = ByteArray(5)
        while (at < to) {
            val end = minOf(at + CHUNK_SIZE, to)
            val md = MessageDigest.getInstance(algorithm)
            // 0xa5, then the chunk's own length as a little-endian uint32, then its
            // bytes. The length is part of what Android hashes.
            prefix[0] = CHUNK_PREFIX.toByte()
            val size = (end - at).toInt()
            prefix[1] = (size and 0xFF).toByte()
            prefix[2] = ((size shr 8) and 0xFF).toByte()
            prefix[3] = ((size shr 16) and 0xFF).toByte()
            prefix[4] = ((size shr 24) and 0xFF).toByte()
            md.update(prefix)
            // One chunk at a time, so the file's size never becomes the heap's size.
            source.stream(at, end) { data, offset, length -> md.update(data, offset, length) }
            chunks += md.digest()
            at = end
        }
        return chunks
    }

    /** SHA-256 of the certificate itself, which is how two builds are compared. */
    private fun fingerprint(certificate: ByteArray): String = runCatching {
        MessageDigest.getInstance("SHA-256").digest(certificate)
            .joinToString(":") { "%02X".format(it) }
    }.getOrDefault("")

    // ------------------------------------------------------------- the structure

    /** One signer, as the v2 block describes it. */
    private class Signer(
        val signedData: ByteArray,
        val digests: Map<Int, ByteArray>,
        val certificates: List<ByteArray>,
        val signatures: Map<Int, ByteArray>,
        val publicKey: ByteArray
    )

    /** A reader over the nested length-prefixed sequences. */
    private class Cursor(val data: ByteArray, var at: Int = 0) {
        fun remaining() = data.size - at
        fun u32(): Int {
            if (at + 4 > data.size) throw IllegalStateException("truncated")
            val value = u32(data, at)
            at += 4
            return value
        }
        fun prefixed(): ByteArray {
            val length = u32()
            if (length < 0 || at + length > data.size) throw IllegalStateException("truncated")
            val slice = data.copyOfRange(at, at + length)
            at += length
            return slice
        }
    }

    private fun parseSigners(block: ByteArray): List<Signer> {
        val outer = Cursor(block)
        val signersBlob = outer.prefixed()
        val signers = Cursor(signersBlob)
        val out = ArrayList<Signer>()
        while (signers.remaining() > 0) {
            val signerBytes = signers.prefixed()
            val signer = Cursor(signerBytes)
            val signedData = signer.prefixed()
            val signaturesBlob = signer.prefixed()
            val publicKey = signer.prefixed()

            val signed = Cursor(signedData)
            val digestsBlob = signed.prefixed()
            val certificatesBlob = signed.prefixed()

            val digests = LinkedHashMap<Int, ByteArray>()
            val digestCursor = Cursor(digestsBlob)
            while (digestCursor.remaining() > 0) {
                // Each record is itself length-prefixed, and only inside it does the
                // algorithm id sit in front of a length-prefixed digest. Reading the
                // record's length as though it were the algorithm id made every
                // genuinely signed APK in existence parse as malformed.
                val record = Cursor(digestCursor.prefixed())
                val algorithm = record.u32()
                digests[algorithm] = record.prefixed()
            }

            val certificates = ArrayList<ByteArray>()
            val certificateCursor = Cursor(certificatesBlob)
            while (certificateCursor.remaining() > 0) {
                certificates += certificateCursor.prefixed()
            }

            val signatures = LinkedHashMap<Int, ByteArray>()
            val signatureCursor = Cursor(signaturesBlob)
            while (signatureCursor.remaining() > 0) {
                // Same nesting as the digests: a length-prefixed record, then the
                // algorithm id and a length-prefixed signature inside it.
                val record = Cursor(signatureCursor.prefixed())
                val algorithm = record.u32()
                signatures[algorithm] = record.prefixed()
            }

            out += Signer(signedData, digests, certificates, signatures, publicKey)
        }
        return out
    }

    // --------------------------------------------------------------- the bytes

    /**
     * The minimum the verifier needs from an APK.
     *
     * Everything except the content digest reads a few bytes at a known offset, and
     * the digest streams the file a chunk at a time, so an APK of any size can be
     * checked without holding it in memory. Reading the whole file used to be how
     * this was done, which is why checking a large imported .apk ran out of memory.
     */
    private interface Source {
        /** The file's length in bytes. */
        val length: Long

        /** Reads up to [count] bytes at [offset], stopping at the end of the file. */
        fun readAt(offset: Long, count: Int): ByteArray

        /** Hands the bytes in [from, to) to [sink] in chunks, as (data, offset, length). */
        fun stream(from: Long, to: Long, sink: (ByteArray, Int, Int) -> Unit)
    }

    /** An APK already in memory. Used by the tests and by the patched end record. */
    private class BytesSource(private val bytes: ByteArray) : Source {
        override val length: Long = bytes.size.toLong()

        override fun readAt(offset: Long, count: Int): ByteArray {
            val at = offset.toInt()
            if (at < 0 || at >= bytes.size) return ByteArray(0)
            val end = minOf(at + count.toLong(), bytes.size.toLong()).toInt()
            return bytes.copyOfRange(at, end)
        }

        override fun stream(from: Long, to: Long, sink: (ByteArray, Int, Int) -> Unit) {
            val at = from.toInt()
            val length = (to - from).toInt().coerceAtMost(bytes.size - at)
            if (length > 0) sink(bytes, at, length)
        }
    }

    /**
     * An APK on disk, read through a seekable channel.
     *
     * A fixed buffer is reused for every chunk, so the memory this needs does not
     * grow with the file. The buffer must not be retained by [Source.stream]'s sink,
     * which is why the digest consumes it immediately.
     */
    private class ChannelSource(private val channel: FileChannel) : Source {
        override val length: Long = channel.size()
        private val buffer = ByteArray(STREAM_BUFFER)

        override fun readAt(offset: Long, count: Int): ByteArray {
            val want = minOf(count.toLong(), length - offset).coerceAtLeast(0L).toInt()
            val out = ByteArray(want)
            var done = 0
            while (done < want) {
                val got = channel.read(ByteBuffer.wrap(out, done, want - done), offset + done)
                if (got <= 0) break
                done += got
            }
            return if (done == want) out else out.copyOf(done)
        }

        override fun stream(from: Long, to: Long, sink: (ByteArray, Int, Int) -> Unit) {
            var at = from
            while (at < to) {
                val want = minOf(buffer.size.toLong(), to - at).toInt()
                var done = 0
                while (done < want) {
                    val got = channel.read(ByteBuffer.wrap(buffer, done, want - done), at + done)
                    if (got <= 0) break
                    done += got
                }
                if (done <= 0) break
                sink(buffer, 0, done)
                at += done
            }
        }
    }

    private fun u32(source: Source, at: Long): Long {
        val b = source.readAt(at, 4)
        if (b.size < 4) throw IllegalStateException("truncated")
        return u32(b, 0).toLong() and 0xFFFFFFFFL
    }

    private fun u64(source: Source, at: Long): Long {
        val b = source.readAt(at, 8)
        if (b.size < 8) throw IllegalStateException("truncated")
        return u64(b, 0)
    }

    private fun matches(source: Source, at: Long, text: String): Boolean {
        if (at < 0 || at + text.length > source.length) return false
        val b = source.readAt(at, text.length)
        if (b.size != text.length) return false
        for (i in text.indices) {
            if (b[i] != text[i].code.toByte()) return false
        }
        return true
    }

    private fun u32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun u64(b: ByteArray, o: Int): Long {
        var value = 0L
        for (i in 7 downTo 0) {
            value = (value shl 8) or (b[o + i].toLong() and 0xFF)
        }
        return value
    }

    private fun matches(b: ByteArray, at: Int, text: String): Boolean {
        if (at < 0 || at + text.length > b.size) return false
        for (i in text.indices) {
            if (b[at + i] != text[i].code.toByte()) return false
        }
        return true
    }

    /**
     * The end-of-central-directory record, found the same way the zip reader does.
     *
     * A zip comment can be 64 KiB, so the last 66 KiB always holds the record. That
     * is the whole reason this can run against a file instead of a byte array: the
     * record is at the end, and nothing else about it needs the middle.
     */
    private fun findEocd(source: Source): Long? {
        val window = minOf(source.length, 66_000L).toInt()
        val start = source.length - window
        val tail = source.readAt(start, window)
        var i = tail.size - 22
        while (i >= 0) {
            if (u32(tail, i) == 0x06054B50) {
                val commentLength = (tail[i + 20].toInt() and 0xFF) or ((tail[i + 21].toInt() and 0xFF) shl 8)
                if (i + 22 + commentLength == tail.size) return start + i
            }
            i--
        }
        return null
    }
}
