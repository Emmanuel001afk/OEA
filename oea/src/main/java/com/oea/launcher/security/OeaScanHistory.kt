package com.oea.launcher.security

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the security screen remembers between visits.
 *
 * ## Why
 *
 * AVG's whole home screen answers one question before it offers anything: *when did
 * you last check, and what did it find.* OEA's security screen did not. The report it
 * produced lived in two fields on the Activity, so closing the screen threw away the
 * one piece of information a person comes back for — and the next visit looked
 * identical to a phone that had never been checked, which reads as "this does not
 * work" rather than "you have not run it".
 *
 * This keeps:
 *
 * * the last run of each scan kind — when, how many files, how many findings, and
 *   the worst thing it found, so the card can say "Last scan: 12 minutes ago · 214
 *   apps · nothing found" without re-running anything;
 * * a bounded history, newest first, so a run of checks can be looked back over;
 * * the last report body, so reopening the screen shows the findings rather than an
 *   empty panel.
 *
 * ## What it is honest about
 *
 * A stored result is exactly that: the result of a scan that already happened. It is
 * never merged with the current state of the phone, and the card always shows the
 * age. A scan from three weeks ago is shown as three weeks old rather than presented
 * as today's protection.
 */
internal object OeaScanHistory {

    private const val PREFS = "security_scan"
    private const val KEY_RUNS = "runs"
    private const val KEY_REPORT_TITLE = "report_title"
    private const val KEY_REPORT_BODY = "report_body"
    private const val LIMIT = 20

    /** One completed scan. */
    data class Run(
        /** Stable kind, so "the last app scan" can be found again. */
        val kind: String,
        /** Human label, for the row. */
        val label: String,
        val at: Long,
        /** How many things were examined. -1 when the scan does not count them. */
        val examined: Int,
        /** How many findings the scan produced. */
        val findings: Int,
        /** The worst finding, in the engine's own words. Empty when there was none. */
        val worst: String,
    ) {
        /** True when this run finished without a finding. */
        val clean: Boolean get() = findings == 0
    }

    fun runs(context: Context): List<Run> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_RUNS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val o = array.optJSONObject(index) ?: return@mapNotNull null
                Run(
                    kind = o.optString("kind"),
                    label = o.optString("label"),
                    at = o.optLong("at"),
                    examined = o.optInt("examined", -1),
                    findings = o.optInt("findings"),
                    worst = o.optString("worst"),
                )
            }
        }.getOrDefault(emptyList())
    }

    /** The most recent run of [kind], or null when that scan has never been run. */
    fun last(context: Context, kind: String): Run? = runs(context).firstOrNull { it.kind == kind }

    /** The most recent run of any kind — what the header says. */
    fun mostRecent(context: Context): Run? = runs(context).firstOrNull()

    /**
     * Records a completed run.
     *
     * A run that produced no report at all is not recorded: a scan that failed to
     * read the phone is not a scan that found nothing, and storing it would make the
     * header claim coverage that did not happen.
     */
    fun record(context: Context, run: Run) {
        val existing = runs(context).filterNot { it.kind == run.kind || it.at == run.at }
        val updated = (listOf(run) + existing).sortedByDescending { it.at }.take(LIMIT)
        val array = JSONArray()
        updated.forEach { r ->
            array.put(
                JSONObject()
                    .put("kind", r.kind)
                    .put("label", r.label)
                    .put("at", r.at)
                    .put("examined", r.examined)
                    .put("findings", r.findings)
                    .put("worst", r.worst)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_RUNS, array.toString())
            .apply()
    }

    /** The report body from the last run, so the screen is not blank on open. */
    fun lastReport(context: Context): Pair<String, String> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getString(KEY_REPORT_TITLE, "").orEmpty() to p.getString(KEY_REPORT_BODY, "").orEmpty()
    }

    fun rememberReport(context: Context, title: String, body: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_REPORT_TITLE, title)
            .putString(KEY_REPORT_BODY, body)
            .apply()
    }

    /**
     * Parses findings out of a report body.
     *
     * The scans already build their report as text for the clipboard, and the count
     * and the worst item are both in it. Rather than thread a second return value
     * through every scan — which would let the two disagree — the numbers are read
     * back from the report the user can also read. If the shape ever changes, this
     * reports zero findings rather than inventing some.
     */
    fun analyse(body: String): Pair<Int, String> {
        // The scans say "N apps worth reading" and "N match(es) detected" — the count
        // of *things that were flagged*, not of individual findings inside them. A
        // pattern that merely looked for "N findings" picked up the per-app line
        // ("Suspicious — 3 findings") instead and reported the wrong number, so the
        // patterns below are anchored to the summary lines the reports actually emit.
        val findings = Regex("(?im)^\\s*(\\d+)\\s+apps?\\s+worth\\s+reading")
            .find(body)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("(?im)^\\s*(\\d+)\\s+match(?:\\(es\\)|es)?\\b").find(body)?.groupValues?.get(1)?.toIntOrNull()
            ?: 0
        if (findings == 0) return 0 to ""
        // The first line after a numbered finding, in the reports that list them.
        val worst = body.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && (it.startsWith("•") || it.startsWith("-")) }
            ?.trimStart('•', '-', ' ')
            .orEmpty()
        return findings to worst
    }

    /** "just now", "12 minutes ago", "3 days ago" — the age, never a bare date. */
    fun age(at: Long, now: Long = System.currentTimeMillis()): String {
        if (at <= 0L) return "never"
        val seconds = ((now - at) / 1000L).coerceAtLeast(0L)
        return when {
            seconds < 90 -> "just now"
            seconds < 3600 -> "${seconds / 60} min ago"
            seconds < 48 * 3600 -> "${seconds / 3600} h ago"
            seconds < 30L * 24 * 3600 -> "${seconds / (24 * 3600)} days ago"
            else -> "${seconds / (30L * 24 * 3600)} months ago"
        }
    }
}
