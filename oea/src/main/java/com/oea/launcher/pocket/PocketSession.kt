package com.oea.launcher.pocket

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import com.oea.launcher.hns.OeaHnsStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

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

internal fun watchdogShouldFail(state: PocketSessionState.State): Boolean =
    state == PocketSessionState.State.STARTING

/** The app's live View plus the controls every OEA door already understands. */
internal class PocketMounted(
    val view: View,
    private val onBack: () -> Boolean,
    private val onDestroy: () -> Unit,
    private val hostPause: () -> Unit,
    private val hostStop: () -> Unit,
    private val hostStart: () -> Unit,
    private val hostResume: () -> Unit,
    private val configurationChanged: (android.content.res.Configuration) -> Unit
) {
    fun goBack(): Boolean = onBack()
    fun destroy() = onDestroy()
    fun onHostPause() = hostPause()
    fun onHostStop() = hostStop()
    fun onHostStart() = hostStart()
    fun onHostResume() = hostResume()
    fun onConfigurationChanged(newConfig: android.content.res.Configuration) = configurationChanged(newConfig)
}

/**
 * Opens an installed source APK as an in-process Pocket without VirtualDisplay,
 * MediaProjection, task reparenting or Android split-screen permission.
 *
 * Threading is deliberate: APK/class/resource preparation runs on [openExecutor]
 * (and is why cold opens do not ANR Home), while Application, Activity, Handler
 * and View construction runs on the main thread. `Activity` itself declares a
 * `Handler()` field; constructing it on the previous raw `pocket-open` thread
 * failed before onCreate with "Can't create handler inside thread ...".
 */
internal object PocketSession {
    private const val WATCHDOG_MS = 45_000L

