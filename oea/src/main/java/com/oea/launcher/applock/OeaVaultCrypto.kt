package com.oea.launcher.applock

import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The vault's byte-level format, with no Android in it.
 *
 * Split out from [OeaVault] for one reason: this is the part that must not be wrong,
 * and code that imports `android.content.Context` cannot be run on a plain JVM. Here it
 * can be compiled and round-tripped against a file of any size, which is how the
 * streaming rewrite was checked before it touched a phone.
 *
 * ## Why the file is encrypted in chunks
 *
 * The obvious way to stream a large file through AES-GCM does not work, and the reason
 * is worth stating because it is not a implementation detail: **GCM decryption cannot
 * hand back plaintext until it has checked the tag at the very end.** Releasing
 * unauthenticated bytes would let a tampered file be read as if it were genuine. The
 * consequence is that a 180 MB video decrypts into 180 MB of heap no matter how
 * carefully the input is read — measured, not assumed: both `CipherInputStream` and a
 * manual `update` loop die at 48 MB of heap.
 *
 * So the file is sealed in 1 MiB chunks, each with its own tag and its own IV derived
 * from a base nonce and the chunk's position:
 *
 *     "OEAV" (4)  nonce (12)  [ chunk 0 plaintext + tag ]  [ chunk 1 … ]  [ empty end tag ]
 *
 * A chunk is verified the moment it is decrypted, so memory is bounded by the chunk and
 * not by the file. The position lives in the IV, so a chunk moved to another place
 * fails its tag; the empty end chunk makes truncation fail rather than quietly
 * returning a shorter file.
 *
 * ## The earlier format
 *
 * Vaults made before this change hold `IV || ciphertext || tag` in one piece. They are
 * still readable — the whole-file path is kept for them. Those files are small by
 * construction, because the old importer could not fit a large one in memory either,
 * which is the bug that produced this file.
 */
internal object OeaVaultCrypto {

    /** Size of one sealed chunk's plaintext. Memory per decrypt is this, not the file size. */
    const val CHUNK_BYTES = 1024 * 1024
    private const val TAG_BYTES = 16
    private const val TAG_BITS = TAG_BYTES * 8

    /**
     * Marks the chunked format, so an older single-block blob can still be recognised.
     *
     * Eight bytes rather than four: an older blob begins with a random 12-byte IV, and
     * the discriminator has to be something that IV cannot plausibly spell. Four bytes
     * would be a one-in-four-billion chance; eight is not a chance.
     */
    private val MAGIC = byteArrayOf(0x4F, 0x45, 0x41, 0x56, 0x41, 0x55, 0x4C, 0x54) // "OEAVAULT"
    private const val MAGIC_BYTES = 8
    private const val HEADER_BYTES = MAGIC_BYTES + 12

    /** How much of a file to move at once when reading. */
    private const val BUFFER = 64 * 1024

    /**
     * Encrypts [input] into [target] and returns the number of plaintext bytes.
     *
     * The bytes pass through [digest] on their way in, which is what lets the caller
     * verify the blob afterwards without keeping a copy of the plaintext.
     */
    fun encrypt(
        input: InputStream,
        target: File,
        key: SecretKeySpec,
        digest: MessageDigest
    ): Long {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        var plain = 0L
        var index = 0
        val buffer = ByteArray(CHUNK_BYTES)
        var filled = 0

        FileOutputStream(target).use { file ->
            file.write(MAGIC)
            file.write(nonce)
            try {
                while (true) {
                    val read = input.read(buffer, filled, buffer.size - filled)
                    if (read < 0) break
                    if (read == 0) continue
                    digest.update(buffer, 0, read)
                    filled += read
                    if (filled == buffer.size) {
                        file.write(seal(key, nonce, index, buffer, filled))
                        plain += filled
                        index++
                        filled = 0
                    }
                }
                if (filled > 0) {
                    file.write(seal(key, nonce, index, buffer, filled))
                    plain += filled
                    index++
                }
                // The end marker: a sealed empty chunk. Without it, cutting the last
                // chunk off would leave a file that decrypts to something shorter and
                // looks perfectly valid.
                file.write(seal(key, nonce, index, buffer, 0))
            } finally {
                input.close()
            }
        }
        if (plain == 0L) target.delete()
        return plain
    }

    /** One chunk's IV: the base nonce with this chunk's position in its last four bytes. */
    private fun ivFor(nonce: ByteArray, index: Int): ByteArray = nonce.clone().apply {
        this[8] = (index ushr 24).toByte()
        this[9] = (index ushr 16).toByte()
        this[10] = (index ushr 8).toByte()
        this[11] = index.toByte()
    }

