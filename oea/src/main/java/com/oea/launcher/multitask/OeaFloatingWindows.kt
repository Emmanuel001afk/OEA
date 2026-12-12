package com.oea.launcher.multitask

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import com.oea.launcher.hns.OeaHnsFloatManager
import com.oea.launcher.hns.OeaHnsCloneInstall
import com.oea.launcher.hns.OeaHnsStore
import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.multitask.projection.OeaLiveWindowManager

/**
 * Entry point for OEA's Floating Multitasking Window.
 *
 * The window itself lives in [OeaFloatingWindowService], an
 * AccessibilityService, using Android's accessibility-overlay window type.
 * This permission is separate from OEA Assistant, and it only grants OEA's
 * own overlay surface—not the ability to embed arbitrary apps. This object is what the rest of
 * OEA talks to: it answers "is the feature on?", "is the service
 * bound?", opens the right Settings page, and forwards show/hide
 * commands to the running service.
 *
 * Two switches are involved, on purpose:
 *   1. Android's Accessibility switch for "OEA Floating Window"
 *      (the permission to host the overlay and filter key events);
 *   2. OEA's own preference ([setEnabled]), which decides whether
 *      the window should actually be drawn once the service binds.
 */
object OeaFloatingWindows {
    private const val PREFS = "oea_floating_window"
    private const val KEY_ENABLED = "floating_window_enabled"
    private const val KEY_DEFAULT_MODE = "floating_window_default_mode"

    /** The selected default is explicit; never silently request the other service as fallback. */
    const val MODE_NATIVE = "native"
    /** Alias for [MODE_NATIVE] representing Android's system freeform / split-screen engine. */
    const val MODE_ANDROID = MODE_NATIVE
    const val MODE_OEA = "oea"
    fun defaultMode(context: Context): String =
        prefs(context).getString(KEY_DEFAULT_MODE, MODE_OEA)?.takeIf { it == MODE_NATIVE || it == MODE_OEA } ?: MODE_OEA
    fun setDefaultMode(context: Context, mode: String) {
        prefs(context).edit().putString(KEY_DEFAULT_MODE, if (mode == MODE_OEA) MODE_OEA else MODE_NATIVE).apply()
    }
    private const val KEY_WIDTH = "floating_window_width"
    private const val KEY_HEIGHT = "floating_window_height"
    private const val KEY_X = "floating_window_x"
    private const val KEY_Y = "floating_window_y"
    private const val KEY_BALL_X = "floating_ball_x"
    private const val KEY_BALL_Y = "floating_ball_y"

    /** The service component, used for Settings deep-links and checks. */
    fun component(context: Context) = ComponentName(context, OeaFloatingWindowService::class.java)

    /** True when the user wants the floating window on. */
    fun enabled(context: Context) = prefs(context).getBoolean(KEY_ENABLED, false)

    /**
     * Resolves an H&S [OeaHnsStore.CloneRecord] for [app] when running in [MODE_OEA].
     * If [app] is already an H&S virtual clone entry, returns it directly; otherwise
     * returns the linked clone or seamlessly auto-provisions one if [OeaHnsStore.autoCloneOnMultitask]
     * is enabled (default true).
     */
    /**
     * The clone that stands for a package, named by package rather than by app entry.
     *
     * Settings and the split launcher only know a package name, so they cannot use
     * [resolveOeaClone]. This resolves the same way — an existing clone of that
     * package, else a new one when auto-clone is on — and returns null when there is
     * nothing and OEA is not allowed to create it.
     */
    fun resolveOeaCloneByPackage(
        context: Context,
        packageName: String,
        label: String
    ): OeaHnsStore.CloneRecord? {
        // An installed clone asked for by its own package targets its record —
        // never a fresh clone of the clone.
        OeaHnsStore.findByInstalledPackage(context, packageName)?.let { return it }
        OeaHnsStore.findForApp(context, packageName, null)?.let { return it }
        if (!OeaHnsStore.autoCloneOnMultitask(context)) return null
        return OeaHnsStore.ensureClone(
            context = context,
            packageName = packageName,
            className = "",
            label = label,
            showInLauncher = false
        )
    }

