package com.oea.launcher.applock

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Private files: photos and anything else the user wants out of the gallery.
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
 *   [OeaAppLockPin] matters more here than anywhere else: a four-digit barrier in front
 *   of a photo is only as good as its lockout.
 * * **Losing the PIN loses the files.** Honest, and unavoidable: a key OEA could recover
 *   would be a key anyone with the device could recover.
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
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val ITERATIONS = 60_000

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
     */
    fun import(context: Context, uri: Uri, pin: String, displayName: String?, mime: String?): Result {
        val resolver = context.contentResolver
        val name = displayName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        val plain = runCatching { resolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            ?: return Result.Failed("OEA could not read that file.")
        if (plain.isEmpty()) return Result.Failed("That file is empty.")
        val type = mime ?: resolver.getType(uri) ?: ""
        return runCatching {
            val blobName = System.currentTimeMillis().toString() + "-" + name.replace('/', '_')
            val blob = File(dir(context), blobName)
            val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(context, pin), GCMParameterSpec(TAG_BITS, iv))
            val sealed = cipher.doFinal(plain)
            // Layout: IV || ciphertext+tag. The IV is not secret and must be stored.
            blob.writeBytes(iv + sealed)

            // Read it back before anything is deleted. A write that reported success and
            // produced an unreadable blob would otherwise cost the user their only copy.
            val verify = runCatching { decryptBytes(context, blob, pin) }.getOrNull()
            if (verify == null || !verify.contentEquals(plain)) {
                blob.delete()
                return Result.Failed(
                    "The encrypted copy did not verify, so nothing was deleted. The original is untouched."
                )
            }

            val item = Item(
                name = name,
                blob = blobName,
                bytes = blob.length(),
                originalBytes = plain.size.toLong(),
                addedAt = System.currentTimeMillis(),
                mime = type,
                image = type.startsWith("image/") || name.substringAfterLast('.').lowercase() in
                    setOf("jpg", "jpeg", "png", "webp", "heic", "gif")
            )
            writeIndex(context, items(context) + item)

            // The delete goes through Android's provider, which is the only thing allowed
            // to remove the file. A refusal is reported, not hidden.
            if (OeaFileDelete.remove(context, uri)) Result.Moved(item) else Result.Copied(item)
        }.getOrElse { error ->
            Result.Failed("Could not put that file in the vault: ${error.message ?: "unknown error"}")
        }
    }

    // ------------------------------------------------------------------ restore

    /**
     * Writes one vaulted picture back into the phone's gallery.
     *
     * The point of a vault you cannot get out of is a vault nobody should trust, so this
     * is a first-class action rather than a hidden menu item.
     */
    fun export(context: Context, item: Item, pin: String): String? {
        val blob = File(dir(context), item.blob)
        if (!blob.isFile) return "That file is missing from the vault."
        val plain = runCatching { decryptBytes(context, blob, pin) }.getOrNull()
            ?: return "That file could not be decrypted with this PIN."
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
            resolver.openOutputStream(target)?.use { it.write(plain) } != null
        }.getOrDefault(false)
        if (!wrote) {
            runCatching { resolver.delete(target, null, null) }
            return "The file could not be written back to the phone."
        }
        return null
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

    /**
     * Decrypts one blob to a byte array.
     *
     * Public inside the package so the viewer can show a picture without going through
     * the gallery — that is the whole point of the vault.
     */
    fun decryptBytes(context: Context, blob: File, pin: String): ByteArray? = runCatching {
        val raw = blob.readBytes()
        if (raw.size <= IV_BYTES) return null
        val iv = raw.copyOfRange(0, IV_BYTES)
        val body = raw.copyOfRange(IV_BYTES, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(context, pin), GCMParameterSpec(TAG_BITS, iv))
        cipher.doFinal(body)
    }.getOrNull()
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
