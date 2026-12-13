package com.oea.launcher.hns

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * APK Signature Scheme v2 signing, written out here rather than borrowed.
 *
 * Why this exists
 * ---------------
 * An H&S clone is a real APK and Android will not install an unsigned one. The
 * clone also has to keep being updatable: an app signed with a different key
 * than the one already installed cannot be installed over it. So every clone is
 * signed with a key OEA generates once and keeps, and re-cloning the same app
 * then replaces cleanly instead of failing with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`.
 *
 * The format
 * ----------
 * An "APK Signing Block" is inserted immediately before the ZIP Central Directory:
 *
 *     [size: u64][pairs…][size: u64]["APK Sig Block 42"]
 *
 * Each pair is `[len: u64][id: u32][value]`, and the v2 pair has id `0x7109871a`.
 * Its value is a nest of length-prefixed sequences: signers → signer → signed
 * data (digests + certificates) and signatures, plus the public key.
 *
 * The digest is the part that is easy to get wrong and impossible to debug on a
 * phone. The archive is split into three sections — everything before the block,
 * the central directory, and the end record — each hashed in 1 MiB chunks with a
 * `0xa5` prefix, and the chunk digests hashed again behind a `0x5a` prefix and a
 * chunk count. Hashing the sections whole instead produces a signature Android
 * rejects with `INSTALL_PARSE_FAILED_NO_CERTIFICATES` and no further detail.
 *
 * The end record is digested with its central-directory offset rewritten to
 * point at the signing block — the offset it had before the block existed. At
 * verification the verifier finds the block, rewrites that field in its own copy,
 * and digests the same bytes. Without this the digest could never be stable,
 * because inserting the block moves the central directory.
 *
 * Pure JVM: no Android imports, so a signed APK can be produced and re-verified
 * by `OeaApkSignature.verify` in a plain unit test.
 */
internal object OeaApkV2Signer {

    /** The v2 signature block pair id. */
    const val V2_ID = 0x7109871AL
    private const val MAGIC = "APK Sig Block 42"

    /**
     * `RSASSA-PKCS1-v1_5 with SHA2-256 digest`. Chosen over the PSS variants
     * because every Android release from 7.0 verifies it, and because the key is
     * OEA's own — there is no legacy key format to honour.
     */
    const val ALGORITHM_RSA_PKCS1_SHA256 = 0x0103
    private const val HASH = "SHA-256"

    /** The chunk size the spec fixes: 1 MiB. */
    private const val CHUNK_SIZE = 1024 * 1024
    private const val CHUNK_PREFIX = 0xA5
    private const val DIGEST_PREFIX = 0x5A

    /** The identity a clone is signed with. Persisted; see [OeaHnsSigningIdentity]. */
    class Identity(val privateKey: PrivateKey, val certificate: X509Certificate)

    /** How the signing went, with enough detail to show the user. */
    data class Outcome(
        val apk: ByteArray,
        val signerSha1: String,
        val signerSha256: String,
        /** Set when the signed APK was written to disk rather than held in memory. */
        val file: File? = null
    )

    /**
     * Signs an already-rebuilt ZIP held in memory. [apk] must have no signing block
     * of its own.
     *
     * The cloner does not use this — it calls [signFile], because a large app does not
     * fit in the heap three times over. This form is kept as the readable reference
     * for the streaming one: same digest, same block, only the plumbing differs, and
     * a fixture small enough to hold in memory can be checked against both.
     */
    fun sign(apk: ByteArray, identity: Identity): Outcome {
        val eocd = findEocd(apk)
            ?: throw IllegalArgumentException("the archive has no end record")
        val cdOffset = u32(apk, eocd + 16).toInt()
        require(cdOffset in 32..apk.size) { "the central directory offset is outside the file" }
        // An APK that already carries a block cannot be signed again without
        // removing it first: the digests would cover the old block's bytes.
        require(cdOffset < 24 || !matches(apk, cdOffset - 16, MAGIC)) {
            "this archive already carries an APK Signing Block"
        }

        val contentDigest = contentDigests(apk, cdOffset, eocd)
        val signedData = buildSignedData(ALGORITHM_RSA_PKCS1_SHA256, contentDigest, identity.certificate)

        val signatureBytes = Signature.getInstance("SHA256withRSA").run {
            initSign(identity.privateKey)
            update(signedData)
            sign()
        }

        val v2Value = buildV2Value(signedData, ALGORITHM_RSA_PKCS1_SHA256, signatureBytes, identity)
        val block = buildBlock(v2Value)

        val out = ByteArrayOutputStream(apk.size + block.size)
        out.write(apk, 0, cdOffset)
        out.write(block)
        out.write(apk, cdOffset, apk.size - cdOffset)
        val signed = out.toByteArray()

        // The end record now has to point past the block at the central directory.
        val newCdOffset = cdOffset + block.size
        val patchedEocd = signed.size - (apk.size - eocd)
        writeInt32(signed, patchedEocd + 16, newCdOffset)
        return Outcome(signed, sha1(identity.certificate.encoded), sha256(identity.certificate.encoded))
    }

    /**
     * Signs [source] into [target] without loading either into memory.
     *
     * Same format as [sign], same digest, same block — only the plumbing differs.
     * A 78 MB APK used to need three copies of itself in the heap; this needs a
     * 1 MiB buffer.
     */
    fun signFile(source: File, target: File, identity: Identity): Outcome {
        RandomAccessFile(source, "r").use { raf ->
            val length = raf.length()
            require(length >= 22) { "the archive is too short to be a ZIP" }
            val eocd = findEocdInFile(raf, length)
            require(eocd >= 0) { "the archive has no end record" }
            val cdOffset = readInt32At(raf, eocd + 16).toLong()
            require(cdOffset in 32..length) { "the central directory offset is outside the file" }
            require(cdOffset < 24 || !magicAt(raf, cdOffset - 16)) {
                "this archive already carries an APK Signing Block"
            }

            val contentDigest = contentDigestsFile(raf, cdOffset, eocd, length)
            val signedData = buildSignedData(ALGORITHM_RSA_PKCS1_SHA256, contentDigest, identity.certificate)
            val signatureBytes = Signature.getInstance("SHA256withRSA").run {
                initSign(identity.privateKey)
                update(signedData)
                sign()
            }
            val v2Value = buildV2Value(signedData, ALGORITHM_RSA_PKCS1_SHA256, signatureBytes, identity)
            val block = buildBlock(v2Value)

            FileOutputStream(target).use { out ->
                copyRange(raf, 0, cdOffset, out)
                out.write(block)
                copyRange(raf, cdOffset, eocd, out)
                // The end record keeps its comment, but its central-directory offset
                // must now point past the block.
                val tail = ByteArray((length - eocd).toInt())
                raf.seek(eocd)
                raf.readFully(tail)
                writeInt32(tail, 16, (cdOffset + block.size).toInt())
                out.write(tail)
            }
        }
        return Outcome(
            apk = ByteArray(0),
            signerSha1 = sha1(identity.certificate.encoded),
            signerSha256 = sha256(identity.certificate.encoded),
            file = target
        )
    }

    private fun findEocdInFile(raf: RandomAccessFile, length: Long): Long {
        // The end record is at most 22 bytes plus a 64 KiB comment.
        val window = minOf(length, 22L + 65_536L).toInt()
        val buffer = ByteArray(window)
        raf.seek(length - window)
        raf.readFully(buffer)
        var at = window - 22
        while (at >= 0) {
            if (buffer[at] == 0x50.toByte() && buffer[at + 1] == 0x4B.toByte() &&
                buffer[at + 2] == 0x05.toByte() && buffer[at + 3] == 0x06.toByte()
            ) {
                val comment = (buffer[at + 20].toInt() and 0xFF) or
                    ((buffer[at + 21].toInt() and 0xFF) shl 8)
                if (at + 22 + comment == window) return length - window + at
            }
            at--
        }
        return -1L
    }

    private fun readInt32At(raf: RandomAccessFile, at: Long): Int {
        val b = ByteArray(4)
        raf.seek(at)
        raf.readFully(b)
        return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or
            ((b[2].toInt() and 0xFF) shl 16) or ((b[3].toInt() and 0xFF) shl 24)
    }

    private fun magicAt(raf: RandomAccessFile, at: Long): Boolean {
        val b = ByteArray(16)
        raf.seek(at)
        raf.readFully(b)
        return String(b, Charsets.ISO_8859_1) == MAGIC
    }

    private fun copyRange(raf: RandomAccessFile, from: Long, to: Long, out: OutputStream) {
        raf.seek(from)
        val buffer = ByteArray(CHUNK_SIZE)
        var remaining = to - from
        while (remaining > 0) {
            val read = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) throw IllegalStateException("the archive ended early")
            out.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun contentDigestsFile(raf: RandomAccessFile, cdOffset: Long, eocd: Long, length: Long): ByteArray {
        val chunks = ArrayList<ByteArray>()
        chunks += sectionChunksFile(raf, 0, cdOffset)
        chunks += sectionChunksFile(raf, cdOffset, eocd)
        val tail = ByteArray((length - eocd).toInt())
        raf.seek(eocd)
        raf.readFully(tail)
        writeInt32(tail, 16, cdOffset.toInt())
        chunks += sectionChunks(tail, 0, tail.size)
        return digestOfChunks(chunks)
    }

    /** [sectionChunks] for a section that is still on disk. */
    private fun sectionChunksFile(raf: RandomAccessFile, from: Long, to: Long): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        raf.seek(from)
        val buffer = ByteArray(CHUNK_SIZE)
        var remaining = to - from
        val prefix = ByteArray(5)
        while (remaining > 0) {
            val read = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) throw IllegalStateException("the archive ended early")
            val md = MessageDigest.getInstance(HASH)
            prefix[0] = CHUNK_PREFIX.toByte()
            writeInt32(prefix, 1, read)
            md.update(prefix)
            md.update(buffer, 0, read)
            out += md.digest()
            remaining -= read
        }
        return out
    }

    // ------------------------------------------------------------ content digest

    /**
     * The value the spec calls the "APK content digest" and stores in the signed
     * data: one digest over every chunk of every section, in order.
     */
    private fun contentDigests(apk: ByteArray, cdOffset: Int, eocd: Int): ByteArray {
        // One digest over every chunk of every section, not one digest per section.
        // Android counts the chunks of the whole file and hashes that count once,
        // against the concatenation of all the chunk digests in order. Producing
        // three separate digests instead gives a 96-byte value where Android
        // compares a 32-byte one, and every install is rejected with "SHA-256
        // digest of contents did not verify".
        val chunks = ArrayList<ByteArray>()
        chunks += sectionChunks(apk, 0, cdOffset)
        chunks += sectionChunks(apk, cdOffset, eocd)
        // The end record, with the central-directory offset set to the offset the
        // signing block will occupy. The block is not in the file yet, so that is
        // simply where the central directory starts right now.
        val tail = apk.copyOfRange(eocd, apk.size)
        writeInt32(tail, 16, cdOffset)
        chunks += sectionChunks(tail, 0, tail.size)

        return digestOfChunks(chunks)
    }

    /** 0x5a, the chunk count, then every chunk digest in order. */
    internal fun digestOfChunks(chunks: List<ByteArray>): ByteArray {
        val md = MessageDigest.getInstance(HASH)
        md.update(DIGEST_PREFIX.toByte())
        val count = ByteArray(4)
        writeInt32(count, 0, chunks.size)
        md.update(count)
        for (chunk in chunks) md.update(chunk)
        return md.digest()
    }

    /** The digest of each 1 MiB chunk of one section, in order. */
    internal fun sectionChunks(bytes: ByteArray, from: Int, to: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var at = from
        val prefix = ByteArray(5)
        while (at < to) {
            val end = minOf(at + CHUNK_SIZE, to)
            val md = MessageDigest.getInstance(HASH)
            // 0xa5, then this chunk's own length as a little-endian uint32, then its
            // bytes. The length is part of what Android hashes; leaving it out makes
            // every digest disagree with the one in the block.
            prefix[0] = CHUNK_PREFIX.toByte()
            writeInt32(prefix, 1, end - at)
            md.update(prefix)
            md.update(bytes, at, end - at)
            out += md.digest()
            at = end
        }
        return out
    }

    private fun writeInt32(target: ByteArray, at: Int, value: Int) {
        target[at] = (value and 0xFF).toByte()
        target[at + 1] = ((value shr 8) and 0xFF).toByte()
        target[at + 2] = ((value shr 16) and 0xFF).toByte()
        target[at + 3] = ((value shr 24) and 0xFF).toByte()
    }

    // ------------------------------------------------------------ v2 structure

    private fun buildSignedData(
        algorithmId: Int,
        contentDigest: ByteArray,
        certificate: X509Certificate
    ): ByteArray {
        // Three levels for the digests, and the middle one is the one that is easy to
        // drop: the field is a length-prefixed sequence of length-prefixed records, and
        // each record is an algorithm id followed by a length-prefixed digest. Writing
        // the sequence around an unwrapped record produces a block Android refuses with
        // "does not start with a length-prefixed field".
        val digestRecord = prefixed(algorithmId, contentDigest)
        val digests = prefixed(digestRecord)
        val certificates = prefixed(certificate.encoded)
        val attributes = ByteArray(0)

        val body = ByteArrayOutputStream()
        writePrefixed(body, digests)
        writePrefixed(body, certificates)
        writePrefixed(body, attributes)
        return body.toByteArray()
    }

    private fun buildV2Value(
        signedData: ByteArray,
        algorithmId: Int,
        signature: ByteArray,
        identity: Identity
    ): ByteArray {
        // Same shape as the digests: a length-prefixed sequence of length-prefixed
        // records, each record being an algorithm id plus a length-prefixed signature.
        val signatureRecord = prefixed(algorithmId, signature)
        val signatures = prefixed(signatureRecord)
        val publicKey = identity.certificate.publicKey.encoded

        val signer = ByteArrayOutputStream()
        writePrefixed(signer, signedData)
        writePrefixed(signer, signatures)
        writePrefixed(signer, publicKey)

        // Two levels, not one: the value is a length-prefixed *sequence of*
        // signers, and each signer is itself length-prefixed. Writing only the
        // inner prefix produces a block every verifier rejects as malformed.
        val signers = ByteArrayOutputStream()
        writePrefixed(signers, signer.toByteArray())
        val outer = ByteArrayOutputStream()
        writePrefixed(outer, signers.toByteArray())
        return outer.toByteArray()
    }

    private fun buildBlock(v2Value: ByteArray): ByteArray {
        val pair = ByteArrayOutputStream()
        writeInt64(pair, (4 + v2Value.size).toLong())
        writeInt32(pair, V2_ID.toInt())
        pair.write(v2Value)

        val pairs = pair.toByteArray()
        val blockSize = pairs.size + 8 + MAGIC.length

        val out = ByteArrayOutputStream(8 + blockSize)
        writeInt64(out, blockSize.toLong())
        out.write(pairs)
        writeInt64(out, blockSize.toLong())
        out.write(MAGIC.toByteArray(Charsets.ISO_8859_1))
        return out.toByteArray()
    }

    // ------------------------------------------------------------ byte writers

    private fun prefixed(algorithmId: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeInt32(out, algorithmId)
        writePrefixed(out, payload)
        return out.toByteArray()
    }

    private fun prefixed(value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writePrefixed(out, value)
        return out.toByteArray()
    }

    private fun writePrefixed(out: ByteArrayOutputStream, value: ByteArray) {
        writeInt32(out, value.size)
        out.write(value)
    }

    private fun writeInt32(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write((value shr 16) and 0xFF)
        out.write((value shr 24) and 0xFF)
    }

    private fun writeInt64(out: ByteArrayOutputStream, value: Long) {
        for (i in 0 until 8) out.write(((value shr (8 * i)) and 0xFF).toInt())
    }

    // ------------------------------------------------------------ fingerprints

    /** The SHA-1 a Google Cloud OAuth client is registered against, `AA:BB:…`. */
    fun sha1(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString(":") { "%02X".format(it) }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(":") { "%02X".format(it) }

    // ------------------------------------------------------------ zip helpers

    private fun findEocd(b: ByteArray): Int? {
        var i = b.size - 22
        while (i >= 0) {
            if (u32(b, i) == 0x06054B50L) {
                val commentLength = (b[i + 20].toInt() and 0xFF) or ((b[i + 21].toInt() and 0xFF) shl 8)
                if (i + 22 + commentLength == b.size) return i
            }
            i--
        }
        return null
    }

    private fun matches(b: ByteArray, at: Int, text: String): Boolean {
        if (at < 0 || at + text.length > b.size) return false
        for (i in text.indices) if (b[at + i] != text[i].code.toByte()) return false
        return true
    }

    private fun u32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)
}

/**
 * The key every H&S clone is signed with.
 *
 * Generated once, kept in app-private storage, and reused forever: two clones of
 * the same app signed with different keys could not replace one another, and
 * Android would refuse the update with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`.
 */
