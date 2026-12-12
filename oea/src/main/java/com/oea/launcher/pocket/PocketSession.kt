package com.oea.launcher.pocket

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.TimeoutException

/**
 * A pocket instance's life: the states one session can be in, and the only
 * transitions that are legal.
 *
 * Pure on purpose — the Android half of [PocketSession] is reflection that
 * only a device can prove, while these transitions are the half CI can pin:
 * a session that reports RUNNING it never reached, or that can be CLOSED
 * twice into an inconsistent state, is how "one window's crash" turns into
 * "the launcher's crash".
 */
internal class PocketSessionState {

    enum class State { IDLE, STARTING, RUNNING, FAILED, CLOSED }

    var state: State = State.IDLE
        private set

    /** True while the session still owns a window it might close. */
    val isActive: Boolean get() = state == State.STARTING || state == State.RUNNING

    /** IDLE → STARTING. False if the session was already begun. */
    fun begin(): Boolean {
        if (state != State.IDLE) return false
        state = State.STARTING
        return true
    }

    /** STARTING → RUNNING: the view exists and the window is up. */
    fun ready(): Boolean {
        if (state != State.STARTING) return false
        state = State.RUNNING
        return true
    }

    /** STARTING|RUNNING → FAILED. Idempotent: failing twice is still failed. */
    fun fail(): Boolean {
        if (state == State.FAILED) return true
        if (!isActive) return false
        state = State.FAILED
        return true
    }

    /** Any state → CLOSED. Idempotent: closing twice is still closed. */
    fun close(): Boolean {
        if (state == State.CLOSED) return true
        state = State.CLOSED
        return true
    }
}

/**
 * The watchdog's single decision, extracted so it can be tested: if the
 * session is still STARTING when the deadline passes, opening hung — mark it
 * failed instead of leaving a window that will never come up.
 */
internal fun watchdogShouldFail(state: PocketSessionState.State): Boolean =
    state == PocketSessionState.State.STARTING

/**
 * The context a pocket Activity runs against: OEA's process, but the app's
 * resources, package name and class loader.
 *
 * Everything that resolves by name — `getResources()`, `getPackageName()`,
 * `getClassLoader()`, and the inflater cloned into this context so
 * `LayoutInflater.from(activity)` inflates the app's layouts against the
 * app's resource table — answers as the app. Everything else (system
 * services, the application) stays OEA's: this wrapper delegates, it does not
 * reimplement, and it never pretends to be a different process.
 */
internal class PocketContext(
    base: Context,
    private val pocketResources: Resources,
    private val pocketPackage: String,
    private val pocketClassLoader: ClassLoader
) : ContextWrapper(base) {

    private var inflater: LayoutInflater? = null

    override fun getResources(): Resources = pocketResources

    override fun getAssets(): android.content.res.AssetManager = pocketResources.assets

    override fun getClassLoader(): ClassLoader = pocketClassLoader

    override fun getPackageName(): String = pocketPackage

    override fun getSystemService(name: String): Any? =
        if (name == LAYOUT_INFLATER_SERVICE) {
            inflater ?: LayoutInflater.from(baseContext)
                .cloneInContext(this)
                .also { inflater = it }
        } else {
            super.getSystemService(name)
        }
}

/**
 * One live pocket window: the app's view plus the two things every door
 * (float, ball-reopen, split pane, H&S full screen) already knows how to call
 * on an [OeaHnsRuntime.SessionController]-shaped mount — go back, destroy.
 */
internal class PocketMounted(
    val view: View,
    private val onBack: () -> Boolean,
    private val onDestroy: () -> Unit
) {
    fun goBack(): Boolean = onBack()
    fun destroy() = onDestroy()
}

/**
 * The runtime half of a pocket instance: it opens the app's own Activity
 * inside OEA's process and hands the resulting view to the SAME mount path
 * OEA's own apps use — float window, ball, split pane, H&S screen — because
 * that path already exists, is already contained, and already knows how to
 * come back.
 *
 * How an Activity is made without ActivityThread takeover (the v1 plan, and
 * deliberately modest): construct the class from the pocket class loader,
 * attach it with reflection over the running platform's own `Activity.attach`
 * (arguments synthesized per parameter type), run `performCreate` — falling
 * back to a reachable `onCreate` — then take the window's decor view. Every
 * step sits inside a named [Stage], so a failure reports *where* it died
 * instead of an undifferentiated "pocket failed".
 *
 * What this does NOT do: hook Instrumentation system-wide, take over
 * ActivityThread, or spawn a process. One instance, one window, one record —
 * and the containment rules in [PocketCrashBarrier] around all of it.
 *
 * The reflection surface (attach's parameter list in particular) differs by
 * Android version; the argument synthesis below covers the types the platform
 * has shipped and fails with a named stage on anything else. First on-device
 * pass (before slice 6's matrix) is where that table gets its truth.
 */
