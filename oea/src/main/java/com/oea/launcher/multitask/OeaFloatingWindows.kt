package com.oea.launcher.multitask

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import com.oea.launcher.hns.OeaHnsFloatManager
import com.oea.launcher.hns.OeaHnsStore
import com.oea.launcher.model.OeaAppInfo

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
    data class Result(val success: Boolean, val message: String)

    private const val PREFS = "oea_floating_window"
    private const val KEY_ENABLED = "floating_window_enabled"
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

    /** Maps a tapped real clone back to the one Pocket of its source app. */
    private fun pocketTargetOf(
        context: Context,
        record: OeaHnsStore.CloneRecord
    ): OeaHnsStore.CloneRecord = OeaHnsStore.floatTarget(context, record)

    /** Package-name form used by Settings, saved pairs and voice commands. */
    fun resolveOeaCloneByPackage(
        context: Context,
        packageName: String,
        label: String
    ): OeaHnsStore.CloneRecord? {
        if (packageName.isBlank()) return null
        OeaHnsStore.findByInstalledPackage(context, packageName)?.let {
            return pocketTargetOf(context, it)
        }
        if (packageName != context.packageName) {
            return OeaHnsStore.ensurePocket(context, packageName, "", label)
        }
        return OeaHnsStore.findForApp(context, packageName, null)
    }

    fun resolveOeaClone(context: Context, app: OeaAppInfo): OeaHnsStore.CloneRecord? {
        OeaHnsStore.cloneIdFromClass(app.className)?.let { cid ->
            OeaHnsStore.byId(context, cid)?.let { return pocketTargetOf(context, it) }
        }
        // Floating an installed clone targets the Pocket of its SOURCE app,
        // never a clone-of-a-clone and never the real clone's own account.
        OeaHnsStore.findByInstalledPackage(context, app.packageName)?.let {
            return pocketTargetOf(context, it)
        }
        if (app.packageName != context.packageName) {
            return OeaHnsStore.ensurePocket(context, app.packageName, app.className, app.label)
        }
        return OeaHnsStore.findForApp(context, app.packageName, app.className)
            ?: OeaHnsStore.ensureClone(
                context = context,
                packageName = app.packageName,
                className = app.className,
                label = app.label,
                showInLauncher = false
            )
    }

    /**
     * Float is always Pocket for a phone app, regardless of an old persisted
     * mode/engine opt-out. OEA's own mini-apps are already in-process Views.
     */
    fun launchDefault(context: Context, app: OeaAppInfo): Result =
        launchInOea(context, app)

    /** OEA-engine float door shared by Home, Overview, H&S and the workspace. */
    fun launchInOea(context: Context, app: OeaAppInfo): Result {
        if (!OeaHnsFloatManager.canDrawFloating(context)) {
            return Result(
                false,
                "Allow \"Display over other apps\" for OEA, or turn on OEA Floating Window in Accessibility, so Pocket windows can stay above apps."
            )
        }
        val clone = resolveOeaClone(context, app)
            ?: return Result(false, "${app.label} cannot be prepared for Pocket.")
        return launchRecord(context, clone)
    }

    /** Record-shaped doors (Clones, Secret Vault, pair pickers) use the same resolver. */
    fun launchRecord(
        context: Context,
        clone: OeaHnsStore.CloneRecord
    ): Result {
        if (!OeaHnsFloatManager.canDrawFloating(context)) {
            return Result(
                false,
                "Allow \"Display over other apps\" for OEA, or turn on OEA Floating Window in Accessibility, so Pocket windows can stay above apps."
            )
        }
        val target = OeaHnsStore.floatTarget(context, clone)
        val out = OeaHnsFloatManager.openFloating(context, target)
        return Result(out.success, out.message)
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
