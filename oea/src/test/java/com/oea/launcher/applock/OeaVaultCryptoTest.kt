package com.oea.launcher.applock

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The vault's encryption, exercised through the object the vault actually calls.
 *
 * A vault that silently stores plain bytes is worse than no vault, because it invites
 * people to put things in it. These tests pin the format [OeaVaultCrypto] writes, and
 * they run on a plain JVM — which is the reason the cipher lives in its own file with
 * no Android in it.
 *
 * They also pin the property that produced the chunked format: a file much larger than
 * the heap must still encrypt and decrypt, because AES-GCM will not release plaintext
 * until its tag is checked and a single block would hold the whole file in memory.
 */
class OeaVaultCryptoTest {

    private val iterations = 60_000

    private fun derive(pin: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
        val raw = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(raw, "AES")
    }

    private fun key(): SecretKeySpec = SecretKeySpec(ByteArray(32) { (it * 7 + 3).toByte() }, "AES")

    private fun temp(name: String): File =
        File(Files.createTempDirectory("oea-vault").toFile(), name)

    /** Encrypts [plain] and returns the blob, the way [OeaVault.import] does. */
    private fun seal(plain: ByteArray, target: File = temp("blob.bin")): Pair<File, ByteArray> {
        val digest = MessageDigest.getInstance("SHA-256")
        val count = OeaVaultCrypto.encrypt(ByteArrayInputStream(plain), target, key(), digest)
        return target to digest.digest().also { assertEquals(plain.size.toLong(), count) }
    }

    private fun open(blob: File): ByteArray? {
        val out = ByteArrayOutputStream()
        return if (OeaVaultCrypto.decrypt(blob, key(), out)) out.toByteArray() else null
    }

    private fun plain(size: Int): ByteArray = ByteArray(size) { (it * 31).toByte() }

    @Test fun aRoundTripReturnsTheOriginalBytes() {
        val source = plain(500_000)
        val (blob, _) = seal(source)
        assertArrayEquals(source, open(blob))
    }

    @Test fun aFileLargerThanTheHeapStillRoundTrips() {
        // 9 MiB in a chunked format: nine chunks, so the decryptor has to get the
        // boundaries right as well as the cipher.
        val source = plain(9 * 1024 * 1024)
        val (blob, _) = seal(source)
        assertTrue(OeaVaultCrypto.isChunked(blob))
        assertArrayEquals(source, open(blob))
    }

    @Test fun aRoundTripWorksAtEveryChunkBoundary() {
        // One byte either side of a boundary, and exactly on it, are the cases a chunked
        // reader gets wrong: a short final chunk that is not the end marker.
        for (size in intArrayOf(1, OeaVaultCrypto.CHUNK_BYTES - 1, OeaVaultCrypto.CHUNK_BYTES,
                 OeaVaultCrypto.CHUNK_BYTES + 1, 2 * OeaVaultCrypto.CHUNK_BYTES)) {
            val source = plain(size)
            val (blob, _) = seal(source, temp("blob-$size.bin"))
            assertArrayEquals("size $size", source, open(blob))
        }
    }

    @Test fun theWrongPinDoesNotDecrypt() {
        val source = plain(4096)
        val (blob, _) = seal(source)
        val out = ByteArrayOutputStream()
        // GCM authenticates, so a wrong key fails rather than returning rubbish. That is
        // the property that matters: no silent garbage that looks like a picture.
        assertFalse(OeaVaultCrypto.decrypt(blob, derive("1949", ByteArray(16) { 1 }), out))
    }

    @Test fun aTamperedBlobDoesNotDecrypt() {
        val source = plain(4096)
        val (blob, _) = seal(source)
        // Flip one bit in the middle of the ciphertext: the tag must reject it.
        java.io.RandomAccessFile(blob, "rw").use { raf ->
            raf.seek(raf.length() / 2)
            raf.write(raf.read() xor 1)
        }
        assertNull(open(blob))
    }

