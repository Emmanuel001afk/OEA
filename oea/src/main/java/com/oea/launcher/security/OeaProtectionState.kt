package com.oea.launcher.security

import android.content.Context

/**
 * What the Security screen remembers about the last check.
 *
 * ## Why this is not [OeaScanHistory]
 *
 * OEA has two scanners and they answer different questions:
 *
 * * [OeaThreatEngine] reads **declarations** — what each installed app can do. It is
 *   the scan that runs on a fresh install, needs no list and no network, and is the
 *   one the Security screen leads with.
 * * [OeaMalwareEngine] reads **code** — permission shapes plus what is actually inside
 *   the APK, and optionally a hash list. It is reached from the scan screen.
 *
 * They were keeping their results in different places, and the Security screen was
 * showing a summary it recomputed by opening the app list every time it was drawn.
 * This is the one record both can write, so "when did I last check" has one answer.
 *
 * ## Honest by construction
 *
 * A stored check is what happened, and the screen always prints its age. Nothing here
 * is merged with the phone's current state — an app uninstalled since the last check
 * still counts in that check's numbers, because that is what the check found.
 */
internal object OeaProtectionState {

    private const val PREFS = "oea_protection"
    private const val KEY_AT = "at"
    private const val KEY_VERDICT = "verdict"
    private const val KEY_CHECKED = "checked"
    private const val KEY_HIGH = "high"
    private const val KEY_REVIEW = "review"
    private const val KEY_LOW = "low"
    private const val KEY_TRIGGER = "trigger"
    private const val KEY_FINDINGS = "findings"

    /** The last check, or null when the rules have never run on this phone. */
    data class Snapshot(
        val at: Long,
        val verdict: OeaThreatEngine.Verdict,
        val checked: Int,
        val high: Int,
        val review: Int,
        val low: Int,
        /**
         * What started it. `manual` is a user pressing the button, `scheduled` is the
         * daily alarm, `install` is a package broadcast. A check the user did not ask
         * for should say so rather than appearing to be one they remember running.
         */
        val trigger: String,
        /**
         * The apps the check actually flagged, in the order it found them.
         *
         * Counts alone were the whole problem with this screen: it could say "1 app is
         * worth checking" and had no way to name the app, so the finding could not be
         * opened, checked or acted on - and a person reading it could not tell whether
         * the scan had done anything at all. This is what "Check again" produced, kept
         * so it survives the sheet being dismissed.
         */
        val findings: List<Flagged> = emptyList(),
    ) {
        val flagged: Int get() = high + review + low
        val clean: Boolean get() = flagged == 0

        /**
         * How many apps the card is actually offering to show.
         *
         * The headline names one severity at a time, so on a report of 1 high and 15 to
         * review it said "1 app needs attention" beside a subheading that said "15 to
         * review" - two different numbers for one check, with nothing on screen to
         * account for the gap. Once the findings are stored the list is the collection
         * of apps the card is pointing at, so the count comes from the list itself.
         */
        val named: Int get() = if (findings.isNotEmpty()) findings.size else flagged

        /** The headline the home card prints. Never "your phone is safe". */
        fun headline(): String = when {
            verdict == OeaThreatEngine.Verdict.HIGH ->
                "$high ${if (high == 1) "app needs" else "apps need"} attention"
            verdict == OeaThreatEngine.Verdict.REVIEW ->
                "$review ${if (review == 1) "app is" else "apps are"} worth checking"
            verdict == OeaThreatEngine.Verdict.LOW ->
                "$low ${if (low == 1) "app is" else "apps are"} worth a look"
            else -> "Nothing stood out"
        }

        /**
         * The headline when the list of flagged apps is available, so the sentence and
         * the rows below it are counting the same thing.
         *
         * "1 app needs attention" over a list of sixteen is technically true and useless:
         * the person reading it wants to know how many apps they are being shown. The
         * severity is still named, so the sentence keeps saying the worst of it.
         */
        fun summary(): String {
            val shown = named
            if (shown == 0) return headline()
            val apps = if (shown == 1) "app" else "apps"
            return when (verdict) {
                OeaThreatEngine.Verdict.HIGH -> "$shown $apps to look at, starting with the urgent ones"
                OeaThreatEngine.Verdict.REVIEW -> "$shown $apps are worth checking"
                OeaThreatEngine.Verdict.LOW -> "$shown $apps worth a look"
                else -> headline()
            }
        }
    }

