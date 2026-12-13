package com.oea.launcher.hns

import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the clone signing identity against the mistake that broke every clone
 * install on device: a stored key that is rejected on read, so a new identity is
 * minted for each build and the clone Android just installed is reported as
 * "signed by a different certificate".
 */
class OeaSigningIdentityTest {

    private fun tempDir(): File = Files.createTempDirectory("oea-signing").toFile().apply { deleteOnExit() }

    @Test
    fun aMatchingKeyAndCertificateCompareOnTheirPublicModulus() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val certificate = OeaSelfSignedCertificate.create(
            pair.public, pair.private, OeaHnsSigningIdentity.SUBJECT_CN, OeaHnsSigningIdentity.SUBJECT_O
        )
        // The old guard compared cert.publicKey.encoded (SPKI) with key.encoded
        // (PKCS#8) and therefore never matched, whatever the key pair was.
        assertFalse(certificate.publicKey.encoded.contentEquals(pair.private.encoded))
        assertTrue(
            OeaHnsSigningIdentity.publicMaterialsMatch(
                pair.private as RSAPrivateKey,
                certificate.publicKey as RSAPublicKey
            )
        )
    }

    @Test
    fun theStoredIdentitySurvivesAReloadInsteadOfBeingRegenerated() {
        val dir = tempDir()
        val created = OeaHnsSigningIdentity.loadOrCreate(dir)
        val reloaded = OeaHnsSigningIdentity.loadOrCreate(dir)
        val existing = OeaHnsSigningIdentity.existing(dir)
        assertNotNull(existing)
        assertEquals(
            OeaApkV2Signer.sha1(created.certificate.encoded),
            OeaApkV2Signer.sha1(reloaded.certificate.encoded)
        )
        assertEquals(
            OeaApkV2Signer.sha1(created.certificate.encoded),
            OeaApkV2Signer.sha1(existing!!.certificate.encoded)
        )
    }

    @Test
    fun aCheckNeverCreatesAnIdentity() {
        // hasCurrentSignature / existing must answer "unknown", not rotate the key.
        val dir = tempDir()
        assertNull(OeaHnsSigningIdentity.existing(dir))
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun aCorruptStoredFileIsNullRatherThanANewIdentity() {
        val dir = tempDir()
        OeaHnsSigningIdentity.loadOrCreate(dir)
        File(dir, "clone-signing.crt").writeBytes(byteArrayOf(1, 2, 3, 4))
        // The signer must not silently replace a key it cannot read.
        assertNull(OeaHnsSigningIdentity.existing(dir))
    }
}
