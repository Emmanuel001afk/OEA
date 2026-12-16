package com.oea.launcher.pocket

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The legal life of one Pocket window. Pure and thread-visible for CI tests. */
internal class PocketSessionState {
    enum class State { IDLE, STARTING, RUNNING, FAILED, CLOSED }

    @Volatile
    var state: State = State.IDLE
        private set

    val isActive: Boolean get() = state == State.STARTING || state == State.RUNNING

    @Synchronized
    fun begin(): Boolean {
        if (state != State.IDLE) return false
        state = State.STARTING
        return true
    }

    @Synchronized
    fun ready(): Boolean {
        if (state != State.STARTING) return false
        state = State.RUNNING
        return true
    }

    /** The startup watchdog's linearization point; loses cleanly to ready()/close(). */
    @Synchronized
    fun failStarting(): Boolean {
        if (state != State.STARTING) return false
        state = State.FAILED
        return true
    }

    @Synchronized
    fun fail(): Boolean {
        if (state == State.FAILED) return true
        if (!isActive) return false
        state = State.FAILED
        return true
    }

    @Synchronized
    fun close(): Boolean {
        if (state == State.CLOSED) return true
        state = State.CLOSED
        return true
    }
}

/** Exactly-once host delivery: Ready XOR startup Failed, then at most one runtime Failed. */
internal class PocketOutcomeGate {
    enum class State { OPEN, READY, FAILED, CANCELLED }

    @Volatile
    var state: State = State.OPEN
        private set

    @Synchronized
    fun claimReady(): Boolean {
        if (state != State.OPEN) return false
        state = State.READY
        return true
    }

    @Synchronized
    fun claimFailure(): Boolean {
        if (state != State.OPEN && state != State.READY) return false
        state = State.FAILED
        return true
    }

    @Synchronized
    fun cancel() {
        state = State.CANCELLED
    }
}

internal fun watchdogShouldFail(state: PocketSessionState.State): Boolean =
    state == PocketSessionState.State.STARTING

internal fun pocketStartupTimeoutMessage(stage: Stage, timeoutMs: Long): String =
    "Pocket startup exceeded ${timeoutMs / 1000} seconds at ${stage.name.lowercase().replace('_', ' ')}"

/** The app's live View plus the controls every OEA door already understands. */
internal class PocketMounted(
    val view: View,
    private val onBack: () -> Boolean,
    private val onDestroy: () -> Unit,
    private val hostPause: () -> Unit,
    private val hostStop: () -> Unit,
    private val hostStart: () -> Unit,
    private val hostResume: () -> Unit,
    private val configurationChanged: (android.content.res.Configuration) -> Unit,
    private val fault: (Stage, Throwable) -> Unit,
    val describeSurface: () -> String = { "surface diagnostics unavailable" }
) {
    fun goBack(): Boolean = onBack()
    fun destroy() = onDestroy()
    fun onHostPause() = hostPause()
    fun onHostStop() = hostStop()
    fun onHostStart() = hostStart()
    fun onHostResume() = hostResume()
    fun onConfigurationChanged(newConfig: android.content.res.Configuration) = configurationChanged(newConfig)
    fun reportFault(stage: Stage, error: Throwable) = fault(stage, error)
}

/**
 * Opens an installed source APK in its owner Pocket process without
 * VirtualDisplay, MediaProjection, task reparenting or Android split-screen
 * permission. API 33+ owners are disposable `:pocketN` UI processes.
 *
 * APK/class/resource preparation runs on [openExecutor]. Application, provider,
 * Activity and View callbacks must run on Android's main thread. The startup
 * deadline deliberately runs on a separate scheduled thread: a Handler on the
 * blocked main Looper cannot observe a blocked main Looper, and the previous
 * implementation cancelled even that Handler before Application.onCreate began.
 */
internal object PocketSession {
    private const val WATCHDOG_MS = 45_000L

