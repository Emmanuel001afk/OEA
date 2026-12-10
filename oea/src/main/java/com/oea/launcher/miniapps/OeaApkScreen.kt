package com.oea.launcher.miniapps

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.oea.launcher.R
import com.oea.launcher.ui.OeaAppKit
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType
import java.util.concurrent.Executors

/**
 * An APK, read and shown before anything is installed.
 *
 * OEA cannot install an app itself and does not pretend to: on every Android since
 * 8, only the platform's package installer may, gated by "install unknown apps"
 * for whichever app requests it. What OEA can do is read the package and tell the
 * user what it is, then hand the file over. That replaces a dialog that says
 * "com.example.demo wants 14 permissions" with one that says what the app calls
 * itself, which version it is, and which of those permissions actually matter.
 *
 * The install is one tap away and never automatic. A launcher that installed APKs
 * in the background would be malware with a friendly face, and it is also the
 * shape of the thing Play review rejects.
 */
internal class OeaApkScreen(
    private val host: Activity,
    kit: OeaKit
) {

    private val kit: OeaAppKit = OeaAppKit(host, kit.palette)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "oea-apk").apply { isDaemon = true } }

    val root: View
    private val bar: LinearLayout
    private val scroller: ScrollView
    private val column: LinearLayout
    private val status: TextView

    private var generation = 0
    private var uri: Uri? = null
    private var archiveUri: Uri? = null
    private var archiveSize = 0L
    private var entry: OeaStorage.Entry? = null
    private var summary = OeaApk.Summary()
    private var signature = OeaApkSignature.Result()
    private var fileName = ""

    init {
        root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(kit.palette.background)
        }
        bar = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        status = kit.text("", 12f, kit.palette.textTertiary)
        column = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(18), kit.dp(4), kit.dp(18), kit.dp(28))
        }
        scroller = ScrollView(host).apply { isFillViewport = true; addView(column) }
        root.addView(bar, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = kit.dp(16); rightMargin = kit.dp(16); topMargin = kit.dp(10); bottomMargin = kit.dp(4)
        })
        root.addView(status, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = kit.dp(18); rightMargin = kit.dp(18); bottomMargin = kit.dp(6)
        })
        root.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    var onClose: (() -> Unit)? = null

    // -------------------------------------------------------------------- open

    /**
     * Reads the package out of [target].
     *
     * The APK arrives as a SAF document, so the manifest is read by unpacking it
     * through the same zip reader the archive viewer uses. Nothing is copied out
     * and nothing is executed.
     */
    fun open(target: Uri, name: String, size: Long, original: OeaStorage.Entry?) {
        val generation = ++generation
        uri = target
        archiveUri = target
        archiveSize = size
        entry = original
        fileName = name
        summary = OeaApk.Summary()
        column.removeAllViews()
        bar.removeAllViews()
        bar.addView(kit.chip("Close", false) { onClose?.invoke() },
            LinearLayout.LayoutParams(-2, kit.dp(38)))
        status.text = "Reading $name…"
        render()

        worker.execute {
            val readings = runCatching {
                val directory = OeaZip.read(host, target, size)
                if (directory.error != null) return@runCatching OeaApk.Summary(error = directory.error)
                val member = directory.members.firstOrNull { it.name == "AndroidManifest.xml" }
                    ?: return@runCatching OeaApk.Summary(
                        error = "this zip has no AndroidManifest.xml, so it is not an app"
                    )
                if (!member.readable) {
                    return@runCatching OeaApk.Summary(
                        error = "its manifest is ${member.reasonUnreadable}"
                    )
                }
                val bytes = OeaZip.extract(host, target, member).getOrElse {
                    return@runCatching OeaApk.Summary(error = it.message ?: "its manifest could not be unpacked")
                }
                OeaApk.summary(bytes)
            }.getOrElse { OeaApk.Summary(error = it.message ?: "this file could not be read") }

            // The whole file has to be hashed, which is why this is here and not
            // on the UI thread: a 200 MB APK takes a moment. It is hashed in
            // chunks, because holding it whole is what made a large .apk run out
            // of memory before it could be checked at all.
            val checked = runCatching { verifyDocument(host, target) }.getOrElse {
                OeaApkSignature.Result(error = it.message ?: "the signature could not be checked")
            }

            host.runOnUiThread {
                if (generation != this.generation) return@runOnUiThread
                summary = readings
                signature = checked
                status.text = ""
                render()
            }
        }
    }

    /**
     * Checks the signature of a document the user picked.
     *
     * The picker usually hands over a real file, which can be read at an offset, so
     * it is checked in place. A provider that hands over a pipe cannot be read that
     * way — there is no moving backwards in a pipe — so it is copied to cache and the
     * copy is checked instead. Either way the APK is never held in memory whole.
     */
    private fun verifyDocument(host: android.app.Activity, target: android.net.Uri): OeaApkSignature.Result {
        val descriptor = host.contentResolver.openFileDescriptor(target, "r")
            ?: return OeaApkSignature.Result(error = "Android would not read the file for checking")
        val stream = runCatching { android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor) }
            .getOrElse {
                runCatching { descriptor.close() }
                return OeaApkSignature.Result(error = "Android would not read the file for checking")
            }
        val inPlace = runCatching { OeaApkSignature.verify(stream.channel) }
        // Closing the stream closes the descriptor it was built from.
        runCatching { stream.close() }
        if (inPlace.isSuccess) return inPlace.getOrThrow()

        val copy = java.io.File.createTempFile("oea_check_", ".apk", host.cacheDir)
        return try {
            host.contentResolver.openInputStream(target)?.use { raw ->
                copy.outputStream().use { raw.copyTo(it) }
            } ?: return OeaApkSignature.Result(error = "Android would not read the file for checking")
            OeaApkSignature.verify(copy)
        } finally {
            runCatching { copy.delete() }
        }
    }

    // ------------------------------------------------------------------- draw

    private fun render() {
        column.removeAllViews()

        if (summary.error != null) {
            column.addView(kit.text(fileName, 17f, kit.palette.text, OeaType.medium).apply {
                setPadding(0, kit.dp(10), 0, kit.dp(8))
            })
            column.addView(kit.text(summary.error!!, 14f, kit.palette.textSecondary).apply {
                setLineSpacing(kit.dpf(4f), 1f)
            })
            installButton(enabled = true, label = "Try the system installer anyway")
            return
        }

        val label = OeaApk.readableLabel(summary.label, summary.packageName)
        column.addView(kit.text(label, 21f, kit.palette.text, OeaType.medium).apply {
            setPadding(0, kit.dp(10), 0, kit.dp(2))
        })
        column.addView(kit.text(summary.packageName, 13f, kit.palette.textTertiary).apply {
            setPadding(0, 0, 0, kit.dp(14))
        })

        val facts = kit.group(column)
        kit.row(facts, R.drawable.oic_rocket_launch, "Version",
            summary.versionName.ifBlank { "not stated" }, value = "code ${summary.versionCode}", chevron = false) {}
        kit.row(facts, R.drawable.oic_phone_android, "Runs on",
            "Android ${androidName(summary.minSdk)} and newer",
            value = "targets ${androidName(summary.targetSdk)}", chevron = false) {}
        kit.row(facts, R.drawable.oic_file_copy, "File", "${summary.permissions.size} permissions requested",
            value = fileName.takeLast(24), chevron = false) {}

        val warnings = summary.warnings()
        kit.sectionTitle(column, if (warnings.isEmpty()) "Permissions" else "Worth a second look")
        if (summary.permissions.isEmpty()) {
            kit.note(column, "This app asks for no permissions at all.")
        } else if (warnings.isEmpty()) {
            kit.note(column, "Nothing here stands out: ${summary.permissions.size} ordinary permissions, " +
                "none of which reach your messages, contacts, location or files.")
        } else {
            val list = kit.group(column)
            warnings.forEach { (permission, reason) ->
                kit.row(
                    list,
                    R.drawable.oic_warning_fill,
                    reason.replaceFirstChar { it.uppercase() },
                    permission.substringAfterLast('.'),
                    chevron = false,
                    iconBg = OeaTheme.alpha(kit.palette.warning, 41),
                    iconTint = kit.palette.warning
                ) {}
            }
        }

        val harmless = summary.permissions.filterNot { p -> warnings.any { it.first == p } }
        if (harmless.isNotEmpty()) {
            kit.sectionTitle(column, "Everything else it asks for")
            kit.note(column, harmless.joinToString("\n") { "· " + it.substringAfterLast('.') })
        }

        if (summary.isDebuggable) {
            kit.sectionTitle(column, "Debug build")
            kit.note(column, "This APK is marked debuggable. Debug builds run slower and expose " +
                "more of the app to anything else on the phone. Most people only see these from " +
                "a developer, not from a store.")
        }

        // The signature, before the install rather than after it. This is the
        // answer to "is this the file its author published", and a repackaged APK
        // keeps its manifest and swaps its code, so the manifest alone is not it.
        kit.sectionTitle(column, "Signature")
        when {
            signature.verified -> {
                val group = kit.group(column)
                kit.row(
                    group, R.drawable.oic_check_circle_fill, "Signed and unchanged",
                    signature.signerName.ifBlank { "the certificate in the file" },
                    value = signature.algorithm,
                    chevron = false,
                    iconBg = OeaTheme.alpha(kit.palette.success, 41),
                    iconTint = kit.palette.success
                ) {}
                kit.note(column,
                    "This file's contents match the digest its signer signed, so it has not been " +
                        "altered since it was built.\n\n" +
                        "That is not the same as \"safe\": it says the file is intact and was signed by " +
                        "the key it carries. Whether that key belongs to the app you are expecting is " +
                        "a question only you can answer -- and the certificate fingerprint below is " +
                        "what to compare if you have another copy to check against."
                )
                kit.note(column, signature.fingerprint.take(95) + "…")
            }
            signature.isSigned -> {
                kit.group(column).let { group ->
                    kit.row(
                        group, R.drawable.oic_warning_fill, "Signature does not match",
                        signature.error.orEmpty(),
                        chevron = false,
                        iconBg = OeaTheme.alpha(kit.palette.danger, 41),
                        iconTint = kit.palette.danger
                    ) {}
                }
                kit.note(column,
                    "The file's contents do not match what its signer signed. That means the APK was " +
                        "altered after it was built -- which is what a repackaged app looks like, where " +
                        "someone has kept the name and changed the code.\n\n" +
                        "OEA will still hand it to Android if you ask, because that is your call, but " +
                        "there is no reading of this result where installing it is a good idea."
                )
            }
            else -> {
                kit.note(column, signature.error ?: "This file carries no signature OEA can check.")
                kit.note(column,
                    "An APK with no v2 signature is either very old or was not signed properly. " +
                        "Android will refuse to install it unless it has some other valid signature, " +
                        "so this is mostly a sign that the file is not what it claims to be."
                )
            }
        }

        kit.sectionTitle(column, "Installing")
        kit.note(column,
            "OEA cannot install an app. Android only lets its own package installer do that, and it " +
                "will ask you to allow installs from OEA the first time. OEA reads the file, shows you " +
                "this, and hands it over; the decision stays yours."
        )
        installButton(enabled = true, label = "Install ${label.take(28)}")
    }

    private fun installButton(enabled: Boolean, label: String) {
        val button = kit.text(label, 15f, kit.palette.onAccentSoft, OeaType.medium).apply {
            gravity = Gravity.CENTER
            setPadding(kit.dp(18), kit.dp(14), kit.dp(18), kit.dp(14))
            setBackgroundColor(kit.palette.accentSoft)
            isClickable = enabled
            isEnabled = enabled
            if (enabled) setOnClickListener { install() }
        }
        column.addView(button, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(20) })
    }

    /**
     * Hands the APK to the platform installer.
     *
     * The URI must be readable by the installer, which is a different process, so
     * the grant is explicit. `application/vnd.android.package-archive` is what
     * makes the system treat it as an install rather than as a random file.
     */
    private fun install() {
        val target = archiveUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(target, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { host.startActivity(intent) }.onFailure {
            kit.confirm(
                "Android would not open the installer",
                "This phone has no package installer that will accept the file from here. " +
                    "That is usually a work profile or a device policy, not something OEA can change.",
                "OK"
            ) {}
        }
    }

    /** The version name behind an SDK level, for the few that matter in practice. */
    private fun androidName(sdk: Int): String = when {
        sdk <= 0 -> "an unknown version"
        sdk >= 36 -> "16"
        sdk >= 35 -> "15"
        sdk >= 34 -> "14"
        sdk >= 33 -> "13"
        sdk >= 31 -> "12"
        sdk >= 30 -> "11"
        sdk >= 29 -> "10"
        sdk >= 28 -> "9"
        sdk >= 26 -> "8"
        sdk >= 24 -> "7"
        sdk >= 23 -> "6"
        sdk >= 21 -> "5"
        else -> "4.4"
    }

    fun detach() {
        generation++
        worker.shutdown()
    }
}
