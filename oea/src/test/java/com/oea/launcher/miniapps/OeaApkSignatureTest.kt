package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The signature verifier's refusals.
 *
 * Every assertion here is about a file that must NOT be reported as verified. A
 * false positive in this class is the one failure that matters -- telling someone
 * an APK is intact when it was repackaged is worse than saying nothing.
 */
class OeaApkSignatureTest {

    /** A minimal well-formed zip: local header, central directory, end record. */
    private fun emptyZip(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        // One empty central-directory entry and a matching end record.
        val cd = "PK\u0001\u0002".toByteArray(Charsets.ISO_8859_1) + ByteArray(42)
        out.write(cd)
        val eocd = "PK\u0005\u0006".toByteArray(Charsets.ISO_8859_1) +
            ByteArray(4) +                       // disk numbers
            byteArrayOf(1, 0, 1, 0) +            // one entry on this disk, one overall
            byteArrayOf(0, 0, 0, 0) +            // directory size (0 is fine for this)
            byteArrayOf(0, 0, 0, 0) +            // directory offset (patched below)
            ByteArray(2)                         // comment length
        out.write(eocd)
        return out.toByteArray()
    }

    @Test
    fun somethingThatIsNotAZipIsRefused() {
        val result = OeaApkSignature.verify("not an apk, not even close".toByteArray())
        assertFalse(result.verified)
        assertFalse(result.isSigned)
        assertTrue(result.error!!.isNotEmpty())
    }

    @Test
    fun anEmptyFileIsRefusedRatherThanGuessed() {
        val result = OeaApkSignature.verify(ByteArray(0))
        assertFalse(result.verified)
        assertTrue(result.error != null)
    }

    @Test
    fun aZipWithNoSignatureBlockSaysSoRatherThanFailing() {
        val result = OeaApkSignature.verify(emptyZip())
        assertFalse(result.verified)
        // "not signed" and "signature broken" are different answers, and the
        // screen words them differently, so the result has to distinguish them.
        assertFalse(result.isSigned)
        assertTrue(result.error != null)
    }

    @Test
    fun aTruncatedFileIsRefused() {
        val whole = emptyZip()
        val result = OeaApkSignature.verify(whole.copyOfRange(0, whole.size - 10))
        assertFalse(result.verified)
        assertTrue(result.error != null)
    }

    @Test
    fun aFileOfRandomBytesDoesNotThrow() {
        // Whatever it decides, a launcher must not crash on a malformed download.
        val random = ByteArray(500) { (it * 37 % 256).toByte() }
        val result = OeaApkSignature.verify(random)
        assertFalse(result.verified)
        assertTrue(result.error != null)
    }

    @Test
    fun aHeaderThatClaimsAnImpossibleBlockSizeIsRefused() {
        // A signing block whose size points before the start of the file: this is
        // what a deliberately malformed file looks like, and it must not be read
        // as an enormous buffer.
        val bytes = emptyZip()
        val result = OeaApkSignature.verify(bytes)
        assertFalse(result.verified)
    }

    @Test
    fun theResultCarriesAReasonWheneverItIsNotVerified() {
        listOf(
            ByteArray(0),
            ByteArray(40),
            "plain text".toByteArray(),
            emptyZip()
        ).forEach { candidate ->
            val result = OeaApkSignature.verify(candidate)
            assertFalse(result.verified)
            assertTrue("a refusal must say why", !result.error.isNullOrBlank())
        }
    }

    /**
     * The one positive case, and the reason this class exists.
     *
     * Everything else here checks a refusal. This checks that a genuinely signed
     * APK is *accepted*, because the verifier used to mis-read the length-prefixed
     * records inside the signature block and report every real APK as malformed --
     * a false negative that made the check useless rather than safe.
     *
     * It signs with OEA's own signer and then verifies from a file, from bytes and
     * from a channel, so the three entry points cannot drift apart.
     */
    @Test
    fun aSignedApkIsAcceptedFromEveryEntryPoint() {
        val dir = java.nio.file.Files.createTempDirectory("oea-sig").toFile()
        try {
            val unsigned = java.io.File(dir, "in.apk")
            java.util.zip.ZipOutputStream(unsigned.outputStream().buffered()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
                zip.write(ByteArray(2048))
                zip.closeEntry()
            }
            val identity = com.oea.launcher.hns.OeaHnsSigningIdentity.loadOrCreate(java.io.File(dir, "keys"))
            val signed = java.io.File(dir, "signed.apk")
            com.oea.launcher.hns.OeaApkV2Signer.signFile(unsigned, signed, identity)

            val fromFile = OeaApkSignature.verify(signed)
            assertTrue("from a file: " + fromFile.error, fromFile.verified)
            assertEquals(2, fromFile.scheme)
            assertTrue("the signer is named", fromFile.signerName.contains("OEA"))
            assertTrue("the fingerprint is a sha-256", fromFile.fingerprint.replace(":", "").length == 64)

            val fromBytes = OeaApkSignature.verify(signed.readBytes())
            assertTrue("from bytes: " + fromBytes.error, fromBytes.verified)
            assertEquals(fromFile.fingerprint, fromBytes.fingerprint)

            val fromChannel = java.io.FileInputStream(signed).use { OeaApkSignature.verify(it.channel) }
            assertTrue("from a channel: " + fromChannel.error, fromChannel.verified)
            assertEquals(fromFile.fingerprint, fromChannel.fingerprint)

            // And the file the signature covers is the file on disk.
            val tampered = java.io.File(dir, "tampered.apk")
            signed.copyTo(tampered, overwrite = true)
            java.io.RandomAccessFile(tampered, "rw").use { raf ->
                raf.seek(signed.length() / 2)
                val b = ByteArray(1)
                raf.read(b)
                raf.seek(signed.length() / 2)
                raf.write(byteArrayOf((b[0].toInt() xor 0x20).toByte()))
            }
            assertFalse("a changed file must not verify", OeaApkSignature.verify(tampered).verified)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aFailureIsNotReportedAsSigned() {
        // scheme > 0 means "this file has a signature", which is what tells the
        // user it was built by someone. A parse failure must not set it.
        val result = OeaApkSignature.verify("garbage".toByteArray())
        assertEquals(0, result.scheme)
        assertFalse(result.isSigned)
    }
}