internal object OeaHnsSigningIdentity {

    private const val KEY_FILE = "clone-signing.key"
    private const val CERT_FILE = "clone-signing.crt"

    const val SUBJECT_CN = "OEA H&S Clone"
    const val SUBJECT_O = "OEA"

    /**
     * The identity already on disk, or null — never generates one.
     *
     * Verification paths use this. [loadOrCreate] is right for signing, but a
     * failed read during a check would mint a new key and then report every
     * correctly signed clone as foreign.
     */
    fun existing(dir: java.io.File): OeaApkV2Signer.Identity? {
        val keyFile = java.io.File(dir, KEY_FILE)
        val certFile = java.io.File(dir, CERT_FILE)
        if (!keyFile.isFile || !certFile.isFile) return null
        return runCatching {
            val key = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(certFile.inputStream()) as X509Certificate
            // Compare the PUBLIC halves. `cert.publicKey.encoded` is a
            // SubjectPublicKeyInfo and `key.encoded` is a PKCS#8 PrivateKeyInfo;
            // those two encodings are never byte-equal, even for a perfect pair.
            // The old comparison therefore rejected every stored key and minted a
            // new signing identity on every call — which is what made a clone that
            // Android had just installed report "signed by a different
            // certificate", and why uninstalling never helped.
            val matches = runCatching { publicMaterialsMatch(key as java.security.interfaces.RSAPrivateKey, cert.publicKey) }
                .getOrDefault(false)
            if (matches) OeaApkV2Signer.Identity(key, cert) else null
        }.getOrNull()
    }