    @Test fun aTruncatedBlobDoesNotDecrypt() {
        val source = plain(3 * 1024 * 1024)
        val (blob, _) = seal(source)
        // Losing the end marker must be refusal, not a shorter file that looks complete.
        val cut = temp("cut.bin").apply {
            blob.inputStream().use { input -> outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var left = blob.length() - 40
                while (left > 0) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    left -= read
                }
            } }
        }
        assertNull(open(cut))
    }

    @Test fun theBlobDoesNotContainThePlaintext() {
        val marker = "MEETING-AT-NOON-MARKER".toByteArray()
        val (blob, _) = seal(marker)
        assertFalse(String(blob.readBytes(), Charsets.ISO_8859_1).contains("MEETING-AT-NOON-MARKER"))
    }

    @Test fun theSameBytesEncryptedTwiceDiffer() {
        // A fresh nonce per file. Reusing one under GCM is catastrophic, so this is pinned.
        val source = plain(2048)
        val (a, _) = seal(source, temp("a.bin"))
        val (b, _) = seal(source, temp("b.bin"))
        assertNotEquals(a.readBytes().toList(), b.readBytes().toList())
    }

    @Test fun anEmptyInputWritesNoBlob() {
        // The vault refuses empty files before it gets here, and the cipher agrees:
        // there is nothing to seal, so no file is left behind for the index to describe.
        val target = temp("empty.bin")
        val count = OeaVaultCrypto.encrypt(
            ByteArrayInputStream(ByteArray(0)), target, key(), MessageDigest.getInstance("SHA-256")
        )
        assertEquals(0L, count)
        assertFalse(target.exists())
    }

    @Test fun theStoredLengthIsLongerThanTheOriginal() {
        // Header, one tag per chunk, and the end marker. A caller showing "N bytes on
        // disk" must not be surprised by that.
        val source = plain(100)
        val (blob, _) = seal(source)
        assertEquals(20 + 100 + 16 + 16, blob.length())
    }

    @Test fun theReadBackDigestMatchesThePlaintext() {
        // This is the check that stands between "the original is deleted" and nothing.
        val source = plain(2 * 1024 * 1024)
        val target = temp("digest.bin")
        val digest = MessageDigest.getInstance("SHA-256")
        OeaVaultCrypto.encrypt(ByteArrayInputStream(source), target, key(), digest)
        assertArrayEquals(digest.digest(), OeaVaultCrypto.digestOfDecrypted(target, key()))
    }

    @Test fun aBlobFromAnEarlierBuildStillOpens() {
        // The format before chunking: IV || ciphertext || tag, no header. A vault made
        // last year has to keep working, so this is written by hand rather than through
        // the object under test.
        val salt = ByteArray(16) { 5 }
        val source = plain(300_000)
        val iv = ByteArray(12) { (it * 3).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, derive("1948", salt), GCMParameterSpec(128, iv))
        val blob = temp("legacy.bin").apply { writeBytes(iv + cipher.doFinal(source)) }

        assertFalse(OeaVaultCrypto.isChunked(blob))
        val out = ByteArrayOutputStream()
        assertTrue(OeaVaultCrypto.decrypt(blob, derive("1948", salt), out))
        assertArrayEquals(source, out.toByteArray())
    }

    @Test fun aDifferentSaltGivesADifferentKeyForTheSamePin() {
        // This is why the salt is per device and stored: it is what stops one precomputed
        // table from covering every OEA vault in existence.
        val saltA = ByteArray(16) { 1 }
        val saltB = ByteArray(16) { 2 }
        val source = plain(2048)
        val target = temp("salt.bin")
        OeaVaultCrypto.encrypt(ByteArrayInputStream(source), target, derive("1948", saltA), MessageDigest.getInstance("SHA-256"))
        val out = ByteArrayOutputStream()
        assertFalse(OeaVaultCrypto.decrypt(target, derive("1948", saltB), out))
    }
}
