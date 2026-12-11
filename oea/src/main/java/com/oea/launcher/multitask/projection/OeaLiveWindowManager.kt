package com.oea.launcher.multitask.projection

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityEvent

/**
 * Owns every live app projection (up to [MAX_WINDOWS] at once) and connects
 * them to the OEA Floating Window accessibility service.
 *
 * The manager deliberately does not know about the service class it lives
 * in: the service pushes events and lifecycle calls in, and reads state out.
 * That keeps the projection package free of launcher dependencies, which
 * keeps the whole feature reviewable and removable.
 *
 * While any session is running, the manager widens the accessibility
 * service's event mask (window-state, windows-changed, and the target
 * packages' content-changed events). This is the same runtime-widening
 * pattern OEA's App Freezer already uses, and it is narrowed again as soon
 * as the last session closes, so idle OEA behaviour is unchanged.
 */
object OeaLiveWindowManager {

    /** The intended end state: three simultaneous floating app windows. */
    const val MAX_WINDOWS = 3

    @Volatile private var serviceRef: AccessibilityService? = null
    private val sessions = ArrayList<OeaLiveWindowSession>()
    private var lastLaunchFailedAt = 0L

    /** Notified whenever a session is added, changes state, or is removed. */
    @Volatile var onStateChanged: (() -> Unit)? = null

    // ---------------------------------------------------------------- service

    /** Called by OeaFloatingWindowService.onServiceConnected. */
    fun attach(service: AccessibilityService) {
        serviceRef = service
    }

    /** Called by onUnbind/onDestroy: stops everything cleanly. */
    fun detach() {
        val keepAliveCtx = serviceRef?.applicationContext
        serviceRef = null
        synchronized(sessions) {
            sessions.toList().forEach { it.close() }
            sessions.clear()
        }
        updateEventMask()
        notifyStateChanged()
        // serviceRef is already null, so the shared sync inside
        // notifyStateChanged cannot see a context — stop the keep-alive
        // explicitly on this path or the foreground notification outlives
        // the last window.
        keepAliveCtx?.let { ctx ->
            runCatching { com.oea.launcher.hns.OeaHnsKeepAliveService.sync(ctx) }
        }
    }

    /** The bound service, or null. */
    fun accessibilityService(): AccessibilityService? = serviceRef

    // ---------------------------------------------------------------- sessions

    /** True when a live window can be started right now. */
    fun canStart(): Boolean = serviceRef != null && count() < MAX_WINDOWS

    /**
     * Everything that decides whether [packageName] can be floated, in one report.
     *
     * Floating crosses four gates, and from the outside they look identical: nothing
     * appears. The clone may not be installed, the assistant may be off, Android may
     * refuse the activity, or the display may fail to be created. Naming the one that
     * stopped it -- with the values that decided it -- is the difference between
     * reading a failure and guessing at it.
     */
    fun diagnose(
        context: android.content.Context,
        packageName: String,
        className: String? = null
    ): String {
        val pm = context.packageManager
        val sb = StringBuilder()
        fun line(label: String, value: String) {
            sb.append(label).append(": ").append(value).append('\n')
        }
        line("package", packageName)
        line(
            "assistant",
            if (serviceRef != null) "on" else "OFF - OEA Assistant (accessibility) is not running"
        )
        line(
            "overlay",
            if (android.provider.Settings.canDrawOverlays(context)) "allowed" else "not allowed"
        )
        val installed = runCatching { pm.getPackageInfo(packageName, 0); true }.getOrDefault(false)
        line(
            "installed",
            if (installed) "yes" else "NO - nothing is installed under this name"
        )
        val launch = com.oea.launcher.multitask.OeaMultitaskIntents
            .resolve(context, packageName, className)
        line(
            "launch activity",
            launch?.component?.className ?: "NONE - OEA is not allowed to open anything in it"
        )
        val policy = OeaProjectionPolicy.check(context, packageName, launch?.component?.className)
        line(
            "allowEmbedded",
            when (policy.verdict) {
                OeaProjectionPolicy.Verdict.PROJECTABLE -> "declared - Android's gate can pass"
                OeaProjectionPolicy.Verdict.BLOCKED -> "NOT DECLARED - Android will refuse this activity"
                OeaProjectionPolicy.Verdict.UNKNOWN -> "unreadable - " + policy.detail
            }
        )
        val flags = launch?.component?.className?.let { name ->
            runCatching {
                pm.getActivityInfo(android.content.ComponentName(packageName, name), 0).flags
            }.getOrNull()
        }
        if (flags != null) {
            val embedded = (flags and 0x80000000.toInt()) != 0
            line("activity flags", "allowEmbedded bit " + if (embedded) "SET" else "CLEAR")
        }
        return sb.toString().trim()
    }