internal object PocketSession {

    /** How long opening may take before the watchdog calls it hung. */
    private const val WATCHDOG_MS = 15_000L

    /**
     * Where opens run: one at a time, off every UI thread. Opening parses
     * the app's dex and resource tables and constructs its Activity — seconds
     * for an app the size of WhatsApp — and doing that on the thread that
     * serves taps is how "float the pocket" becomes "OEA Launcher isn't
     * responding". The mount path hands back a container immediately and
     * fills it from here.
     */
    val openExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "pocket-open").apply { isDaemon = true }
        }

    /** What [open] produced. */
    sealed class Outcome {
        class Ready(val mounted: PocketMounted) : Outcome()
        class Failed(val report: CrashReport) : Outcome()
    }

    private data class SourcePlan(
        val base: File,
        val splits: List<File>,
        val nativeLibDir: String,
        val sourcePackage: String,
        val activityClass: String,
        val label: String,
        val theme: Int
    )

    /**
     * Opens [record]'s app and returns the mounted outcome. Never throws:
     * every failure path becomes [Outcome.Failed] with a [CrashReport] that
     * names the stage — this function's callers are window code, and window
     * code must not be where a pocket fault escapes.
     */
    fun open(
        baseContext: Context,
        appCtx: Context,
        record: com.oea.launcher.hns.OeaHnsStore.CloneRecord,
        hostActivity: Activity?
    ): Outcome {
        val state = PocketSessionState()
        if (!state.begin()) {
            return Outcome.Failed(
                CrashReport.of(record.id, Stage.MOUNT, IllegalStateException("session already begun"))
            )
        }
        startWatchdog(state, record.id)
        var stage = Stage.RESOLVE
        try {
            val plan = planSource(appCtx, record)

            stage = Stage.LOAD
            val libDir = plan.nativeLibDir.takeIf { it.isNotBlank() }?.let { File(it) }
            val loader = PocketRuntime.createClassLoader(plan.base, plan.splits, libDir)
            val pocketResources = PocketRuntime.createResources(
                plan.base, plan.splits, File(appCtx.applicationInfo.sourceDir), appCtx.resources
            )
            val pocketCtx = PocketContext(hostActivity ?: baseContext, pocketResources, plan.sourcePackage, loader)

            stage = Stage.CREATE_ACTIVITY
            val activity = instantiate(plan.activityClass, loader)

            stage = Stage.ATTACH
            val intent = Intent().setClassName(plan.sourcePackage, plan.activityClass)
            val info = activityInfo(appCtx, plan)
            attach(activity, pocketCtx, intent, info, plan.label)
            if (plan.theme != 0) activity.setTheme(plan.theme)

            stage = Stage.CREATE_VIEW
            create(activity)
            val view = activity.window.peekDecorView()
                ?: activity.window.decorView
                ?: throw IllegalStateException("the app produced no view")

            stage = Stage.MOUNT
            val mounted = PocketMounted(
                view = view,
                onBack = {
                    runCatching { activity.onBackPressed() }
                        .onFailure { state.fail() }
                        .isSuccess
                },
                onDestroy = {
                    runCatching { activity.finish() }
                    state.close()
                }
            )
            if (!state.ready()) {
                // The watchdog already gave up on us between view and mount.
                runCatching { mounted.destroy() }
                return Outcome.Failed(
                    CrashReport.of(record.id, Stage.WATCHDOG, TimeoutException("opening exceeded ${WATCHDOG_MS}ms"))
                )
            }
            return Outcome.Ready(mounted)
        } catch (error: Throwable) {
            val cause = (error as? InvocationTargetException)?.targetException ?: error
            val report = CrashReport.of(record.id, stage, cause)
            PocketCrashBarrier.publish(report, cause)
            state.fail()
            return Outcome.Failed(report)
        }
    }

    /**
     * The source APKs and activity to run: the ORIGINAL app's own install
     * (base + splits) — never a re-signed copy, which is the entire point of
     * the pocket model. A record with no activity class fails here, at the
     * first stage, with that fact recorded.
     */
    private fun planSource(appCtx: Context, record: com.oea.launcher.hns.OeaHnsStore.CloneRecord): SourcePlan {
        val activityClass = record.sourceClass.ifBlank {
            throw IllegalArgumentException("record ${record.id} names no activity class")
        }
        val appInfo: ApplicationInfo = appCtx.packageManager.getApplicationInfo(record.sourcePackage, 0)
        return SourcePlan(
            base = File(appInfo.sourceDir),
            splits = appInfo.splitSourceDirs?.map { File(it) } ?: emptyList(),
            nativeLibDir = appInfo.nativeLibraryDir.orEmpty(),
            sourcePackage = record.sourcePackage,
            activityClass = activityClass,
            label = record.label,
            theme = runCatching {
                appCtx.packageManager.getActivityInfo(
                    ComponentName(record.sourcePackage, activityClass), 0
                ).theme
            }.getOrDefault(0)
        )
    }

    private fun activityInfo(appCtx: Context, plan: SourcePlan): ActivityInfo =
        appCtx.packageManager.getActivityInfo(ComponentName(plan.sourcePackage, plan.activityClass), 0)

    private fun instantiate(activityClass: String, loader: ClassLoader): Activity =
        Class.forName(activityClass, true, loader)
            .getDeclaredConstructor()
            .newInstance() as? Activity
            ?: throw IllegalStateException("$activityClass is not an Activity")

    /**
     * `Activity.attach` — the one hidden call this design depends on. The
     * platform's own method is found by name and first-parameter type (its
     * list has grown across releases), and every argument is synthesized
     * from the parameter's type: the real context/thread/instrumentation
     * where the platform requires them, null for the optional references, 0
     * for primitives. An argument set the platform rejects surfaces here as
     * ATTACH-stage failure, which is exactly where the on-device pass looks.
     */
    private fun attach(
        activity: Activity,
        context: Context,
        intent: Intent,
        info: ActivityInfo,
        label: CharSequence
    ) {
        val method = Activity::class.java.declaredMethods.firstOrNull {
            it.name == "attach" && it.parameterTypes.firstOrNull() == Context::class.java
        } ?: throw IllegalStateException("Activity.attach not found on this Android version")
        method.isAccessible = true
        val args = method.parameterTypes.map { type ->
            argFor(type, context, intent, info, label)
        }
        runCatching { method.invoke(activity, *args.toTypedArray()) }
            .onFailure { throw (it as? InvocationTargetException)?.targetException ?: it }
    }

    private fun argFor(
        type: Class<*>,
        context: Context,
        intent: Intent,
        info: ActivityInfo,
        label: CharSequence
    ): Any? = when (type) {
        Context::class.java -> context
        Application::class.java -> context.applicationContext
        Intent::class.java -> intent
        ActivityInfo::class.java -> info
        CharSequence::class.java -> label
        Configuration::class.java -> context.resources.configuration
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Boolean::class.javaPrimitiveType -> false
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        // Hidden types by name, not class literal: ActivityThread is hidden
        // API and is deliberately absent from the SDK this compiles against.
        else -> when (type.name) {
            "android.app.ActivityThread" -> currentActivityThread()
            "android.app.Instrumentation" -> instrumentationOf(currentActivityThread())
            else -> null // IBinder token, parent, id, referrer, voice interactor, window, callback
        }
    }

    private fun currentActivityThread(): Any? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentActivityThread")
            .invoke(null)
    }.getOrNull()

    private fun instrumentationOf(activityThread: Any?): Instrumentation? {
        if (activityThread == null) return null
        return runCatching {
            activityThread.javaClass.getDeclaredField("mInstrumentation")
                .apply { isAccessible = true }
                .get(activityThread) as? Instrumentation
        }.getOrNull()
    }

    /** performCreate when the platform exposes it, onCreate otherwise. */
    private fun create(activity: Activity) {
        val performCreate = runCatching {
            Activity::class.java.getDeclaredMethod("performCreate", Bundle::class.java)
                .apply { isAccessible = true }
        }.getOrNull()
        if (performCreate != null) {
            runCatching { performCreate.invoke(activity, null as Bundle?) }
                .onFailure { throw (it as? InvocationTargetException)?.targetException ?: it }
        } else {
            val onCreate = Activity::class.java.getDeclaredMethod("onCreate", Bundle::class.java)
                .apply { isAccessible = true }
            runCatching { onCreate.invoke(activity, null as Bundle?) }
                .onFailure { throw (it as? InvocationTargetException)?.targetException ?: it }
        }
    }

    /**
     * The background clock on a slow open: if the session is still STARTING
     * when it fires, opening hung. The thread itself carries the crash
     * handler, so a fault inside the watchdog is contained like any other
     * pocket thread — reported, closed, swallowed.
     */
    private fun startWatchdog(state: PocketSessionState, recordId: String): Thread {
        val watchdog = Thread(
            {
                runCatching { Thread.sleep(WATCHDOG_MS) }
                if (watchdogShouldFail(state.state)) {
                    val error = TimeoutException("pocket open exceeded ${WATCHDOG_MS}ms")
                    PocketCrashBarrier.publish(
                        CrashReport.of(recordId, Stage.WATCHDOG, error), error
                    )
                    state.fail()
                }
            },
            "pocket-watchdog-$recordId"
        )
        watchdog.isDaemon = true
        watchdog.uncaughtExceptionHandler = PocketCrashBarrier.threadHandler(recordId) {
            state.fail()
        }
        watchdog.start()
        return watchdog
    }
}
