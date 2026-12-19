package com.oea.launcher.fault

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.oea.engine.core.OeaGuard
import com.oea.launcher.data.OeaDataStore
import com.oea.launcher.pocket.PocketCrashBarrier
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * OEA's stability boundary.
 *
 * OEA is a home screen: if the process dies, the user loses the launcher, not
 * just a feature. So every fault inside the app is routed here — from a game,
 * a widget provider, a socket thread, an accessibility callback or Home itself —
 * and [OeaFaultPolicy] decides the least destructive way to keep Home usable.
 *
 * Three layers work together:
 *
 * 1. [install] replaces the process default uncaught-exception handler, so a
 *    fault on *any* thread (including framework threads such as a game's
 *    GLThread) is classified before Android kills the process.
 * 2. [guard] / [value] wrap the entry points of each OEA screen and service, so
 *    a fault is handled where it is understood instead of escaping.
 * 3. A stall watchdog samples Home's UI thread, so a hang (a slow widget, a
 *    blocked content provider) is recorded with its stack instead of showing
 *    Android's "OEA Launcher isn't responding" dialog.
 *
 * A fault that reaches the main thread's own uncaught-exception handler has
 * already unwound `Looper.loop()`, so merely posting a recovery Runnable would
 * never run — nothing pumps that queue once the loop has returned.
 *
 * This used to be "fixed" by calling `Looper.loop()` again from inside the
 * handler. That was removed after it was traced on a phone: the unwound stack
 * took the current `ActivityThread` message handler with it, so the re-entered
 * loop drained the queue with no handler that could resume a paused Activity,
 * draw a view or dispatch a touch. The process stayed alive, Home stayed on
 * screen and answered nothing — the "have to switch the phone off and on
 * again" symptom — and because the crash never reached Android, nothing ever
 * restarted OEA. A hard restart is now always the lesser harm: Android brings
 * Home straight back, the saved workspace is reattached, and the fault is in
 * the log. Only a fault that was *handled where it happened* (see [guard]) is
 * contained in place, because there the stack is intact.
 *
 * Nothing here is a substitute for fixing the fault; the point is that a fault
 * in one part of OEA must never be visible as a launcher crash.
 */
object OeaFaultShield {
    private const val TAG = "OeaFault"

    /** What the front screen must provide for the shield to be able to help it. */
    interface Recovery {
        /** Rebuilds Home's surface in place, keeping the saved layout. True when done. */
        fun rebuildHome(): Boolean = false

        /** Closes only the OEA screen in front (game, hub, boost, phone). True when closed. */
        fun closeFrontScreen(): Boolean = false

        /** Restarts Home with optional subsystems disabled. True when handled. */
        fun enterSafeMode(): Boolean = false
    }

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val mainThread = Looper.getMainLooper().thread
    private val repeats = HashMap<String, MutableList<Long>>()
    private val listeners = CopyOnWriteArraySet<(OeaFaultRecord) -> Unit>()
    private val stallRecords = AtomicInteger()
    /**
     * A freeze that lasts long enough to need a reboot.
     *
     * The difference between "the launcher was busy" and "the launcher was gone" is
     * duration, and it is the one number nobody could report after the fact. A
     * [OeaStallPolicy.FROZEN_MS] stall is treated differently from a short one: it is
     * recorded regardless of the cooldown, because losing it means losing the only
     * evidence of what froze, and it escalates to a rebuild rather than sitting in
     * slow mode until the user gives up and reboots.
     */
    private val pendingToken = AtomicLong()
    private val servedToken = AtomicLong()
    private val watchdogGate = java.util.concurrent.Semaphore(0)
    private val rebuildPending = AtomicBoolean(false)
    private val safeModePending = AtomicBoolean(false)
    @Volatile private var frozenReportedForToken = -1L
    @Volatile private var lastStallAt = 0L
    @Volatile private var lastStallWindowAt = 0L
    @Volatile private var installed = false
    @Volatile private var watchdogRunning = false
    @Volatile private var previous: Thread.UncaughtExceptionHandler? = null
    @Volatile
    var recovery: Recovery? = null
        private set
    @Volatile private var frontScreen: Activity? = null
    @Volatile private var frontIsGame = false
    @Volatile private var frontIsRecoverableScreen = false
    @Volatile private var homeRendered = false