    /** True when [certificate] carries the public half of [privateKey]. */
    internal fun publicMaterialsMatch(
        privateKey: java.security.interfaces.RSAPrivateKey,
        publicKey: java.security.PublicKey
    ): Boolean {
        val rsa = publicKey as? java.security.interfaces.RSAPublicKey ?: return false
        return rsa.modulus == privateKey.modulus
    }

    /** Loads the identity from [dir], creating it on first use. Signing only. */
    fun loadOrCreate(dir: java.io.File): OeaApkV2Signer.Identity {
        existing(dir)?.let { return it }
        val created = create()
        dir.mkdirs()
        val keyFile = java.io.File(dir, KEY_FILE)
        val certFile = java.io.File(dir, CERT_FILE)
        keyFile.writeBytes(created.privateKey.encoded)
        certFile.writeBytes(created.certificate.encoded)
        keyFile.setReadable(false, false)
        keyFile.setReadable(true, true)
        keyFile.setWritable(false, false)
        keyFile.setWritable(true, true)
        return created
    }

    /** Generates a fresh RSA-2048 key and a self-signed certificate for it. */
    fun create(): OeaApkV2Signer.Identity {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val keyPair = generator.generateKeyPair()
        val certificate = OeaSelfSignedCertificate.create(
            keyPair.public, keyPair.private, SUBJECT_CN, SUBJECT_O
        )
        return OeaApkV2Signer.Identity(keyPair.private, certificate)
    }
}

