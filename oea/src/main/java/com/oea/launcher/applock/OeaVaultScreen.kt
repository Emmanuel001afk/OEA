package com.oea.launcher.applock

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import com.oea.launcher.R
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaType
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The private-file vault, as a screen.
 *
 * ## Why the PIN comes first
 *
 * The vault's key is derived from the App Lock PIN, so there is no vault to read before
 * the PIN is typed — the screen asks first and never renders a file list behind the
 * prompt. The lockout from [OeaAppLockPin] applies here too, because a four-digit barrier
 * is the whole of the security on this screen.
 *
 * ## Honest about what a picture in here is
 *
 * A vaulted photo is **not in the gallery any more** — the original was deleted through
 * Android's own delete. The screen says so, because "hidden" and "moved" are different
 * promises and only one of them is true. A file whose original Android refused to delete
 * is marked as a copy, so the user knows it is still somewhere else.
 */
internal class OeaVaultScreen(
    private val host: Activity,
    /**
     * Either kit: the settings screen and the Console each build their own,
     * and this screen uses only members both have.
     */
    private val kit: OeaKit,
    private val content: LinearLayout,
    private val onBack: () -> Unit,
) {

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "oea-vault").apply { isDaemon = true }
    }

    /** Held only while the screen is open, and only in memory. */
    private var pin: String? = null
    private var busy = false

    companion object {
        const val REQUEST_PICK = 0x0FA7
    }

    /** Draws the vault, or the PIN prompt when it is still locked. */
    fun attach() {
        // Sweep any decrypted cache leftovers off the UI thread so opening the vault
        // never blocks a frame on filesystem deletes.
        val appContext = host.applicationContext
        runCatching { worker.execute { OeaVault.sweepLeftovers(appContext) } }
        content.removeAllViews()
        banner()
        val known = pin
        if (known == null) {
            askForPin()
        } else {
            list(known)
        }
    }

    /** Called by the host when the file picker returns. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_PICK) return false
        val uri = data?.data ?: return true
        val known = pin
        if (resultCode != Activity.RESULT_OK || known == null) return true
        if (busy) return true
        busy = true
        // Take a read grant for the duration of the copy; the URI outlives this intent.
        runCatching {
            host.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val name = displayName(uri)
        val mime = runCatching { host.contentResolver.getType(uri) }.getOrNull()
        val status = kit.text("Encrypting…", 13f, kit.palette.textSecondary)
        content.addView(status)
        worker.execute {
            val result = OeaVault.import(host.applicationContext, uri, known, name, mime)
            host.runOnUiThread {
                busy = false
                if (host.isDestroyed) return@runOnUiThread
                when (result) {
                    is OeaVault.Result.Moved ->
                        toast("${result.vaulted.name} is in the vault, and the original is deleted.")
                    is OeaVault.Result.Copied ->
                        toast("${result.vaulted.name} is encrypted in the vault, but Android would not delete the original.")
                    is OeaVault.Result.Failed -> toast(result.why)
                }
                attach()
            }
        }
        return true
    }

    // ------------------------------------------------------------------- pieces

    private fun banner() {
        kit.banner(
            content,
            R.drawable.oic_lock,
            "Private files",
            "Encrypted with a key derived from your App Lock PIN and stored in OEA's own " +
                "private folder. Nothing here is in the gallery. Losing the PIN loses these files — " +
                "that is what makes the encryption real.",
            OeaKit.Tone.INFO
        )
    }

    private fun askForPin() {
        val waiting = OeaAppLockStore.waitRemaining(host)
        if (waiting > 0L) {
            kit.banner(
                content, R.drawable.oic_lock, "Paused", OeaAppLockPin.waitMessage(waiting),
                OeaKit.Tone.WARNING
            )
            content.addView(
                kit.tonalButton("Try again") { attach() },
                LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(8) }
            )
            return
        }
        if (!OeaAppLockStore.hasPin(host)) {
            kit.banner(
                content, R.drawable.oic_warning_fill, "Set an App Lock PIN first",
                "The vault's key is derived from that PIN. Without one there is nothing to " +
                    "encrypt with, so OEA will not create a vault you cannot open.",
                OeaKit.Tone.WARNING
            )
            content.addView(
                kit.tonalButton("Open Privacy settings") { onBack() },
                LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(8) }
            )
            return
        }
        content.addView(
            kit.primaryButton("Unlock vault", R.drawable.oic_lock) {
                kit.prompt(
                    "Vault PIN", "Your App Lock PIN unlocks the vault.", "PIN",
                    numeric = true, password = true, confirmLabel = "Unlock"
                ) { typed ->
                    if (!OeaAppLockStore.verifyPin(host, typed)) {
                        // verifyPin records the failure; the prompt stays open with the
                        // error rather than dismissing, so a mistyped digit costs one
                        // attempt and no lost progress.
                        val wait = OeaAppLockStore.waitRemaining(host)
                        return@prompt if (wait > 0L) OeaAppLockPin.waitMessage(wait) else "Incorrect PIN"
                    }
                    // verifyPin already ran the lockout machine, so a wrong PIN has
                    // been counted before this point. The PIN is held in memory only for
                    // as long as this screen is open.
                    //
                    // This is one of the few places the plaintext exists, so it is also
                    // where a digest left by an older build gets rewritten in the strong
                    // format — the vault must not keep a weak PIN alive just because the
                    // only screen the user visits is this one.
                    runCatching { OeaAppLockStore.upgradePin(host, typed) }
                    pin = typed
                    host.window.decorView.post { attach() }
                    null
                }
            },
            LinearLayout.LayoutParams(-1, kit.dp(50)).apply { topMargin = kit.dp(6) }
        )
    }

    private fun list(openPin: String) {
        val items = OeaVault.items(host)
        kit.sectionTitle(content, "In the vault")
        if (items.isEmpty()) {
            kit.note(
                content,
                "Nothing here yet. Adding a file encrypts it, deletes the original through " +
                    "Android's own delete, and keeps the encrypted copy in OEA's private folder."
            )
        } else {
            kit.note(
                content,
                "${items.size} ${if (items.size == 1) "file" else "files"} · " +
                    sizeText(OeaVault.totalBytes(host)) + " encrypted on disk"
            )
            val grid = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
            items.chunked(2).forEachIndexed { rowIndex, pair ->
                val row = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEachIndexed { column, item ->
                    row.addView(
                        tile(item, openPin),
                        LinearLayout.LayoutParams(0, -2, 1f).apply { if (column > 0) leftMargin = kit.dp(10) }
                    )
                }
                if (pair.size == 1) {
                    row.addView(View(host), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = kit.dp(10) })
                }
                grid.addView(row, LinearLayout.LayoutParams(-1, -2).apply { if (rowIndex > 0) topMargin = kit.dp(10) })
            }
            content.addView(grid)
        }

        content.addView(
            kit.primaryButton("Add a file", R.drawable.oic_folder) { pick() },
            LinearLayout.LayoutParams(-1, kit.dp(50)).apply { topMargin = kit.dp(14) }
        )
        kit.note(
            content,
            "Files you add are moved, not hidden: the encrypted copy is the only copy OEA " +
                "can see. Deleting a vault entry deletes those bytes for good."
        )
    }

    /**
     * One entry: a real thumbnail for a picture, an icon otherwise.
     *
     * The bitmap is decoded from the decrypted bytes, never from a file URI — a vaulted
     * photo has no gallery URI, which is the point.
     */
    private fun tile(item: OeaVault.Item, openPin: String): View {
        val card = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.rounded(kit.palette.card, 18, kit.palette.stroke, 1)
            setPadding(kit.dp(10), kit.dp(10), kit.dp(10), kit.dp(12))
        }
        val frame = android.widget.FrameLayout(host).apply {
            background = kit.rounded(kit.palette.background, 12)
        }
        val picture = ImageView(host).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(if (item.image) R.drawable.oic_photo_library else R.drawable.oic_text_fields)
            setColorFilter(kit.palette.textSecondary)
        }
        frame.addView(picture, android.widget.FrameLayout.LayoutParams(-1, -1))
        card.addView(frame, LinearLayout.LayoutParams(-1, kit.dp(96)))
        card.addView(
            kit.text(item.name, 12.5f, kit.palette.text, OeaType.medium).apply {
                maxLines = 2
                setPadding(0, kit.dp(8), 0, 0)
            }
        )
        card.addView(
            kit.text(
                sizeText(item.originalBytes) + " · " + ago(item.addedAt),
                11.5f, kit.palette.textSecondary
            ).apply { setPadding(0, kit.dp(2), 0, 0) }
        )

        if (item.image) {
            // Decoding is a disk read plus a JPEG parse; it does not belong on the frame.
            // The thumbnail is downsampled to the tile, so a vault of many photos costs
            // a few small bitmaps instead of one full-size one per row.
            worker.execute {
                val bitmap = OeaVault.thumbnail(host.applicationContext, item, openPin, kit.dp(96))
                host.runOnUiThread {
                    if (bitmap != null && !host.isDestroyed) {
                        picture.clearColorFilter()
                        picture.setImageBitmap(bitmap)
                    }
                }
            }
        }

        card.setOnClickListener { details(item, openPin) }
        return card
    }

    private fun details(item: OeaVault.Item, openPin: String) {
        kit.sheet(item.name, sizeText(item.originalBytes) + " · added " + ago(item.addedAt)) { panel, dialog ->
            kit.note(
                panel,
                when {
                    item.image -> "This is a picture: OEA can decrypt it and show it here, or write it back to the gallery."
                    item.video -> "This is a video: OEA can decrypt it and play it here, or write it back to Movies."
                    item.audio -> "This is audio: OEA can decrypt it and play it here, or write it back to Music."
                    else -> "OEA can decrypt this and write it back to Downloads."
                }
            )
            val group = kit.group(panel)
            if (item.image) {
                kit.row(group, R.drawable.oic_photo_library, "View now", "Shown from the decrypted bytes, not the gallery", chevron = true) {
                    dialog.dismiss()
                    viewFull(item, openPin)
                }
            }
            if (item.video) {
                kit.row(group, R.drawable.oic_play_arrow, "Play video", "Decrypted to private cache and played here", chevron = true) {
                    dialog.dismiss()
                    playVideo(item, openPin)
                }
            }
            if (item.audio) {
                kit.row(group, R.drawable.oic_music_note, "Play audio", "Decrypted to private cache and played here", chevron = true) {
                    dialog.dismiss()
                    playAudio(item, openPin)
                }
            }
            kit.row(group, R.drawable.oic_file_download, "Restore to phone", "Decrypts it back into Pictures or Downloads", chevron = true) {
                val why = OeaVault.export(host, item, openPin)
                dialog.dismiss()
                toast(why ?: "${item.name} is back on the phone.")
                attach()
            }
            kit.row(group, R.drawable.oic_delete, "Delete from vault", "Removes the encrypted bytes. This cannot be undone.", chevron = true) {
                kit.confirm(
                    "Delete ${item.name}?",
                    "The encrypted copy is the only copy. This deletes it for good.",
                    "Delete", destructive = true
                ) {
                    OeaVault.remove(host, item)
                    dialog.dismiss()
                    attach()
                }
            }
        }
    }

    /** Decrypted copies and players held for the current preview. */
    private val tempFiles = ArrayList<File>()
    private var player: android.media.MediaPlayer? = null

    /** Stops playback and wipes every decrypted copy the current preview holds. */
    private fun releaseMedia() {
        player?.let { held ->
            runCatching { if (held.isPlaying) held.stop() }
            runCatching { held.release() }
        }
        player = null
        tempFiles.forEach { runCatching { it.delete() } }
        tempFiles.clear()
    }

    /** Called when this screen is dropped, so no decrypted copy outlives it. */
    fun release() {
        releaseMedia()
    }

    fun dispose() {
        releaseMedia()
        worker.shutdownNow()
    }

    private fun previewChrome(title: String, status: android.widget.TextView?) {
        content.removeAllViews()
        content.addView(
            kit.chip("‹ Vault", false) { releaseMedia(); attach() },
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { bottomMargin = kit.dp(8) }
        )
        content.addView(
            kit.text(title, 14f, kit.palette.text, OeaType.medium).apply {
                setPadding(0, 0, 0, kit.dp(8))
            }
        )
        status?.let { content.addView(it) }
    }

    /** Plays a vaulted video. The decrypted copy lives in private cache and is wiped when the preview ends. */
    private fun playVideo(item: OeaVault.Item, openPin: String) {
        if (!OeaVault.canHoldInCache(host, item)) {
            toast(
                "Not enough free space to play ${item.name} here. Restore it to Movies " +
                    "instead, or free up space and try again."
            )
            return
        }
        releaseMedia()
        val status = kit.text("Decrypting ${item.name}…", 13f, kit.palette.textSecondary)
        previewChrome(item.name, status)
        worker.execute {
            val temp = OeaVault.decryptToCache(host.applicationContext, item, openPin, "vault_video")
            host.runOnUiThread {
                if (host.isDestroyed) { temp?.delete(); return@runOnUiThread }
                content.removeView(status)
                if (temp == null) {
                    toast("Could not decrypt ${item.name} with this PIN.")
                    return@runOnUiThread
                }
                tempFiles += temp
                val holder = android.widget.FrameLayout(host).apply {
                    background = kit.rounded(0xFF000000.toInt(), 14)
                }
                val video = android.widget.VideoView(host).apply {
                    setVideoPath(temp.absolutePath)
                    setOnPreparedListener { mp -> mp.isLooping = false; start() }
                }
                holder.addView(video, android.widget.FrameLayout.LayoutParams(-1, kit.dp(280)))
                content.addView(holder, LinearLayout.LayoutParams(-1, kit.dp(280)))
                kit.note(
                    content,
                    "Playing from a decrypted copy in OEA's private cache. It is wiped as soon as you leave."
                )
            }
        }
    }

    /** Plays vaulted audio, with a pause button rather than an invisible player. */
    private fun playAudio(item: OeaVault.Item, openPin: String) {
        releaseMedia()
        val status = kit.text("Decrypting ${item.name}…", 13f, kit.palette.textSecondary)
        previewChrome(item.name, status)
        worker.execute {
            val temp = OeaVault.decryptToCache(host.applicationContext, item, openPin, "vault_audio")
            host.runOnUiThread {
                if (host.isDestroyed) { temp?.delete(); return@runOnUiThread }
                content.removeView(status)
                if (temp == null) {
                    toast("Could not decrypt ${item.name} with this PIN.")
                    return@runOnUiThread
                }
                tempFiles += temp
                val held = android.media.MediaPlayer()
                val started = runCatching {
                    held.setDataSource(temp.absolutePath)
                    held.prepare()
                    held.start()
                }.isSuccess
                if (!started) {
                    runCatching { held.release() }
                    toast("That audio could not be played.")
                    return@runOnUiThread
                }
                player = held
                kit.note(content, "Playing from OEA's private cache. It is wiped as soon as you leave.")
                content.addView(
                    kit.tonalButton("Pause / Resume") {
                        player?.let { if (it.isPlaying) it.pause() else it.start() }
                    },
                    LinearLayout.LayoutParams(-1, kit.dp(44))
                )
            }
        }
    }

    /** A full-width view of one decrypted picture. */
    private fun viewFull(item: OeaVault.Item, openPin: String) {
        val frame = android.widget.FrameLayout(host).apply {
            background = kit.rounded(kit.palette.background, 16)
        }
        val picture = ImageView(host).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        frame.addView(picture, android.widget.FrameLayout.LayoutParams(-1, -2))
        content.removeAllViews()
        content.addView(
            kit.chip("‹ Vault", false) { attach() },
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { bottomMargin = kit.dp(8) }
        )
        content.addView(frame, LinearLayout.LayoutParams(-1, -2))
        content.addView(
            kit.text(item.name, 14f, kit.palette.text, OeaType.medium).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, kit.dp(10), 0, 0)
            }
        )
        worker.execute {
            val temp = OeaVault.decryptToCache(host.applicationContext, item, openPin, "vault_view")
            // A 108 MP photo is 400 MB of pixels at full size; the screen cannot show
            // more than it has, so it is decoded no larger than that.
            val edge = host.resources.displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) }
            val bitmap = temp?.let { file ->
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.path, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= edge && bounds.outHeight / (sample * 2) >= edge) {
                        sample *= 2
                    }
                    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
                } finally {
                    file.delete()
                }
            }
            host.runOnUiThread {
                if (bitmap != null && !host.isDestroyed) picture.setImageBitmap(bitmap)
                else if (!host.isDestroyed) toast("That picture could not be decoded.")
            }
        }
    }

    private fun pick() {
        runCatching {
            host.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                REQUEST_PICK
            )
        }.onFailure { toast("No document picker is available on this device.") }
    }

    // ------------------------------------------------------------------ helpers

    private fun displayName(uri: Uri): String? = runCatching {
        host.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')

    private fun toast(message: String) {
        android.widget.Toast.makeText(host, message, android.widget.Toast.LENGTH_LONG).show()
    }

    private fun sizeText(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }

    private fun ago(at: Long): String {
        val seconds = ((System.currentTimeMillis() - at) / 1000).coerceAtLeast(0)
        return when {
            seconds < 60 -> "just now"
            seconds < 3600 -> "${seconds / 60} min ago"
            seconds < 86_400 -> "${seconds / 3600} h ago"
            seconds < 172_800 -> "yesterday"
            else -> SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(at))
        }
    }
}