    val openExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pocket-prepare").apply { isDaemon = true }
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
        val sourcePath: String,
        val sourceStamp: Long
    )

    private val main = Handler(Looper.getMainLooper())
    private val environments = ConcurrentHashMap<String, Cached>()
    private val liveWindows = ConcurrentHashMap<String, CopyOnWriteArraySet<() -> Unit>>()

    /**
     * Starts an open and calls [onResult] on the main thread. A Ready callback
     * may later be followed by one Failed callback if app input/navigation
     * throws; the mount uses that to swap only this window to its error state.
     */
    fun openAsync(
        baseContext: Context,
        appCtx: Context,
        record: OeaHnsStore.CloneRecord,
        hostActivity: Activity?,
        hostActivityProvider: (() -> Activity?)? = null,
        onAppClosed: () -> Unit = {},
        onAppBackground: () -> Unit = onAppClosed,
        onResult: (Outcome) -> Unit
    ): OpenHandle {
        val state = PocketSessionState()
        val initialSettled = AtomicBoolean(false)
        val runtimeFailed = AtomicBoolean(false)
        lateinit var timeout: Runnable
        val handle = OpenHandle {
            main.removeCallbacks(timeout)
            state.close()
        }
        if (!state.begin()) {
            val report = CrashReport.of(
                record.id, Stage.MOUNT, IllegalStateException("session already begun")
            )
            main.post { onResult(Outcome.Failed(report)) }
            return handle
        }

        var stack: PocketActivityStack? = null
        fun publishFailure(stage: Stage, error: Throwable): CrashReport {
            val cause = unwrap(error)
            val report = CrashReport.of(record.id, stage, cause)
            PocketCrashBarrier.publish(report, cause)
            state.fail()
            return report
        }

        fun runtimeFailure(stage: Stage, error: Throwable) {
            val report = publishFailure(stage, error)
            main.post {
                if (handle.isCancelled || !runtimeFailed.compareAndSet(false, true)) return@post
                runCatching { stack?.close() }
                onResult(Outcome.Failed(report))
            }
        }

        timeout = Runnable {
            if (handle.isCancelled || !watchdogShouldFail(state.state)) return@Runnable
            val report = publishFailure(
                Stage.WATCHDOG,
                TimeoutException("Pocket startup exceeded ${WATCHDOG_MS / 1000} seconds")
            )
            if (initialSettled.compareAndSet(false, true)) {
                runCatching { stack?.close() }
                onResult(Outcome.Failed(report))
            }
        }
        main.postDelayed(timeout, WATCHDOG_MS)

        openExecutor.execute {
            var stage = Stage.RESOLVE
            try {
                if (handle.isCancelled) return@execute
                stage = Stage.ATTACH
                PocketFrameworkAccess.requireReady()
                if (!PocketClientBridge.install()) {
                    throw activityClientBridgeFailure(
                        android.os.Build.VERSION.SDK_INT,
                        PocketClientBridge.installError
                    )
                }
                stage = Stage.RESOLVE
                val component = resolveLauncher(appCtx, record)
                stage = Stage.LOAD
                val environment = environmentFor(appCtx, record)
                // Verify the class and its dex path off the UI thread, WITHOUT
                // running static initialisers or constructing Android objects.
                Class.forName(component.className, false, environment.loader)
                if (handle.isCancelled || !state.isActive) return@execute

                main.post {
                    if (handle.isCancelled || !initialSettled.compareAndSet(false, true)) {
                        return@post
                    }
                    main.removeCallbacks(timeout)
                    val outcome: Outcome = try {
                        stage = Stage.APPLICATION
                        environment.requireApplication()
                        stage = Stage.CREATE_VIEW
                        val launch = Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_LAUNCHER)
                            .setComponent(component)
                        val created = PocketActivityStack(
                            record = record,
                            environment = environment,
                            baseContext = baseContext,
                            hostActivity = hostActivity,
                            hostActivityProvider = hostActivityProvider,
                            onFault = ::runtimeFailure,
                            onEmpty = onAppClosed,
                            onBackground = onAppBackground
                        )
                        stack = created
                        val raw = created.openInitial(launch)
                        if (!state.ready()) {
                            created.close()
                            return@post
                        }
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
                                created.close()
                                state.close()
                            },
                            hostPause = created::onHostPause,
                            hostStop = created::onHostStop,
                            hostStart = created::onHostStart,
                            hostResume = created::onHostResume,
                            configurationChanged = created::onConfigurationChanged
                        )
                        Outcome.Ready(mounted)
                    } catch (error: Throwable) {
                        val step = error as? PocketStepException
                        val report = publishFailure(step?.stage ?: stage, step?.cause ?: error)
                        runCatching { stack?.close() }
                        Outcome.Failed(report)
                    }
                    // Host UI delivery is outside the Pocket try/catch: a host
                    // callback fault must never be mistaken for an app fault
                    // and delivered a second time.
                    onResult(outcome)
                }
            } catch (error: Throwable) {
                val cause = unwrap(error)
                val report = CrashReport.of(record.id, stage, cause)
                PocketCrashBarrier.publish(report, cause)
                state.fail()
                main.post {
                    if (handle.isCancelled || !initialSettled.compareAndSet(false, true)) return@post
                    main.removeCallbacks(timeout)
                    onResult(Outcome.Failed(report))
                }
            }
        }
        return handle
    }

    /** Stops live windows and clears cached Application/preferences before a data wipe/delete. */
    fun reset(recordId: String) {
        val finish = {
            liveWindows.remove(recordId)?.forEach { close -> runCatching { close() } }
            environments.remove(recordId)?.environment?.clearPreferences()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) finish() else main.post { finish() }
    }

    private fun resolveLauncher(
        appCtx: Context,
        record: OeaHnsStore.CloneRecord
    ): ComponentName {
        if (record.sourceClass.isNotBlank()) {
            val className = if (record.sourceClass.startsWith(".")) {
                record.sourcePackage + record.sourceClass
            } else record.sourceClass
            return ComponentName(record.sourcePackage, className)
        }
        val launch = appCtx.packageManager.getLaunchIntentForPackage(record.sourcePackage)
            ?: throw IllegalArgumentException("${record.displayLabel} has no launchable Activity")
        return launch.component
            ?: throw IllegalArgumentException("${record.displayLabel} has no launcher component")
    }

    private fun environmentFor(
        appCtx: Context,
        record: OeaHnsStore.CloneRecord
    ): PocketEnvironment {
        val raw = appCtx.packageManager.getApplicationInfo(record.sourcePackage, 0)
        val base = File(raw.sourceDir)
        val stamp = base.lastModified()
        environments[record.id]?.let { cached ->
            if (cached.sourcePath == raw.sourceDir && cached.sourceStamp == stamp) {
                return cached.environment
            }
            environments.remove(record.id, cached)
        }
        val created = PocketEnvironment.create(appCtx, record)
        val cached = Cached(created, raw.sourceDir, stamp)
        return environments.putIfAbsent(record.id, cached)?.environment ?: created
    }
}
