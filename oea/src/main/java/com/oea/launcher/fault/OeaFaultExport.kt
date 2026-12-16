package com.oea.launcher.fault

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.oea.launcher.pocket.PocketMountDiagnostics
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Turns the diagnostics log into a file the user can actually keep.
 *
 * ## Why a file and not just the text
 *
 * The log could be copied or shared as plain text, which is fine for pasting into a
 * message and useless for everything else: it cannot be attached, it cannot be opened
 * in an editor on a PC, and a share sheet that only carries text drops the structure.
 * A crash report is something people save, mail, or hand to someone else, so it is
 * written as a file with a name that says what it is and when it was taken.
 *
 * ## Two ways out, because they fail differently
 *
 * * **Save to Downloads** writes through `MediaStore`, so the file belongs to the user
 *   and survives OEA being uninstalled. This is the one that works with no other app
 *   installed.
 * * **Share** hands a `FileProvider` URI to whatever the user picks. This is the one
 *   that works when they want it in email or a chat.
 *
 * Both are attempted through the same [render] so the file contents are identical.
 *
 * ## What the file contains
 *
 * The records are tab-separated on disk for compactness; the export is not. It is
 * plain readable text with a header naming the app, the device, the Android version
 * and the time, because a report with no context is half a report.
 */
internal object OeaFaultExport {

    private const val MIME = "text/plain"
    private const val FOLDER = "OEA"

    /** The file name for a report taken now: `oea-diagnostics-2026-12-08-1043.txt`. */
    fun fileName(at: Long = System.currentTimeMillis()): String =
        "oea-diagnostics-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date(at)) + ".txt"

    /** The same design for the Stability screen, named for what it is. */
    fun stabilityFileName(at: Long = System.currentTimeMillis()): String =
        "oea-stability-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date(at)) + ".txt"

    /**
     * The report as readable text.
     *
     * [records] is newest first, as [OeaFaultLog.history] returns it. The header is
     * built first and never drops a field it could not read: an unknown value is
     * written as "unknown" rather than omitted, so a gap is visible instead of silent.
     */
    /**
     * The stability report: the recorded problems plus the session context that is
     * deliberately *not* saved to disk.
     *
     * [session] is how many faults each subsystem contained this session and
     * [engine] is the engine guard's own counts; both are live values that vanish
     * when the process dies, which is exactly why a report taken while the app is
     * running is worth more than the persisted log alone.
     */
    fun renderStability(
        context: Context,
        records: List<OeaFaultRecord>,
        session: Map<String, Int>,
        engine: Map<String, Int>,
        safeMode: Boolean,
        at: Long = System.currentTimeMillis(),
    ): String {
        val out = StringBuilder(render(context, records, at))
        // Inserted before the records rather than after: whoever reads this wants to
        // know whether the phone was in safe mode before they read a single fault.
        val context1 = StringBuilder()
        context1.appendLine()
        context1.appendLine("Session")
        context1.appendLine("-------")
        context1.appendLine("Safe mode  : " + if (safeMode) "on (optional subsystems are off)" else "off")
        val merged = LinkedHashMap<String, Int>()
        engine.forEach { (k, v) -> merged[k] = v }
        session.forEach { (k, v) -> merged[k] = (merged[k] ?: 0) + v }
        if (merged.isEmpty()) {
            context1.appendLine("Contained  : nothing this session")
        } else {
            context1.appendLine("Contained this session, by subsystem:")
            merged.entries.sortedByDescending { it.value }.forEach { (name, count) ->
                context1.appendLine("  " + name + "  x" + count)
            }
        }
        val pockets = PocketMountDiagnostics.snapshots()
        if (pockets.isNotEmpty()) {
            context1.appendLine("Recent Pocket mounts (diagnostic evidence, not additional faults):")
            pockets.forEach { (id, snapshot) ->
                // The record id alone is opaque: the app it stands for is the one
                // fact a reader needs to act on this report.
                val sourcePackage = runCatching {
                    com.oea.launcher.pocket.PocketStore.byId(context, id)?.sourcePackage
                }.getOrNull()
                context1.appendLine(
                    "  [${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(snapshot.at))}] " +
                        "$id (${snapshot.label}) ${snapshot.state}" +
                        (sourcePackage?.let { " pkg=$it" } ?: "")
                )
                val compatibility = com.oea.launcher.pocket.PocketGuestCompatibilityRegistry.of(id)
                if (compatibility.startupDeaths > 0) {
                    context1.appendLine(
                        "    pocket-startup-deaths=${compatibility.startupDeaths}" +
                            " lastStage=${compatibility.lastStage.ifBlank { "unknown" }}" +
                            (if (compatibility.isUnsupported()) " verdict=unsupported" else "")
                    )
                }
                if (snapshot.detail.isNotBlank()) context1.appendLine("    " + snapshot.detail)
            }
        }
        val marker = "Records    : "
        val at2 = out.indexOf(marker)
        if (at2 >= 0) {
            val end = out.indexOf('\n', at2)
            if (end >= 0) return out.substring(0, end + 1) + context1 + out.substring(end + 1)
        }
        return out.toString() + context1
    }

