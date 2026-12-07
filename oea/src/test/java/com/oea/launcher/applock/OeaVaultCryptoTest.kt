package com.oea.launcher.applock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java.security.SecureRandom

/**
 * The vault's encryption.
 *
 * A vault that silently stores plain bytes is worse than no vault, because it invites
 * people to put things in it. These tests exercise the actual cipher and key derivation
 * that [OeaVault] uses, without Android, so the format is pinned: IV || ciphertext+tag,
 * AES-GCM, key from PBKDF2 over the PIN.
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

    /** The same layout `OeaVault.import` writes. */
    private fun seal(pin: String, salt: ByteArray, plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, derive(pin, salt), GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(plain)
    }

    private fun open(pin: String, salt: ByteArray, blob: ByteArray): ByteArray? = runCatching {
        val iv = blob.copyOfRange(0, 12)
        val body = blob.copyOfRange(12, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, derive(pin, salt), GCMParameterSpec(128, iv))
        cipher.doFinal(body)
    }.getOrNull()

    @Test fun aRoundTripReturnsTheOriginalBytes() {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val plain = "a private photo, in bytes".toByteArray()
        assertTrue(plain.contentEquals(open("1948", salt, seal("1948", salt, plain))))
    }

    @Test fun theWrongPinDoesNotDecrypt() {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val blob = seal("1948", salt, "secret".toByteArray())
        // GCM authenticates, so a wrong key fails rather than returning rubbish. That is
        // the property that matters: no silent garbage that looks like a picture.
        assertEquals(null, open("1949", salt, blob))
    }

    @Test fun aTamperedBlobDoesNotDecrypt() {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val blob = seal("1948", salt, "secret".toByteArray())
        // Flip one bit in the ciphertext: the tag must reject it.
        blob[14] = (blob[14].toInt() xor 1).toByte()
        assertEquals(null, open("1948", salt, blob))
    }

    @Test fun aTruncatedBlobDoesNotDecrypt() {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val blob = seal("1948", salt, "secret".toByteArray())
        assertEquals(null, open("1948", salt, blob.copyOfRange(0, 20)))
    }

    @Test fun theBlobDoesNotContainThePlaintext() {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val plain = "MEETING-AT-NOON-MARKER".toByteArray()
        val blob = seal("1948", salt, plain)
        assertFalse(String(blob, Charsets.ISO_8859_1).contains("MEETING-AT-NOON-MARKER"))
    }

    @Test fun aDifferentSaltGivesADifferentKeyForTheSamePin() {
        // This is why the salt is per device and stored: it is what stops one precomputed
        // table from covering every OEA vault in existence.
        val saltA = ByteArray(16) { 1 }
        val saltB = ByteArray(16) { 2 }
        val blob = seal("1948", saltA, "secret".toByteArray())
        assertEquals(null, open("1948", saltB, blob))
    }

    @Test fun theSameBytesEncryptedTwiceDiffer() {
        // A fresh IV per file. Reusing one under GCM is catastrophic, so this is pinned.
        val salt = ByteArray(16) { 7 }
        val plain = "same".toByteArray()
        val a = seal("1948", salt, plain)
        val b = seal("1948", salt, plain)
        assertNotEquals(a.toList(), b.toList())
    }

    @Test fun anEmptyFileStillRoundTrips() {
        // The vault refuses empty files, but the cipher must not be the thing that breaks
        // if that rule ever changes.
        val salt = ByteArray(16) { 3 }
        val blob = seal("1948", salt, ByteArray(0))
        assertEquals(0, open("1948", salt, blob)?.size)
    }

    @Test fun theStoredLengthIsLongerThanTheOriginal() {
        // 12-byte IV plus a 16-byte tag. The vault stores the encrypted length, and a
        // caller showing "N bytes on disk" must not be surprised by that.
        val salt = ByteArray(16) { 5 }
        val plain = ByteArray(100)
        assertEquals(100 + 12 + 16, seal("1948", salt, plain).size)
    }
}
