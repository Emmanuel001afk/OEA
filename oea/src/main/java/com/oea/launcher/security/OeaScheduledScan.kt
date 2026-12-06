package com.oea.launcher.security

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File

/**
 * The scan the alarm runs.
 *
 * The same code read as the visible one, without a screen. It exists as its own object
 * for one reason: the code that runs while nobody is watching has to be testable
 * without an Activity, and the summary it produces is what the history stores.
 */
internal object OeaScheduledScan {

    /** How many apps a single scheduled run will read, so it cannot run all night. */
    private const val MAX_APPS = 400

    /** The run to record, and the report body to store beside it. */
    data class Outcome(val run: OeaScanHistory.Run, val body: String)

    fun run(context: Context): Outcome {
        val started = System.currentTimeMillis()
        val manager = context.packageManager
        val apps = manager.getInstalledApplications(0)
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .take(MAX_APPS)

        var read = 0
        var unread = 0
        val flagged = ArrayList<String>()
        // How many were left for the next run. Computed from the same filter, not from
        // the truncated list, so the number is the truth rather than a guess.
        val userApps = manager.getInstalledApplications(0)
            .count { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
        val skipped = (userApps - apps.size).coerceAtLeast(0)

        apps.forEach { app ->
            if (Thread.currentThread().isInterrupted) return@forEach
            val apk = app.sourceDir?.let(::File)
            if (apk == null || !apk.isFile) {
                unread++
                return@forEach
            }
            val report = runCatching { OeaMalwareScanner.scan(apk) }.getOrNull()
            if (report == null || report.verdict == OeaMalwareEngine.Verdict.UNSCANNED) {
                unread++
                return@forEach
            }
            read++
            if (report.detections.isNotEmpty()) {
                val label = runCatching { manager.getApplicationLabel(app).toString() }
                    .getOrDefault(app.packageName)
                flagged += "• $label (${app.packageName})\n  " +
                    OeaMalwareEngine.verdictLabel(report.verdict) + " — " +
                    report.detections.joinToString(", ") { it.title }
            }
        }

        val seconds = ((System.currentTimeMillis() - started) / 1000).coerceAtLeast(1)
        val body = buildString {
            append("Scheduled scan complete\n")
            append("Apps read: ").append(read).append(" of ").append(apps.size).append('\n')
            append("Findings: ").append(flagged.size).append('\n')
            append("Duration: ").append(seconds).append("s\n")
            if (unread > 0) append("Unreadable: ").append(unread).append(" (not judged)\n")
            if (skipped > 0) append("Deferred: ").append(skipped).append(" (over the nightly limit)\n")
            append('\n')
            if (flagged.isEmpty()) {
                append("No rule matched in any readable app.\n\n")
                append(OeaMalwareEngine.methodSentence())
            } else {
                append(flagged.joinToString("\n"))
            }
        }
        return Outcome(
            run = OeaScanHistory.Run(
                kind = "scheduled",
                label = "Scheduled scan",
                at = System.currentTimeMillis(),
                examined = read,
                findings = flagged.size,
                worst = flagged.firstOrNull()?.substringAfter("— ")?.take(80).orEmpty(),
            ),
            body = body
        )
    }
}