    /** Home is on screen and usable; faults are then recovered in place instead of shown. */
    @Volatile var homeHealthy = false
        private set

    /** Optional subsystems (widgets, At a Glance, island, game boost overlays) are skipped. */
    @Volatile var safeMode = false
        private set

    /** True while the front screen is an OEA game or the games hub. */
    val isGameScreenInFront get() = frontIsGame

    fun addListener(listener: (OeaFaultRecord) -> Unit) { listeners += listener }
    fun removeListener(listener: (OeaFaultRecord) -> Unit) { listeners -= listener }

    /**
     * A screen that wants to present faults itself while it is in front (Home does,
     * because it can offer a "Details" button straight into the fault log).
     *
     * Returning true means "I showed it"; the shield then stays quiet. This exists
     * because containing a fault *silently* was the worst of both worlds: the user
     * saw something misbehave and had no way to find out what. Every contained fault
     * is now either shown by a screen or announced, never only written to a file.
     */
    @Volatile private var alertPresenter: ((OeaFaultRecord) -> Boolean)? = null

    fun setAlertPresenter(presenter: ((OeaFaultRecord) -> Boolean)?) { alertPresenter = presenter }

    /** Announces a contained fault that no screen took responsibility for. */
    private fun announce(record: OeaFaultRecord) {
        val app = appContext ?: return
        val now = System.currentTimeMillis()
        val last = lastAlert
        // At most one announcement every few seconds: a fault loop must not turn
        // into a toast loop, which is its own kind of unusable launcher.
        if (now - last.at < 12_000L && last.subsystem == record.subsystem) return
        lastAlert = last.copy(at = now, subsystem = record.subsystem)
        runCatching {
            android.widget.Toast.makeText(
                app,
                "OEA contained a problem in ${record.subsystemLabel()}. Settings › Stability has the details.",
                android.widget.Toast.LENGTH_LONG
).show()
        }
    }

    private data class AlertMark(val at: Long = 0L, val subsystem: String = "")

    @Volatile private var lastAlert = AlertMark()

    // ------------------------------------------------------------------ install

