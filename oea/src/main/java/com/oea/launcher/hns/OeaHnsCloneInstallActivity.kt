package com.oea.launcher.hns

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType
import kotlin.concurrent.thread

/** Builds, signs and installs one genuine clone; optionally advances a repair-all queue. */
class OeaHnsCloneInstallActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private val statusView: TextView get() = status
    private val detailView: TextView get() = detail
    private lateinit var progress: ProgressBar
    private lateinit var actions: LinearLayout
    private lateinit var kit: OeaKit

    @Volatile private var stageStartedAt = 0L
    @Volatile private var stageGatherMs = 0L
    @Volatile private var stageCommitMs = 0L
    @Volatile private var stagePromptShownAt = 0L
    @Volatile private var cancelled = false
    private var cloneThread: Thread? = null
    private var buildHandle: OeaCloneBuildClient.Handle? = null

    override fun onDestroy() {
        // Rotation creates a new owner too; the old Activity must never deliver
        // a second callback/install session. The isolated build has unique files.
        cancelled = true
        buildHandle?.cancel()
        buildHandle = null
        cloneThread?.interrupt()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OeaFaultShield.guard("hns.clone-install") {
            build()
            if (!handleResult(intent)) start()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        cancelled = false
        OeaFaultShield.guard("hns.clone-install.result") { handleResult(intent) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != OeaHnsCloneInstall.REQUEST_SYSTEM_UNINSTALL) return
        OeaFaultShield.guard("hns.clone-install.system-uninstall") {
            if (resultCode == RESULT_OK) {
                intent.putExtra(EXTRA_STALE_REMOVED, true)
                statusView.text = "Old copy removed. Building the clone again…"
                start()
            } else {
                fail(
                    "Android did not remove the old copy of this clone, so the new one cannot be " +
                        "installed. Remove it in Settings › Apps, then try again.",
                    allowRetry = true
                )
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
            textSize = 18f
            typeface = OeaType.medium
            setTextColor(palette.text)
            gravity = Gravity.CENTER
        }
        content.addView(status, LinearLayout.LayoutParams(-1, -2))
        detail = TextView(this).apply {
            textSize = 13.5f
            setTextColor(palette.textSecondary)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.15f)
            setTextIsSelectable(true)
            setPadding(0, kit.dp(12), 0, kit.dp(18))
        }
        content.addView(detail, LinearLayout.LayoutParams(-1, -2))
        actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(actions, LinearLayout.LayoutParams(-1, -2))
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(palette.background)
            addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        setContentView(scroll)
    }

    private fun actionButton(label: String, kind: Int = 1, onClick: () -> Unit) {
        val view = when (kind) {
            0 -> kit.primaryButton(label, onClick = onClick)
            1 -> kit.tonalButton(label, onClick = onClick)
            else -> kit.quietButton(label, onClick = onClick)
        }
        actions.addView(view, LinearLayout.LayoutParams(-1, kit.dp(46)).apply { bottomMargin = kit.dp(8) })
    }

    private fun repairQueue(): ArrayList<String> =
        ArrayList(intent.getStringArrayListExtra(EXTRA_REPAIR_QUEUE).orEmpty())

    private fun timingBreakdown(): String {
        val total = (android.os.SystemClock.elapsedRealtime() - stageStartedAt).coerceAtLeast(0L)
        val prompt = if (stagePromptShownAt > 0) android.os.SystemClock.elapsedRealtime() - stagePromptShownAt else 0L
        val finalize = (total - stageGatherMs - stageCommitMs - prompt).coerceAtLeast(0L)
        fun seconds(ms: Long) = String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
        return "patch+sign ${seconds(stageGatherMs)} · session ${seconds(stageCommitMs)}" +
            (if (prompt > 0) " · confirmation ${seconds(prompt)}" else "") +
            " · Android finalize ${seconds(finalize)} · total ${seconds(total)}"
    }

    private fun start() {
        stageStartedAt = 0L
        stageGatherMs = 0L
        stageCommitMs = 0L
        stagePromptShownAt = 0L
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        actions.removeAllViews()
        actions.visibility = View.GONE

        val cloneId = intent.getStringExtra(EXTRA_CLONE_ID).orEmpty()
        val record = OeaHnsStore.byId(this, cloneId)
        if (record == null) {
            fail("That clone no longer exists in H&S.", allowRetry = false)
            return
        }
        val reconciled = OeaHnsCloneInstall.reconcile(this, record)
        val forceRebuild = intent.getBooleanExtra(EXTRA_FORCE_REBUILD, false)
        if (reconciled.installed && !forceRebuild) {
            showInstalled(reconciled, alreadyInstalled = true)
            return
        }
        // Ask before building: a blocked installer switch fails identically at the
        // very end of a multi-second patch/sign, and saying so first is the whole
        // difference between "cloning is broken" and one setting to turn on.
        if (OeaHnsCloneInstall.installSourceBlocked(this)) {
            fail(
                "Android is not letting OEA install apps from itself, so a clone cannot be " +
                    "installed yet. Turn on Settings › Apps › OEA › Install unknown apps, then " +
                    "press Try again. Building the clone was not started, and nothing on the " +
                    "phone changed.",
                allowRetry = true,
                installSetting = true
            )
            return
        }

        if (!intent.getBooleanExtra(EXTRA_STALE_REMOVED, false)) {
            val stale = OeaHnsCloneInstall.foreignClonePackage(this, reconciled)
            if (stale != null) {
                statusView.text = "Removing an incompatible old copy…"
                detailView.text = "$stale is signed with a different certificate. Android cannot update it " +
                    "in place, so OEA must remove that clone package before installing this record. " +
                    "Your original app and other clones are untouched."
                progress.visibility = View.VISIBLE
                OeaHnsCloneInstall.uninstall(
                    this, stale,
                    OeaHnsCloneInstall.staleRemovalIntent(this, cloneId, repairQueue())
                )
                return
            }
        }

        statusView.text = if (forceRebuild && reconciled.installed) {
            "Updating & repairing ${reconciled.displayLabel}…"
        } else "Building ${reconciled.displayLabel}…"
        detailView.text = "Coordinating manifest, resources, split APKs and package/authority literals, " +
            "then signing with OEA's clone identity. Nothing is installed until Android confirms it."
        progress.visibility = View.VISIBLE

        val app = applicationContext
        stageStartedAt = android.os.SystemClock.elapsedRealtime()
        val requested = OeaHnsStore.byId(app, cloneId) ?: reconciled
        buildHandle?.cancel()
        buildHandle = OeaCloneBuildClient.build(app, requested, object : OeaCloneBuildClient.Callback {
            override fun onBuilt(built: OeaHnsCloneInstall.Prepared) {
                if (cancelled) {
                    OeaHnsCloneInstall.discardProducts(built.products)
                    return
                }
                stageGatherMs = android.os.SystemClock.elapsedRealtime() - stageStartedAt
                if (built.record != requested) OeaHnsStore.update(app, built.record)
                installBuilt(app, reconciled.displayLabel, built)
            }

            override fun onFailed(error: Throwable) {
                if (cancelled) return
                OeaFaultShield.note("hns.clone.build", error)
                val reason = if (error is OutOfMemoryError) {
                    // Same sentence the pre-flight refusal uses, so an OOM the
                    // budget did not predict reads as an explanation and not as
                    // a crash dump. Retrying cannot help: the heap ceiling is the
                    // device's, not a transient condition.
                    OeaCloneMemoryBudget.explainOutOfMemory(
                        error,
                        OeaCloneMemoryBudget.plan(OeaCloneMemoryBudget.runtimeMaxBytes())
                    )
                } else {
                    error.message ?: error.javaClass.simpleName
                }
                fail("Could not build ${reconciled.displayLabel}: $reason")
            }
        })
    }

    /** PackageInstaller IPC stays on a worker in Home's process after :clone returns the signed files. */
    private fun installBuilt(
        app: android.content.Context,
        displayLabel: String,
        built: OeaHnsCloneInstall.Prepared
    ) {
        statusView.text = "Installing $displayLabel…"
        detailView.text = "Android will show its own install confirmation. OEA cannot skip that prompt."
        cloneThread = thread(name = "hns-install-${built.record.id}") {
            try {
                if (cancelled || Thread.currentThread().isInterrupted) {
                    OeaHnsCloneInstall.discardProducts(built.products)
                    return@thread
                }
                val pending = OeaHnsCloneInstall.resultIntent(
                    app, built.record.id, built.report.clonePackage, repairQueue()
                )
                OeaHnsCloneInstall.install(app, built, pending)
                stageCommitMs = android.os.SystemClock.elapsedRealtime() - stageStartedAt - stageGatherMs
                android.util.Log.i(
                    "OeaHns",
                    "clone $displayLabel (${built.report.clonePackage}) " +
                        "patch+sign=${stageGatherMs}ms session=${stageCommitMs}ms; " +
                        built.report.notes.joinToString(" | ")
                )
                runOnUiThread {
                    if (!cancelled) {
                        progress.visibility = View.GONE
                        detailView.text = "Waiting for Android to verify and install the independent package…"
                    }
                }
            } catch (error: Throwable) {
                OeaHnsCloneInstall.discardProducts(built.products)
                if (cancelled) return@thread
                OeaFaultShield.note("hns.clone.install", error)
                val reason = error.message ?: error.javaClass.simpleName
                runOnUiThread { if (!cancelled) fail("Could not install $displayLabel: $reason") }
            }
        }
    }

    private fun handleResult(resultIntent: Intent?): Boolean {
        if (resultIntent == null) return false
        if (resultIntent.action == ACTION_STALE_REMOVED) return handleStaleRemoval(resultIntent)
        if (resultIntent.action != ACTION_INSTALL_RESULT) return false
        setIntent(resultIntent)
        val cloneId = resultIntent.getStringExtra(EXTRA_CLONE_ID).orEmpty()
        val resultStatus = resultIntent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = resultIntent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        when (resultStatus) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = resultIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    stagePromptShownAt = android.os.SystemClock.elapsedRealtime()
                    runCatching { startActivity(confirm) }.onFailure {
                        fail("Android's install confirmation could not be shown: ${it.message ?: it.javaClass.simpleName}")
                    }
                } else fail("Android asked for user confirmation but supplied no confirmation screen.")
                return true
            }
            PackageInstaller.STATUS_SUCCESS -> {
                val record = OeaHnsStore.byId(this, cloneId)
                val clonePackage = resultIntent.getStringExtra(EXTRA_CLONE_PACKAGE)
                    ?: resultIntent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty()
                if (record == null) {
                    fail("Android installed $clonePackage, but its H&S record was deleted before the result arrived.", false)
                    return true
                }
                val expected = OeaHnsCloneInstall.clonePackageOf(record)
                if (clonePackage != expected) {
                    fail("Android returned package $clonePackage for a record whose independent identity is $expected.", false)
                    return true
                }
                val verification = verifyInstalled(record)
                if (verification != null) {
                    val stale = OeaHnsCloneInstall.foreignClonePackage(this, record)
                    fail(verification)
                    if (stale != null) addRemoveOldCopyButton(record, stale)
                    return true
                }
                val wantedHome = !record.secret && (record.homePinned || OeaHnsStore.autoAddToHome(this))
                val homePlaced = OeaHnsCloneInstall.markInstalled(this, cloneId, clonePackage)
                android.util.Log.i("OeaHns", "clone ${record.displayLabel} installed: ${timingBreakdown()}")
                val installed = OeaHnsStore.byId(this, cloneId) ?: record.copy(installedPackage = clonePackage)
                if (advanceRepairQueue("${installed.displayLabel} installed. Preparing the next clone…")) return true
                showInstalled(installed, alreadyInstalled = false, homePinFailed = wantedHome && !homePlaced)
                return true
            }
            else -> {
                // Keep Android's own words: `describeStatus` explains the common
                // statuses, and without the raw code and message on screen the
                // one experiment that would name an uncommon failure is lost.
                val legacy = resultIntent.getIntExtra("android.content.pm.extra.LEGACY_STATUS", 0)
                val record = OeaHnsStore.byId(this, cloneId)
                fail(
                    OeaHnsCloneInstall.describeStatus(resultStatus, message, legacy) +
                        "\n\nDiagnostics: status=$resultStatus legacy=$legacy" +
                        (message?.takeIf { it.isNotBlank() }?.let { "\nAndroid: $it" } ?: "") +
                        record?.let { "\ntarget=${OeaHnsCloneInstall.clonePackageOf(it)} source=${it.sourcePackage}" }.orEmpty()
                )
                val stale = record?.let { OeaHnsCloneInstall.foreignClonePackage(this, it) }
                if (record != null && stale != null) addRemoveOldCopyButton(record, stale)
                return true
            }
        }
    }

    /**
     * Post-install truth check.
     *
     * Android has already verified the signatures of every APK it installed into
     * this session — it refuses the session otherwise — so a clone that exists
     * afterwards was signed by this OEA install. This check therefore answers
     * "can the clone be launched and read", and a certificate reading problem is
     * reported as a note, never as a failed install: a first install that the
     * system completed is not allowed to be called a stale package.
     */
    private fun verifyInstalled(record: OeaHnsStore.CloneRecord): String? {
        val pkg = OeaHnsCloneInstall.clonePackageOf(record)
        val present = runCatching { packageManager.getPackageInfo(pkg, 0) }.getOrNull()
            ?: return "Android reported success, but $pkg is not installed afterwards."
        // A key OEA no longer holds is not by itself a fault: clearing OEA's data
        // regenerates the clone key, and a clone installed by the earlier OEA still
        // launches. Provenance separates that case from a stranger's package
        // squatting on the clone's name, and only the stranger is an error. The
        // earlier clone is reported on the installed screen instead of failing an
        // install that did happen.
        if (!OeaHnsCloneInstall.hasCurrentSignature(this, pkg) && !OeaHnsCloneInstall.isOurClone(this, pkg)) {
            return "$pkg is signed by a certificate OEA did not create, so it is not this clone. " +
                "Remove the old copy and install again."
        }
        val resourceCheck = runCatching {
            val appInfo = present.applicationInfo ?: error("Android returned no ApplicationInfo")
            val resources = packageManager.getResourcesForApplication(appInfo)
            check(resources.assets != null) { "APK assets did not open" }
            packageManager.getApplicationLabel(appInfo)?.toString().orEmpty()
            OeaHnsCloneLauncher.launchIntent(this, record)
                ?: error("No enabled ${if (record.secret) "Secret" else "launcher"} activity resolved inside $pkg")
        }
        return resourceCheck.exceptionOrNull()?.let {
            "$pkg installed, but OEA's resource/launch verification failed: ${it.message ?: it.javaClass.simpleName}. " +
                "Use Update / repair to rebuild it; no launch success is being claimed."
        }
    }

    private fun showInstalled(
        record: OeaHnsStore.CloneRecord,
        alreadyInstalled: Boolean,
        homePinFailed: Boolean = false
    ) {
        progress.visibility = View.GONE
        statusView.text = if (alreadyInstalled) "${record.displayLabel} is already installed" else "${record.displayLabel} installed"
        val home = when {
            record.secret -> "available in Secret Vault only"
            homePinFailed -> "installed, but OEA Home had no free cell; add it from H&S after making space"
            record.homePinned -> "added to OEA Home"
            else -> "managed in H&S"
        }
        val extra = OeaHnsCloneLauncher.companionHint(record.sourcePackage)
            ?: OeaHnsCloneLauncher.signInNote(record.sourcePackage)
        detailView.text = buildString {
            append("Independent package ${record.installedPackage} is signed and its Android resources/launcher resolve; $home. ")
            if (!alreadyInstalled && stageStartedAt > 0) append(timingBreakdown()).append(". ")
            append("This verifies installation, not the app provider's login, integrity or server policy.")
            if (extra != null) append("\n\n").append(extra)
        }
        actions.removeAllViews()
        actionButton("Open ${record.displayLabel}", 0) {
            OeaHnsCloneLauncher.open(this, record)
            finish()
        }
        if (alreadyInstalled) {
            actionButton("Update / repair from original", 1) {
                intent.putExtra(EXTRA_FORCE_REBUILD, true)
                start()
            }
        }
        if (repairQueue().isNotEmpty()) actionButton("Continue repair all", 1) { advanceRepairQueue() }
        actionButton("Done", 2) { finish() }
        actions.visibility = View.VISIBLE
    }

    private fun addRemoveOldCopyButton(record: OeaHnsStore.CloneRecord, stale: String) {
        actionButton("Remove old copy & install", 1) {
            actions.removeAllViews()
            actions.visibility = View.GONE
            progress.visibility = View.VISIBLE
            statusView.text = "Removing $stale…"
            detailView.text = "Android may ask you to confirm. Only this OEA clone package is removed."
            OeaHnsCloneInstall.uninstall(
                this, stale,
                OeaHnsCloneInstall.staleRemovalIntent(this, record.id, repairQueue())
            )
        }
    }

    private fun handleStaleRemoval(resultIntent: Intent): Boolean {
        setIntent(resultIntent)
        val removed = resultIntent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (removed == PackageInstaller.STATUS_SUCCESS) {
            resultIntent.putExtra(EXTRA_STALE_REMOVED, true)
            start()
            return true
        }
        if (removed == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = resultIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            if (confirm != null) {
                statusView.text = "Confirm removal of the old clone…"
                detailView.text = "Android must confirm removal when the old copy uses an earlier OEA signing key."
                runCatching { startActivity(confirm) }.onFailure { fail("Could not show Android's removal confirmation: ${it.message}") }
                return true
            }
        }
        val cloneId = resultIntent.getStringExtra(EXTRA_CLONE_ID).orEmpty()
        val record = OeaHnsStore.byId(this, cloneId)
        val stillThere = record?.let { OeaHnsCloneInstall.clonePackageOnPhone(this, it) }
        if (stillThere != null && systemUninstallAttempts.add(cloneId) &&
            OeaHnsCloneInstall.uninstallThroughSystem(this, stillThere)
        ) {
            statusView.text = "Asking Android to remove the old copy…"
            detailView.text = "Confirm Android's uninstall dialog; OEA will continue once the package name is free."
            return true
        }
        fail(
            "Android could not remove the old clone package. Remove it in Settings › Apps and retry. " +
                OeaHnsCloneInstall.describeStatus(removed, resultIntent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
        )
        return true
    }

    private fun advanceRepairQueue(toastMessage: String? = null): Boolean {
        val byId = OeaHnsStore.list(this).associateBy { it.id }
        val (next, remaining) = OeaHnsCloneInstall.nextRepairRecord(repairQueue()) { byId[it] }
            ?: return false
        if (toastMessage != null) Toast.makeText(this, toastMessage, Toast.LENGTH_LONG).show()
        OeaHnsCloneInstall.request(this, next, forceRebuild = true, remainingRepairIds = remaining)
        finish()
        return true
    }

    private fun fail(message: String, allowRetry: Boolean = true, installSetting: Boolean = false) {
        progress.visibility = View.GONE
        statusView.text = "Could not install clone"
        detailView.text = message
        actions.removeAllViews()
        // Retry stays the primary action: it is the one the user is told to press
        // after fixing the cause. The Settings shortcut sits under it and goes
        // straight to the switch that caused the refusal.
        if (allowRetry) actionButton("Try again", 0) {
            intent.putExtra(EXTRA_STALE_REMOVED, false)
            start()
        }
        if (installSetting) actionButton("Open Install unknown apps", 1) {
            runCatching {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            }.onFailure {
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)) }
            }
        }
        if (repairQueue().isNotEmpty()) actionButton("Skip this clone & continue", 1) { advanceRepairQueue() }
        actionButton("Copy diagnostics", 1) {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val record = intent.getStringExtra(EXTRA_CLONE_ID)?.let { OeaHnsStore.byId(this, it) }
            clipboard.setPrimaryClip(
                ClipData.newPlainText(
                    "OEA clone diagnostics",
                    "source=${record?.sourcePackage}\ntarget=${record?.let(OeaHnsCloneInstall::clonePackageOf)}\n$message"
                )
            )
            Toast.makeText(this, "Diagnostics copied.", Toast.LENGTH_SHORT).show()
        }
        actionButton("Close", 2) { finish() }
        actions.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    companion object {
        const val EXTRA_CLONE_ID = "com.oea.launcher.hns.CLONE_ID"
        const val EXTRA_CLONE_PACKAGE = "com.oea.launcher.hns.CLONE_PACKAGE"
        const val EXTRA_FORCE_REBUILD = "com.oea.launcher.hns.FORCE_REBUILD"
        const val EXTRA_REPAIR_QUEUE = "com.oea.launcher.hns.REPAIR_QUEUE"
        const val ACTION_INSTALL_RESULT = "com.oea.launcher.hns.INSTALL_RESULT"
        const val ACTION_STALE_REMOVED = "com.oea.launcher.hns.STALE_REMOVED"
        const val EXTRA_STALE_REMOVED = "com.oea.launcher.hns.STALE_REMOVED"
        private val systemUninstallAttempts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    }
}
