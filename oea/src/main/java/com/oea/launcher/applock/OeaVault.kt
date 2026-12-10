package com.oea.launcher.applock

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec

/**
 * Private files: photos, videos, documents — anything the user wants out of the gallery.
 *
 * ## How this is different from hiding an app
 *
 * App Lock stops someone *opening* an app. It does nothing about the file itself: the
 * picture is still in `DCIM`, still in the gallery, still in every "recent photos" strip
 * on the phone. A vault has to move the bytes somewhere the gallery index cannot see and
 * encrypt them so a copy taken off the device is not a photo.
 *
 * So this **copies the file into OEA's own private storage, encrypted, and then deletes
 * the original through Android's own delete**. Three consequences, all stated in the UI
 * rather than glossed:
 *
 * * **It is a move, not a hide.** Once the original is deleted there is one copy, and it
 *   is the encrypted one. If the deletion is refused (some providers refuse), the
 *   original stays and the vault holds a *copy* — the screen says which happened.
 * * **The key is derived from the App Lock PIN.** There is no second password to forget.
 *   It also means a wrong PIN cannot decrypt anything, which is why the PIN policy in
 *   [OeaAppLockPin] matters more here than anywhere else: a four-digit barrier in front of
 *   a photo is only as good as its lockout.
 * * **Losing the PIN loses the files.** Honest, and unavoidable: a key OEA could recover
 *   would be a key anyone with the device could recover.
 *
 * ## Nothing is held in memory
 *
 * Every operation here streams: import, verify, export, and the copy a viewer needs.
 * This used to read the whole file into a byte array and then hold three more copies of
 * it while encrypting, which meant a video — the very thing a vault is for — ran out of
 * memory and was reported as "could not read that file". A 25 MB video needed about
 * 150 MB of heap; Android gives a normal app about 128 MB. A 2 GB video now costs a
 * 64 KiB buffer, whatever the phone.
 *
 * The one thing that is *not* streamed is the key derivation, which is deliberately slow.
 *
 * ## What it does not claim
 *
 * This is AES-GCM with a PIN-derived key, not a hardware keystore secret — OEA has no
 * dependency to reach the Keystore's biometric-bound keys and does not pretend to. It
 * protects the bytes at rest. It does not protect a phone that is unlocked and showing
 * the vault, which is what the PIN prompt in front of the screen is for.
 */
internal object OeaVault {

    private const val DIR = "vault"
    private const val INDEX = "vault_index.tsv"
    private const val SALT_FILE = "vault_salt"
    private const val SALT_BYTES = 16
    private const val ITERATIONS = 60_000

    /**
     * Headroom kept on disk beyond the file being encrypted. The encrypted blob is the
     * same size as the original plus 28 bytes, so this covers the index rewrite and
     * whatever else the phone does meanwhile.
     */
    private const val MIN_FREE = 8L * 1024 * 1024

    /** One file in the vault. */
    data class Item(
        val name: String,
        /** The encrypted blob's file name inside the vault directory. */
        val blob: String,
        val bytes: Long,
        /** Size before encryption, for the row's subtitle. */
        val originalBytes: Long,
        val addedAt: Long,
        val mime: String,
        /** True when this is a picture the viewer can show. */
        val image: Boolean,
    ) {
        val video: Boolean
            get() = mime.startsWith("video/") || name.substringAfterLast('.').lowercase() in
                setOf("mp4", "mkv", "webm", "mov", "3gp", "avi")
        val audio: Boolean
            get() = mime.startsWith("audio/") || name.substringAfterLast('.').lowercase() in
                setOf("mp3", "m4a", "wav", "ogg", "flac", "aac", "opus")
    }

    /** The outcome of putting one file in. */
    sealed interface Result {
        /** The original was deleted after a verified copy. [vaulted] is the new item. */
        data class Moved(val vaulted: Item) : Result
        /** The copy is safe but Android refused to delete the original. */
        data class Copied(val vaulted: Item) : Result
        /** Nothing was stored. [why] is a sentence for the user. */
        data class Failed(val why: String) : Result
    }

