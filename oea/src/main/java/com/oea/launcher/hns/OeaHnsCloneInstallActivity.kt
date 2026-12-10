package com.oea.launcher.hns

import android.app.Activity
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.oea.launcher.R
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType
import kotlin.concurrent.thread

/**
 * Clones an app and installs the result.
 *
 * Two phases, and the screen says which one it is in, because they fail
 * differently and the user needs to know which:
 *
 *  1. **Cloning** — read the APKs, rewrite the manifest, sign. Happens here, on a
 *     worker. Nothing is written to the phone yet.
 *  2. **Installing** — hand the signed APKs to `PackageInstaller`. Android then
 *     shows its own confirmation dialog; that prompt is the system's, not OEA's,
 *     and it cannot be skipped.
 *
 * If phase 1 fails the clone is simply not installable, and the screen says why in
 * a sentence. It never falls back to opening a website, because a website is not
 * the app the user asked for.
 *
 * A failure stays on screen until the user dismisses it. It used to show a toast
 * and finish in the same frame, which made the one sentence that explained the
 * failure — Android's own reason, the only thing that makes a rejected clone
 * diagnosable — impossible to read or photograph.
 */
class OeaHnsCloneInstallActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var progress: ProgressBar
    private lateinit var actions: LinearLayout
    private lateinit var kit: OeaKit

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OeaFaultShield.guard("hns.clone-install") {
            // The views have to exist before a result is handled: Android delivers
            // the install result as a fresh intent, so when this activity was
            // reclaimed while it waited, the result arrives here in onCreate and
            // not in onNewIntent. Handling it first meant writing to views that
            // had not been created, and the failure was never shown at all.
            build()
            if (handleResult(intent)) return@guard
            start()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        OeaFaultShield.guard("hns.clone-install.result") { handleResult(intent) }
    }

    private fun build() {
        val palette = OeaTheme.resolve(applicationContext)
        kit = OeaKit(this, palette)
        val pad = kit.dp(24)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
        }
        progress = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(palette.accent)
        }
        content.addView(progress, LinearLayout.LayoutParams(kit.dp(40), kit.dp(40)).apply { bottomMargin = kit.dp(18) })

        status = TextView(this).apply {
            textSize = 17f
            typeface = OeaType.medium
            setTextColor(palette.text)
            gravity = Gravity.CENTER
        }
        content.addView(status, LinearLayout.LayoutParams(-1, -2))

        detail = TextView(this).apply {
            textSize = 13f
            setTextColor(palette.textSecondary)
            gravity = Gravity.CENTER
            setPadding(0, kit.dp(10), 0, 0)
            // Selectable, so the exact wording can be copied out without a button.
            setTextIsSelectable(true)
        }
        content.addView(detail, LinearLayout.LayoutParams(-1, -2))

        actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        content.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(18) })

        // A rejected clone can produce several sentences, and a small phone in
        // landscape cannot fit them beside three buttons. Scrolling is cheaper
        // than truncating the only useful fact on the screen.
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(palette.background)
            addView(content, ViewGroup.LayoutParams(-1, -2))
        }
        setContentView(scroll)
    }

    /** The buttons a terminal state offers. Added once, shown when needed. */
    private fun actionButton(label: String, kind: Int, onClick: () -> Unit) {
        val view = when (kind) {
            0 -> kit.primaryButton(label, onClick = onClick)
            1 -> kit.tonalButton(label, onClick = onClick)
            else -> kit.quietButton(label, onClick = onClick)
        }
        actions.addView(view, LinearLayout.LayoutParams(-1, kit.dp(46)).apply { bottomMargin = kit.dp(8) })
    }

    private fun start() {
        val cloneId = intent.getStringExtra(EXTRA_CLONE_ID).orEmpty()
        val record = OeaHnsStore.byId(this, cloneId)
        if (record == null) {
            fail("That clone no longer exists in H&S.")
            return
        }

        status.text = "Cloning ${record.displayLabel}…"
        detail.text = "Reading the APK, rewriting its manifest and signing it. Nothing is installed yet."
        progress.visibility = View.VISIBLE
        actions.visibility = View.GONE

        thread(name = "hns-clone") {
            try {
                val prepared = OeaHnsCloneInstall.gather(this, record)
                runOnUiThread {
                    status.text = "Installing ${record.displayLabel}…"
                    detail.text = "Android will ask you to confirm. That prompt is the system's, " +
                        "and OEA cannot skip it."
                }
                val pending = OeaHnsCloneInstall.resultIntent(
                    this, cloneId, prepared.report.clonePackage,
                    thenFloat = intent.getBooleanExtra(EXTRA_THEN_FLOAT, false)
                )
                OeaHnsCloneInstall.install(this, prepared, pending)
                runOnUiThread {
                    progress.visibility = View.GONE
                    detail.text = "Waiting for Android…"
                }
            } catch (t: Throwable) {
                runOnUiThread { fail(t.message ?: "The clone could not be built.") }
            }
        }
    }

    /**
     * Handles the intent Android sends back once the install finishes. Returns true
     * when the intent was a result, so the caller knows not to start a fresh clone.
     */
    private fun handleResult(intent: Intent?): Boolean {
        if (intent?.action != ACTION_INSTALL_RESULT) return false
        val cloneId = intent.getStringExtra(EXTRA_CLONE_ID).orEmpty()
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Android wants the user to confirm. Hand the dialog over and stay
                // alive; the real result arrives in a later intent.
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) runCatching { startActivity(confirm) }
                return true
            }
            PackageInstaller.STATUS_SUCCESS -> {
                val record = OeaHnsStore.byId(this, cloneId)
                val clonePackage = intent.getStringExtra(EXTRA_CLONE_PACKAGE)
                    ?: intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty()
                if (clonePackage.isNotBlank()) {
                    OeaHnsCloneInstall.markInstalled(this, cloneId, clonePackage)
                }
                Toast.makeText(
                    this,
                    "${record?.displayLabel ?: "The clone"} is installed.",
                    Toast.LENGTH_SHORT
                ).show()
                // The user asked to float this app, not to install it. Finishing
                // here and telling them to try again is one step more than they
                // asked for, and the step they are most likely to give up on.
                if (intent.getBooleanExtra(EXTRA_THEN_FLOAT, false) && record != null) {
                    OeaHnsFloatManager.openFloating(this, record)
                }
                finish()
                return true
            }
            else -> {
                // The legacy status carries the INSTALL_PARSE_FAILED_* code, which is
                // the single most useful fact about a rejected clone.
                val legacy = intent.getIntExtra("android.content.pm.extra.LEGACY_STATUS", 0)
                fail(OeaHnsCloneInstall.describeStatus(status, message, legacy))
                return true
            }
        }
    }

    /**
     * Puts the failure on screen and leaves it there.
     *
     * The screen is the whole point of this activity when something goes wrong:
     * Android's reason for rejecting a clone is long, technical, and the only
     * thing that makes the failure fixable. So it stays until the user dismisses
     * it, the screen does not sleep underneath it, and the wording can be copied
     * out to report it.
     */
    private fun fail(message: String) {
        progress.visibility = View.GONE
        status.text = "Could not clone"
        detail.text = message
        actions.removeAllViews()
        actionButton("Try again", 0) {
            actions.visibility = View.GONE
            start()
        }
        actionButton("Copy details", 1) {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("OEA clone install failure", "Could not clone\n$message")
            )
            Toast.makeText(this, "Copied.", Toast.LENGTH_SHORT).show()
        }
        actionButton("Close", 2) { finish() }
        actions.visibility = View.VISIBLE
        // Nothing is more useless than an explanation the phone sleeps through.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    companion object {
        const val EXTRA_CLONE_ID = "com.oea.launcher.hns.CLONE_ID"
        const val EXTRA_CLONE_PACKAGE = "com.oea.launcher.hns.CLONE_PACKAGE"
        const val EXTRA_THEN_FLOAT = "com.oea.launcher.hns.THEN_FLOAT"
        const val ACTION_INSTALL_RESULT = "com.oea.launcher.hns.INSTALL_RESULT"
    }
}
