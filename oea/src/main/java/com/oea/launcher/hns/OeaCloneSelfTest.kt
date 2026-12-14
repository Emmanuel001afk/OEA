package com.oea.launcher.hns

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.widget.LinearLayout
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.pocket.PocketSession
import com.oea.launcher.pocket.PocketStore
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaType
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Answers "will this app work as a clone?" before anything is built or installed.
 *
 * A clone is a real re-signed package, and some apps refuse to run under that:
 * Google Play answers a re-signed copy with "File corrupted, please reinstall the
 * App from Google Play". That message is the app's own check, not a bug in the
 * install, and the only honest way to find it used to be installing the clone
 * and watching it close.
 *
 * This runs the app's *original*, unmodified APK inside Pocket with its real
 * signing certificate intact and no system permission, and reports whether its
 * UI comes up. Pocket is a stand-in for the trial, not for the clone: it proves
 * the app starts here, it does not prove a re-signed copy will be accepted.
 * Nothing is patched, signed, installed or written.
 */
internal object OeaCloneSelfTest {

    class Result(
        val started: Boolean,
        /** Why it did not start, in words that name a next step. */
        val stage: String,
        val reason: String
    )

    fun label(packageName: String): String = when {
        packageName == "com.android.vending" || packageName.contains("vending") ->
            "Google Play verifies its own install. A re-signed clone is answered with " +
                "\"File corrupted, please reinstall the App from Google Play\" and no clone can change that. " +
                "Keep Play as the original app and use Pocket if you need it beside OEA."
        packageName.contains("whatsapp") ->
            "WhatsApp accepts a re-signed package for installation and can reject the account flow. " +
                "A different number, or its companion-device link, is the reliable path."
        packageName.contains("google") || packageName.contains("gmail") || packageName.contains("youtube") ->
            "Google sign-in checks the developer certificate; a re-signed clone can only use " +
                "email/password or browser sign-in where the app offers it."
        packageName.contains("bank") || packageName.contains("pay") || packageName.contains("wallet") ->
            "Banking and payment apps check the signature and the device's integrity. " +
                "A clone is very likely to refuse; Pocket shares OEA's uid, so it is not a safe place either."
        else -> ""
    }

    /**
     * Starts the app in Pocket, then closes it again. [onResult] runs on the main
     * thread. Main-thread only.
     */
    fun run(host: Activity, packageName: String, onResult: (Result) -> Unit) {
        val app = host.applicationContext
        val launched = SystemClock.elapsedRealtime()
        val settled = AtomicBoolean(false)
        var handle: PocketSession.OpenHandle? = null

        fun finish(result: Result) {
            if (!settled.compareAndSet(false, true)) return
            runCatching { handle?.cancel() }
            onResult(result)
        }

        if (packageName.isBlank() || packageName.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)) {
            finish(Result(false, "not an original app", "Choose the installed original app, not a clone."))
            return
        }
        val installed = runCatching { app.packageManager.getApplicationInfo(packageName, 0) }.getOrNull()
        if (installed == null) {
            finish(Result(false, "not installed", "$packageName is no longer installed on this phone."))
            return
        }
        // A trial must never leave a Pocket record or data directory behind.
        val existing = PocketStore.forPackage(app, packageName)
        val record = existing ?: PocketStore.ensure(app, packageName, "", packageName)

        val timeout = Runnable {
            if (existing == null) runCatching { PocketStore.delete(app, record.id) { _, _ -> } }
            finish(
                Result(
                    false, "did not finish starting within 30 s",
                    "${record.displayLabel} did not finish starting in Pocket, which usually means it " +
                        "waits on a Google Play service or on a login screen it cannot reach there. " +
                        "That is what a clone would run into as well."
                )
            )
        }
        host.window.decorView.postDelayed(timeout, SELF_TEST_TIMEOUT_MS)

        handle = PocketSession.openAsync(
            baseContext = host,
            appCtx = app,
            record = record,
            hostActivity = host,
            onResult = { outcome ->
                host.window.decorView.removeCallbacks(timeout)
                when (outcome) {
                    is PocketSession.Outcome.Ready -> {
                        val took = SystemClock.elapsedRealtime() - launched
                        runCatching { outcome.mounted.destroy() }
                        if (existing == null) {
                            runCatching { PocketStore.delete(app, record.id) { _, _ -> } }
                        }
                        finish(
                            Result(
                                true, "started in ${took / 1000.0}s",
                                "${record.displayLabel} started with its original signature intact, so its " +
                                    "own code runs here. A re-signed clone can still be refused by the app's " +
                                    "signature or Play Integrity checks — this trial cannot rule that out, and " +
                                    "an install is the only way to know for certain."
                            )
                        )
                    }
                    is PocketSession.Outcome.Failed -> {
                        OeaFaultShield.note("hns.clone.self-test", outcome.report.message)
                        if (existing == null) {
                            runCatching { PocketStore.delete(app, record.id) { _, _ -> } }
                        }
                        finish(
                            Result(
                                false,
                                "stopped at ${outcome.report.stage.name.lowercase().replace('_', ' ')}",
                                outcome.report.message.lineSequence().firstOrNull()?.trim().orEmpty()
                                    .ifBlank { outcome.report.errorClass }
                            )
                        )
                    }
                }
            }
        )
    }

    private const val SELF_TEST_TIMEOUT_MS = 30_000L

    /** The sheet a clone row opens: the trial, then what to do about the answer. */
    fun show(host: Activity, kit: OeaKit, packageName: String, label: String) {
        kit.sheet("Will $label work as a clone?", "Checked against the original APK; nothing is installed") { panel, dialog ->
            val title = kit.text("Trying the original app in Pocket…", 14f, kit.palette.text, OeaType.medium)
            panel.addView(title, LinearLayout.LayoutParams(-1, -2))
            val body = kit.text(
                "This starts $label with its real signature to see whether its own code runs here. " +
                    "Nothing is patched, signed or installed, and any Pocket record this creates is removed again.",
                12.5f, kit.palette.textSecondary
            ).apply { setPadding(0, kit.dp(6), 0, kit.dp(2)) }
            panel.addView(body, LinearLayout.LayoutParams(-1, -2))

            val hint = label(packageName)
            if (hint.isNotBlank()) {
                panel.addView(
                    kit.text(hint, 12.5f, kit.palette.accent).apply { setPadding(0, kit.dp(10), 0, 0) },
                    LinearLayout.LayoutParams(-1, -2)
                )
            }

            OeaCloneSelfTest.run(host, packageName) { result ->
                title.text = if (result.started) "$label started in Pocket" else "$label did not start"
                body.text = buildString {
                    append("Stage: ").append(result.stage).append('\n')
                    append(result.reason)
                }
                if (result.started) {
                    panel.addView(
                        kit.tonalButton("Clone it anyway") { dialog.dismiss() },
                        LinearLayout.LayoutParams(-1, kit.dp(44)).apply { topMargin = kit.dp(10) }
                    )
                }
            }
        }
    }
}
