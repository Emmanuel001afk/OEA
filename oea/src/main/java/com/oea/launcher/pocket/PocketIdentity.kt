package com.oea.launcher.pocket

import com.oea.launcher.miniapps.OeaApkSignature
import java.io.File
import java.security.MessageDigest

/**
 * What a pocket instance IS, before any of its code runs.
 *
 * A pocket app is loaded into OEA's process instead of installed, so the two
 * things an installed app would get from Android have to be supplied here:
 *
 *  - **its identity** — the package name it was built with, and the *original*
 *    signing certificates read out of the source APK. An app that checks its
 *    own signature (WhatsApp does) must see the certificate it was signed
 *    with, not OEA's re-signing key — that check is exactly what kills a real
 *    clone, and answering it honestly is this class's first job.
 *  - **its storage** — data and cache directories that belong to this
 *    instance alone, under `filesDir/pocket/<id>/`. The record id is treated
 *    as hostile input: anything that is not a plain token is replaced with a
 *    stable hash, so no id can walk out of the pocket root. Everything a
 *    pocket writes goes through these paths, and [PocketIdentities.ensureDirs]
 *    is the only place that creates them.
 *
 * The source APKs stay where Android put them and are opened read-only;
 * nothing here copies, patches or re-signs them.
 */
internal data class PocketIdentity(
    val recordId: String,
    val packageName: String,
    /** Base APK first, then splits — read-only views of the installed original. */
    val sourceApks: List<File>,
    val dataDir: File,
    val cacheDir: File,
    /**
     * The source APK's signing certificates, DER bytes verbatim from its
     * signature block. Empty when the file could not be verified intact —
     * an identity that failed verification is never handed to app code.
     */
    val signingCerts: List<ByteArray>,
    /** SHA-256 fingerprint of the first certificate, for logs and diagnostics. */
    val sourceFingerprint: String
) {
    val verified: Boolean get() = signingCerts.isNotEmpty()
}

/** The verifier's answer behind [PocketIdentity.signingCerts]. */
internal data class SourceSigner(
    val certs: List<ByteArray>,
    val fingerprint: String
)

internal object PocketIdentities {

    private const val ROOT_DIR = "pocket"
    private const val MAX_ID = 64

    /**
     * `filesDir/pocket/<safe id>` — the root every pocket path hangs from.
     *
     * [safeId] is the whole security story: a record id is data, not a path,
     * and anything that is not a plain token becomes a stable hash instead of
     * being joined onto the root.
     */
    fun instanceRoot(filesDir: File, recordId: String): File =
        File(File(filesDir, ROOT_DIR), safeId(recordId))

    /**
     * Creates this instance's directories. The only write primitive in this
     * file: it never resolves a path it did not build from [instanceRoot], so
     * no record id — however hostile — can cause a write outside the pocket
     * root. Returns the root for convenience.
     */
    fun ensureDirs(filesDir: File, recordId: String): File {
        val root = instanceRoot(filesDir, recordId)
        File(root, "data").mkdirs()
        File(root, "cache").mkdirs()
        return root
    }

    /**
     * The original signing certificates of [baseApk], plus its fingerprint.
     *
     * Empty when the file is not an intact, verifiable, signed APK: guessing
     * here would hand app code an identity that is not its own, which is the
     * one answer a proxy package manager must never give.
     */
    fun signingCertsOf(baseApk: File): SourceSigner {
        val result = OeaApkSignature.verify(baseApk)
        return if (result.verified) {
            SourceSigner(result.certs, result.fingerprint)
        } else {
            SourceSigner(emptyList(), "")
        }
    }

    /**
     * SharedPreferences files live in Android's per-process SharedPreferences
     * directory, so namespace them by the same safe instance id and a hash of
     * the app's requested file name. Two pockets that both ask for `session`
     * can never read or overwrite each other's (or OEA's) preferences.
     */
    fun preferenceStoreName(
        recordId: String,
        requestedName: String,
        deviceProtected: Boolean = false
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(requestedName.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return preferenceFilePrefix(recordId) + (if (deviceProtected) "dp_" else "") + digest
    }

    fun preferenceFilePrefix(recordId: String): String = "oea_pocket_${safeId(recordId)}_"

    /** Deletes only this pocket's directories and namespaced preferences. */
    fun clear(filesDir: File, recordId: String) {
        instanceRoot(filesDir, recordId).deleteRecursively()
        val sharedPrefs = File(filesDir.parentFile, "shared_prefs")
        val prefix = preferenceFilePrefix(recordId)
        clearPreferenceXml(sharedPrefs, prefix)
    }

    /** Device-encrypted preferences live under /data/user_de, not filesDir.parent. */
    fun clearDeviceProtectedPreferences(context: android.content.Context, recordId: String) {
        val deviceFiles = context.createDeviceProtectedStorageContext().filesDir
        clearPreferenceXml(File(deviceFiles.parentFile, "shared_prefs"), preferenceFilePrefix(recordId))
    }

    private fun clearPreferenceXml(directory: File, prefix: String) {
        directory.listFiles()?.forEach { file ->
            if (file.name.startsWith(prefix) && file.name.endsWith(".xml")) file.delete()
        }
    }

    /** Builds the identity for one pocket instance; creates its directories. */
    fun build(
        filesDir: File,
        recordId: String,
        packageName: String,
        sourceApks: List<File>
    ): PocketIdentity {
        val root = ensureDirs(filesDir, recordId)
        val signer = sourceApks.firstOrNull()?.let { signingCertsOf(it) }
            ?: SourceSigner(emptyList(), "")
        return PocketIdentity(
            recordId = recordId,
            packageName = packageName,
            sourceApks = sourceApks,
            dataDir = File(root, "data"),
            cacheDir = File(root, "cache"),
            signingCerts = signer.certs,
            sourceFingerprint = signer.fingerprint
        )
    }

    /**
     * A plain token stays itself; anything else becomes `h` + the first 40
     * hex characters of its SHA-256.
     *
     * The rules — non-empty, ≤ 64 chars, starts alphanumeric, only
     * `[A-Za-z0-9._-]`, no `..` — accept every id H&S has ever minted
     * (`c<base36>_<digits>`) and reject every path shape (`../..`, `a/b`,
     * absolute paths, separators, blank) by construction rather than by
     * cleaning: a rewritten path can still surprise, a hash cannot.
     */
    private fun safeId(recordId: String): String {
        val id = recordId.trim()
        val plain = id.isNotEmpty() && id.length <= MAX_ID &&
            id.first().isLetterOrDigit() &&
            id.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' } &&
            !id.contains("..")
        if (plain) return id
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(id.toByteArray(Charsets.UTF_8))
        return "h" + digest.joinToString("") { "%02x".format(it) }.take(40)
    }
}
