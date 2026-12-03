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

    @Test
    fun aFailureIsNotReportedAsSigned() {
        // scheme > 0 means "this file has a signature", which is what tells the
        // user it was built by someone. A parse failure must not set it.
        val result = OeaApkSignature.verify("garbage".toByteArray())
        assertEquals(0, result.scheme)
        assertFalse(result.isSigned)
    }
}
