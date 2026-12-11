package com.oea.launcher.split

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.widget.Toast
import com.oea.launcher.assistant.OeaAssistant
import com.oea.launcher.hns.OeaCloneSplitActivity
import com.oea.launcher.hns.OeaHnsCloneInstall
import com.oea.launcher.hns.OeaHnsSplitActivity
import com.oea.launcher.hns.OeaHnsStore
import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.multitask.OeaFloatingWindows
import com.oea.launcher.multitask.OeaMultitaskIntents

/**
 * Opens two apps side by side using Android's own split screen.
 *
 * Android only pairs an adjacent launch with the task that is *currently* in
 * front. Launching the second app on a fixed timer therefore fails whenever the
 * first app is still starting: the second one simply opens full screen on top
 * (and Back then flips between them). OEA instead:
 *
 * 1. opens the first app full screen;
 * 2. waits until Android reports it is really in front (OEA Assistant window
 *    events, else Usage access, else a cold-start-safe delay);
 * 3. Android 12L+ (API 32): opens the second app with
 *    FLAG_ACTIVITY_LAUNCH_ADJACENT, which makes Android enter split screen with
 *    the first app in the other half.
 *    Android 7–12 (API 24–31): LAUNCH_ADJACENT only works once split screen is
 *    active, so OEA Assistant first docks the first app with the system split
 *    toggle, then the second app fills the other half;
 * 4. with OEA Assistant, verifies that two app windows really share the screen
 *    and, if the device kept them full screen, recovers once through the system
 *    split-screen toggle.
 */
object OeaSplitLauncher {
    data class Result(val success: Boolean, val message: String)

    private val main = Handler(Looper.getMainLooper())

    /**
     * Splits two packages. The package-name form is what Settings and voice
     * commands use, so it goes through the same resolver as an app entry:
     * asking the package for its default entry point opened OEA Home for every
     * OEA tool, because they all share one package.
     */
    fun launchPair(context: Context, first: String, second: String): Result {
        if (first.isBlank() || second.isBlank() || first == second) return Result(false, "Choose two different apps.")
        if (OeaFloatingWindows.defaultMode(context) == OeaFloatingWindows.MODE_OEA) {
            // A package name is not enough to identify one of OEA's own apps: they
            // all share this package, so "split com.oea.launcher twice" cannot say
            // which two. The Home pair and the app list know the component; Settings,
            // Console and a voice command do not.
            val own = context.packageName
            if (first == own || second == own) {
                return Result(
                    false,
                    "OEA's own apps all share one package, so OEA cannot tell which two you mean " +
                        "from a package name. Split them from Home, where each app is named."
                )
            }
            val c1 = OeaFloatingWindows.resolveOeaCloneByPackage(context, first, first.substringAfterLast('.'))
                ?: return Result(false, "Clone $first in H&S first (or turn on Auto-prepare in H&S Settings).")
            val c2 = OeaFloatingWindows.resolveOeaCloneByPackage(context, second, second.substringAfterLast('.'))
                ?: return Result(false, "Clone $second in H&S first (or turn on Auto-prepare in H&S Settings).")
            if (c1.virtual || c2.virtual) {
                val pockets = listOf(c1, c2).filter { it.virtual }
                    .joinToString(" and ") { it.displayLabel }
                return Result(
                    false,
                    "$pockets runs inside OEA as a pocket app — there is no package " +
                        "to install. Split it again once its pocket window opens."
                )
            }
            if (!c1.installed || !c2.installed) {
                // Cloning is the only thing that makes a real app splittable, so
                // start it for whichever half is not ready rather than refusing.
                if (!c1.installed) OeaHnsCloneInstall.request(context, c1)
                if (!c2.installed) OeaHnsCloneInstall.request(context, c2)
                return Result(
                    true,
                    "OEA is cloning ${listOf(c1, c2).filter { !it.installed }.joinToString(" and ") { it.displayLabel }}. " +
                        "Android will ask you to confirm; split them again afterwards."
                )
            }
            OeaCloneSplitActivity.open(
                context,
                OeaCloneSplitActivity.Target(c1.installedPackage, c1.displayLabel),
                OeaCloneSplitActivity.Target(c2.installedPackage, c2.displayLabel)
            )
            return Result(true, "Opened OEA Split Screen with two real apps.")
        }
        val a = OeaMultitaskIntents.resolve(context, first, null)
            ?: return Result(false, "The first app cannot be launched.")
        val b = OeaMultitaskIntents.resolve(context, second, null)
            ?: return Result(false, "The second app cannot be launched.")
        OeaMultitaskIntents.record(context, first, a.component?.className)
        OeaMultitaskIntents.record(context, second, b.component?.className)
        return launchPair(context, a, b)
    }

