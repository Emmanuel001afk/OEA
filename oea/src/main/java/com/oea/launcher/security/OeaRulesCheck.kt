package com.oea.launcher.security

import android.content.Context

/**
 * The rules check, run when nobody is watching.
 *
 * Shared by the daily alarm and by the install watcher, because both of them are
 * "check the declarations of every installed app" and two copies of that would
 * eventually disagree about what a check is.
 *
 * It writes into [OeaProtectionState], which is what the Security screen reads, so an
 * automatic check updates the home card instead of running invisibly.
 */
internal object OeaRulesCheck {

    /**
     * Reads every installed app and records the outcome.
     *
     * Returns null when the app list could not be read at all — that is not a clean
     * phone and must not be recorded as one.
     */
    fun run(context: Context, trigger: String): OeaThreatEngine.Report? {
        val facts = OeaAppAudit.collect(context) ?: return null
        val report = OeaThreatEngine.assessInstalled(
            facts,
            OeaAppAudit.allowedPackages(context),
            context.packageName
        )
        // The allow list is the user's decision, not a clean result: it is counted in
        // the report so the screen can say how many apps were not judged.
        OeaProtectionState.record(context, report, trigger)
        return report
    }
}
