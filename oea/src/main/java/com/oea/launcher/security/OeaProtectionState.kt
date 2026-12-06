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
    ) {
        val flagged: Int get() = high + review + low
        val clean: Boolean get() = flagged == 0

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
            .apply()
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