    /** What one half of a split should launch. */
    private fun splitTarget(context: Context, app: OeaAppInfo): OeaCloneSplitActivity.Target? {
        if (app.packageName == context.packageName) {
            return OeaCloneSplitActivity.Target(app.packageName, app.label, app.className)
        }

        val clone = OeaFloatingWindows.resolveOeaClone(context, app) ?: return null
        // A clone that exists but is not installed yet still has a package name: the
        // cloner derives it from the source package, deterministically. Returning it
        // lets the caller start the install below instead of refusing — which is what
        // used to happen, and it made Auto-prepare look broken: the record had just
        // been created, and the split still said to clone the app first.
        val targetPackage = clone.installedPackage.ifBlank {
            com.oea.launcher.hns.OeaAxmlPatcher.suggestedClonePackage(clone.sourcePackage)
        }
        return OeaCloneSplitActivity.Target(targetPackage, clone.displayLabel)
    }

    /**
     * Why a split could not start, in terms of what the user can actually change.
     *
     * Telling someone to turn on Auto-prepare while it is already on is worse than
     * saying nothing, so the two cases are told apart here.
     */
    private fun notPrepared(context: Context, app: OeaAppInfo): String =
        if (com.oea.launcher.hns.OeaHnsStore.autoCloneOnMultitask(context)) {
            "${app.label} could not be prepared for OEA Split. Open H&S and clone it there, then split again."
        } else {
            "Clone ${app.label} in H&S first (or turn on Auto-prepare in H&S Settings)."
        }

    private fun OeaAppInfo.isInstalledClone(context: Context): Boolean =
        OeaFloatingWindows.resolveOeaClone(context, this)?.installed == true

    /** Splits two app entries strictly according to the selected Multitask mode (OEA vs Android). */
    fun launchPair(context: Context, first: OeaAppInfo, second: OeaAppInfo): Result {
        if (OeaFloatingWindows.defaultMode(context) == OeaFloatingWindows.MODE_OEA) {
            val own = context.packageName
            val bothOwn = first.packageName == own && second.packageName == own

            // Two of OEA's own apps: their Views are OEA's, so they mount straight
            // into the two panes. No display, no projection, and they behave exactly
            // as they do full screen.
            if (bothOwn) {
                val c1 = OeaFloatingWindows.resolveOeaClone(context, first)
                    ?: return Result(false, notPrepared(context, first))
                val c2 = OeaFloatingWindows.resolveOeaClone(context, second)
                    ?: return Result(false, notPrepared(context, second))
                // The same component twice means two copies of one app, which is a
                // legitimate thing to ask for — but it needs a second clone, not the
                // same record in both panes.
                // Splitting the same app twice is still multitasking making a clone,
                // so it is filed in the Pocket with everything else multitasking made
                // rather than in the unlimited shelf the user curates by hand.
                val secondRecord = if (c1.id == c2.id) {
                    OeaHnsStore.createClone(
                        context = context,
                        packageName = second.packageName,
                        className = second.className,
                        label = second.label,
                        section = OeaHnsStore.Section.POCKET
                    )
                } else c2
                OeaHnsSplitActivity.open(context, c1.id, secondRecord.id)
                return Result(true, "Opened OEA Split Screen.")
            }

            // Every other pairing needs a display per pane. A general app has to be
            // an installed clone; OEA's own apps can be projected directly, because
            // their activities are already embeddable.
            val pockets = listOf(first, second).filter {
                it.packageName != own &&
                    OeaFloatingWindows.resolveOeaClone(context, it)?.virtual == true
            }
            if (pockets.isNotEmpty()) {
                val names = pockets.joinToString(" and ") { it.label }
                return Result(
                    false,
                    "$names runs inside OEA as a pocket app — there is no package " +
                        "to install. Split it again once its pocket window opens."
                )
            }
            val t1 = splitTarget(context, first)
                ?: return Result(false, notPrepared(context, first))
            val t2 = splitTarget(context, second)
                ?: return Result(false, notPrepared(context, second))
            val missing = listOfNotNull(
                first.takeIf { it.packageName != own && !it.isInstalledClone(context) },
                second.takeIf { it.packageName != own && !it.isInstalledClone(context) }
            )
            if (missing.isNotEmpty()) {
                missing.forEach { app ->
                    OeaFloatingWindows.resolveOeaClone(context, app)?.let { OeaHnsCloneInstall.request(context, it) }
                }
                return Result(
                    true,
                    "OEA is cloning ${missing.joinToString(" and ") { it.label }}. Android will ask you " +
                        "to confirm; split them again afterwards."
                )
            }
            OeaCloneSplitActivity.open(context, t1, t2)
            return Result(true, "Opened OEA Split Screen.")
        }
        if (first.packageName == second.packageName && first.className == second.className) {
            return Result(false, "Choose two different apps.")
        }
        val a = OeaMultitaskIntents.resolve(context, first)
            ?: return Result(false, "${first.label} cannot be launched.")
        val b = OeaMultitaskIntents.resolve(context, second)
            ?: return Result(false, "${second.label} cannot be launched.")
        OeaMultitaskIntents.record(context, first)
        OeaMultitaskIntents.record(context, second)
        return launchPair(context, a, b)
    }