/**
 * A minimal DER X.509 v3 self-signed certificate.
 *
 * Only what a verifier needs: a subject, a validity window, the public key, and a
 * signature over all of it. It is a real certificate — `CertificateFactory` parses
 * it and Android's signature verification accepts it — it is simply not issued by
 * anyone, because "is this key the developer's?" is exactly the question a clone
 * cannot answer and must not pretend to.
 */
internal object OeaSelfSignedCertificate {

    private const val OID_SHA256_RSA = "1.2.840.113549.1.1.11"
    private const val OID_CN = "2.5.4.3"
    private const val OID_O = "2.5.4.10"
    private const val OID_BASIC_CONSTRAINTS = "2.5.29.19"

    fun create(
        publicKey: PublicKey,
        privateKey: PrivateKey,
        commonName: String,
        organisation: String
    ): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = encodeTime(now - 24L * 60 * 60 * 1000)
        val notAfter = encodeTime(now + 3650L * 24 * 60 * 60 * 1000)

        val name = encodeName(commonName, organisation)
        val algorithm = encodeAlgorithmIdentifier(OID_SHA256_RSA)

        val tbs = ByteArrayOutputStream()
        // version [0] EXPLICIT 2 — v3, so basicConstraints can be carried.
        tbs.write(0xA0); tbs.write(3); tbs.write(0x02); tbs.write(1); tbs.write(2)
        tbs.write(encodeInteger(BigInteger.valueOf(now)))
        tbs.write(algorithm)
        tbs.write(name)      // issuer
        val validity = ByteArrayOutputStream()
        validity.write(0x18); validity.write(notBefore.size); validity.write(notBefore)
        validity.write(0x18); validity.write(notAfter.size); validity.write(notAfter)
        tbs.write(wrap(0x30, validity.toByteArray()))
        tbs.write(name)      // subject
        tbs.write(publicKey.encoded)