    private fun seal(key: SecretKeySpec, nonce: ByteArray, index: Int, plain: ByteArray, length: Int): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, ivFor(nonce, index)))
        return cipher.doFinal(plain, 0, length)
    }

    /**
     * Decrypts [blob] into [sink].
     *
     * False means a tag did not verify, the file is truncated, or the read failed — and
     * the caller must treat whatever reached [sink] as untrustworthy. Every chunk is
     * checked before it is written, so a bad file is refused at the first altered byte
     * rather than after the whole thing has been handed over.
     */
    @Suppress("UNREACHABLE_CODE")
    fun decrypt(blob: File, key: SecretKeySpec, sink: OutputStream): Boolean {
        return try {
            FileInputStream(blob).use { raw ->
                val header = ByteArray(HEADER_BYTES)
                DataInputStream(raw).readFully(header)
                if (!header.copyOfRange(0, MAGIC_BYTES).contentEquals(MAGIC)) {
                    return decryptLegacy(blob, key, sink)
                }
                val nonce = header.copyOfRange(MAGIC_BYTES, HEADER_BYTES)
                // Every chunk is CHUNK_BYTES of plaintext except the last, so where one
                // ends follows from how much of the file is left: a full chunk when there
                // is more than one chunk's worth remaining, and otherwise everything but
                // the end marker that has to follow it.
                val total = blob.length()
                var position = HEADER_BYTES.toLong()
                var index = 0
                while (true) {
                    val remaining = total - position
                    if (remaining < TAG_BYTES) return false
                    if (remaining == TAG_BYTES.toLong()) {
                        val marker = ByteArray(TAG_BYTES)
                        DataInputStream(raw).readFully(marker)
                        return sealCheck(key, nonce, index, marker).isEmpty()
                    }
                    // A chunk is full only when there is a whole chunk *plus* the end
                    // marker still to come. Comparing against one chunk's worth alone
                    // gets this wrong for a file one byte short of the boundary: it
                    // would read a byte of the end marker as though it were data.
                    val want = if (remaining >= CHUNK_BYTES + 2 * TAG_BYTES) {
                        CHUNK_BYTES + TAG_BYTES
                    } else {
                        (remaining - TAG_BYTES).toInt()
                    }
                    if (want <= TAG_BYTES) return false
                    val sealed = ByteArray(want)
                    DataInputStream(raw).readFully(sealed)
                    val piece = sealCheck(key, nonce, index, sealed)
                    if (piece.isNotEmpty()) sink.write(piece)
                    position += want
                    index++
                }
                true
            }
        } catch (t: Throwable) {
            false
        }
    }

    /** Opens one sealed chunk, or throws when its tag does not verify. */
    private fun sealCheck(key: SecretKeySpec, nonce: ByteArray, index: Int, sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, ivFor(nonce, index)))
        return cipher.doFinal(sealed)
    }

    /**
     * The whole-file format used before chunking. Kept because a vault made by an
     * earlier build must still open.
     */
    private fun decryptLegacy(blob: File, key: SecretKeySpec, sink: OutputStream): Boolean {
        return try {
            FileInputStream(blob).use { raw ->
                val iv = ByteArray(12)
                DataInputStream(raw).readFully(iv)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
                val body = raw.readBytes()
                sink.write(cipher.doFinal(body))
                sink.flush()
                true
            }
        } catch (t: Throwable) {
            false
        }
    }

    /** SHA-256 of [blob]'s decrypted plaintext, or null when it cannot be read. */
    fun digestOfDecrypted(blob: File, key: SecretKeySpec): ByteArray? {
        val digest = MessageDigest.getInstance("SHA-256")
        return if (decrypt(blob, key, DigestSink(digest))) digest.digest() else null
    }

    /** A sink that only hashes. */
    private class DigestSink(private val digest: MessageDigest) : OutputStream() {
        override fun write(value: Int) = digest.update(value.toByte())
        override fun write(buffer: ByteArray, from: Int, length: Int) =
            digest.update(buffer, from, length)
    }

    /** True when [blob] is in the chunked format. Exposed for diagnostics and tests. */
    fun isChunked(blob: File): Boolean = try {
        FileInputStream(blob).use { raw ->
            val magic = ByteArray(MAGIC_BYTES)
            DataInputStream(raw).readFully(magic)
            magic.contentEquals(MAGIC)
        }
    } catch (t: Throwable) {
        false
    }
}