    fun launchPair(context: Context, firstIntent: Intent, secondIntent: Intent): Result {
        if (Build.VERSION.SDK_INT < 24) return Result(false, "Android 7.0 or newer is required for split screen.")
        val app = context.applicationContext
        val modern = Build.VERSION.SDK_INT >= 32
        if (!modern && !OeaAssistant.isConnected()) {
            // Opening both apps without split support only stacks them full
            // screen, which is exactly what split screen is meant to avoid.
            return Result(false, "Turn on OEA Assistant so OEA can enter split screen on this Android version.")
        }
        // Preserve existing task state; CLEAR_TOP can destroy/recreate an app's
        // activity stack and is not required to request adjacent placement.
        val a = Intent(firstIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val b = Intent(secondIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
        return runCatching {
            app.startActivity(a)
            SplitSession(app, a, b, modern).start()
            Result(true, "Opening split screen…")
        }.getOrElse {
            Result(false, "Android/OEM rejected split screen: ${it.message ?: "unsupported"}")
        }
    }

    private class SplitSession(
        private val app: Context,
        private val first: Intent,
        private val second: Intent,
        private val modern: Boolean
) {
        private val firstPackage = first.component?.packageName ?: first.`package`
        private val launchedAt = System.currentTimeMillis()
        private var recovered = false

        fun start() {
            awaitFirstInFront { main.postDelayed({ openSecond() }, SETTLE_MS) }
        }

        private fun openSecond() {
            if (modern) {
                launch(second)
            } else {
                OeaAssistant.toggleSplitScreen()
                main.postDelayed({ launch(second) }, DOCK_SETTLE_MS)
            }
            if (OeaAssistant.isConnected()) main.postDelayed({ verify() }, VERIFY_DELAY_MS)
        }

        private fun verify() {
            if (OeaAssistant.isSplitScreenActive()) return
            if (recovered) {
                toast("Android kept these apps full screen. One of them may not support split screen.")
                return
            }
            recovered = true
            // The second app opened full screen. Dock it with the system split
            // toggle, then bring the first app into the other half.
            if (!OeaAssistant.toggleSplitScreen()) {
                toast("This device didn't allow split screen for these apps.")
                return
            }
            main.postDelayed({
                launch(Intent(first).addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT))
                main.postDelayed({ verify() }, VERIFY_DELAY_MS)
            }, DOCK_SETTLE_MS)
        }

        private fun launch(intent: Intent) {
            runCatching { app.startActivity(intent) }
                .onFailure { toast("Android/OEM rejected split screen: ${it.message ?: "unsupported"}") }
        }

        /** Calls [then] once the first app is really in front, or after a cold-start-safe fallback. */
        private fun awaitFirstInFront(then: () -> Unit) {
            val pkg = firstPackage
            if (pkg == null) {
                main.postDelayed(then, FALLBACK_DELAY_MS)
                return
            }
            if (OeaAssistant.isConnected() && OeaAssistant.watchForeground(pkg, FOREGROUND_TIMEOUT_MS) { then() }) return
            if (hasUsageAccess()) {
                pollUsage(pkg, SystemClock.uptimeMillis() + FOREGROUND_TIMEOUT_MS, then)
                return
            }
            main.postDelayed(then, FALLBACK_DELAY_MS)
        }

        private fun pollUsage(pkg: String, deadline: Long, then: () -> Unit) {
            if (resumedSinceLaunch(pkg) || SystemClock.uptimeMillis() >= deadline) {
                then()
                return
            }
            main.postDelayed({ pollUsage(pkg, deadline, then) }, USAGE_POLL_MS)
        }

        private fun resumedSinceLaunch(pkg: String): Boolean = runCatching {
            val usm = app.getSystemService(UsageStatsManager::class.java) ?: return false
            val events = usm.queryEvents(launchedAt - 1_000L, System.currentTimeMillis())
            val event = UsageEvents.Event()
            var seen = false
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val resumed = if (Build.VERSION.SDK_INT >= 29) {
                    event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                } else {
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                }
                if (resumed && event.packageName == pkg && event.timeStamp >= launchedAt - 250L) seen = true
            }
            seen
        }.getOrDefault(false)

        // One capability layer decides what OEA can read; this keeps split screen
        // in step with the Permissions & access screen instead of its own check.
        private fun hasUsageAccess(): Boolean = com.oea.launcher.privilege.OeaPrivileges.canReadUsage(app)

        private fun toast(message: String) {
            main.post { Toast.makeText(app, message, Toast.LENGTH_LONG).show() }
        }
    }

    /** Small pause after the first app is in front, so its task is fully resumed. */
    private const val SETTLE_MS = 220L
    private const val DOCK_SETTLE_MS = 900L
    private const val VERIFY_DELAY_MS = 1_400L
    private const val FOREGROUND_TIMEOUT_MS = 3_000L
    private const val FALLBACK_DELAY_MS = 1_100L
    private const val USAGE_POLL_MS = 120L
}