    /** Number of sessions that still occupy a window slot. */
    fun count(): Int {
        prune()
        return synchronized(sessions) { sessions.size }
    }

    /** Live/failed sessions; closed ones are pruned automatically. */
    fun list(): List<OeaLiveWindowSession> {
        prune()
        return synchronized(sessions) { sessions.toList() }
    }

    /**
     * The session already running this component.
     *
     * Matching the package alone made every OEA tool look like one app: with
     * Notes already open in a live window, opening Calculator "already had a
     * live window". When [className] is known it is matched too.
     */
    fun find(pkg: String, className: String?): OeaLiveWindowSession? {
        prune()
        return synchronized(sessions) {
            sessions.firstOrNull {
                it.packageName == pkg && (className.isNullOrBlank() || it.activityName == className)
            }
        }
    }

    /**
     * Starts a live window for the launchable component of [packageName].
     * Returns a user-facing result line; never throws.
     */
    fun start(context: android.content.Context, packageName: String, appLabel: String, className: String? = null): String {
        val service = serviceRef
            ?: return "OEA Floating Window accessibility is off, so live app windows cannot run. Enable it in OEA Settings › Multitasking."
        val existing = find(packageName, className)
        if (existing != null) {
            existing.restore()
            return "$appLabel already has a live window."
        }
        if (!canStart()) {
            return "Up to $MAX_WINDOWS live windows can run at once. Close one first."
        }
        // One launch at a time: the trampoline handshake is global.
        if (synchronized(sessions) { sessions.any { it.state == OeaProjectionState.STARTING } }) {
            return "Another app is still starting in a live window. Wait a moment."
        }
        prune()
        // Resolve the component OEA means, not the package's default: an OEA
        // tool shares OEA's package, so the default answer was OEA Home.
        val launchIntent = com.oea.launcher.multitask.OeaMultitaskIntents.resolve(service, packageName, className)
            ?: return "$appLabel has no activity OEA is allowed to open."
        val activityName = launchIntent.component?.className
            ?: return "$appLabel has no launchable activity."

        // Android's own precondition, checked before a display is created and
        // before anything is launched. Without this the phone spent up to a
        // minute building a private display and running every legal launch
        // route, only to end with an empty window — for an app the platform
        // had ruled out from the start.
        val policy = OeaProjectionPolicy.check(service, packageName, activityName)
        if (policy.verdict == OeaProjectionPolicy.Verdict.BLOCKED) {
            return OeaProjectionPolicy.blockedMessage(
                appLabel, policy, builtByOea = OeaProjectionPolicy.builtByOea(packageName)
            )
        }

        val metrics = service.resources.displayMetrics
        val index = count()
        val startX = ((metrics.widthPixels * 0.06f) + index * dp(service, 18)).toInt()
        val startY = ((metrics.heightPixels * 0.08f) + index * dp(service, 24)).toInt()

        val session = OeaLiveWindowSession(service, packageName, activityName, appLabel, startX, startY)
        synchronized(sessions) { sessions.add(session) }
        updateEventMask()
        notifyStateChanged()
        // A live window is still the user opening that app.
        com.oea.launcher.multitask.OeaMultitaskIntents.record(service, packageName, activityName)
        session.start()
        return "Starting a live window for $appLabel. Real app, private display, phone screen untouched."
    }