    fun resolveOeaClone(context: Context, app: OeaAppInfo): OeaHnsStore.CloneRecord? {
        OeaHnsStore.cloneIdFromClass(app.className)?.let { cid ->
            OeaHnsStore.byId(context, cid)?.let { return it }
        }
        // Same rule as above, for taps that carry a component: if this package
        // IS an installed clone, it already has a record — auto-provisioning
        // here would file a clone of the clone and multiply replicas forever.
        OeaHnsStore.findByInstalledPackage(context, app.packageName)?.let { return it }
        OeaHnsStore.findForApp(context, app.packageName, app.className)?.let { return it }
        if (!OeaHnsStore.autoCloneOnMultitask(context)) return null
        return OeaHnsStore.ensureClone(
            context = context,
            packageName = app.packageName,
            className = app.className,
            label = app.label,
            showInLauncher = false
        )
    }

    /** Routes floating-window requests strictly through the user's selected default mode. */
    fun launchDefault(context: Context, app: OeaAppInfo): OeaMultitaskLauncher.Result {
        if (defaultMode(context) == MODE_NATIVE) {
            return OeaMultitaskLauncher.launchFloating(context, app)
        }
        // MODE_OEA. OEA's own mini-apps float natively: their Views are OEA's, so
        // they go straight into an OEA overlay window with no projection at all.
        if (app.packageName == context.packageName) {
            if (!OeaHnsFloatManager.canDrawFloating(context)) {
                return OeaMultitaskLauncher.Result(
                    false,
                    "Allow \"Display over other apps\" once in OEA Settings › Multitasking so OEA can draw floating windows."
                )
            }
            val clone = resolveOeaClone(context, app)
                ?: return OeaMultitaskLauncher.Result(
                    false,
                    "${app.label} has no H&S workspace instance yet. Clone it in H&S or enable Auto-prepare in H&S Settings."
                )
            val out = OeaHnsFloatManager.openFloating(context, clone)
            return OeaMultitaskLauncher.Result(out.success, out.message)
        }

        // Everything else is a real app, and OEA cannot host a real app's views.
        // It can only host a clone of it, on a display OEA owns.
        val clone = resolveOeaClone(context, app)
            ?: return OeaMultitaskLauncher.Result(
                false,
                "${app.label} has no H&S clone yet. Clone it in H&S, or turn on Auto-prepare in H&S Settings."
            )
        return launchClone(context, clone)
    }

    /**
     * Floats [clone] as a real app on a private display, or starts cloning it if it
     * has not been installed yet.
     *
     * There is no third branch. A clone that is not installed cannot be drawn, and
     * the one thing this must never do is draw a browser in its place.
     */
    private fun launchClone(context: Context, clone: OeaHnsStore.CloneRecord): OeaMultitaskLauncher.Result {
        // Float-from-any-record targeting: with the pocket switch on, floating
        // the original or any clone opens THE pocket instance.
        val target = OeaHnsStore.floatTarget(context, clone)
        if (target.virtual) {
            if (!OeaHnsStore.virtualEngineEnabled(context)) {
                // A pocket record with the switch off has no package to put on
                // a display and nothing to install — routing it to the cloner
                // (the branch below) would send the user to install a package
                // that must never exist.
                return OeaMultitaskLauncher.Result(
                    true,
                    "${target.displayLabel} runs inside OEA as a pocket app — there is " +
                        "nothing to install. Open it from H&S."
                )
            }
            // The switch is on: float the pocket itself — openFloating mounts
            // it in-process through the same session path as any pocket window.
            val out = OeaHnsFloatManager.openFloating(context, target)
            return OeaMultitaskLauncher.Result(out.success, out.message)
        }
        if (!target.installed) {
            // thenFloat: the user asked to float this app. Installing it is the
            // means, so the window opens itself the moment Android finishes.
            OeaHnsCloneInstall.request(context, target, thenFloat = true)
            return OeaMultitaskLauncher.Result(
                true,
                "${target.displayLabel} is being cloned now. Android will ask you to confirm the install, " +
                    "and the window opens as soon as it finishes."
            )
        }
        val service = OeaFloatingWindowService.instance()
            ?: return OeaMultitaskLauncher.Result(
                false,
                "Turn on OEA Floating Window so OEA can show ${target.displayLabel} in a window. " +
                    "It is off right now — OEA needs it to reach into an app it does not own."
            )
        val message = OeaLiveWindowManager.start(service, target.installedPackage, target.displayLabel)
        val started = OeaLiveWindowManager.find(target.installedPackage, null) != null
        return OeaMultitaskLauncher.Result(started, message)
    }