    fun install(app: Application) {
        if (installed) return
        installed = true
        appContext = app
        OeaFaultLog.init(app)
        safeMode = OeaDataStore.get(app).homeSafeMode()
        // A fatal fault shortly before this start means the last session ended badly;
        // give Home a clean, minimal start instead of replaying the same failure.
        val lastFatal = OeaFaultLog.latest(FaultAction.ESCALATE)
        if (lastFatal > 0L && System.currentTimeMillis() - lastFatal < 120_000L && !safeMode) {
            safeMode = true
            OeaDataStore.get(app).setHomeSafeMode(true)
            Log.w(TAG, "Previous OEA session ended in an unrecoverable fault; Home starts in safe mode")
        }
        trackFrontScreen(app)
        previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error -> onUncaught(thread, error) }
        // The engine is a library inside this process; let it report faults here too,
        // so a contained engine fault still shows up in OEA's health log.
        OeaGuard.sink = OeaGuard.Sink { source, error, fatal ->
            val kind = OeaFaultPolicy.classify(Thread.currentThread(), mainThread, frontIsRecoverableScreen)
            handle(if (fatal && kind == ThreadKind.UNKNOWN) ThreadKind.WORKER else kind, source, error, fatal, contained = true)
        }
        startWatchdog()
    }

    /**
     * Minimal handler for `:clone` and `:pocketN`: no SharedPreferences, stall
     * monitor or Home recovery in a worker process. Expected failures are
     * returned over IPC; anything escaping is logged and delegated to Android.
     */
    fun installIsolatedWorker() {
        if (installed) return
        installed = true
        previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            Log.e(TAG, "Uncaught isolated worker fault on ${thread.name}", error)
            val delegate = previous
            if (delegate != null && delegate !== Thread.getDefaultUncaughtExceptionHandler()) {
                delegate.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    /** Home calls this after its first successful attach, once per session. */
    fun noteHomeRendered() {
        homeRendered = true
        homeHealthy = true
    }

    fun noteHomeUnhealthy() { homeHealthy = false }

    fun setRecovery(value: Recovery?) { recovery = value }

    fun setSafeMode(enabled: Boolean, persist: Context? = null) {
        safeMode = enabled
        persist?.let { OeaDataStore.get(it).setHomeSafeMode(enabled) }
    }

    // ---------------------------------------------------------------- guarding

    /**
     * Runs [block] with the fault policy behind it. Returns true when the block
     * completed. Used at every screen and service entry point so a fault is
     * handled where it can be explained and recovered.
     */
    inline fun guard(owner: String, block: () -> Unit): Boolean {
        try {
            block()
            return true
        } catch (t: Throwable) {
            OeaFaultShield.onFaulted(owner, t, contained = true)
            return false
        }
    }

    /** [guard] for code that produces a value. */
    inline fun <T> value(owner: String, fallback: T, block: () -> T): T =
        try {
            block()
        } catch (t: Throwable) {
            OeaFaultShield.onFaulted(owner, t, contained = true)
            fallback
        }

    /** Records an already-handled problem (a fallback was taken) without triggering recovery. */
    fun note(owner: String, error: Throwable) {
        val record = OeaFaultRecord.of(
            kind = OeaFaultPolicy.classify(Thread.currentThread(), mainThread, frontIsRecoverableScreen),
            thread = Thread.currentThread(),
            subsystem = owner,
            error = error,
            action = FaultAction.CONTAIN,
            reason = "handled with a fallback",
            repeats = 1,
            process = processName()
)
        OeaFaultLog.record(record)
        publish(record)
    }

    /**
     * Records a contained guest fault with guest provenance. [OeaFaultRecord]'s
     * process/thread/kind describe where the code failed; the reason names the
     * Home thread/process that observed and contained it. Keeping those roles
     * separate avoids presenting Home's observer as the crashing main thread.
     */
    fun noteGuest(
        owner: String,
        error: Throwable,
        originProcess: String,
        originPid: Int,
        originThread: String,
        guestErrorClass: String,
        guestMessage: String,
        guestFrames: List<String>
    ) {
        val observerProcess = processName()
        val observerThread = Thread.currentThread()
        val guestProcess = originProcess.ifBlank { observerProcess }.take(160) +
            if (originPid > 0) "(pid $originPid)" else ""
        val record = OeaFaultRecord.of(
            kind = ThreadKind.POCKET_GUEST,
            thread = observerThread,
            subsystem = owner,
            error = error,
            action = FaultAction.CONTAIN,
            reason = "guest origin; observed and contained by ${observerThread.name} ($observerProcess) with a fallback",
            repeats = 1,
            process = guestProcess
        ).copy(
            thread = originThread.ifBlank { "unknown guest thread" }.take(120),
            errorClass = guestErrorClass.take(300),
            message = guestMessage.take(1_500),
            frames = guestFrames.take(24).map { it.removePrefix("native: ").take(400) }
        )
        OeaFaultLog.record(record)
        publish(record)
    }

    /** Records an already-handled problem described by text only (no exception object). */
    fun note(owner: String, message: String) = note(owner, IllegalStateException(message))

    /**
     * Called by [guard] / [value] when a screen or service entry point throws.
     *
     * The fault is recorded, and Home-scoped faults additionally run the policy's
     * action: a Home that failed to resume or redraw is not a Home the user can
     * use, so the surface is rebuilt (or safe mode is entered) right away. A
     * game-scoped fault is left alone here — the game screen owns its own
     * recovery, and Home must not react to it at all.
     */
    fun onFaulted(owner: String, error: Throwable, contained: Boolean) {
        val kind = OeaFaultPolicy.classify(Thread.currentThread(), mainThread, frontIsRecoverableScreen)
        val action = handle(kind, owner, error, fatal = false, contained = contained, thread = Thread.currentThread())
        val homeScoped = owner == "home" || owner.startsWith("home:") || owner.startsWith("workspace")
        if (homeScoped && (action == FaultAction.REBUILD_HOME || action == FaultAction.SAFE_MODE)) act(action)
    }

    // ------------------------------------------------------------- fault intake

    private fun onUncaught(thread: Thread, error: Throwable) {
        // A guest worker belongs to its Pocket window, not generic "system".
        // Never do this on main: an unwound main Looper must still escalate.
        if (thread !== mainThread && PocketCrashBarrier.handleUncaught(thread, error)) return
        val kind = OeaFaultPolicy.classify(thread, mainThread, frontIsRecoverableScreen)
        val subsystem = subsystemOf(thread, error)
        if (thread === mainThread) {
            // Never resume Looper.loop() from here. The stack that unwound on the
            // way in is the one that carries ActivityThread's own message
            // handling; re-entering the loop without it leaves a process that
            // pumps messages nothing can serve. The user sees a frozen Home that
            // a restart cures, and Android never learns the process is broken, so
            // it never restarts it either. Handing the fault back makes Android
            // replace the process; Home comes back on the saved workspace.
            val seen = runCatching { countRecent(subsystem) }.getOrDefault(1)
            runCatching {
                OeaFaultLog.record(
                    OeaFaultRecord.of(
                        kind = kind,
                        thread = thread,
                        subsystem = subsystem,
                        error = error,
                        action = FaultAction.ESCALATE,
                        reason = "uncaught fault on the UI thread; the process restarts instead of leaving a frozen Home",
                        repeats = seen,
                        process = processName()
                    )
                )
            }
            escalate(thread, error)
            return
        }
        // A worker, GL or binder thread can die without taking the UI loop with
        // it, so the policy's containment actions genuinely survive there.
        val action = handle(kind, subsystem, error, fatal = true, contained = false, thread = thread)
        if (action == FaultAction.ESCALATE) escalate(thread, error)
    }

    /** Hands the dying thread back to Android's own handler (records the crash and kills the process). */
    private fun escalate(thread: Thread, error: Throwable) {
        val handler = previous
        if (handler != null) {
            runCatching { handler.uncaughtException(thread, error) }
        } else {
            Log.e(TAG, "Unrecoverable fault with no previous handler; killing the process so Home can restart", error)
            runCatching { android.os.Process.killProcess(android.os.Process.myPid()) }
            runCatching { kotlin.system.exitProcess(10) }
        }
    }

    /** @return the action taken, so [onUncaught] can decide whether to escalate. */
    private fun handle(
        kind: ThreadKind,
        subsystem: String,
        error: Throwable,
        fatal: Boolean,
        contained: Boolean,
        thread: Thread = Thread.currentThread()
): FaultAction {
        val seen = countRecent(subsystem)
        val input = FaultInput(
            kind = kind,
            subsystem = subsystem,
            repeats = seen,
            windowMs = OeaFaultPolicy.WINDOW_MS,
            fatalError = fatal && OeaFaultPolicy.isFatalError(error),
            stackOverflow = OeaFaultPolicy.isStackOverflow(error),
            alreadyInSafeMode = safeMode,
            homeRendered = homeRendered,
            onOeaScreen = frontScreen != null
)
        var decision = OeaFaultPolicy.decide(input)
        // A fault the caller already handled never escalates; recovery is optional.
        if (contained && decision.action == FaultAction.ESCALATE) {
            decision = FaultDecision(FaultAction.SAFE_MODE, "repeated faults at $subsystem; disabling optional subsystems")
        }
        val record = OeaFaultRecord.of(kind, thread, subsystem, error, decision.action, decision.reason, seen, processName())
        OeaFaultLog.record(record)
        publish(record)
        if (!contained) act(decision.action)
        return decision.action
    }

    private fun act(action: FaultAction) {
        when (action) {
            FaultAction.CONTAIN -> Unit
            FaultAction.CLOSE_SCREEN -> main.post {
                // Every action is itself contained: recovery must not be able to
                // produce a second fault (which would loop through the handler).
                val r = recovery
                if (r == null || !OeaFaultShield.value("fault:close", false) { r.closeFrontScreen() }) closeFrontActivity()
            }

            FaultAction.REBUILD_HOME -> if (rebuildPending.compareAndSet(false, true)) {
                main.post {
                    try {
                        val r = recovery
                        if (r == null || !OeaFaultShield.value("fault:rebuild", false) { r.rebuildHome() }) {
                            // A failed Home rebuild must never finish the launcher Activity.
                            // Closing it can make Android forget the active Home surface and
                            // leave the user at a blank screen or the default-launcher chooser.
                            homeHealthy = false
                            safeMode = true
                            context()?.let { app -> OeaDataStore.get(app).setHomeSafeMode(true) }
                            val recoveredInSafeMode = r != null &&
                                OeaFaultShield.value("fault:safe-mode-after-rebuild", false) { r.enterSafeMode() }
                            if (!recoveredInSafeMode) restartHome()
                        }
                    } finally {
                        rebuildPending.set(false)
                    }
                }
            }

            FaultAction.SAFE_MODE -> if (safeModePending.compareAndSet(false, true)) {
                main.post {
                    try {
                        safeMode = true
                        context()?.let { app -> OeaDataStore.get(app).setHomeSafeMode(true) }
                        val r = recovery
                        if (r == null || !OeaFaultShield.value("fault:safe-mode", false) { r.enterSafeMode() }) restartHome()
                    } finally {
                        safeModePending.set(false)
                    }
                }
            }

            FaultAction.ESCALATE -> Unit
        }
    }

    private fun publish(record: OeaFaultRecord) {
        main.post {
            listeners.toList().forEach { runCatching { it(record) } }
            val shown = runCatching { alertPresenter?.invoke(record) == true }.getOrDefault(false)
            if (!shown) runCatching { announce(record) }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun closeFrontActivity() {
        val activity = frontScreen ?: return
        main.post { runCatching { if (!activity.isFinishing) activity.finish() } }
    }

    /** Last resort: ask Android to bring Home up again (the activity recreates itself). */
    private fun restartHome() {
        val app = context() ?: return
        main.post {
            runCatching {
                val intent = app.packageManager.getLaunchIntentForPackage(app.packageName)
                    ?: return@runCatching
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
                app.startActivity(intent)
            }.onFailure { Log.w(TAG, "Home could not be restarted automatically", it) }
        }
    }

    private fun subsystemOf(thread: Thread, error: Throwable): String {
        val name = thread.name
        val fromThread = when {
            name.startsWith("GLThread") -> "game:renderer"
            // A camera worker belongs to the camera screen, not to "system" and not
            // to the engine. It was called "OeaCamera2", which matched nothing here.
            name.startsWith("oea-camera") -> "miniapps:camera"
            name.startsWith("oea-") -> "engine:" + name.removePrefix("oea-").takeWhile { it.isLetterOrDigit() || it == '-' || it == '_' }
            else -> null
        }
        if (fromThread != null) return fromThread
        val top = error.stackTrace.firstOrNull()?.className.orEmpty()
        val screenSubsystem = if (thread === mainThread) {
            frontScreen?.javaClass?.name?.let { OeaFaultPolicy.subsystemForScreenClassName(it) }
        } else null
        if (screenSubsystem != null) return screenSubsystem
        return when {
            top.startsWith("com.oea.launcher.miniapps.") ->
                OeaFaultPolicy.subsystemForScreenClassName(top) ?: "miniapp:unknown"
            top.startsWith("com.oea.games.") -> "game:" + top.substringAfter("com.oea.games.").substringBefore('.')
            top.startsWith("com.oea.engine.") -> "engine:" + top.substringAfter("com.oea.engine.").substringBefore('.')
            top.startsWith("com.oea.launcher.games.") -> "oea-games"
            top.startsWith("com.oea.launcher.gameboost.") -> "game-boost"
            top.startsWith("com.oea.launcher.phone.") -> "phone"
            top.startsWith("com.oea.launcher.callblocker.") -> "call-blocker"
            top.startsWith("com.oea.launcher.freezer.") || top.startsWith("com.oea.launcher.applock.") -> "freezer"
            top.startsWith("com.oea.launcher.assistant.") -> "assistant"
            top.startsWith("com.oea.launcher.widgets") -> "widget-host"
            top.startsWith("com.oea.launcher.workspace.") || top.startsWith("com.oea.launcher.engine.") ||
                top.startsWith("com.oea.launcher.ui.") || top.startsWith("com.oea.launcher.model.") -> "home"
            else -> if (thread === mainThread) "home" else "system"
        }
    }

    private fun countRecent(subsystem: String): Int = synchronized(lock) {
        val now = System.currentTimeMillis()
        val list = repeats.getOrPut(subsystem) { ArrayList() }
        list.add(now)
        while (list.isNotEmpty() && now - list.first() > OeaFaultPolicy.WINDOW_MS) list.removeAt(0)
        if (list.size > 64) list.subList(0, list.size - 64).clear()
        list.size
    }

    /** Fault counts per subsystem for the current session, used by the health list. */
    fun sessionCounts(): Map<String, Int> = synchronized(lock) { repeats.mapValues { it.value.size } }

    // ---------------------------------------------------------------- stall net

    /**
     * Samples Home's UI thread. A token posted to the main Looper that is not
     * served within [STALL_MS] means something blocked it; the stack says what.
     */
    private fun advanceServedToken(token: Long) {
        while (true) {
            val current = servedToken.get()
            if (token <= current || servedToken.compareAndSet(current, token)) return
        }
    }

    private fun startWatchdog() {
        if (watchdogRunning) return
        watchdogRunning = true
        Thread({
            while (true) {
                if (frontScreen == null) {
                    // Nobody is viewing an OEA screen; sync tokens so background/doze
                    // time is never blamed as a UI stall, and sleep without waking main.
                    advanceServedToken(pendingToken.get())
                    frozenReportedForToken = -1L
                    runCatching { watchdogGate.tryAcquire(60L, java.util.concurrent.TimeUnit.SECONDS) }
                    continue
                }
                val token = pendingToken.incrementAndGet()
                runCatching { main.post { advanceServedToken(token) } }
                Thread.sleep(TICK_MS)
                if (frontScreen == null) continue
                val served = servedToken.get()
                val unserved = (pendingToken.get() - served).coerceAtLeast(0L)
                if (unserved == 0L) {
                    frozenReportedForToken = -1L
                    continue
                }
                val verdict = OeaStallPolicy.verdict(unserved)
                if (verdict != OeaStallPolicy.Verdict.FINE) {
                    // Do not advance servedToken here: resetting on STALL prevented a
                    // continuously blocked thread from ever reaching FROZEN_MS.
                    if (verdict == OeaStallPolicy.Verdict.FROZEN) {
                        if (frozenReportedForToken != served) {
                            frozenReportedForToken = served
                            recordStall(unserved, verdict)
                        }
                    } else {
                        recordStall(unserved, verdict)
                    }
                }
            }
        }, "oea-watchdog").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    /**
     * The frames worth reporting for a blocked UI thread.
     *
     * `Thread.stackTrace` on Android starts with the *native bridge* frames - an
     * `android.os.MessageQueue.nativePollOnce` that has line number -2, or the method
     * an `@FastNative` JNI stub stands in for, rendered as `nSetStopped(498)`. On a
     * blocked thread those frames fill the whole window, so this used to report
     *
     *     nSetStopped(-2) / setStopped(498) / performDraw(4569) / performTraversals(3751)
     *
     * which names the *mechanism* - a surface being hidden - and not one line of the
     * code that asked for it. The record could not answer "what did OEA do", and every
     * one of the five stalls in the 2026-12-10 log looked like that.
     *
     * So: skip the native bridge stubs at the top, then skip the platform's own frames,
     * and report from the first frame that belongs to OEA. Android's frames are the
     * context; OEA's frames are the answer. When the block really is inside the
     * platform (a binder call, a dexopt load), nothing of OEA's is on the stack at all,
     * so the platform path is the fallback rather than an empty record.
     */
    private fun blockedFrames(stack: Array<StackTraceElement>): List<String> {
        // Only the native stubs go. Platform *Java* frames are kept, because when the
        // block really is inside the platform they are the entire story - record #9 in
        // the 2026-12-10 log is an APK asset load whose stack has no OEA frame on it at
        // all, and dropping `android.` along with the stubs left the record blank.
        val readable = stack.filter { it.lineNumber >= 0 }
        val ours = readable.filter { it.className.startsWith("com.oea.") }
        val chosen = ours.ifEmpty { readable }
        return chosen.take(5).map { element ->
            // The class matters here: the same method name appears on many screens, and a
            // stall in the gallery is a different problem from one in the vault.
            val owner = element.className.substringAfterLast('.')
            "$owner.${element.methodName}(${element.lineNumber})"
        }
    }

    private fun recordStall(unserved: Long, verdict: OeaStallPolicy.Verdict) {
        // A backgrounded app or a game/recoverable screen in front must not trigger
        // Home stall recovery.
        if (frontScreen == null || frontIsRecoverableScreen) return
        // Monotonic elapsed time for the cooldown; wall-clock changes must not
        // disable or flood the Home stall watchdog.
        val elapsedNow = android.os.SystemClock.elapsedRealtime()
        val frozen = verdict == OeaStallPolicy.Verdict.FROZEN
        if (!OeaStallPolicy.shouldRecord(verdict, elapsedNow - lastStallAt)) return
        lastStallAt = elapsedNow
        val now = System.currentTimeMillis()
        val frames = runCatching { blockedFrames(mainThread.stackTrace) }.getOrDefault(emptyList())
        if (lastStallWindowAt != 0L && elapsedNow - lastStallWindowAt > 10L * 60_000L) {
            stallRecords.set(0)
        }
        lastStallWindowAt = elapsedNow
        val count = stallRecords.incrementAndGet()
        val blockedMs = OeaStallPolicy.blockedMs(unserved)
        val record = OeaFaultRecord(
            at = now,
            process = processName(),
            thread = "main",
            kind = ThreadKind.MAIN_HOME,
            // A freeze gets its own subsystem so the diagnostics list can separate
            // "the launcher stuttered" from "the launcher stopped", which are
            // different problems with different causes.
            subsystem = if (frozen) "home:freeze" else "home:stall",
            errorClass = if (frozen) "UiThreadFrozen" else "UiThreadBlocked",
            message = "Home's UI thread did not respond for about ${blockedMs}ms",
            frames = frames,
            // A single freeze is worth acting on immediately: the user's alternative is
            // to reboot the phone. Rebuilding Home from the saved layout is safe, and if
            // that fails the existing escalation takes over.
            action = when {
                frozen -> FaultAction.REBUILD_HOME
                count >= 3 -> FaultAction.SAFE_MODE
                else -> FaultAction.CONTAIN
            },
            reason = when {
                frozen -> "the launcher stopped responding; rebuilding Home from its saved layout"
                count >= 3 -> "repeated stalls; optional subsystems will be skipped"
                else -> "recorded for diagnosis"
            },
            repeats = count
)
        OeaFaultLog.record(record)
        publish(record)
        when {
            frozen -> act(FaultAction.REBUILD_HOME)
            count >= 3 -> act(FaultAction.SAFE_MODE)
        }
    }

    /** Application context, set by [install]; used for preference writes and restarts. */
    private var appContext: Context? = null

    /** Null only before [install] ran, in which case there is nothing to recover. */
    private fun context(): Context? = appContext

    private fun processName(): String = runCatching {
        if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
        else String(readBytes(File("/proc/self/cmdline"))).trim('\u0000', ' ')
    }.getOrDefault("com.oea.launcher")

    private fun readBytes(file: File): ByteArray = file.readBytes()

    // ------------------------------------------------------------- front screen

    private fun trackFrontScreen(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                frontScreen = activity
                frontIsGame = isGameActivity(activity)
                frontIsRecoverableScreen = isRecoverableOeaActivity(activity)
                advanceServedToken(pendingToken.get())
                if (watchdogGate.availablePermits() == 0) watchdogGate.release()
            }

            override fun onActivityPaused(activity: Activity) {
                if (frontScreen === activity) {
                    frontScreen = null
                    frontIsGame = false
                    frontIsRecoverableScreen = false
                }
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                if (frontScreen === activity) {
                    frontScreen = null
                    frontIsGame = false
                    frontIsRecoverableScreen = false
                }
            }
        })
    }

    private fun isGameActivity(activity: Activity): Boolean {
        val name = activity.javaClass.name
        return name.contains(".games.") || name.contains("GameBoost") || name.contains(".gameboost.")
    }

    private fun isRecoverableOeaActivity(activity: Activity): Boolean =
        isGameActivity(activity) ||
            OeaFaultPolicy.isRecoverableOeaScreenName(activity.javaClass.name)

    // Sampling constants live in [OeaStallPolicy], where they are unit-tested.
    private const val TICK_MS = OeaStallPolicy.TICK_MS
}
