package com.oea.launcher.pocket

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicInteger

/** A failure whose stage belongs to the exact Activity operation that threw. */
internal class PocketStepException(val stage: Stage, cause: Throwable) : RuntimeException(cause)

/**
 * Bounded delays before re-running a create that died on
 * UnsatisfiedLinkError: Chrome posts libchrome's load to a background
 * thread from ChromeApplicationImpl.onCreate (log 2026-12-21, 71 records)
 * and Pocket reaches instantiateActivity before that thread finishes.
 * Null means the budget is spent and the ordinary fault path takes over.
 */
internal fun nativeLoadRetryDelayMs(attempt: Int): Long? = when (attempt) {
    0 -> 500L
    1 -> 1_000L
    2 -> 1_500L
    3 -> 2_500L
    else -> null
}

/** Isolated sessions hand genuinely external navigation to Home without a blocking Binder call. */
internal fun interface PocketExternalTransport {
    fun launch(
        intent: Intent,
        options: Bundle?,
        requestCode: Int,
        completion: (resultCode: Int, data: Intent?, error: Throwable?) -> Unit
    )
}

/**
 * One Pocket window's Activity stack. Every constructor, attach, lifecycle
 * call and View operation runs on Android's main thread.
 *
 * Android's Instrumentation normally sends startActivity straight to the
 * system ActivityTaskManager. That would open the ORIGINAL installed app's
 * account. This stack's Instrumentation intercepts explicit intents into the
 * source package and mounts the target Activity here instead; genuinely
 * external intents (browser, dialer, picker) still use the real OEA host.
 */
