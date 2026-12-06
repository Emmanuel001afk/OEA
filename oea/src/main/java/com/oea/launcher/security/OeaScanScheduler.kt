package com.oea.launcher.security

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * The thing that makes "Automatic scan" true.
 *
 * A settings screen that remembers a time and does nothing at that time is worse than
 * having no setting: it tells the user they are protected on a schedule that does not
 * exist. So the toggle writes a preference *and* arms an alarm, and the alarm runs the
 * scan.
 *
 * ## Why an alarm and not WorkManager
 *
 * The scan is a foreground-ish job that ends with a notification-shaped result in the
 * history, it is allowed to run only when the screen is off and the phone idle, and it
 * must fire at roughly a stated time so that the sentence "daily at 14:45" is not a
 * fiction. `AlarmManager.setInexactRepeating` does exactly that with no dependency and
 * no library to add — the project has a rule against pulling one in for this.
 *
 * ## What it does not claim
 *
 * Doze can delay an inexact alarm by minutes or, on a phone that has been asleep for
 * days, considerably longer; and a manufacturer that kills background work can drop it
 * outright. The screen says so. The history is the record of what actually ran, so a
 * schedule that was missed is visible rather than silently assumed to have worked.
 */
internal object OeaScanScheduler {

    const val ACTION_RUN_SCHEDULED_SCAN = "com.oea.launcher.SCHEDULED_SCAN"
    private const val REQUEST_CODE = 4711

    private const val PREFS = "oea_security_schedule"
    private const val KEY_ON = "on"
    private const val KEY_HOUR = "hour"
    private const val KEY_MINUTE = "minute"
    /** When a scheduled run last began, so a duplicate delivery is not a second scan. */
    private const val KEY_LAST = "last_run"

    private fun intent(context: Context): PendingIntent {
        val alarm = Intent(context, ScheduledScanReceiver::class.java)
            .setAction(ACTION_RUN_SCHEDULED_SCAN)
        // FLAG_IMMUTABLE is required from Android 12 and correct before it: nothing
        // needs to rewrite this intent.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, REQUEST_CODE, alarm, flags)
    }

    /** Arms the daily scan at [hour]:[minute], replacing any previous schedule. */
    fun arm(context: Context, hour: Int, minute: Int) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = intent(context)
        // An alarm set in the past would fire immediately and then every interval from
        // there, which reads as "it scanned at a random time". Start from the next
        // occurrence of the chosen wall clock.
        val next = nextRun(hour, minute)
        val interval = AlarmManager.INTERVAL_DAY
        runCatching {
            manager.setInexactRepeating(AlarmManager.RTC_WAKEUP, next, interval, pending)
        }.onFailure {
            // Some OEM builds restrict repeating alarms. A single alarm that re-arms
            // itself still works and is better than a toggle that does nothing.
            runCatching { manager.set(AlarmManager.RTC_WAKEUP, next, pending) }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ON, true).putInt(KEY_HOUR, hour).putInt(KEY_MINUTE, minute).apply()
    }

    fun cancel(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        runCatching { manager?.cancel(intent(context)) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, false).apply()
    }

    /** Re-arms after a reboot, when every alarm on the device has been dropped. */
    fun restore(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ON, false)) {
            arm(context, prefs.getInt(KEY_HOUR, 3), prefs.getInt(KEY_MINUTE, 0))
            return
        }
        // The rules check has its own toggle and must survive a reboot too.
        if (OeaProtectionState.automatic(context)) {
            val (hour, minute) = OeaProtectionState.automaticTime(context)
            arm(context, hour, minute)
        }
    }

    /** True when this delivery should run, i.e. no run has happened in the last 20 hours. */
    internal fun shouldRunNow(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Either automatic check being on is reason enough to wake: the security
        // screen lets the user choose the code scan and the rules check separately,
        // and the alarm is shared between them.
        if (!prefs.getBoolean(KEY_ON, false) && !OeaProtectionState.automatic(context)) return false
        val last = prefs.getLong(KEY_LAST, 0L)
        return System.currentTimeMillis() - last > 20L * 60 * 60 * 1000
    }

    internal fun markRan(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST, System.currentTimeMillis()).apply()
    }

    /** True when the user switched on the automatic code / hash scan. */
    internal fun codeScanEnabled(context: Context): Boolean =
        context.getSharedPreferences("oea_security_schedule", Context.MODE_PRIVATE)
            .getBoolean(KEY_ON, false)

    private fun nextRun(hour: Int, minute: Int): Long {
        val calendar = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, hour)
            set(java.util.Calendar.MINUTE, minute)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return calendar.timeInMillis
    }
}

/**
 * Receives the daily alarm.
 *
 * It performs the same code read the screen does, on a background thread, and writes the
 * outcome into the same history the screen reads. Running it from a receiver rather than
 * opening an Activity is deliberate: an alarm that throws a window in the user's face at
 * three in the morning is an alarm they will turn off.
 */
class ScheduledScanReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != OeaScanScheduler.ACTION_RUN_SCHEDULED_SCAN) return
        if (!OeaScanScheduler.shouldRunNow(context)) return
        OeaScanScheduler.markRan(context)

        val app = context.applicationContext
        val pending = goAsync()
        Thread({
            try {
                // The code scan only records a history entry when it is switched on.
                // Running it regardless would mean the history filled with scans the
                // user had turned off.
                if (OeaScanScheduler.codeScanEnabled(app)) {
                    val outcome = OeaScheduledScan.run(app)
                    OeaScanHistory.record(app, outcome.run)
                    OeaScanHistory.rememberReport(app, "Scheduled scan", outcome.body)
                }
                // The rules check feeds the security home card, which is the thing a
                // person actually looks at. It costs seconds and needs nothing.
                if (OeaProtectionState.automatic(app)) {
                    OeaRulesCheck.run(app, "scheduled")
                }
                // Re-arm at 24 hours: covers the single-alarm fallback in `arm`.
                OeaScanScheduler.restore(app)
            } catch (error: Throwable) {
                // A scheduled scan that fails must leave a trace, or the history will
                // show a clean gap and read as "checked and fine".
                runCatching {
                    OeaScanHistory.record(
                        app,
                        OeaScanHistory.Run(
                            kind = "scheduled",
                            label = "Scheduled scan",
                            at = System.currentTimeMillis(),
                            examined = 0,
                            findings = 0,
                            worst = "Could not run: " + (error.message ?: error.javaClass.simpleName)
                        )
                    )
                }
            } finally {
                pending.finish()
            }
        }, "oea-scheduled-scan").start()
    }
}

/**
 * Re-arms the daily scan after a reboot or an app update.
 *
 * A reboot clears every alarm on the device. The preference survives, so without this
 * the screen would keep saying "Daily at 14:45" for a scan the system had already
 * forgotten — the most misleading state the feature could be in.
 */
class ScanScheduleRestoreReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON" -> OeaScanScheduler.restore(context.applicationContext)
        }
    }
}
