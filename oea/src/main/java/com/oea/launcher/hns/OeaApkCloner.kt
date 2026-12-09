package com.oea.launcher.hns

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Turns an app's APK (and its split APKs) into a signed clone APK.
 *
 * What "a clone" means here
 * ------------------------
 * Not a copy of the app's data and not a web page — a *second installation* of the
 * same app under a different package name, signed with OEA's own key. That is what
 * makes it a real app Android will run in its own process, and it is the only thing
 * that lets OEA host it: the manifest rewrite adds `android:allowEmbedded`, which is
 * the attribute Android checks before it will place an activity on a display that
 * belongs to another app.
 *
 * Split APKs
 * ----------
 * A modern app is often several APKs: a base plus `config.arm64_v8a`,
 * `config.xxhdpi`, `config.en` and so on. They are not merged — each carries its own
 * manifest and its own resources, and merging them would break the resource IDs the
 * code is compiled against. Each split is patched the same way (same target package,
 * same `allowEmbedded` grant) and all of them are signed with the same key, then
 * handed to one install session. Android treats them as one app, exactly as it does
 * for the original.
 *
 * What is deliberately dropped
 * ----------------------------
 * The `META-INF` signature entries ending in `.SF`, `.RSA`, `.DSA` or `.EC`, plus
 * `MANIFEST.MF` — the original v1
 * signature. Those files describe the *original* bytes, so leaving them in place
 * would leave a signature that no longer matches anything. The clone is signed with
 * v2 instead, which is what every Android release from 7.0 verifies first.
 *
 * Everything else — dex, resources, native libraries, assets — is copied byte for
 * byte. Only the manifest and the signature change.
 */
internal object OeaApkCloner {

    /** One APK of an app: the base, or a named split. */
    class Split(val name: String, val bytes: ByteArray)

    /** One patched, signed APK, ready to be written into an install session. */
    class Product(val splitName: String, val apk: ByteArray)

    /** What happened, in sentences worth showing the user. */
    data class Report(
        val sourcePackage: String,
        val clonePackage: String,
        val splits: List<String>,
        val notes: List<String>
    )

    private val V1_SIGNATURE = Regex("META-INF/(MANIFEST\\.MF|[^/]+\\.(SF|RSA|DSA|EC))", RegexOption.IGNORE_CASE)

    /**
     * Clones [splits]. The base APK (the one whose manifest carries the package and
     * no `split` attribute) decides the target package; every other split is
     * rewritten to the same package so the install session accepts them as one app.
     */
    fun clone(splits: List<Split>, identity: OeaApkV2Signer.Identity): Pair<List<Product>, Report> {
        require(splits.isNotEmpty()) { "no APKs to clone" }

        val manifests = splits.associate { it.name to readManifest(it.bytes) }
        val base = manifests.entries.firstOrNull { it.value != null }
            ?: throw IllegalArgumentException("none of the APKs carries an AndroidManifest.xml")
        val sourcePackage = OeaAxmlPatcher.packageName(base.value!!)
            ?: throw IllegalArgumentException("the manifest does not declare a package")
        val clonePackage = OeaAxmlPatcher.suggestedClonePackage(sourcePackage)

        val notes = ArrayList<String>()
        val products = ArrayList<Product>(splits.size)
        for (split in splits) {
            val manifest = manifests[split.name]
                ?: throw IllegalArgumentException("${split.name} has no AndroidManifest.xml")
            val patched = OeaAxmlPatcher.patch(manifest, clonePackage)
                ?: throw IllegalArgumentException(
                    "${split.name}'s manifest is not in a shape OEA can rewrite safely"
                )
            notes += "[${split.name}] " + patched.notes.joinToString("; ")
            val rebuilt = rebuild(split.bytes, patched.bytes)
            val signed = OeaApkV2Signer.sign(rebuilt, identity)
            products += Product(split.name, signed.apk)
        }

        val report = Report(
            sourcePackage = sourcePackage,
            clonePackage = clonePackage,
            splits = splits.map { it.name },
            notes = notes
        )
        return products to report
    }

    // ------------------------------------------------------------ zip work

    private fun readManifest(apk: ByteArray): ByteArray? {
        ZipInputStream(ByteArrayInputStream(apk)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "AndroidManifest.xml") return zip.readBytes()
            }
        }
        return null
    }

    /**
     * Rebuilds the archive with the patched manifest and without the original's v1
     * signature, preserving each entry's compression method so the APK stays the
     * size and layout the app was built with.
     */
    private fun rebuild(source: ByteArray, manifest: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(source.size + 4096)
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml").apply { method = ZipEntry.DEFLATED })
            zip.write(manifest)
            zip.closeEntry()

            ZipInputStream(ByteArrayInputStream(source)).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    if (entry.isDirectory || entry.name == "AndroidManifest.xml") continue
                    if (V1_SIGNATURE.matches(entry.name)) continue
                    val next = ZipEntry(entry.name).apply {
                        method = entry.method
                        // A stored entry must declare its size up front; a deflated
                        // one can stream. ZipEntry.size is unknown from
                        // ZipInputStream, so deflate anything that was stored.
                        if (method == ZipEntry.STORED) method = ZipEntry.DEFLATED
                        time = entry.time
                    }
                    zip.putNextEntry(next)
                    input.copyTo(zip)
                    zip.closeEntry()
                }
            }
        }
        return out.toByteArray()
    }
}