@SuppressLint("ClickableViewAccessibility")
internal class PocketActivityStack(
    private val record: PocketStore.PocketRecord,
    private val environment: PocketEnvironment,
    private val baseContext: Context,
    private val hostActivity: Activity?,
    private val hostActivityProvider: (() -> Activity?)? = null,
    private val onFault: (Stage, Throwable) -> Unit,
    private val onEmpty: () -> Unit = {},
    private val onBackground: () -> Unit = onEmpty,
    private val externalTransport: PocketExternalTransport? = null
) {
    private class Entry(
        val token: PocketActivityToken,
        val activity: Activity,
        val decor: View,
        val component: ComponentName,
        val requestCode: Int,
        val noHistory: Boolean,
        val callerToken: PocketActivityToken? = null,
        var started: Boolean = true,
        var resumed: Boolean = true
    )

    private val main = Handler(Looper.getMainLooper())
    private val taskId = NEXT_TASK_ID.incrementAndGet()
    private data class PendingLaunch(
        val intent: Intent,
        val caller: Activity?,
        val requestCode: Int,
        val options: Bundle?
    )

    private val entries = ArrayList<Entry>()
    private val pendingLaunches = ArrayDeque<PendingLaunch>()
    private var opening = false
    private var readyToNavigate = false
    private var closed = false

    /** Budget for native-load races; reset once an activity is created. */
    private var nativeLoadRetries = 0
    private var reportingFault = false

    private val root = object : PocketDecorFrameLayout(baseContext) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = try {
            super.dispatchTouchEvent(event)
        } catch (error: Throwable) {
            inputFault(error)
            true
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean = try {
            super.dispatchKeyEvent(event)
        } catch (error: Throwable) {
            inputFault(error)
            true
        }
    }

    private val router: (Intent, Bundle?) -> Boolean = { intent, options ->
        route(intent, null, -1, options)
    }
    private val externalRouter: (Intent, Bundle?) -> Unit = { intent, options ->
        launchExternal(intent, options, null, -1)
    }
    private val environmentRouting = PocketEnvironment.Routing(router, externalRouter, onFault)

    // Each embedded window owns its qualifiers. Sharing Environment's mutable
    // Resources would let a Float resize overwrite a full-screen Activity.
    @Suppress("DEPRECATION")
    private val windowResources = environment.resourcesFor(baseContext.resources.configuration)

    private val instrumentation = object : Instrumentation() {
        // These framework virtual methods are @UnsupportedAppUsage and absent
        // from Google's public android.jar. Defining their exact signatures
        // still overrides them in ART's vtable; `override` would not compile
        // against the public SDK. Pocket's R8 keep rule preserves both methods.
        @Suppress("VIRTUAL_MEMBER_HIDDEN")
        fun execStartActivity(
            who: Context,
            contextThread: android.os.IBinder,
            token: android.os.IBinder,
            target: Activity?,
            intent: Intent,
            requestCode: Int,
            options: Bundle?
        ): ActivityResult? {
            // Context/Application-originated calls have a null Activity target;
            // they must still offer explicit self-package intents to Pocket.
            if (route(intent, target, requestCode, options)) return null
            launchExternal(intent, options, target, requestCode)
            return null
        }

        @Suppress("VIRTUAL_MEMBER_HIDDEN")
        fun execStartActivity(
            who: Context,
            contextThread: android.os.IBinder,
            token: android.os.IBinder,
            target: String?,
            intent: Intent,
            requestCode: Int,
            options: Bundle?
        ): ActivityResult? {
            val caller = who as? Activity
            if (!route(intent, caller, requestCode, options)) {
                launchExternal(intent, options, caller, requestCode)
            }
            return null
        }
    }

    val view: View get() = root

    /** Installed before Application.onCreate so startup navigation cannot escape Pocket. */
    fun installRouting() {
        environment.installRouting(environmentRouting)
    }

    fun openInitial(intent: Intent): PocketMounted {
        checkMain()
        installRouting()
        readyToNavigate = true
        openRouted(intent, null, -1, null)
        return PocketMounted(
            view, ::goBack, ::close, ::onHostPause, ::onHostStop, ::onHostStart, ::onHostResume,
            ::onConfigurationChanged, onFault, { surfaceDiagnostics() }
        )
    }

    fun currentActivityName(): String = entries.lastOrNull()?.activity?.javaClass?.name ?: "none"

    fun surfaceDiagnostics(): String {
        val top = entries.lastOrNull()
        return PocketMountDiagnostics.describe(
            root = root,
            activityName = top?.activity?.javaClass?.name ?: "none",
            component = top?.component?.flattenToShortString() ?: "none"
        )
    }

    /** False means the intent is external and the real host may handle it. */
    private fun route(
        intent: Intent,
        caller: Activity?,
        requestCode: Int,
        options: Bundle?
    ): Boolean {
        val resolution = pocketResolution(intent)
        val internal = isInternal(intent, resolution)
        if (!internal && !mayForwardExternalIntent(environment.packageName, intent, resolution)) {
            // A mixed implicit Intent can make Android choose the real installed
            // app even when another app is also a candidate. Do not forward it:
            // either keep the app alive with a contained navigation fault, or
            // consume a late intent after this Pocket has closed.
            if (!closed) {
                reportFault(
                    Stage.NAVIGATE,
                    SecurityException("Pocket refused an ambiguous Intent involving ${environment.packageName}")
                )
            }
            return true
        }
        when (pocketNavigationDisposition(closed, internal)) {
            PocketNavigationDisposition.FORWARD_EXTERNAL -> return false
            // Lifecycle teardown may still call startActivity. Never let that
            // intent escape into the phone's original app after this Pocket closed.
            PocketNavigationDisposition.CONSUME_CLOSED -> return true
            PocketNavigationDisposition.ROUTE_INTERNAL -> Unit
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val copy = Intent(intent)
            main.post {
                if (!closed) route(copy, caller, requestCode, options)
            }
            return true
        }
        if (!readyToNavigate) {
            // Application.onCreate runs before the launcher Activity. Queue its
            // self-navigation rather than constructing an Activity re-entrantly.
            pendingLaunches += PendingLaunch(Intent(intent), caller, requestCode, options)
            return true
        }
        openRouted(Intent(intent), caller, requestCode, options)
        return true
    }

    /** Serialises startActivity calls made re-entrantly from onCreate/onResume. */
    private fun openRouted(
        intent: Intent,
        caller: Activity?,
        requestCode: Int,
        options: Bundle?
    ) {
        if (closed) return
        if (opening) {
            pendingLaunches += PendingLaunch(intent, caller, requestCode, options)
            return
        }
        opening = true
        try {
            openInternal(intent, caller, requestCode, options)
            nativeLoadRetries = 0
        } catch (error: Throwable) {
            val step = error as? PocketStepException
            val cause = step?.cause ?: error
            if (cause is UnsatisfiedLinkError && scheduleNativeLoadRetry(intent, caller, requestCode, options)) {
                // Guest native libraries are still loading on their bootstrap
                // thread; the delayed retry re-enters through openRouted.
            } else {
                reportFault(step?.stage ?: Stage.NAVIGATE, cause)
            }
        } finally {
            opening = false
        }
        drainPendingLaunches()
    }

    private fun pocketResolution(intent: Intent): PocketIntentResolution? {
        // Explicit targets are already known. An implicit Intent needs the
        // source package's own resolution table: without it, a same-app action
        // such as an internal VIEW/MAIN navigation is incorrectly sent to the
        // real installed app under OEA's UID.
        return if (intent.component == null && intent.`package` == null) {
            resolvePocketIntent(environment.sourceContext.packageManager, intent)
        } else null
    }

    private fun isInternal(intent: Intent): Boolean = isInternal(intent, pocketResolution(intent))

    private fun isInternal(intent: Intent, resolution: PocketIntentResolution?): Boolean =
        pocketIntentIsInternal(
            environment.packageName,
            intent.component?.packageName,
            intent.`package`,
            resolution
        )

    private fun openInternal(
        intent: Intent,
        caller: Activity?,
        requestCode: Int,
        options: Bundle?
    ) {
        checkMain()
        val component = resolveComponent(intent)
        intent.component = component
        if (intent.action == null) intent.action = Intent.ACTION_MAIN

        // singleTop and CLEAR_TOP reuse an existing Activity rather than
        // building an endless splash/login/main chain in a small window.
        val existingIndex = entries.indexOfLast { it.component == component }
        val clearTop = intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0
        val singleTop = intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0
        if (existingIndex >= 0 && (clearTop || (singleTop && existingIndex == entries.lastIndex))) {
            while (entries.lastIndex > existingIndex) destroyTop(deliverResult = true)
            val existing = entries.last()
            deliverNewIntent(existing.activity, intent)
            if (!existing.resumed) resume(existing)
            return
        }
        if (intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0) {
            while (entries.isNotEmpty()) destroyTop(deliverResult = false)
        }

        val previous = entries.lastOrNull()
        val callerEntry = entries.lastOrNull { it.activity == caller } ?: previous
        if (previous != null && previous.resumed) pause(previous)
        val parentRequest = if (caller != null && requestCode >= 0) requestCode else -1
        val entry = try {
            createEntry(component, intent, parentRequest, callerEntry?.token)
        } catch (error: Throwable) {
            previous?.let { if (!it.resumed && entries.contains(it)) resume(it) }
            throw error
        }
        entries += entry
        root.removeAllViews()
        root.addView(entry.decor, FrameLayout.LayoutParams(-1, -1))

        // Honour android:noHistory and FLAG_ACTIVITY_NO_HISTORY on the
        // previous screen now that its replacement is visible.
        if (previous != null && previous.noHistory && entries.size > 1) {
            entries.remove(previous)
            destroyEntry(previous)
            deliverResultToCaller(previous, null, null)
        } else if (previous != null && previous.started) {
            stop(previous)
        }
    }

    private fun createEntry(
        component: ComponentName,
        intent: Intent,
        requestCode: Int,
        callerToken: PocketActivityToken?
    ): Entry {
        val rawInfo = try {
            environment.sourceContext.packageManager.getActivityInfo(component, 0)
        } catch (error: Throwable) {
            throw PocketStepException(Stage.RESOLVE, error)
        }
        val info = ActivityInfo(rawInfo).apply {
            applicationInfo = environment.applicationInfo
            if (theme == 0) theme = environment.applicationInfo.theme
        }
        val target = PocketComponentPolicy.launchTarget(
            component.packageName, component.className, rawInfo.targetActivity
        )
        intent.setExtrasClassLoader(environment.loader)
        val activity = try {
            environment.instantiateActivity(target.instanceClassName, intent)
        } catch (error: Throwable) {
            throw PocketStepException(Stage.CREATE_ACTIVITY, unwrap(error))
        }
        // The overlay/full-screen baseContext owns resources and services.
        // Do not retain a replaceable transparent Float host as every Pocket
        // Activity's base Context; hostActivity is only a result-launch door.
        val activityContext = PocketContext(
            baseContext,
            environment.hostContext(),
            environment,
            routingOverride = environmentRouting,
            resourceOverride = windowResources
        )
        val token = PocketActivityToken()
        try {
            var started = false
            var resumed = false
            withPocketLoader(environment.loader) {
                step(Stage.ATTACH) {
                    attach(activity, activityContext, intent, info, token)
                    PocketClientBridge.register(
                        token,
                        state = { tokenState(token, callerToken) },
                        handler = { action -> main.post { if (!closed) onClientAction(token, action) } }
                    )
                    if (info.theme != 0) activity.setTheme(info.theme)
                }
                step(Stage.CREATE_VIEW) {
                    setCalled(activity, false)
                    instrumentation.callActivityOnCreate(activity, null)
                    verifySuperCalled(activity, "onCreate")
                }
                if (!activity.isFinishing) {
                    step(Stage.START) {
                        invokeLifecycle(activity, "performStart", "onStart")
                        // ActivityThread.handleStartActivity dispatches this
                        // after onStart; AppCompat/Flutter delegates rely on it.
                        setCalled(activity, false)
                        instrumentation.callActivityOnPostCreate(activity, null)
                        verifySuperCalled(activity, "onPostCreate")
                    }
                    started = true
                }
                if (!activity.isFinishing) {
                    step(Stage.RESUME) { invokeLifecycle(activity, "performResume", "onResume") }
                    resumed = true
                }
            }
            val decor = activity.window.peekDecorView() ?: activity.window.decorView
            (decor.parent as? android.view.ViewGroup)?.removeView(decor)
            markWindowMounted(activity, decor)
            return Entry(
                token = token,
                activity = activity,
                decor = decor,
                component = component,
                requestCode = requestCode,
                noHistory = info.flags and ActivityInfo.FLAG_NO_HISTORY != 0 ||
                    intent.flags and Intent.FLAG_ACTIVITY_NO_HISTORY != 0,
                callerToken = callerToken,
                started = started,
                resumed = resumed
            )
        } catch (error: Throwable) {
            PocketClientBridge.unregister(token)
            runCatching { invokeLifecycle(activity, "performDestroy", "onDestroy") }
            if (error is PocketStepException) throw error
            throw PocketStepException(Stage.CREATE_VIEW, unwrap(error))
        }
    }

    /** Back first belongs to fragments/Compose callbacks, then to our Activity stack. */
    fun goBack(): Boolean {
        if (closed || entries.isEmpty()) return false
        val top = entries.last()
        val supportBefore = supportBackCount(top.activity)
        val platformBefore = platformBackCount(top.activity)
        val hasCallback = hasEnabledBackCallback(top.activity)
        try {
            withPocketLoader(environment.loader) {
                when {
                    hasCallback == true -> dispatchAndroidxBack(top.activity)
                    supportBefore > 0 || platformBefore > 0 -> {
                        @Suppress("DEPRECATION")
                        top.activity.onBackPressed()
                    }
                    entries.size > 1 && PocketClientBridge.installed && Build.VERSION.SDK_INT >= 31 -> {
                        // Framework default Back reaches PocketClientBridge,
                        // which posts finishAfterTransition for this child.
                        @Suppress("DEPRECATION")
                        top.activity.onBackPressed()
                    }
                }
            }
        } catch (error: Throwable) {
            reportFault(Stage.NAVIGATE, unwrap(error))
            return true
        }
        if (supportBackCount(top.activity) < supportBefore ||
            platformBackCount(top.activity) < platformBefore ||
            hasCallback == true ||
            (entries.size > 1 && PocketClientBridge.installed && Build.VERSION.SDK_INT >= 31)
        ) {
            return true
        }
        if (entries.size > 1) {
            finishEntry(top)
            return true
        }
        return false
    }

    private fun onClientAction(token: PocketActivityToken, action: PocketClientAction) {
        checkMain()
        val entry = entries.lastOrNull { it.token == token } ?: return
        when (action) {
            is PocketClientAction.Finish -> when {
                pocketFinishClosesStack(action.finishTask, action.affinity) -> {
                    close()
                    onEmpty()
                }
                else -> finishEntry(entry, action.resultCode, action.resultData)
            }
            is PocketClientAction.FinishChildren -> {
                val children = entries.filter {
                    it.callerToken == token && it.requestCode == action.requestCode
                }
                children.sortedByDescending(entries::indexOf).forEach {
                    finishEntry(it, android.app.Activity.RESULT_CANCELED, null)
                }
            }
            PocketClientAction.Background -> onBackground()
            is PocketClientAction.NavigateUp -> {
                val up = action.intent
                if (up != null && isInternal(up)) {
                    entry.activity.setResult(action.resultCode, action.resultData)
                    up.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    openRouted(up, entry.activity, -1, null)
                } else {
                    finishEntry(entry, action.resultCode, action.resultData)
                }
            }
        }
    }

    private fun tokenState(
        token: PocketActivityToken,
        callerToken: PocketActivityToken?
    ): PocketTokenState {
        val index = entries.indexOfLast { it.token == token }
        val entry = entries.getOrNull(index)
        val caller = entries.lastOrNull { it.token == callerToken }
        return PocketTokenState(
            isTop = index < 0 || index == entries.lastIndex,
            isRoot = index <= 0,
            callingComponent = if ((entry?.requestCode ?: -1) >= 0) caller?.component else null,
            callingPackage = if ((entry?.requestCode ?: -1) >= 0) environment.packageName else null,
            launchedFromPackage = caller?.let { environment.packageName },
            tokenBelow = entries.getOrNull(index - 1)?.token,
            taskId = taskId,
            configuration = Configuration(environment.pocketResources.configuration)
        )
    }

    private fun dispatchAndroidxBack(activity: Activity) {
        val dispatcher = activity.javaClass.methods
            .first { it.name == "getOnBackPressedDispatcher" && it.parameterTypes.isEmpty() }
            .invoke(activity)
        dispatcher.javaClass.getMethod("onBackPressed").invoke(dispatcher)
    }

    private fun finishEntry(
        finished: Entry,
        explicitCode: Int? = null,
        explicitData: Intent? = null
    ) {
        if (!entries.contains(finished)) return
        if (opening) {
            // Finish transitions are serialized for the same reason as launches:
            // onActivityResult/onDestroy are allowed to start another Activity.
            main.post { if (!closed) finishEntry(finished, explicitCode, explicitData) }
            return
        }
        opening = true
        try {
            val index = entries.indexOf(finished)
            if (index < 0) return
            val result = explicitResult(explicitCode, explicitData) ?: resultOf(finished.activity)
            if (index != entries.lastIndex) {
                entries.removeAt(index)
                destroyEntry(finished)
                deliverResultToCaller(finished, result)
                return
            }
            val parent = entries.getOrNull(index - 1)
            destroyTop(deliverResult = false)
            if (parent == null) {
                close()
                onEmpty()
                return
            }
            root.removeAllViews()
            root.addView(parent.decor, FrameLayout.LayoutParams(-1, -1))
            deliverResultToCaller(finished, result)
            if (entries.contains(parent) && !parent.resumed) resume(parent)
        } finally {
            opening = false
            drainPendingLaunches()
        }
    }

    private fun destroyTop(deliverResult: Boolean) {
        val top = entries.removeAt(entries.lastIndex)
        val result = if (deliverResult) resultOf(top.activity) else null
        destroyEntry(top)
        if (result != null) deliverResultToCaller(top, result)
    }

    private fun explicitResult(code: Int?, data: Intent?): Pair<Int, Intent?>? =
        if (code == null && data == null) null else (code ?: Activity.RESULT_CANCELED) to data

    private fun deliverResultToCaller(finished: Entry, result: Pair<Int, Intent?>) {
        if (finished.requestCode < 0) return
        val caller = entries.lastOrNull { it.token == finished.callerToken } ?: return
        deliverActivityResult(caller.activity, finished.requestCode, result.first, result.second)
    }

    private fun deliverResultToCaller(finished: Entry, code: Int?, data: Intent?) {
        deliverResultToCaller(finished, explicitResult(code, data) ?: resultOf(finished.activity))
    }

    /**
     * Chrome loads libchrome on a background thread posted from
     * ChromeApplicationImpl.onCreate; real Android has seconds of
     * bindApplication tail before the first activity, Pocket races it and
     * dies with "is the library loaded?" (71 records, log 2026-12-21). Retry
     * the launch on bounded delays instead of killing the window; exhausting
     * the budget falls back to the ordinary fault path.
     */
    private fun scheduleNativeLoadRetry(
        intent: Intent,
        caller: Activity?,
        requestCode: Int,
        options: Bundle?
    ): Boolean {
        if (closed) return false
        val attempt = nativeLoadRetries
        val delay = nativeLoadRetryDelayMs(attempt) ?: return false
        nativeLoadRetries = attempt + 1
        PocketMountDiagnostics.note(
            record.id, record.displayLabel, "native-load-wait",
            "create_activity hit UnsatisfiedLinkError; guest native libraries are still " +
                "loading — retry #${attempt + 1} in ${delay}ms."
        )
        val copy = Intent(intent)
        main.postDelayed({
            if (!closed) openRouted(copy, caller, requestCode, options)
        }, delay)
        return true
    }

    private fun drainPendingLaunches() {
        while (!closed && !opening && pendingLaunches.isNotEmpty()) {
            val next = pendingLaunches.removeFirst()
            openRouted(next.intent, next.caller, next.requestCode, next.options)
        }
    }

    private fun pause(entry: Entry) {
        withPocketLoader(environment.loader) {
            step(Stage.NAVIGATE) { invokeLifecycle(entry.activity, "performPause", "onPause") }
        }
        entry.resumed = false
    }

    private fun resume(entry: Entry) {
        if (!entry.started) {
            withPocketLoader(environment.loader) {
                step(Stage.START) { restart(entry.activity) }
            }
            entry.started = true
        }
        withPocketLoader(environment.loader) {
            step(Stage.RESUME) { invokeLifecycle(entry.activity, "performResume", "onResume") }
        }
        entry.resumed = true
        updateWindowVisibility(entry.activity, true)
    }

    private fun stop(entry: Entry) {
        if (entry.resumed) pause(entry)
        if (!entry.started) return
        withPocketLoader(environment.loader) {
            step(Stage.NAVIGATE) { invokeLifecycle(entry.activity, "performStop", "onStop") }
        }
        entry.started = false
        updateWindowVisibility(entry.activity, false)
    }

    fun onHostPause() = dispatchHostLifecycle { top ->
        if (top.resumed) pause(top)
    }

    fun onHostStop() = dispatchHostLifecycle { top ->
        stop(top)
    }

    fun onHostStart() = dispatchHostLifecycle { top ->
        if (!top.started) {
            restart(top.activity)
            top.started = true
            updateWindowVisibility(top.activity, true)
        }
    }

    fun onHostResume() = dispatchHostLifecycle { top ->
        if (!top.started) {
            restart(top.activity)
            top.started = true
        }
        if (!top.resumed) resume(top)
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val copy = Configuration(newConfig)
            main.post { onConfigurationChanged(copy) }
            return
        }
        if (closed) return
        @Suppress("DEPRECATION")
        windowResources.updateConfiguration(Configuration(newConfig), windowResources.displayMetrics)
        if (externalTransport == null) {
            // Compatibility renderer retains its historical Application-wide
            // configuration; isolated windows keep qualifiers stack-local.
            environment.updateConfiguration(newConfig)
        }
        entries.toList().forEach { entry ->
            runCatching {
                withPocketLoader(environment.loader) {
                    entry.activity.onConfigurationChanged(Configuration(newConfig))
                }
            }.onFailure { reportFault(Stage.NAVIGATE, unwrap(it)) }
        }
    }

    private fun dispatchHostLifecycle(block: (Entry) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { dispatchHostLifecycle(block) }
            return
        }
        if (closed || opening) return
        val top = entries.lastOrNull() ?: return
        try {
            withPocketLoader(environment.loader) { block(top) }
        } catch (error: Throwable) {
            val step = error as? PocketStepException
            reportFault(step?.stage ?: Stage.NAVIGATE, step?.cause ?: error)
        }
    }

    private fun destroyEntry(entry: Entry) {
        PocketClientBridge.unregister(entry.token)
        runCatching { if (entry.resumed) pause(entry) }
        entry.resumed = false
        if (entry.started) {
            runCatching {
                withPocketLoader(environment.loader) {
                    invokeLifecycle(entry.activity, "performStop", "onStop")
                }
            }
            entry.started = false
        }
        runCatching {
            withPocketLoader(environment.loader) {
                invokeLifecycle(entry.activity, "performDestroy", "onDestroy")
            }
        }
        runCatching { updateWindowVisibility(entry.activity, false) }
        runCatching {
            PocketFrameworkAccess.declaredField(Activity::class.java, "mWindowAdded")
                .apply { isAccessible = true }.setBoolean(entry.activity, false)
        }
        (entry.decor.parent as? android.view.ViewGroup)?.removeView(entry.decor)
        runCatching {
            PocketFrameworkAccess.declaredField(Activity::class.java, "mDecor")
                .apply { isAccessible = true }.set(entry.activity, null)
        }
    }

    fun close() {
        if (closed) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { close() }
            return
        }
        closed = true
        PocketResultRouter.cancelOwner(this)
        pendingLaunches.clear()
        environment.uninstallRouting(environmentRouting)
        root.removeAllViews()
        while (entries.isNotEmpty()) destroyTop(deliverResult = false)
    }

    private fun currentHostActivity(): Activity? {
        val candidate = hostActivityProvider?.invoke() ?: hostActivity
        return candidate?.takeIf { !it.isFinishing && !it.isDestroyed }
    }

    private fun launchExternal(
        intent: Intent,
        options: Bundle?,
        caller: Activity?,
        requestCode: Int
    ) {
        if (!readyToNavigate) {
            val copy = Intent(intent)
            main.post { if (!closed) launchExternal(copy, options, caller, requestCode) }
            return
        }
        val isolatedTransport = externalTransport
        if (isolatedTransport != null) {
            val forward = forward@{
                if (closed) return@forward
                try {
                    isolatedTransport.launch(Intent(intent), options, requestCode) { code, data, error ->
                        main.post {
                            if (closed) return@post
                            if (error != null) {
                                reportFault(Stage.NAVIGATE, error)
                            } else if (caller != null && requestCode >= 0 && entries.any { it.activity == caller }) {
                                deliverActivityResult(caller, requestCode, code, data)
                            }
                        }
                    }
                } catch (error: Throwable) {
                    reportFault(Stage.NAVIGATE, unwrap(error))
                }
            }
            // Application.onCreate navigation waits until openInitial has mounted
            // the launcher; ordinary external navigation remains non-blocking.
            if (Looper.myLooper() != Looper.getMainLooper()) {
                main.post { forward() }
            } else {
                forward()
            }
            return
        }
        val launch = launch@{
            if (closed) return@launch
            val context = currentHostActivity() ?: environment.hostContext()
            val outgoing = Intent(intent).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            var launchedForResult = false
            if (caller != null && requestCode >= 0 && context is Activity) {
                launchedForResult = PocketResultRouter.launch(
                    owner = this,
                    host = context,
                    intent = outgoing,
                    options = options
                ) { resultCode, data ->
                    main.post {
                        if (!closed && entries.any { it.activity == caller }) {
                            deliverActivityResult(caller, requestCode, resultCode, data)
                        }
                    }
                }
            }
            if (!launchedForResult) {
                if (context is Activity) context.startActivity(outgoing, options)
                else context.startActivity(outgoing)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching(launch).onFailure { reportFault(Stage.NAVIGATE, it) }
        } else {
            main.post { runCatching(launch).onFailure { reportFault(Stage.NAVIGATE, it) } }
        }
    }

    private fun deliverActivityResult(
        activity: Activity,
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        withPocketLoader(environment.loader) {
            runCatching {
                PocketFrameworkAccess.declaredField(Activity::class.java, "mStartedActivity")
                    .apply { isAccessible = true }
                    .setBoolean(activity, false)
            }
            val method = Activity::class.java.getDeclaredMethod(
                "onActivityResult", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Intent::class.java
            ).apply { isAccessible = true }
            try {
                method.invoke(activity, requestCode, resultCode, data)
            } catch (error: InvocationTargetException) {
                reportFault(Stage.NAVIGATE, error.targetException)
            }
        }
    }

    private fun resolveComponent(intent: Intent): ComponentName {
        intent.component?.let { component ->
            if (component.packageName != environment.packageName ||
                (intent.`package` != null && intent.`package` != environment.packageName)
            ) {
                throw PocketStepException(
                    Stage.RESOLVE,
                    IllegalArgumentException("Explicit Intent target is outside ${environment.packageName}")
                )
            }
            return component
        }
        val resolved = environment.sourceContext.packageManager.resolveActivity(intent, 0)
            ?: throw PocketStepException(
                Stage.RESOLVE, IllegalArgumentException("No Activity resolves ${intent.action}")
            )
        val info = resolved.activityInfo
            ?: throw PocketStepException(
                Stage.RESOLVE, IllegalArgumentException("The resolved Activity has no component info")
            )
        // Routing and construction are separate PM calls. Never instantiate an
        // external Activity in the guest if the installed package table changed
        // between those calls.
        if (info.packageName != environment.packageName) {
            throw PocketStepException(
                Stage.RESOLVE,
                IllegalArgumentException("Implicit Intent resolved outside ${environment.packageName}")
            )
        }
        return ComponentName(info.packageName, info.name)
    }

    private fun attach(
        activity: Activity,
        context: PocketContext,
        intent: Intent,
        info: ActivityInfo,
        token: PocketActivityToken
    ) {
        val frameworkMethods = PocketFrameworkAccess.declaredMethods(Activity::class.java)
        val method = PocketLifecyclePolicy.selectAttachMethod(frameworkMethods)
            ?: throw IllegalStateException("Activity.attach is unavailable on this Android version")
        method.isAccessible = true
        val thread = currentActivityThread()
            ?: throw IllegalStateException("ActivityThread is unavailable on the main thread")
        val loadedLabel = info.loadLabel(environment.sourceContext.packageManager).toString()
        val label = loadedLabel.ifBlank { record.displayLabel }
        val ident = NEXT_IDENT.incrementAndGet()
        val args = PocketLifecyclePolicy.attachArguments(
            method = method,
            context = context,
            thread = thread,
            instrumentation = instrumentation,
            token = token,
            ident = ident,
            application = environment.requireApplication(),
            intent = intent,
            info = info,
            label = label,
            embeddedId = "pocket:${record.id}:$ident",
            referrer = environment.packageName,
            configuration = Configuration(environment.pocketResources.configuration)
        )
        invokeFramework(method, activity, args)
    }

    private fun setCalled(activity: Activity, value: Boolean) {
        PocketFrameworkAccess.declaredField(Activity::class.java, "mCalled")
            .apply { isAccessible = true }.setBoolean(activity, value)
    }

    private fun verifySuperCalled(activity: Activity, hook: String) {
        val called = PocketFrameworkAccess.declaredField(Activity::class.java, "mCalled")
            .apply { isAccessible = true }.getBoolean(activity)
        if (!called) throw IllegalStateException("${activity.javaClass.name} did not call super.$hook")
    }

    /**
     * The View is mounted in the owner Pocket ViewRootImpl (SurfaceControlViewHost
     * on API 33+) rather than registered with WindowManager under an unknown
     * system Activity token. Mirror the
     * Activity bookkeeping that ActivityThread performs around wm.addView, and
     * set mWindowAdded first so makeVisible() never attempts a second WM add.
     */
    private fun markWindowMounted(activity: Activity, decor: View) {
        PocketFrameworkAccess.declaredField(Activity::class.java, "mDecor")
            .apply { isAccessible = true }.set(activity, decor)
        PocketFrameworkAccess.declaredField(Activity::class.java, "mWindowAdded")
            .apply { isAccessible = true }.setBoolean(activity, true)
        updateWindowVisibility(activity, true)
    }

    private fun updateWindowVisibility(activity: Activity, show: Boolean) {
        val decor = PocketFrameworkAccess.declaredField(Activity::class.java, "mDecor")
            .apply { isAccessible = true }.get(activity) as? View ?: return
        PocketFrameworkAccess.declaredField(Activity::class.java, "mVisibleFromServer")
            .apply { isAccessible = true }.setBoolean(activity, show)
        if (!show) {
            decor.visibility = View.INVISIBLE
            return
        }
        val visibleFromClient = PocketFrameworkAccess.declaredField(
            Activity::class.java, "mVisibleFromClient"
        ).apply { isAccessible = true }.getBoolean(activity)
        if (visibleFromClient) {
            val makeVisible = PocketFrameworkAccess.declaredMethods(Activity::class.java)
                .first { it.name == "makeVisible" && it.parameterTypes.isEmpty() }
                .apply { isAccessible = true }
            invokeFramework(makeVisible, activity, emptyList())
        } else {
            decor.visibility = View.INVISIBLE
        }
    }

    /** Synthesizes Android-version-specific lifecycle parameters (API 35/36 added reason strings). */
    private fun invokeLifecycle(activity: Activity, performName: String, fallbackName: String) {
        try {
            val method = PocketLifecyclePolicy.selectLifecycleMethod(
                PocketFrameworkAccess.declaredMethods(Activity::class.java), performName
            )
            if (method != null) {
                method.isAccessible = true
                invokeFramework(
                    method, activity, PocketLifecyclePolicy.lifecycleArguments(performName, method)
                )
                return
            }
            val parameterTypes = if (fallbackName == "onCreate") arrayOf(Bundle::class.java) else emptyArray()
            val fallback = Activity::class.java.getDeclaredMethod(fallbackName, *parameterTypes)
                .apply { isAccessible = true }
            try {
                if (parameterTypes.isEmpty()) fallback.invoke(activity)
                else fallback.invoke(activity, null as Bundle?)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        } catch (error: IllegalArgumentException) {
            // Pocket decor is re-parented into OEA's host tree, never
            // registered with WindowManagerGlobal: Window.setFlags during
            // resume reaches Activity.onWindowAttributesChanged, which cannot
            // find the view and throws. The Window keeps the flags either
            // way; Phormi hit this on every resume (log 2026-12-21).
            if (error.message.orEmpty().contains("not attached to window manager")) {
                PocketMountDiagnostics.note(
                    record.id, record.displayLabel, "lifecycle-window-attrs",
                    "$performName: swallowed window-attributes IAE — the Pocket decor is " +
                        "hosted by OEA's view tree, not WindowManagerGlobal."
                )
                return
            }
            throw error
        }
    }

    /** A stopped Activity must receive onRestart before its start/resume dispatch. */
    private fun restart(activity: Activity) {
        val performRestart = PocketLifecyclePolicy.selectLifecycleMethod(
            PocketFrameworkAccess.declaredMethods(Activity::class.java), "performRestart"
        )
        if (performRestart != null) {
            performRestart.isAccessible = true
            invokeFramework(
                performRestart,
                activity,
                PocketLifecyclePolicy.lifecycleArguments("performRestart", performRestart)
            )
        } else {
            instrumentation.callActivityOnRestart(activity)
            invokeLifecycle(activity, "performStart", "onStart")
        }
    }

    private fun invokeFramework(method: java.lang.reflect.Method, receiver: Any, args: List<Any?>) {
        try {
            method.invoke(receiver, *args.toTypedArray())
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    private fun deliverNewIntent(activity: Activity, intent: Intent) {
        withPocketLoader(environment.loader) {
            val perform = PocketFrameworkAccess.declaredMethods(Activity::class.java)
                .filter { it.name == "performNewIntent" && it.parameterTypes.size == 1 }
                .firstOrNull()
            if (perform != null) {
                perform.isAccessible = true
                try {
                    perform.invoke(activity, intent)
                } catch (error: InvocationTargetException) {
                    throw error.targetException
                }
            } else {
                val method = Activity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
                    .apply { isAccessible = true }
                method.invoke(activity, intent)
            }
        }
    }

    private fun resultOf(activity: Activity): Pair<Int, Intent?> {
        val code = runCatching {
            PocketFrameworkAccess.declaredField(Activity::class.java, "mResultCode").apply { isAccessible = true }.getInt(activity)
        }.getOrDefault(Activity.RESULT_CANCELED)
        val data = runCatching {
            PocketFrameworkAccess.declaredField(Activity::class.java, "mResultData").apply { isAccessible = true }.get(activity) as? Intent
        }.getOrNull()
        return code to data
    }

    private fun supportBackCount(activity: Activity): Int = runCatching {
        val manager = activity.javaClass.methods
            .firstOrNull { it.name == "getSupportFragmentManager" && it.parameterTypes.isEmpty() }
            ?.invoke(activity) ?: return 0
        manager.javaClass.getMethod("getBackStackEntryCount").invoke(manager) as Int
    }.getOrDefault(0)

    @Suppress("DEPRECATION")
    private fun platformBackCount(activity: Activity): Int =
        runCatching { activity.fragmentManager?.backStackEntryCount ?: 0 }.getOrDefault(0)

    private fun hasEnabledBackCallback(activity: Activity): Boolean? = runCatching {
        val dispatcher = activity.javaClass.methods
            .firstOrNull { it.name == "getOnBackPressedDispatcher" && it.parameterTypes.isEmpty() }
            ?.invoke(activity) ?: return null
        val method = dispatcher.javaClass.methods
            .firstOrNull { it.name == "hasEnabledCallbacks" && it.parameterTypes.isEmpty() }
            ?: return null
        method.invoke(dispatcher) as Boolean
    }.getOrNull()

    private fun inputFault(error: Throwable) {
        reportFault(Stage.INPUT, error)
    }

    private fun reportFault(stage: Stage, error: Throwable) {
        if (closed || reportingFault) return
        reportingFault = true
        onFault(stage, unwrap(error))
    }

    private fun currentActivityThread(): Any? = runCatching {
        val type = Class.forName("android.app.ActivityThread")
        PocketFrameworkAccess.declaredMethods(type)
            .first { it.name == "currentActivityThread" && it.parameterTypes.isEmpty() }
            .apply { isAccessible = true }
            .invoke(null)
    }.getOrNull()

    private inline fun <T> step(stage: Stage, block: () -> T): T = try {
        block()
    } catch (error: Throwable) {
        if (error is PocketStepException) throw error
        throw PocketStepException(stage, unwrap(error))
    }

    private fun checkMain() {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Pocket Activities and Views must be created on Android's main thread"
        }
    }

    private companion object {
        val NEXT_IDENT = AtomicInteger(0x4F450000)
        // Keep synthetic tasks distinct from normal small system task ids and
        // from other simultaneously open Pocket stacks.
        val NEXT_TASK_ID = AtomicInteger(0x004F0000)
    }
}