    val openExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pocket-prepare").apply { isDaemon = true }
    }

    private val watchdogExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "pocket-startup-watchdog").apply { isDaemon = true }
    }

    sealed class Outcome {
        class Ready(val mounted: PocketMounted) : Outcome()
        class Failed(val report: CrashReport) : Outcome()
    }

    class OpenHandle internal constructor(private val onCancel: () -> Unit) {
        private val cancelled = AtomicBoolean(false)
        val isCancelled: Boolean get() = cancelled.get()

        fun cancel() {
            if (cancelled.compareAndSet(false, true)) onCancel()
        }
    }

    private data class Cached(
        val environment: PocketEnvironment,
        val sourceFingerprint: String
    )

    private val main = Handler(Looper.getMainLooper())
    private val environments = ConcurrentHashMap<String, Cached>()
    private val liveWindows = ConcurrentHashMap<String, CopyOnWriteArraySet<() -> Unit>>()

    /**
     * Starts an open and calls [onResult] on the main thread. A Ready callback
     * may later be followed by one Failed callback if app input/navigation or a
     * guest worker thread throws; only this window then swaps to its error state.
     */
    fun openAsync(
        baseContext: Context,
        appCtx: Context,
        record: PocketStore.PocketRecord,
        hostActivity: Activity?,
        hostActivityProvider: (() -> Activity?)? = null,
        onAppClosed: () -> Unit = {},
        onAppBackground: () -> Unit = onAppClosed,
        initialConfiguration: android.content.res.Configuration? = null,
        externalTransport: PocketExternalTransport? = null,
        onViewCreated: ((View) -> Unit)? = null,
        onFirstFrame: ((String) -> Unit)? = null,
        onStageChanged: (Stage) -> Unit = {},
        onResult: (Outcome) -> Unit
    ): OpenHandle {
        val state = PocketSessionState()
        val outcomes = PocketOutcomeGate()
        val firstFrameDrawn = AtomicBoolean(false)
        val lastSurfaceDetail = AtomicReference("stack not created")
        val describeSurface = AtomicReference<() -> String> { lastSurfaceDetail.get() }
        val stage = AtomicReference(Stage.RESOLVE)
        val firstFailure = AtomicReference<CrashReport?>(null)
        val timeoutFuture = AtomicReference<ScheduledFuture<*>?>(null)
        val faultRegistration = AtomicReference<(() -> Unit)?>(null)
        val stack = AtomicReference<PocketActivityStack?>(null)

        val handle = OpenHandle {
            outcomes.cancel()
            timeoutFuture.getAndSet(null)?.cancel(false)
            faultRegistration.getAndSet(null)?.invoke()
            state.close()
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { stack.get()?.close() }
                val detail = describeSurface.get().invoke()
                lastSurfaceDetail.set(detail)
                PocketMountDiagnostics.note(record.id, record.displayLabel, "closed", detail)
            } else {
                main.post { runCatching { stack.get()?.close() } }
                PocketMountDiagnostics.note(record.id, record.displayLabel, "closed", lastSurfaceDetail.get())
            }
        }
        fun advanceStage(next: Stage) {
            stage.set(next)
            if (!handle.isCancelled) runCatching { onStageChanged(next) }
        }
        if (!state.begin()) {
            val report = CrashReport.of(
                record.id, Stage.MOUNT, IllegalStateException("session already begun")
            )
            main.post { if (outcomes.claimFailure()) onResult(Outcome.Failed(report)) }
            return handle
        }

        fun publishFailure(failureStage: Stage, error: Throwable): CrashReport? {
            // Failing is the publication linearization point: a closed session
            // or one that already reached Ready cannot emit a startup timeout.
            if (handle.isCancelled || !state.fail()) return null
            val cause = unwrap(error)
            val report = CrashReport.of(record.id, failureStage, cause)
            firstFailure.compareAndSet(null, report)
            PocketCrashBarrier.publish(report, cause)
            PocketMountDiagnostics.note(
                record.id, record.displayLabel, "failed:${report.stage}",
                lastSurfaceDetail.get() + " error=${report.errorClass}: ${report.message}"
            )
            return report
        }

        fun dispatchFailure(report: CrashReport) {
            main.post {
                if (handle.isCancelled || !outcomes.claimFailure()) return@post
                timeoutFuture.getAndSet(null)?.cancel(false)
                faultRegistration.getAndSet(null)?.invoke()
                runCatching { stack.get()?.close() }
                onResult(Outcome.Failed(report))
            }
        }

        fun runtimeFailure(failureStage: Stage, error: Throwable) {
            val report = publishFailure(failureStage, error) ?: return
            dispatchFailure(report)
        }

        fun guestThreadFailure(report: CrashReport) {
            if (handle.isCancelled || !state.fail()) return
            firstFailure.compareAndSet(null, report)
            PocketMountDiagnostics.note(
                record.id, record.displayLabel, "thread-failed:${report.stage}",
                lastSurfaceDetail.get() + " error=${report.errorClass}: ${report.message}"
            )
            dispatchFailure(report)
        }

        val timeoutTask = Runnable {
            if (handle.isCancelled || !watchdogShouldFail(state.state)) return@Runnable
            val timeout = TimeoutException(pocketStartupTimeoutMessage(stage.get(), WATCHDOG_MS))
            val blockedStack = runCatching { Looper.getMainLooper().thread.stackTrace }
                .getOrDefault(emptyArray())
            if (blockedStack.isNotEmpty()) timeout.stackTrace = blockedStack
            // Do not merely inspect STARTING and publish later: ready() may win
            // while the main stack is captured. Claim STARTING -> FAILED first.
            if (handle.isCancelled || !state.failStarting() || handle.isCancelled) return@Runnable
            val report = CrashReport.of(record.id, Stage.WATCHDOG, timeout)
            firstFailure.compareAndSet(null, report)
            PocketCrashBarrier.publish(report, timeout)
            PocketMountDiagnostics.note(
                record.id, record.displayLabel, "failed:watchdog",
                lastSurfaceDetail.get() + " error=${report.errorClass}: ${report.message}"
            )
            dispatchFailure(report)
        }
        timeoutFuture.set(watchdogExecutor.schedule(timeoutTask, WATCHDOG_MS, TimeUnit.MILLISECONDS))

        openExecutor.execute {
            try {
                if (handle.isCancelled) return@execute
                advanceStage(Stage.ATTACH)
                PocketFrameworkAccess.requireReady()
                // Pocket notifications are not supported. In disposable guest
                // processes only, swallow cancellations of the guest package:
                // it has no Pocket notifications to cancel and Android rejects
                // attempts made from OEA's UID. Never touch host notifications.
                if (supportsIsolatedPocketSurface() &&
                    PocketGuestSlots.isGuestProcess(android.app.Application.getProcessName())) {
                    PocketNotificationCancellation.install(record.sourcePackage)
                }
                if (!PocketClientBridge.install()) {
                    throw activityClientBridgeFailure(
                        android.os.Build.VERSION.SDK_INT,
                        PocketClientBridge.installError
                    )
                }
                advanceStage(Stage.RESOLVE)
                var resolved = resolveLauncher(appCtx, record)
                advanceStage(Stage.LOAD)
                val environment = environmentFor(appCtx, record)
                // Verify the instantiable class (an activity-alias's target),
                // without running static initialisers on this worker. If Play
                // replaced the launcher between resolution and dex loading,
                // retry only a genuinely different installed component once.
                try {
                    Class.forName(resolved.instanceClassName, false, environment.loader)
                } catch (missing: ClassNotFoundException) {
                    val refreshed = runCatching {
                        resolveLauncher(appCtx, record.copy(sourceClass = ""))
                    }.getOrNull() ?: throw missing
                    if (refreshed == resolved) throw missing
                    resolved = refreshed
                    Class.forName(resolved.instanceClassName, false, environment.loader)
                }
                val component = resolved.component
                environment.prepareProvidersOffMain()
                if (handle.isCancelled || !state.isActive) return@execute
                faultRegistration.set(
                    PocketCrashBarrier.registerSession(environment.loader, record.id) { report, _ ->
                        guestThreadFailure(report)
                    }
                )
                if (handle.isCancelled) {
                    faultRegistration.getAndSet(null)?.invoke()
                    return@execute
                }

                main.post {
                    if (handle.isCancelled || !state.isActive) return@post
                    val outcome: Outcome? = try {
                        advanceStage(Stage.APPLICATION)
                        initialConfiguration?.let(environment::updateConfiguration)
                        val created = PocketActivityStack(
                            record = record,
                            environment = environment,
                            baseContext = baseContext,
                            hostActivity = hostActivity,
                            hostActivityProvider = hostActivityProvider,
                            onFault = ::runtimeFailure,
                            onEmpty = onAppClosed,
                            onBackground = onAppBackground,
                            externalTransport = externalTransport
                        )
                        stack.set(created)
                        // Routing exists before Application.onCreate. Startup
                        // self-intents queue until openInitial below.
                        created.installRouting()
                        environment.requireApplication()
                        // A daemon watchdog may have failed this session while
                        // main was inside guest onCreate; do not start Activities
                        // for a window whose host is already receiving timeout.
                        if (handle.isCancelled || state.state != PocketSessionState.State.STARTING) {
                            return@post
                        }
                        advanceStage(Stage.CREATE_VIEW)
                        val launch = Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_LAUNCHER)
                            .setComponent(component)
                        val raw = created.openInitial(launch)
                        advanceStage(Stage.MOUNT)
                        if (onViewCreated != null) onViewCreated(raw.view)
                        val earlierFailure = firstFailure.get()
                        if (earlierFailure != null || !state.ready()) {
                            created.close()
                            if (earlierFailure != null && !handle.isCancelled && outcomes.claimFailure()) {
                                timeoutFuture.getAndSet(null)?.cancel(false)
                                faultRegistration.getAndSet(null)?.invoke()
                                Outcome.Failed(earlierFailure)
                            } else null
                        } else if (handle.isCancelled) {
                            created.close()
                            null
                        } else {
                            val surfaceSnapshot = {
                                created.surfaceDiagnostics().also { lastSurfaceDetail.set(it) }
                            }
                            describeSurface.set(surfaceSnapshot)
                            if (raw.view.viewTreeObserver.isAlive) {
                                raw.view.viewTreeObserver.addOnPreDrawListener(object :
                                    android.view.ViewTreeObserver.OnPreDrawListener {
                                    override fun onPreDraw(): Boolean {
                                        firstFrameDrawn.set(true)
                                        if (raw.view.viewTreeObserver.isAlive) {
                                            raw.view.viewTreeObserver.removeOnPreDrawListener(this)
                                        }
                                        val detail = PocketMountDiagnostics.describe(
                                            raw.view, created.currentActivityName(),
                                            component.flattenToShortString(), drawn = true
                                        )
                                        lastSurfaceDetail.set(detail)
                                        PocketMountDiagnostics.note(
                                            record.id, record.displayLabel, "first-frame", detail
                                        )
                                        if (onFirstFrame != null) onFirstFrame(detail)
                                        return true
                                    }
                                })
                            }
                            raw.view.postDelayed({
                                if (state.isActive && !handle.isCancelled) {
                                    if (!raw.view.isAttachedToWindow) {
                                        runtimeFailure(
                                            Stage.MOUNT,
                                            IllegalStateException(
                                                "Guest decor did not attach to the Pocket window. " + surfaceSnapshot()
                                            )
                                        )
                                    } else if (raw.view.width <= 0 || raw.view.height <= 0) {
                                        runtimeFailure(
                                            Stage.MOUNT,
                                            IllegalStateException(
                                                "Guest decor has no drawable area (${raw.view.width}x${raw.view.height}). " +
                                                    surfaceSnapshot()
                                            )
                                        )
                                    } else if (!firstFrameDrawn.get()) {
                                        runtimeFailure(
                                            Stage.MOUNT,
                                            IllegalStateException(
                                                "Guest decor never produced a frame. " + surfaceSnapshot()
                                            )
                                        )
                                    }
                                }
                            }, 6_000L)
                            val closeRegistration = {
                                handle.cancel()
                                created.close()
                                onAppClosed()
                            }
                            liveWindows.computeIfAbsent(record.id) { CopyOnWriteArraySet() }
                                .add(closeRegistration)
                            val mounted = PocketMounted(
                                view = raw.view,
                                onBack = {
                                    try {
                                        raw.goBack()
                                    } catch (error: Throwable) {
                                        val step = error as? PocketStepException
                                        runtimeFailure(step?.stage ?: Stage.NAVIGATE, step?.cause ?: error)
                                        true
                                    }
                                },
                                onDestroy = {
                                    liveWindows[record.id]?.remove(closeRegistration)
                                    faultRegistration.getAndSet(null)?.invoke()
                                    created.close()
                                    state.close()
                                },
                                hostPause = created::onHostPause,
                                hostStop = created::onHostStop,
                                hostStart = created::onHostStart,
                                hostResume = created::onHostResume,
                                configurationChanged = created::onConfigurationChanged,
                                fault = ::runtimeFailure,
                                describeSurface = surfaceSnapshot
                            )
                            PocketMountDiagnostics.note(
                                record.id, record.displayLabel, "mounted-awaiting-frame", surfaceSnapshot()
                            )
                            val duringMount = firstFailure.get()
                            if (duringMount != null || state.state != PocketSessionState.State.RUNNING) {
                                liveWindows[record.id]?.remove(closeRegistration)
                                faultRegistration.getAndSet(null)?.invoke()
                                created.close()
                                if (duringMount != null && !handle.isCancelled && outcomes.claimFailure()) {
                                    timeoutFuture.getAndSet(null)?.cancel(false)
                                    Outcome.Failed(duringMount)
                                } else null
                            } else if (handle.isCancelled || !outcomes.claimReady()) {
                                liveWindows[record.id]?.remove(closeRegistration)
                                faultRegistration.getAndSet(null)?.invoke()
                                created.close()
                                state.close()
                                null
                            } else {
                                timeoutFuture.getAndSet(null)?.cancel(false)
                                Outcome.Ready(mounted)
                            }
                        }
                    } catch (error: Throwable) {
                        val step = error as? PocketStepException
                        val report = publishFailure(step?.stage ?: stage.get(), step?.cause ?: error)
                        runCatching { stack.get()?.close() }
                        if (report != null && !handle.isCancelled && outcomes.claimFailure()) {
                            timeoutFuture.getAndSet(null)?.cancel(false)
                            faultRegistration.getAndSet(null)?.invoke()
                            Outcome.Failed(report)
                        } else null
                    }
                    // Host UI delivery is outside the Pocket try/catch: a host
                    // callback fault is not a guest fault and is never delivered twice.
                    if (outcome != null) onResult(outcome)
                }
            } catch (error: Throwable) {
                faultRegistration.getAndSet(null)?.invoke()
                val report = publishFailure(stage.get(), error) ?: return@execute
                dispatchFailure(report)
            }
        }
        return handle
    }

    /**
     * Stops live windows and clears Application/providers/storage before a data
     * wipe. Keep the ClassLoader for OEA's process lifetime: surviving guest
     * threads or an already-loaded native .so make replacement unsafe.
     */
    fun reset(recordId: String) {
        val finish = {
            liveWindows.remove(recordId)?.forEach { close -> runCatching { close() } }
            environments[recordId]?.environment?.let { environment ->
                PocketCrashBarrier.unregisterSession(environment.loader)
                runCatching { environment.dispose() }
                environment.clearPreferences()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) finish() else main.post { finish() }
    }

    private data class ResolvedLauncher(
        val component: ComponentName,
        val instanceClassName: String
    )

    private fun resolveLauncher(
        appCtx: Context,
        record: PocketStore.PocketRecord
    ): ResolvedLauncher {
        val installed = runCatching {
            appCtx.packageManager.getLaunchIntentForPackage(record.sourcePackage)?.component?.className
        }.getOrNull()
        val resolvedClass = PocketComponentPolicy.reconciledClassName(
            record.sourcePackage, record.sourceClass, installed
        )
        if (resolvedClass.isBlank()) {
            throw IllegalArgumentException("${record.displayLabel} has no launchable Activity")
        }
        val requested = ComponentName(
            record.sourcePackage,
            PocketComponentPolicy.className(record.sourcePackage, resolvedClass)
        )
        val info = appCtx.packageManager.getActivityInfo(requested, 0)
        val target = PocketComponentPolicy.launchTarget(
            requested.packageName, requested.className, info.targetActivity
        )
        return ResolvedLauncher(
            component = ComponentName(requested.packageName, target.requestedClassName),
            instanceClassName = target.instanceClassName
        )
    }

    private fun environmentFor(
        appCtx: Context,
        record: PocketStore.PocketRecord
    ): PocketEnvironment {
        val raw = appCtx.packageManager.getApplicationInfo(record.sourcePackage, 0)
        val apkPaths = listOf(raw.sourceDir) + raw.splitSourceDirs.orEmpty()
        val fingerprint = pocketApkFingerprint(apkPaths) { path ->
            val file = File(path)
            file.lastModified() to file.length()
        }
        environments[record.id]?.let { cached ->
            return when (pocketLoaderCacheAction(cached.sourceFingerprint, fingerprint)) {
                PocketLoaderCacheAction.REUSE -> cached.environment
                PocketLoaderCacheAction.RESTART_REQUIRED -> throw IllegalStateException(
                    "${record.displayLabel} was updated after this Pocket runtime loaded. " +
                        "Restart OEA before opening the updated app here; your original app can open now."
                )
                PocketLoaderCacheAction.CREATE -> cached.environment
            }
        }
        val created = PocketEnvironment.create(appCtx, record)
        val cached = Cached(created, fingerprint)
        return environments.putIfAbsent(record.id, cached)?.environment ?: created
    }
}