    // ------------------------------------------------------------------ storage

    private fun dir(context: Context): File =
        File(context.applicationContext.filesDir, DIR).apply { mkdirs() }

    private fun indexFile(context: Context) = File(dir(context), INDEX)

    /**
     * Entries, newest first.
     *
     * A line that cannot be parsed is skipped rather than failing the whole list — one
     * corrupt row should lose one file, not the vault.
     */
    fun items(context: Context): List<Item> {
        val file = indexFile(context)
        if (!file.isFile) return emptyList()
        return file.readLines().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 7) return@mapNotNull null
            runCatching {
                Item(
                    name = parts[0],
                    blob = parts[1],
                    bytes = parts[2].toLong(),
                    originalBytes = parts[3].toLong(),
                    addedAt = parts[4].toLong(),
                    mime = parts[5],
                    image = parts[6] == "1"
                )
            }.getOrNull()
        }.sortedByDescending { it.addedAt }
    }

    private fun writeIndex(context: Context, items: List<Item>) {
        val text = items.joinToString("\n") { item ->
            listOf(
                item.name, item.blob, item.bytes.toString(), item.originalBytes.toString(),
                item.addedAt.toString(), item.mime, if (item.image) "1" else "0"
            ).joinToString("\t")
        }
        indexFile(context).writeText(text)
    }

    // --------------------------------------------------------------------- keys

    /**
     * The salt the key is derived from.
     *
     * Generated once per device and stored beside the vault. A per-item salt would be
     * better in theory and worse in practice here: the PIN is the only secret, so it has
     * to be typed once per visit, and deriving a different key per file would mean
     * typing it once per file.
     */
    private fun salt(context: Context): ByteArray {
        val file = File(dir(context), SALT_FILE)
        if (file.isFile) {
            val existing = file.readBytes()
            if (existing.size == SALT_BYTES) return existing
        }
        val fresh = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        file.writeBytes(fresh)
        return fresh
    }

    /** The AES key for this PIN. Derived, never stored. */
    private fun key(context: Context, pin: String): SecretKeySpec {
        val spec = javax.crypto.spec.PBEKeySpec(pin.toCharArray(), salt(context), ITERATIONS, 256)
        val raw = try {
            javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return SecretKeySpec(raw, "AES")
    }

    // ------------------------------------------------------------------- import

    /**
     * Puts [uri] in the vault.
     *
     * Call off the main thread. The order is copy, verify, then delete: a file is never
     * removed from storage before an encrypted copy is on disk and readable back.
     *
     * The copy is streamed and the verification compares digests rather than bytes, so
     * the file's size never decides whether it fits.
     */
    fun import(context: Context, uri: Uri, pin: String, displayName: String?, mime: String?): Result {
        val resolver = context.contentResolver
        val name = displayName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        val type = mime ?: resolver.getType(uri) ?: ""
        val folder = dir(context)

        // Space first. A blob that runs out of disk halfway through is worse than a
        // refusal: the index would then describe bytes that are not there.
        val expected = sizeOf(context, uri)
        if (expected > 0 && folder.usableSpace < expected + MIN_FREE) {
            return Result.Failed(
                "Not enough free space to encrypt ${readableSize(expected)}. " +
                    "Free up space and try again — the original is untouched."
            )
        }

        val key = key(context, pin)
        val digest = MessageDigest.getInstance("SHA-256")
        val staging = File(folder, "incoming-${System.nanoTime()}")
        val plainBytes = try {
            OeaVaultCrypto.encrypt(
                resolver.openInputStream(uri) ?: throw java.io.IOException("unreadable"),
                staging, key, digest
            )
        } catch (t: Throwable) {
            staging.delete()
            return Result.Failed(failureFor(t, name))
        }
        if (plainBytes == 0L) {
            staging.delete()
            return Result.Failed("That file is empty.")
        }

        // Read it back before anything is deleted. A write that reported success and
        // produced an unreadable blob would otherwise cost the user their only copy.
        // The comparison is of digests, so a large file never needs two copies in memory.
        val expectedDigest = digest.digest()
        val readBack = try {
            OeaVaultCrypto.digestOfDecrypted(staging, key)
        } catch (t: Throwable) {
            null
        }
        if (readBack == null || !readBack.contentEquals(expectedDigest)) {
            staging.delete()
            return Result.Failed(
                "The encrypted copy did not verify, so nothing was deleted. The original is untouched."
            )
        }

        val blobName = uniqueBlobName(folder, name)
        val blob = File(folder, blobName)
        if (!staging.renameTo(blob)) {
            staging.delete()
            return Result.Failed("The encrypted copy could not be stored. The original is untouched.")
        }

        val item = Item(
            name = name,
            blob = blobName,
            bytes = blob.length(),
            originalBytes = plainBytes,
            addedAt = System.currentTimeMillis(),
            mime = type,
            image = type.startsWith("image/") || name.substringAfterLast('.').lowercase() in
                setOf("jpg", "jpeg", "png", "webp", "heic", "gif")
        )
        writeIndex(context, items(context) + item)

        // The delete goes through Android's provider, which is the only thing allowed
        // to remove the file. A refusal is reported, not hidden.
        val removed = OeaFileDelete.remove(context, uri)
        // The read grant was only needed to copy the file, and Android allows a limited
        // number of them. Dropping it here keeps the picker working for the next import.
        runCatching {
            resolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return if (removed) Result.Moved(item) else Result.Copied(item)
    }

    /** The file's size in bytes, or 0 when the provider will not say. */
    private fun sizeOf(context: Context, uri: Uri): Long = runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (column >= 0 && cursor.moveToFirst() && !cursor.isNull(column)) cursor.getLong(column) else 0L
        } ?: 0L
    }.getOrDefault(0L)

    /**
     * A name no other blob has.
     *
     * Importing several files at once can land two of them in the same millisecond, and
     * a name built from the timestamp alone would have made the second overwrite the
     * first while both index rows pointed at different names.
     */
    private fun uniqueBlobName(folder: File, name: String): String {
        val safe = name.replace('/', '_')
        var candidate = "${System.currentTimeMillis()}-$safe"
        var attempt = 0
        while (File(folder, candidate).exists()) {
            attempt++
            candidate = "${System.currentTimeMillis()}-$attempt-$safe"
        }
        return candidate
    }

    // ------------------------------------------------------------------ viewing

    /**
     * True when the cache can hold a decrypted copy of [item].
     *
     * Android's player needs a real file to read, so playing a vaulted video means
     * decrypting it to private cache first. That is fine for a phone recording and not
     * fine for a two-hour film on a full phone, and the difference is worth saying out
     * loud rather than reporting a decrypt failure.
     */
    fun canHoldInCache(context: Context, item: Item): Boolean =
        context.applicationContext.cacheDir.usableSpace >= item.originalBytes + MIN_FREE

    /**
     * Decrypts [item] into a private file in the cache so it can be shown or played.
     *
     * The caller owns the file and must delete it when the view goes away — a decrypted
     * copy on disk is the one thing this vault exists to avoid. Nothing outside OEA can
     * reach the cache directory, and the name never reveals the original.
     */
    fun decryptToCache(context: Context, item: Item, pin: String, prefix: String): File? {
        val blob = File(dir(context), item.blob)
        if (!blob.isFile) return null
        val extension = item.name.substringAfterLast('.', "").lowercase().ifBlank { "bin" }
        val target = File(context.applicationContext.cacheDir, "${prefix}_${System.nanoTime()}.$extension")
        val ok = FileOutputStream(target).use { out -> OeaVaultCrypto.decrypt(blob, key(context, pin), out) }
        if (!ok) {
            target.delete()
            return null
        }
        return target
    }

    /**
     * A downsampled picture for a list row, or null when it cannot be decoded.
     *
     * Decoding a full-size bitmap per row is what made a vault of many photos run out of
     * memory: a 12 MP photo is about 48 MB of pixels, and there is no reason for a
     * 96 dp tile to hold them.
     */
    fun thumbnail(context: Context, item: Item, pin: String, edgePx: Int): android.graphics.Bitmap? {
        val temp = decryptToCache(context, item, pin, "vault_thumb") ?: return null
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(temp.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= edgePx && bounds.outHeight / (sample * 2) >= edgePx) {
                sample *= 2
            }
            val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            android.graphics.BitmapFactory.decodeFile(temp.path, options)
        } finally {
            temp.delete()
        }
    }

    // ------------------------------------------------------------------ restore

    /**
     * Writes one vaulted file back into the phone's gallery.
     *
     * The point of a vault you cannot get out of is a vault nobody should trust, so this
     * is a first-class action rather than a hidden menu item. The bytes are streamed
     * straight into MediaStore, so restoring a large video costs no more memory than
     * restoring a photo.
     */
    fun export(context: Context, item: Item, pin: String): String? {
        val blob = File(dir(context), item.blob)
        if (!blob.isFile) return "That file is missing from the vault."
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mime.ifBlank { "application/octet-stream" })
            when {
                item.image -> put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/OEA")
                item.video -> put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/OEA")
                item.audio -> put(MediaStore.MediaColumns.RELATIVE_PATH, "Music/OEA")
            }
        }
        val collection = when {
            item.image -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            item.video -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            item.audio -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val target = runCatching { resolver.insert(collection, values) }.getOrNull()
            ?: return "Android would not create a place for that file."
        val wrote = runCatching {
            resolver.openOutputStream(target)?.use { out ->
                OeaVaultCrypto.decrypt(blob, key(context, pin), out)
            } == true
        }.getOrDefault(false)
        if (!wrote) {
            runCatching { resolver.delete(target, null, null) }
            return "The file could not be written back to the phone."
        }
        return null
    }

    /**
     * Deletes decrypted copies left in the cache by an earlier run.
     *
     * A preview writes a decrypted file so Android's player has something to read. The
     * screen deletes it when the preview ends, but a process that is killed mid-play
     * never gets the chance — and a decrypted photo sitting in the cache is exactly what
     * this vault exists to prevent. Anything with the vault's prefix is therefore wiped
     * whenever the vault is opened.
     */
    fun sweepLeftovers(context: Context) {
        val cache = context.applicationContext.cacheDir ?: return
        cache.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("vault_")) runCatching { file.delete() }
        }
    }

    /** Removes one item from the vault and deletes its blob. Returns false when missing. */
    fun remove(context: Context, item: Item): Boolean {
        val blob = File(dir(context), item.blob)
        val gone = !blob.isFile || blob.delete()
        if (!gone) return false
        writeIndex(context, items(context).filterNot { it.blob == item.blob })
        return true
    }

    /** Total encrypted bytes held, for the header line. */
    fun totalBytes(context: Context): Long = items(context).sumOf { it.bytes }

    // ----------------------------------------------------------------- messages

    /** A sentence for a failure, without blaming the file for a full heap. */
    private fun failureFor(error: Throwable, name: String): String = when (error) {
        is OutOfMemoryError ->
            "That file is too large for this phone to encrypt. Free up memory and try again."
        is java.io.FileNotFoundException ->
            "That file is no longer where the picker found it."
        is SecurityException ->
            "Android would not let OEA read that file. Pick it again and it will work."
        else -> "Could not put $name in the vault: ${error.message ?: "unknown error"}"
    }

    private fun readableSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }
}

/**
 * Deletes a file through the platform, so the vault never removes bytes itself.
 *
 * Split out because it is the one step with a permission story: a SAF document is
 * deleted with `DocumentsContract`, a MediaStore row needs a `MediaStore.createDeleteRequest`
 * sender on Android 11+, and neither is something OEA may do on its own authority.
 */
internal object OeaFileDelete {

    /** True when the file is gone after this call. */
    fun remove(context: Context, uri: Uri): Boolean {
        // SAF documents first: this is the provider that granted the URI.
        val saf = runCatching {
            android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri)
        }.getOrDefault(false)
        if (saf) return true
        // A MediaStore row: the platform's own delete, refused unless it owns the row.
        return runCatching { context.contentResolver.delete(uri, null, null) > 0 }
            .getOrDefault(false)
    }
}