    /** Opens [app] on the legacy accessibility floating workspace when explicitly requested. */
    fun openInLegacyWorkspace(app: OeaAppInfo): String? {
        val service = instance() ?: return null
        return service.openApp(app)
    }

    /** Turns the OEA-side preference on/off. */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        // If Android has not bound the service yet, the window appears
        // as soon as the user finishes enabling it in Accessibility.
        // Off removes EVERYTHING the service draws — the window and the
        // collapsed ball — because "off" must mean nothing above apps.
        val service = instance()
        if (enabled) service?.expand() else service?.hideAll()
    }

    /** True when Android has bound the accessibility service right now. */
    fun isRunning(context: Context): Boolean = instance() != null

    /** True when the user has granted OEA Floating Window in Accessibility. */
    fun isAccessibilityEnabled(context: Context): Boolean {
        val me = component(context).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { ComponentName.unflattenFromString(it.trim())?.flattenToString() == me }
    }

    /**
     * True when the service is enabled AND its config asks for the
     * capabilities OEA needs (key filtering, not-important views).
     */
    fun isFullyConfigured(context: Context): Boolean {
        if (!isAccessibilityEnabled(context)) return false
        return runCatching {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
            val enabled = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?: return false
            enabled.any { it.id == component(context).flattenToString() }
        }.getOrDefault(false)
    }

    /** Opens Android's Accessibility page, focused on this service. */
    fun openSetup(context: Context) {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val details = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").apply {
                putExtra(Intent.EXTRA_COMPONENT_NAME, component(context).flattenToString())
                addFlags(flags)
            }
            if (runCatching { context.startActivity(details) }.isSuccess) return
        }
        runCatching {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(flags))
        }
    }

    /**
     * Collapses the workspace into the small draggable ball (keeps the
     * service alive; tap the ball to reopen).
     */
    fun collapse() = instance()?.collapse()

    /** Expands the window (removing the collapsed ball). */
    fun expand() = instance()?.expand()

    /** Removes the window and the ball without touching the preference. */
    fun hideAll() = instance()?.hideAll()

    /** True while the floating window is actually on screen. */
    fun isWindowShowing(): Boolean = instance()?.isWindowShowing() == true

    /** Persists the resting position after a drag/fling. */
    internal fun savePosition(context: Context, x: Int, y: Int) {
        prefs(context).edit().putInt(KEY_X, x).putInt(KEY_Y, y).apply()
    }

    /** Persists the size after a corner-resize gesture. */
    internal fun saveSize(context: Context, width: Int, height: Int) {
        prefs(context).edit().putInt(KEY_WIDTH, width).putInt(KEY_HEIGHT, height).apply()
    }

    /** Persists where the collapsed ball settled. */
    internal fun saveBallPosition(context: Context, x: Int, y: Int) {
        prefs(context).edit().putInt(KEY_BALL_X, x).putInt(KEY_BALL_Y, y).apply()
    }

    /** Restores the collapsed ball's resting position, if it ever settled. */
    internal fun restoreBallPosition(context: Context, callback: (x: Int?, y: Int?) -> Unit) {
        val p = prefs(context)
        val x = p.getInt(KEY_BALL_X, Int.MIN_VALUE)
        val y = p.getInt(KEY_BALL_Y, Int.MIN_VALUE)
        callback(
            if (x != Int.MIN_VALUE) x else null,
            if (y != Int.MIN_VALUE) y else null
        )
    }

    /**
     * Restores the last geometry (width, height, x, y) into [callback].
     * Falls back to the defaults (0,0 = the service docks itself) when
     * nothing was saved yet or the saved values are impossible.
     */
    internal fun restoreGeometry(context: Context, callback: (width: Int, height: Int, x: Int?, y: Int?) -> Unit) {
        val p = prefs(context)
        val width = p.getInt(KEY_WIDTH, 0)
        val height = p.getInt(KEY_HEIGHT, 0)
        val x = p.getInt(KEY_X, Int.MIN_VALUE)
        val y = p.getInt(KEY_Y, Int.MIN_VALUE)
        callback(
            if (width > 0) width else 0,
            if (height > 0) height else 0,
            if (x != Int.MIN_VALUE) x else null,
            if (y != Int.MIN_VALUE) y else null
        )
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun instance(): OeaFloatingWindowService? = OeaFloatingWindowService.instance()
}
