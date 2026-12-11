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
    /**
     * The same two views under names nothing can shadow.
     *
     * [onActivityResult] declares a local `status: Int` for the parcelable's status
     * code, which is the one name in this class guaranteed to collide. New code uses
     * these so a reference to the view can never resolve to the int.
     */
    private val statusView: TextView get() = status
    private val detailView: TextView get() = detail
    private lateinit var progress: ProgressBar
    private lateinit var actions: LinearLayout
    private lateinit var kit: OeaKit

    /**
     * Set once the system's own uninstall dialog has been offered for this clone.
     *
     * It stops a loop: if Android reports the removal but the package is somehow
     * still there, offering the dialog again would ask the same question forever.
     */
    private var systemUninstallTried = false

    /**
     * Stage clock for the honest timing line. Clone felt slow with no number
     * anywhere: patch+sign, the session write, the wait for the user's
     * confirmation and Android's own post-install optimization all ran inside
     * one silent "Cloning…". These fields split that wall into its parts, for
     * the completion log, the success toast and logcat.
     */
    @Volatile private var stageStartedAt = 0L
    @Volatile private var stageGatherMs = 0L
    @Volatile private var stageCommitMs = 0L
    @Volatile private var stagePromptShownAt = 0L

    /** "patch+sign 4.2s · install 38.1s · your confirmation 6.0s · total 74.3s" */
    private fun timingBreakdown(): String {
        val now = android.os.SystemClock.elapsedRealtime()
        val total = if (stageStartedAt > 0) now - stageStartedAt else 0L
        val promptWait = if (stagePromptShownAt > 0) now - stagePromptShownAt else 0L
        val androidMs = (total - stageGatherMs - stageCommitMs - promptWait).coerceAtLeast(0L)
        fun s(ms: Long) = String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
        return "patch+sign ${s(stageGatherMs)} · install ${s(stageCommitMs)}" +
            (if (promptWait > 0) " · your confirmation ${s(promptWait)}" else "") +
            " · Android finalize ${s(androidMs)} · total ${s(total)}"
    }

    /**
     * Set when the user backs out of this screen. The clone thread runs
     * detached from the activity — patching a large APK takes a while — so
     * without this flag it kept working after the user cancelled and fired
     * the system install prompt later, carrying the user back to an interface
     * they had already left.
     */
    @Volatile private var cancelled = false
    private var cloneThread: Thread? = null

    override fun onDestroy() {
        if (isFinishing) {
            cancelled = true
            cloneThread?.interrupt()
        }
        super.onDestroy()
    }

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

    /**
     * The answer to Android's own uninstall dialog — the fallback for a stale copy
     * that `PackageInstaller.uninstall()` could not remove.
     *
     * A confirmation means the name is free, so the clone is attempted again from
     * the top. A cancellation means the user declined, and the honest thing is to
     * say so rather than retry forever.
     */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != OeaHnsCloneInstall.REQUEST_SYSTEM_UNINSTALL) return
        OeaFaultShield.guard("hns.clone-install.system-uninstall") {
            if (resultCode == RESULT_OK) {
                statusView.text = "Old copy removed. Cloning again…"
                detailView.text = "The name is free now, so the new clone can be installed."
                start()
            } else {
                fail("Android did not remove the old copy of this clone, so the new one " +
                    "cannot be installed. You can remove it yourself in Settings › Apps, " +
                    "then clone again.")
            }
        }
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
        // A stale-removal round re-enters this method; the new attempt's clock
        // starts here, not at the first, doomed, one.
        stageStartedAt = 0L
        stageGatherMs = 0L
        stageCommitMs = 0L
        stagePromptShownAt = 0L
        val cloneId = intent.getStringExtra(EXTRA_CLONE_ID).orEmpty()
        val record = OeaHnsStore.byId(this, cloneId)
        if (record == null) {
            fail("That clone no longer exists in H&S.")
            return
        }

        // Android is the authority on what is installed, not the record. A clone
        // can be on the phone while H&S still shows "Not installed yet" for it —
        // because the install result never came back, or because the clone was
        // removed from H&S and its package was left behind. Trusting the record
        // then produced the worst of both: H&S saying nothing was installed while
        // Android refused to install over the copy that was.
        val reconciled = OeaHnsCloneInstall.reconcile(this, record)
        if (reconciled.installed) {
            // There is nothing to install — but the user did not open this screen to
            // be told that. Whatever they asked for (Float, usually) happens now, and
            // the screen says it is happening rather than that it is already fine.
            status.text = "${reconciled.displayLabel} is already installed."
            detail.text = "Android already has this clone, so there is nothing to install."
            progress.visibility = View.GONE
            actions.visibility = View.GONE
            if (intent.getBooleanExtra(EXTRA_THEN_FLOAT, false)) {
                // Reported honestly: the floating window is what was asked for, and
                // if it cannot open the reason is shown here rather than a bare close.
                val outcome = OeaHnsFloatManager.openFloating(this, reconciled)
                if (!outcome.success) {
                    status.text = "Could not float ${reconciled.displayLabel}."
                    detail.text = outcome.message
                    actions.visibility = View.VISIBLE
                    actions.removeAllViews()
                    actionButton("Close", 2) { finish() }
                    if (outcome.needsOverlayPermission) {
                        actionButton("Allow display over other apps", 1) {
                            OeaHnsFloatManager.openOverlayPermissionSetup(this)
                        }
                    }
                    return
                }
                detail.text = "Opening ${reconciled.displayLabel} in a floating window."
            }
            finish()
            return
        }

        // A package under the clone's name that OEA did not sign: Android will not
        // install over it, and it is OEA's own leftover. Remove it and come back
        // here, rather than sending the user to Settings to do it by hand.
        if (!intent.getBooleanExtra(EXTRA_STALE_REMOVED, false)) {
            val stale = OeaHnsCloneInstall.foreignClonePackage(this, reconciled)
            if (stale != null) {
                status.text = "Removing an old copy of ${reconciled.displayLabel}…"
                detail.text = "A copy of this app from an earlier clone is still installed and was " +
                    "signed with a different key. Android would refuse to install over it, so OEA " +
                    "is removing it first. Your new clone replaces it."
                progress.visibility = View.VISIBLE
                actions.visibility = View.GONE
                OeaHnsCloneInstall.uninstall(
                    this, stale,
                    OeaHnsCloneInstall.staleRemovalIntent(
                        this, cloneId, intent.getBooleanExtra(EXTRA_THEN_FLOAT, false)
                    )
                )
                return
            }
        }

        status.text = "Cloning ${record.displayLabel}…"
        detail.text = "Reading the APK, rewriting its manifest and signing it. Nothing is installed yet."
        progress.visibility = View.VISIBLE
        actions.visibility = View.GONE

        cloneThread = thread(name = "hns-clone") {
            try {
                stageStartedAt = android.os.SystemClock.elapsedRealtime()
                val prepared = OeaHnsCloneInstall.gather(this, record)
                stageGatherMs = android.os.SystemClock.elapsedRealtime() - stageStartedAt
                // The user may have left while a large APK was being patched.
                // A cancelled request stays cancelled: no install session, no
                // system prompt appearing later over whatever the user moved
                // on to.
                if (cancelled) return@thread
                runOnUiThread {
                    if (cancelled) return@runOnUiThread
                    status.text = "Installing ${record.displayLabel}…"
                    detail.text = "Android will ask you to confirm. That prompt is the system's, " +
                        "and OEA cannot skip it."
                }
                val pending = OeaHnsCloneInstall.resultIntent(
                    this, cloneId, prepared.report.clonePackage,
                    thenFloat = intent.getBooleanExtra(EXTRA_THEN_FLOAT, false)
                )
                if (cancelled) return@thread
                OeaHnsCloneInstall.install(this, prepared, pending)
                stageCommitMs = android.os.SystemClock.elapsedRealtime() -
                    stageStartedAt - stageGatherMs
                android.util.Log.i(
                    "OeaHns",
                    "clone ${record.displayLabel}: patch+sign=${stageGatherMs}ms " +
                        "install=${stageCommitMs}ms (waiting for confirmation and Android's " +
                        "finalize follow)"
                )
                runOnUiThread {
                    if (cancelled) return@runOnUiThread
                    progress.visibility = View.GONE
                    detail.text = "Waiting for Android…"
                }
            } catch (t: Throwable) {
                if (cancelled) return@thread
                runOnUiThread { if (!cancelled) fail(t.message ?: "The clone could not be built.") }
            }
        }
    }

    /**
     * Handles the intent Android sends back once the install finishes. Returns true
     * when the intent was a result, so the caller knows not to start a fresh clone.
     */
    private fun handleResult(intent: Intent?): Boolean {
        if (intent == null) return false

        // Android has finished removing a stale copy. Success means the name is free
        // and the clone can be attempted for real; anything else is worth reading,
        // because it is the only reason the clone could not be replaced.
        if (intent.action == ACTION_STALE_REMOVED) {
            val removed = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            if (removed == PackageInstaller.STATUS_SUCCESS) {
                setIntent(intent)
                start()
                return true
            }
            // OEA holds only REQUEST_DELETE_PACKAGES, and the copy being removed is
            // signed with a key OEA no longer has — so OEA is not the app that owns
            // it, and Android requires the user to confirm the removal. That request
            // arrives as STATUS_PENDING_USER_ACTION (−1) with the confirmation
            // activity in EXTRA_INTENT, exactly like the install prompt handled
            // below. Treating it as a hard failure is what produced "Android would
            // not remove the old copy … (status -1)": the prompt was never launched,
            // so no result other than refusal could ever arrive.
            if (removed == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    statusView.text = "Confirm the removal of the old copy…"
                    detailView.text = "Android is asking you to confirm. The old copy is signed " +
                        "with a key OEA no longer has, so the system will not let OEA remove it " +
                        "silently. Once it is gone, the new clone installs straight away."
                    progress.visibility = View.VISIBLE
                    actions.removeAllViews()
                    actions.visibility = View.GONE
                    runCatching { startActivity(confirm) }.onFailure { t ->
                        fail("Android asked you to confirm the removal but OEA could not show " +
                            "the prompt: ${t.message ?: t.javaClass.simpleName}")
                    }
                    // The real removal result comes back to this activity through the
                    // same PendingIntent once the user answers the prompt.
                    return true
                }
                // No prompt came with it, so no result other than the refusal below
                // can arrive: fall through rather than wait forever.
            }
            // The session route itself failed — the expected outcome once OEA is no
            // longer recorded as the installer. Ask the user through Android's own
            // dialog before giving up: it is the one route that does not depend on
            // who installed the old copy. Without it this screen was a dead end —
            // the old copy blocked the install and nothing removed it.
            val staleId = intent.getStringExtra(EXTRA_CLONE_ID).orEmpty()
            val staleRecord = OeaHnsStore.byId(this, staleId)
            val stillThere = staleRecord?.let {
                OeaHnsCloneInstall.clonePackageOnPhone(this, it)
            }
            if (stillThere != null && !systemUninstallTried &&
                OeaHnsCloneInstall.uninstallThroughSystem(this, stillThere)
            ) {
                systemUninstallTried = true
                statusView.text = "Asking Android to remove the old copy…"
                detailView.text = "Android will ask you to confirm removing the old copy of " +
                    "this clone. Confirm it and the new one installs in its place."
                return true
            }
            fail("Android would not remove the old copy of this clone, so the new one " +
                "cannot be installed. You can remove it yourself in Settings › Apps, " +
                "then clone again. " + OeaHnsCloneInstall.describeStatus(
                    removed, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                ))
            return true
        }

        if (intent.action != ACTION_INSTALL_RESULT) return false
        val cloneId = intent.getStringExtra(EXTRA_CLONE_ID).orEmpty()
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Android wants the user to confirm. Hand the dialog over and stay
                // alive; the real result arrives in a later intent.
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    stagePromptShownAt = android.os.SystemClock.elapsedRealtime()
                    runCatching { startActivity(confirm) }
                }
                return true
            }
            PackageInstaller.STATUS_SUCCESS -> {
                val record = OeaHnsStore.byId(this, cloneId)
                val clonePackage = intent.getStringExtra(EXTRA_CLONE_PACKAGE)
                    ?: intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty()
                // STATUS_SUCCESS means Android accepted the session. It is not proof
                // the package is on the phone: a clone signed with an identity that
                // changed between builds can be accepted and then rejected at commit
                // time with INSTALL_FAILED_UPDATE_INCOMPATIBLE. Saying "is installed"
                // from this callback alone is how a successful-looking toast ended up
                // over an app that was never installed.
                val reallyThere = clonePackage.isNotBlank() && runCatching {
                    packageManager.getPackageInfo(clonePackage, 0)
                    true
                }.getOrDefault(false)
                val signingConflict = reallyThere &&
                    record != null && OeaHnsCloneInstall.foreignClonePackage(this, record) != null
                if (!reallyThere || signingConflict) {
                    // Android reported success but the phone does not have our clone.
                    // Show the real state instead of a success toast and a close.
                    val stale = if (record != null) OeaHnsCloneInstall.foreignClonePackage(this, record) else null
                    fail(
                        if (stale != null) {
                            "Android installed over a copy of $stale that was signed with a " +
                                "different key, and the copy on the phone is still the old one. " +
                                "Remove it with Uninstall below, then install this clone again."
                        } else {
                            "Android accepted the install but $clonePackage is not on the phone " +
                                "afterwards. The install did not complete."
                        }
                    )
                    actions.visibility = View.VISIBLE
                    if (stale != null) {
                        actionButton("Uninstall the old copy", 1) {
                            actions.removeAllViews()
                            actions.visibility = View.GONE
                            statusView.text = "Removing the old copy of " +
                                "${record?.displayLabel ?: "this clone"}…"
                            detailView.text = "Android may ask you to confirm — the old copy is " +
                                "signed with a key OEA no longer has, so the system will not let " +
                                "OEA remove it silently. The install continues as soon as it is gone."
                            progress.visibility = View.VISIBLE
                            // The result has to come back to this activity: a bare uninstall()
                            // hands the status to a broadcast receiver nothing handles, so the
                            // confirmation prompt was never launched and the button did
                            // nothing at all. staleRemovalIntent routes it here, where the
                            // ACTION_STALE_REMOVED branch above runs the removal to the end
                            // and re-enters start() once the name is free.
                            OeaHnsCloneInstall.uninstall(
                                this, stale,
                                OeaHnsCloneInstall.staleRemovalIntent(
                                    this, cloneId, intent.getBooleanExtra(EXTRA_THEN_FLOAT, false)
                                )
                            )
                        }
                    }
                    return true
                }
                OeaHnsCloneInstall.markInstalled(this, cloneId, clonePackage)
                // The whole complaint about cloning was "minutes, and no idea
                // where they went": the split goes to logcat, and the total to
                // the toast the user is already looking at.
                android.util.Log.i(
                    "OeaHns",
                    "clone ${record?.displayLabel ?: clonePackage} installed: ${timingBreakdown()}"
                )
                val totalSec = if (stageStartedAt > 0) {
                    (android.os.SystemClock.elapsedRealtime() - stageStartedAt) / 1000
                } else 0L
                Toast.makeText(
                    this,
                    if (totalSec > 0) {
                        "${record?.displayLabel ?: "The clone"} is installed in ${totalSec}s."
                    } else {
                        "${record?.displayLabel ?: "The clone"} is installed."
                    },
                    Toast.LENGTH_SHORT
                ).show()
                // The user asked to float this app, not to install it. Finishing
                // here and telling them to try again is one step more than they
                // asked for, and the step they are most likely to give up on.
                if (intent.getBooleanExtra(EXTRA_THEN_FLOAT, false) && record != null) {
                    OeaHnsFloatManager.openFloating(this, OeaHnsStore.byId(this, cloneId) ?: record)
                }
                finish()
                return true
            }
            else -> {
                // The legacy status carries the INSTALL_PARSE_FAILED_* code, which is
                // the single most useful fact about a rejected clone.
                val legacy = intent.getIntExtra("android.content.pm.extra.LEGACY_STATUS", 0)
                val record = OeaHnsStore.byId(this, cloneId)
                val stale = if (record != null) OeaHnsCloneInstall.foreignClonePackage(this, record) else null
                fail(OeaHnsCloneInstall.describeStatus(status, message, legacy))
                // A package signed by a *different key* is the one failure OEA can
                // actually fix, because OEA is what put it there. Android's code for
                // it is INSTALL_FAILED_UPDATE_INCOMPATIBLE (-7), which arrives folded
                // into STATUS_FAILURE_CONFLICT. Leaving the user at "Android said:
                // …signatures do not match…" with only Try again is a dead end that
                // repeats the same refusal for as long as they are willing to press it.
                if (stale != null) {
                    // No local named `status`/`detail` here: `status` is the Int from
                    // the parcelable extra, and shadowing the views made a later
                    // reference to them resolve to the wrong thing.
                    detailView.text = detailView.text.toString() +
                        "\n\nThe copy on the phone is signed with a key OEA no longer has - " +
                        "it was made before OEA was reinstalled or its data was cleared. " +
                        "Removing it is safe: it is an OEA clone, not one of your apps."
                    actions.visibility = View.VISIBLE
                    actionButton("Remove the old copy and install", 1) {
                        actions.visibility = View.GONE
                        statusView.text = "Removing the old copy of ${record?.displayLabel ?: "the clone"}…"
                        detailView.text = "Android is removing it now. This screen continues when " +
                            "it is gone, and installs the new clone straight away."
                        progress.visibility = View.VISIBLE
                        OeaHnsCloneInstall.uninstall(
                            this, stale,
                            OeaHnsCloneInstall.staleRemovalIntent(
                                this, cloneId, intent.getBooleanExtra(EXTRA_THEN_FLOAT, false)
                            )
                        )
                    }
                }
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
        /** Android reports the removal of a stale clone package into this. */
        const val ACTION_STALE_REMOVED = "com.oea.launcher.hns.STALE_REMOVED"
        /** True on an intent that has already had the stale copy removed for it. */
        const val EXTRA_STALE_REMOVED = "com.oea.launcher.hns.STALE_REMOVED"
    }
}
