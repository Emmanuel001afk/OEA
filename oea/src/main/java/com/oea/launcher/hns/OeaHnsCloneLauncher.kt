package com.oea.launcher.hns

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.oea.launcher.fault.OeaFaultShield

/**
 * How a clone is opened, and the one distinction that decides it.
 *
 * A clone is either **installed** — a real app with its own package, process and
 * Linux uid — or it is **not yet**, in which case there is nothing on the phone to
 * open. Those two states need different answers, and confusing them is what made an
 * installed clone keep showing "not installed yet":
 *
 *  - **Installed** → launch the app. It opens in its own task, with its own icon in
 *    Recents, exactly like any other app, because that is what it is.
 *  - **Not installed** → the H&S runner, whose only content is an honest notice and
 *    the one button that fixes it.
 *
 * There is no third state, and no branch that opens a browser in place of the app.
 */
internal object OeaHnsCloneLauncher {

    /** Opens [record] the way its current state allows. */
    fun open(context: Context, record: OeaHnsStore.CloneRecord) {
        // Reconcile first, so the launcher, H&S and the installer all read the same
        // phone. Without this the record could say "installed" about a package that
        // is gone, or about one some other key signed -- and this would launch it.
        val record = OeaHnsCloneInstall.reconcile(context, record)
        // OEA's own apps are OEA: launch the component directly. There is no
        // clone package to look for — and never will be — so the installed
        // branch below would find nothing and drop the user in the runner.
        if (record.ownApp && record.sourceClass.isNotBlank()) {
            val own = Intent().setClassName(context.packageName, record.sourceClass)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            if (runCatching { context.startActivity(own) }.isSuccess) return
            // The component is gone (renamed build); fall through to the host.
        }
        // Pocket records always use the in-process H&S host, even if a stale
        // record from an older build still carries a clone package string.
        if (record.virtual) {
            OeaHnsHostActivity.open(context, record.id)
            return
        }
        if (record.installed) {
            if (launchInstalled(context, record)) return
            // The package is recorded as installed but Android no longer has it —
            // the user removed it from Settings. Fall through to the runner, which
            // offers to install it again, rather than silently doing nothing.
            OeaHnsStore.update(context, record.copy(installedPackage = ""))
        }
        OeaHnsHostActivity.open(context, record.id)
    }

    /**
     * Starts the installed clone's own launcher activity.
     *
     * The package is asked for its launch intent rather than guessing a component:
     * the clone keeps the original app's activity names, but only Android knows
     * which one is the entry point after the manifest rewrite.
     */
    private fun launchInstalled(context: Context, record: OeaHnsStore.CloneRecord): Boolean {
        val app = context.applicationContext
        val intent = app.packageManager.getLaunchIntentForPackage(record.installedPackage)
        if (intent == null) {
            OeaFaultShield.note("hns.clone.launch", IllegalStateException("${record.installedPackage} has no launch intent"))
            return false
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching { app.startActivity(intent) }
            .onFailure { OeaFaultShield.note("hns.clone.launch", it) }
            .isSuccess
    }

    /**
     * The guidance a companion-linked app needs, or null when the app needs none.
     *
     * WhatsApp and its siblings refuse to run as a second copy until the phone is
     * linked as a companion device. That is the app's own flow — a QR code on the
     * clone's screen, scanned by the primary phone — and it is the only supported
     * way to have a second account. It is not a browser, and nothing here opens one:
     * the clone shows WhatsApp's own screen.
     */
    fun companionHint(packageName: String): String? {
        val pkg = packageName.lowercase()
        return when {
            pkg.contains("whatsapp") ->
                "Open the clone, then on your main phone open WhatsApp › Settings › Link a Device " +
                    "and scan the code on the clone's screen. The clone becomes a companion device " +
                    "with its own chat list, and your main WhatsApp stays signed in."
            else -> null
        }
    }

    /**
     * The honest limit for apps that verify their own signature.
     *
     * Google's sign-in button checks that `(packageName, signingCertSHA1)` matches an
     * OAuth client registered by the developer. A clone is signed with OEA's key, so
     * that check can never pass and no amount of repacking will change it. Email and
     * password still work, and so does the browser-based OAuth popup — only the
     * one-tap button does not.
     */
    fun signInNote(packageName: String): String? {
        val pkg = packageName.lowercase()
        return when {
            pkg.contains("google") || pkg.contains("gmail") || pkg.contains("youtube") ->
                "Google's one-tap sign-in button will not accept this clone, because Google " +
                    "checks the developer's signing certificate and this clone is signed by OEA. " +
                    "Sign in with your email and password instead — that works."
            else -> null
        }
    }
}