    fun last(context: Context): Snapshot? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = p.getLong(KEY_AT, 0L)
        if (at <= 0L) return null
        return Snapshot(
            at = at,
            verdict = runCatching { OeaThreatEngine.Verdict.valueOf(p.getString(KEY_VERDICT, "") ?: "") }
                .getOrDefault(OeaThreatEngine.Verdict.CLEAN),
            checked = p.getInt(KEY_CHECKED, 0),
            high = p.getInt(KEY_HIGH, 0),
            review = p.getInt(KEY_REVIEW, 0),
            low = p.getInt(KEY_LOW, 0),
            trigger = p.getString(KEY_TRIGGER, "manual") ?: "manual",
            findings = readFindings(p.getString(KEY_FINDINGS, null)),
        )
    }

    /** Stores a completed rules check. */
    fun record(context: Context, report: OeaThreatEngine.Report, trigger: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_AT, System.currentTimeMillis())
            .putString(KEY_VERDICT, report.verdict.name)
            .putInt(KEY_CHECKED, report.checked)
            .putInt(KEY_HIGH, report.high)
            .putInt(KEY_REVIEW, report.review)
            .putInt(KEY_LOW, report.low)
            .putString(KEY_TRIGGER, trigger)
            .putString(KEY_FINDINGS, writeFindings(report))
            .apply()
    }

    /** One flagged app, as much as the Security screen needs to show and open it. */
    data class Flagged(
        val packageName: String,
        val label: String,
        /** `HIGH`, `MEDIUM` or `LOW` — the worst finding against this app. */
        val severity: String,
        /** The first finding's title, so the row says *why* without opening it. */
        val reason: String,
        val findings: Int,
    )

    /*
     * Stored as one line per app, tab separated, for the same reason the fault log is
     * text: a single malformed line loses that app and no more, and the record stays
     * readable with any editor if it ever has to be inspected by hand.
     */
    private fun writeFindings(report: OeaThreatEngine.Report): String =
        report.assessments.joinToString("\n") { assessment ->
            val worst = assessment.highest ?: OeaThreatEngine.Severity.LOW
            listOf(
                assessment.facts.packageName,
                assessment.facts.label,
                worst.name,
                assessment.findings.firstOrNull()?.title.orEmpty(),
                assessment.findings.size.toString(),
            ).joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ') }
        }

    private fun readFindings(raw: String?): List<Flagged> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split('\n').mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 5 || parts[0].isBlank()) return@mapNotNull null
            Flagged(
                packageName = parts[0],
                label = parts[1].ifBlank { parts[0] },
                severity = parts[2].ifBlank { "LOW" },
                reason = parts[3],
                findings = parts[4].toIntOrNull() ?: 1,
            )
        }
    }

    /**
     * How the last check started, in a phrase that fits after a date.
     *
     * Only the two automatic triggers are described. A manual check needs no
     * explanation, so it returns null and the caller prints nothing.
     */
    fun triggerNote(snapshot: Snapshot): String? = when (snapshot.trigger) {
        "scheduled" -> "ran automatically"
        "install" -> "ran when an app was installed"
        else -> null
    }

    // ------------------------------------------------------------ automatic checks

    private const val KEY_AUTO = "auto_rules"
    private const val KEY_HOUR = "auto_hour"
    private const val KEY_MINUTE = "auto_minute"

    fun automatic(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO, false)

    fun automaticTime(context: Context): Pair<Int, Int> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getInt(KEY_HOUR, 3) to p.getInt(KEY_MINUTE, 0)
    }

    fun setAutomatic(context: Context, on: Boolean, hour: Int, minute: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO, on)
            .putInt(KEY_HOUR, hour)
            .putInt(KEY_MINUTE, minute)
            .apply()
    }
}