        // extensions [3] EXPLICIT Extensions, and Extensions is itself a
        // SEQUENCE OF Extension — so the wrapper is a SEQUENCE of SEQUENCEs.
        // One level short here and no parser will accept the certificate.
        val basicConstraints = byteArrayOf(0x04, 0x02, 0x30, 0x00)
        val extension = ByteArrayOutputStream()
        extension.write(encodeOid(OID_BASIC_CONSTRAINTS))
        extension.write(0x01); extension.write(1); extension.write(0xFF)      // critical
        extension.write(basicConstraints)
        val extensions = wrap(0x30, wrap(0x30, extension.toByteArray()))
        tbs.write(0xA3)
        tbs.write(encodeLength(extensions.size))
        tbs.write(extensions)

        val tbsDer = wrap(0x30, tbs.toByteArray())

        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey)
        signer.update(tbsDer)
        val signature = signer.sign()

        val out = ByteArrayOutputStream()
        out.write(wrap(0x30, concat(tbsDer, algorithm, bitString(signature))))
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(java.io.ByteArrayInputStream(out.toByteArray())) as X509Certificate
    }

    // ------------------------------------------------------------ DER pieces

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return out.toByteArray()
    }

    private fun wrap(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        out.write(encodeLength(body.size))
        out.write(body)
        return out.toByteArray()
    }

    private fun encodeLength(length: Int): ByteArray = when {
        length < 0x80 -> byteArrayOf(length.toByte())
        length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
        length < 0x10000 -> byteArrayOf(0x82.toByte(), (length shr 8).toByte(), length.toByte())
        else -> byteArrayOf(0x83.toByte(), (length shr 16).toByte(), (length shr 8).toByte(), length.toByte())
    }

    private fun encodeInteger(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(0x02)
        out.write(encodeLength(bytes.size))
        out.write(bytes)
        return out.toByteArray()
    }

    private fun encodeOid(oid: String): ByteArray {
        val parts = oid.split('.').map { it.toInt() }
        val body = ByteArrayOutputStream()
        body.write(parts[0] * 40 + parts[1])
        for (i in 2 until parts.size) {
            var value = parts[i]
            val stack = ArrayDeque<Int>()
            stack.addLast(value and 0x7F)
            value = value shr 7
            while (value > 0) {
                stack.addLast((value and 0x7F) or 0x80)
                value = value shr 7
            }
            while (stack.isNotEmpty()) body.write(stack.removeLast())
        }
        val out = ByteArrayOutputStream()
        out.write(0x06)
        out.write(encodeLength(body.size()))
        out.write(body.toByteArray())
        return out.toByteArray()
    }

    private fun encodeAlgorithmIdentifier(oid: String): ByteArray {
        val body = concat(encodeOid(oid), byteArrayOf(0x05, 0x00))
        return wrap(0x30, body)
    }

    private fun encodeName(commonName: String, organisation: String): ByteArray {
        fun rdn(oid: String, value: String): ByteArray {
            val atv = ByteArrayOutputStream()
            atv.write(encodeOid(oid))
            val text = value.toByteArray(Charsets.UTF_8)
            atv.write(0x0C)
            atv.write(encodeLength(text.size))
            atv.write(text)
            return wrap(0x31, wrap(0x30, atv.toByteArray()))
        }
        return wrap(0x30, concat(rdn(OID_CN, commonName), rdn(OID_O, organisation)))
    }

    /** GeneralizedTime, which stays valid past 2049. */
    private fun encodeTime(epochMillis: Long): ByteArray {
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"))
        calendar.timeInMillis = epochMillis
        val text = "%04d%02d%02d%02d%02d%02dZ".format(
            calendar.get(Calendar.YEAR),
            calendar.get(Calendar.MONTH) + 1,
            calendar.get(Calendar.DAY_OF_MONTH),
            calendar.get(Calendar.HOUR_OF_DAY),
            calendar.get(Calendar.MINUTE),
            calendar.get(Calendar.SECOND)
        )
        return text.toByteArray(Charsets.US_ASCII)
    }

    private fun bitString(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x03)
        out.write(encodeLength(bytes.size + 1))
        out.write(0)   // no unused bits
        out.write(bytes)
        return out.toByteArray()
    }
}
