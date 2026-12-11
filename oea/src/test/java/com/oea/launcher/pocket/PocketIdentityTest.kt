package com.oea.launcher.pocket

import com.oea.launcher.hns.OeaApkV2Signer
import com.oea.launcher.hns.OeaHnsSigningIdentity
import com.oea.launcher.miniapps.OeaApkSignature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * PocketIdentity's three promises: the original certificates come back from a
 * real signed APK, every path stays under `filesDir/pocket/`, and nothing is
 * ever written outside the instance root.
 *
 * The identity layer is the part of the pocket engine that must be right
 * before any app code runs: wrong certificates make signature-checking apps
 * die (the exact real-clone failure this engine exists to remove), and a path
 * that escapes the root is a write-anywhere bug inside OEA's own storage.
 */
class PocketIdentityTest {

    private fun tempDir(): File = Files.createTempDirectory("pocket-identity").toFile()

    /**
     * A minimal but *correctly addressed* zip: one central-directory record and
     * an end record whose central-directory offset really points at it.
     *
     * The signature tests' helper leaves that offset at zero, which is fine for
     * exercising refusals but cannot be signed — the signer requires an offset
     * inside the file. The signatures are written as hex bytes so this file
     * carries no control characters of its own.
     */
    private fun minimalZip(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x50, 0x4B, 0x01, 0x02))  // central-directory signature
        out.write(ByteArray(42))                        // one empty directory entry
        val cdOffset = 46
        out.write(byteArrayOf(0x50, 0x4B, 0x05, 0x06))  // end-record signature
        out.write(ByteArray(4))                         // disk numbers
        out.write(byteArrayOf(1, 0, 1, 0))              // one entry on this disk, one overall
        out.write(ByteArray(4))                         // directory size
        out.write(byteArrayOf(cdOffset.toByte(), 0, 0, 0))  // directory offset, little-endian
        out.write(ByteArray(2))                         // comment length
        return out.toByteArray()
    }

    @Test
    fun everyHostileIdStaysInsideThePocketRoot() {
        val filesDir = tempDir()
        val pocketRoot = File(filesDir, "pocket").canonicalFile
        val hostile = listOf(
            "../evil", "..", ".", "a/b", "a\\b", "/etc/passwd", "", "   ",
            "a..b", "..%2fescape", "x".repeat(200), " leading", "c1/trailing/"
        )
        for (id in hostile) {
            val root = PocketIdentities.instanceRoot(filesDir, id).canonicalFile
            assertTrue(
                "id='$id' escaped the pocket root: $root",
                root.path == pocketRoot.path ||
                    root.path.startsWith(pocketRoot.path + File.separator)
            )
            assertFalse("id='$id' produced a dotted path: $root", root.path.contains(".."))
        }
    }

    @Test
    fun aNormalRecordIdGivesTheDocumentedLayout() {
        val filesDir = tempDir()
        val root = PocketIdentities.instanceRoot(filesDir, "cabc123_x9")
        assertEquals(File(File(filesDir, "pocket"), "cabc123_x9"), root)

        val identity = PocketIdentities.build(
            filesDir, "cabc123_x9", "com.example.app", listOf(File(filesDir, "no-such.apk"))
        )
        assertEquals(File(root, "data"), identity.dataDir)
        assertEquals(File(root, "cache"), identity.cacheDir)
        assertEquals("com.example.app", identity.packageName)
        // A missing APK yields no identity rather than an invented one.
        assertFalse(identity.verified)
        assertTrue(identity.signingCerts.isEmpty())
    }

    @Test
    fun originalCertificatesComeBackFromASignedApk() {
        val filesDir = tempDir()
        val identity = OeaHnsSigningIdentity.create()
        val apk = File(filesDir, "sample.apk")
        apk.writeBytes(OeaApkV2Signer.sign(minimalZip(), identity).apk)

        val signer = PocketIdentities.signingCertsOf(apk)
        assertEquals(1, signer.certs.size)
        assertTrue(
            "the cert must be the source APK's, byte for byte",
            signer.certs[0].contentEquals(identity.certificate.encoded)
        )
        assertEquals(OeaApkSignature.verify(apk).fingerprint, signer.fingerprint)
        assertTrue(signer.fingerprint.isNotEmpty())

        // …and through build(), the path the pocket engine will actually call.
        val pocket = PocketIdentities.build(filesDir, "c1", "com.example.app", listOf(apk))
        assertTrue(pocket.verified)
        assertTrue(pocket.signingCerts[0].contentEquals(identity.certificate.encoded))
        assertEquals(signer.fingerprint, pocket.sourceFingerprint)
    }

    @Test
    fun anUnsignedApkGetsNoCertificatesRatherThanGuesses() {
        val filesDir = tempDir()
        val apk = File(filesDir, "plain.zip")
        apk.writeBytes(minimalZip())

        val signer = PocketIdentities.signingCertsOf(apk)
        assertTrue(signer.certs.isEmpty())
        assertEquals("", signer.fingerprint)
        assertFalse(PocketIdentities.build(filesDir, "c1", "com.example.app", listOf(apk)).verified)
    }

    @Test
    fun aTamperedApkLosesItsOwnIdentity() {
        val filesDir = tempDir()
        val apk = File(filesDir, "tampered.apk")
        val signed = OeaApkV2Signer.sign(minimalZip(), OeaHnsSigningIdentity.create()).apk
        // Flip one byte inside the first section — structure intact, digest not.
        signed[10] = (signed[10].toInt() xor 0x01).toByte()
        apk.writeBytes(signed)

        val result = OeaApkSignature.verify(apk)
        assertFalse(result.verified)
        val signer = PocketIdentities.signingCertsOf(apk)
        assertTrue(signer.certs.isEmpty())
        assertEquals("", signer.fingerprint)
    }

    @Test
    fun ensureDirsWritesOnlyUnderThePocketRoot() {
        val filesDir = tempDir()
        PocketIdentities.ensureDirs(filesDir, "../../escape")

        // Nothing exists at filesDir's top level except the pocket root itself.
        val top = filesDir.listFiles()!!.map { it.name }
        assertEquals(listOf("pocket"), top)

        val root = PocketIdentities.instanceRoot(filesDir, "../../escape")
        assertTrue(File(root, "data").isDirectory)
        assertTrue(File(root, "cache").isDirectory)
        // The instance dirs are inside the root, and the root is inside pocket/.
        val pocketRoot = File(filesDir, "pocket").canonicalFile
        assertTrue(root.canonicalFile.path.startsWith(pocketRoot.path + File.separator))
    }
}