    /**
     * Starts an app inside [parent] — half of OEA's split screen — instead of in a
     * floating window of its own.
     *
     * Returns null, with the reason in [message], when the projection cannot run
     * at all; the caller shows that sentence rather than an empty pane.
     */
    fun startInPane(
        service: AccessibilityService,
        parent: android.view.ViewGroup,
        width: Int,
        height: Int,
        packageName: String,
        appLabel: String,
        className: String? = null
    ): OeaLiveWindowSession? {
        val existing = find(packageName, className)
        if (existing != null) {
            message = "$appLabel is already open in a live window. Close it first."
            return null
        }
        if (!canStart()) {
            message = "Up to $MAX_WINDOWS live windows can run at once. Close one first."
            return null
        }
        if (synchronized(sessions) { sessions.any { it.state == OeaProjectionState.STARTING } }) {
            message = "Another app is still starting. Wait a moment, then split."
            return null
        }
        val launchIntent = com.oea.launcher.multitask.OeaMultitaskIntents.resolve(service, packageName, className)
        val activityName = launchIntent?.component?.className
        if (activityName == null) {
            message = "$appLabel has no launchable activity."
            return null
        }
        val session = OeaLiveWindowSession(
            service, packageName, activityName, appLabel,
            startX = 0, startY = 0,
            paneParent = parent, paneWidth = width, paneHeight = height
        )
        synchronized(sessions) { sessions.add(session) }
        updateEventMask()
        notifyStateChanged()
        session.start()
        return session
    }

    /** Why the last [startInPane] refused, when it did. */
    @Volatile var message: String = ""
        private set

    /** Stops one session. */
    fun stop(session: OeaLiveWindowSession) {
        synchronized(sessions) { sessions.remove(session) }
        session.close()
        updateEventMask()
        notifyStateChanged()
    }

    /** Stops everything (kill switch). */
    fun stopAll() {
        synchronized(sessions) {
            sessions.toList().forEach { it.close() }
            sessions.clear()
        }
        updateEventMask()
        notifyStateChanged()
    }

    /** Removes closed sessions from the list so they stop occupying slots. */
    fun prune() {
        val changed = synchronized(sessions) {
            val before = sessions.size
            sessions.removeAll { it.state == OeaProjectionState.STOPPED }
            before != sessions.size
        }
        if (changed) updateEventMask()
    }

    /** True when a launch is in progress, which blocks any other launch. */
    fun isLaunching(): Boolean =
        synchronized(sessions) { sessions.any { it.state == OeaProjectionState.STARTING } }

    /** Runs [then] once no launch is in progress — immediately if none is. */
    fun whenIdle(then: () -> Unit) {
        if (!isLaunching()) {
            then()
            return
        }
        val previous = onStateChanged
        onStateChanged = {
            previous?.invoke()
            if (!isLaunching()) {
                onStateChanged = previous
                then()
            }
        }
    }

    fun notifyStateChanged() {
        // The keep-alive follows the session set: a foreground notification
        // while any live window exists (and while any in-process H&S float
        // exists), none when the last one closes. Without this OEA hosting a
        // heavy app was an ordinary background service — the low-memory killer
        // took the process seconds after WhatsApp or a game opened, closing
        // every window with it.
        serviceRef?.applicationContext?.let { ctx ->
            runCatching { com.oea.launcher.hns.OeaHnsKeepAliveService.sync(ctx) }
        }
        onStateChanged?.let { cb ->
            android.os.Handler(android.os.Looper.getMainLooper()).post { cb() }
        }
    }

    // ---------------------------------------------------------------- events

    /**
     * Routes accessibility events to sessions. Called from
     * OeaFloatingWindowService.onAccessibilityEvent; must stay cheap.
     */
    fun onAccessibilityEvent(event: AccessibilityEvent) {
        val live = synchronized(sessions) { sessions.toList() }
        if (live.isEmpty()) return
        for (session in live) {
            session.onAccessibilityEvent(event)
        }
        // TextureView render callbacks arrive through the overlay; a11y
        // events keep the "last seen" clock warm per package.
    }

    /**
     * Widens/narrows the service's event mask depending on live sessions.
     * Window-state events are always wanted (default config); content-changed
     * and windows-changed are only requested while projections run.
     */
    private fun updateEventMask() {
        val service = serviceRef ?: return
        val active = synchronized(sessions) {
            sessions.any { it.state != OeaProjectionState.STOPPED && it.state != OeaProjectionState.FAILED }
        }
        try {
            service.serviceInfo?.let { info ->
                val wanted = if (active) {
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                        AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                } else {
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                }
                if (info.eventTypes != wanted) {
                    info.eventTypes = wanted
                    service.serviceInfo = info
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun dp(context: android.content.Context, v: Int): Int =
        (v * context.resources.displayMetrics.density + 0.5f).toInt()
}