    fun render(context: Context, records: List<OeaFaultRecord>, at: Long = System.currentTimeMillis()): String {
        val out = StringBuilder(4096)
        out.appendLine("OEA diagnostics")
        out.appendLine("===============")
        out.appendLine()
        out.appendLine("Taken      : " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(at)))
        out.appendLine("App        : " + appLabel(context) + " (" + context.packageName + ")")
        out.appendLine("Android    : " + android.os.Build.VERSION.RELEASE + " (API " + android.os.Build.VERSION.SDK_INT + ")")
        out.appendLine("Device     : " + listOfNotNull(
            android.os.Build.MANUFACTURER?.takeIf { it.isNotBlank() },
            android.os.Build.MODEL?.takeIf { it.isNotBlank() }
        ).joinToString(" ").ifBlank { "unknown" })
        val version = runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.versionName ?: "unknown"} (code ${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)})"
        }.getOrDefault("unknown")
        out.appendLine("OEA version: " + version)
        out.appendLine("Records    : " + records.size)
        out.appendLine()
        if (records.isEmpty()) {
            out.appendLine("No problems recorded.")
            out.appendLine()
            out.appendLine("OEA only writes here when something had to be contained.")
            return out.toString()
        }
        // Newest first, which is how the screen shows them and how anyone reading a
        // crash report wants them.
        records.forEachIndexed { index, record ->
            out.appendLine("#" + (index + 1) + " · " +
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(record.at)))
            if (record.subsystem.startsWith("pocket:")) {
                val id = record.subsystem.split(':').getOrNull(1)
                val pocket = runCatching { com.oea.launcher.pocket.PocketStore.byId(context, id) }.getOrNull()
                if (pocket == null) {
                    out.appendLine("Pocket app : unknown (record ${id ?: "unknown"} is no longer available)")
                } else {
                    out.appendLine("Pocket app : ${pocket.displayLabel} (${pocket.sourcePackage})")
                    val sourceVersion = runCatching {
                        @Suppress("DEPRECATION")
                        val info = context.packageManager.getPackageInfo(pocket.sourcePackage, 0)
                        "${info.versionName ?: "unknown"} (code ${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)})"
                    }.getOrDefault("unavailable (app removed or not visible)")
                    out.appendLine("App version: $sourceVersion (installed at report time)")
                    out.appendLine("Component  : ${pocket.sourceClass.ifBlank { "resolved dynamically" }}")
                }
            }
            out.appendLine(record.body().trimEnd())
            out.appendLine()
        }
        out.appendLine("---")
        out.appendLine("Written by OEA on the device. Nothing here was sent anywhere.")
        return out.toString()
    }

    /**
     * Writes [text] into the user's Downloads folder and returns whether it landed.
     *
     * `MediaStore.Downloads` needs no storage permission on any supported version and
     * makes the file visible in every file manager and over USB. A name that already
     * exists gets a suffix rather than overwriting: two reports a minute apart must not
     * silently replace each other.
     */
    fun saveToDownloads(context: Context, text: String, name: String = fileName()): String? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/" + FOLDER)
        }
        val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }
            .getOrNull() ?: return null
        val wrote = runCatching {
            resolver.openOutputStream(uri)?.use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
                stream.flush()
            } != null
        }.getOrDefault(false)
        if (!wrote) {
            // A row with no content is worse than no row: it looks like a saved report.
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        return "Download/$FOLDER/$name"
    }

    /**
     * Writes the same report to a shareable cache file and returns a URI for it.
     *
     * The cache is deliberate: this file is a transient hand-off, and Android is
     * allowed to clear it once the user has finished with it.
     */
    fun shareableUri(context: Context, text: String, name: String = fileName()): Uri? = runCatching {
        val dir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val file = File(dir, name)
        file.writeText(text)
        FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    }.getOrNull()

    /** A share intent for one exported report, with the grant the receiving app needs. */
    fun shareIntent(uri: Uri, name: String): Intent = Intent(Intent.ACTION_SEND).apply {
        type = MIME
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, name)
        // Without an explicit grant the receiving app gets a URI it may not read, and
        // the share silently produces an empty attachment.
        clipData = ClipData.newRawUri(name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun appLabel(context: Context): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(context.packageName, 0)).toString()
    }.getOrDefault("OEA")
}
