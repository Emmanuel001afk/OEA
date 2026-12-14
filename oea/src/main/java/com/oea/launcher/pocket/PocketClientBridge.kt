package com.oea.launcher.pocket

import android.content.ComponentName
import android.content.res.Configuration
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.view.Display
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/** A Binder identity that can only belong to an in-process Pocket Activity. */
internal class PocketActivityToken : Binder()

internal sealed interface PocketClientAction {
    data class Finish(
        val finishTask: Int,
        val affinity: Boolean,
        val resultCode: Int? = null,
        val resultData: android.content.Intent? = null
    ) : PocketClientAction
    data class FinishChildren(val requestCode: Int) : PocketClientAction
    data object Background : PocketClientAction
    data class NavigateUp(
        val intent: android.content.Intent?,
        val resultCode: Int,
        val resultData: android.content.Intent?
    ) : PocketClientAction
}

/** Metadata Android/ androidx may ask about a synthetic Activity token. */
internal data class PocketTokenState(
    val isTop: Boolean,
    val isRoot: Boolean,
    val callingComponent: ComponentName?,
    val callingPackage: String?,
    val launchedFromPackage: String?,
    val tokenBelow: IBinder?,
    val taskId: Int,
    val configuration: Configuration
)


/** ActivityClient exists on Android 12+; older stacks keep Back in-process. */
internal fun requiresActivityClientBridge(sdkInt: Int): Boolean = sdkInt >= 31

/**
 * Preserve the original reflection class and call stack in incident exports.
 * The API-level context rides as a suppressed exception instead of replacing
 * the useful `NoSuchFieldException` with a wrapper's executor-only stack.
 */
internal fun activityClientBridgeFailure(sdkInt: Int, cause: Throwable?): Throwable {
    val context = IllegalStateException(
        "Android API $sdkInt Activity client bridge could not be prepared"
    )
    if (cause == null) return context
    cause.addSuppressed(context)
    return cause
}

/** Pure task-finish semantics shared by the proxy and JVM policy tests. */
internal fun pocketFinishClosesStack(finishTask: Int, affinity: Boolean): Boolean =
    affinity || finishTask == 1 /* FINISH_TASK_WITH_ROOT_ACTIVITY */ ||
        finishTask == 2 /* FINISH_TASK_WITH_ACTIVITY */

/**
 * Calls an emulated app makes during startup, before any Activity token exists.
 *
 * `ActivityManager.getHistoricalProcessExitReasons(packageName, …)` is how
 * AndroidX Startup, WorkManager and most crash reporters ask "did I die last
 * time?" in `Application.onCreate`. The system checks `DUMP` against the
 * *caller's* package, and the caller is a guest Activity the platform does not
 * know by that name — so the call is denied and the app's own bootstrap throws:
 *
 * ```
 * PocketRemoteException: SecurityException: Permission Denial:
 *   getHistoricalProcessExitReasons from pid=… requires android.permission.DUMP
 * ```
 *
 * There is no token to filter on here, so the proxy answered it by delegating —
 * which is exactly what cannot work. OEA already records every guest death in
 * Stability, and the process exit history is system bookkeeping about a package
 * the guest is not installed as, so the honest answer is an empty history.
 */
internal fun isTokenlessProcessHistoryQuery(methodName: String): Boolean =
    methodName == "getHistoricalProcessExitReasons"

/**
 * Framework activity-service boundary, wrapped once and filtered by Pocket token.
 * API 31+ uses ActivityClient (plus direct ActivityTaskManager calls); API 29–30
 * uses ActivityTaskManager; API 28 and 26–27 use their IActivityManager singleton.
 *
 * Passing an unregistered Binder to ActivityTaskManager makes finish(), back,
 * finishAffinity() and orientation/task queries either no-op or throw. A
 * dynamic proxy lets ONLY [PocketActivityToken] calls be answered by the local
 * Activity stack. Every call for a real OEA/phone token goes to the untouched
 * system controller with the same arguments and exceptions.
 */
internal object PocketClientBridge {
    private val handlers = ConcurrentHashMap<IBinder, (PocketClientAction) -> Unit>()
    private val states = ConcurrentHashMap<IBinder, () -> PocketTokenState>()

    @Volatile
    var installed: Boolean = false
        private set

    @Volatile
    var installError: Throwable? = null
        private set

    @Volatile
    private var originalController: Any? = null

    @Volatile
    private var proxyController: Any? = null

    internal data class Target(
        val ownerClass: String,
        val singletonField: String,
        val interfaceClass: String,
        val hasKnownInstanceCache: Boolean = false
    )

    private data class Binding(
        val singleton: Any,
        val instanceField: java.lang.reflect.Field,
        val knownField: java.lang.reflect.Field?,
        val original: Any,
        val proxy: Any
    )

    /** Pure SDK routing table, covered on every supported boundary by JVM tests. */
    fun targetsFor(sdkInt: Int): List<Target> = when {
        sdkInt >= 31 -> listOf(
            Target(
                "android.app.ActivityClient",
                "INTERFACE_SINGLETON",
                "android.app.IActivityClientController",
                hasKnownInstanceCache = true
            ),
            // A few framework helpers still call ActivityTaskManager directly.
            Target(
                "android.app.ActivityTaskManager",
                "IActivityTaskManagerSingleton",
                "android.app.IActivityTaskManager"
            )
        )
        sdkInt >= 29 -> listOf(
            Target(
                "android.app.ActivityTaskManager",
                "IActivityTaskManagerSingleton",
                "android.app.IActivityTaskManager"
            )
        )
        sdkInt == 28 -> listOf(
            Target(
                "android.app.ActivityManager",
                "IActivityManagerSingleton",
                "android.app.IActivityManager"
            )
        )
        else -> listOf(
            Target(
                "android.app.ActivityManagerNative",
                "gDefault",
                "android.app.IActivityManager"
            )
        )
    }

    @Synchronized
    fun install(): Boolean {
        if (installed) return true
        PocketFrameworkAccess.requireReady()
        return runCatching {
            val singletonClass = Class.forName("android.util.Singleton")
            val instanceField = PocketFrameworkAccess.declaredField(singletonClass, "mInstance")
                .apply { isAccessible = true }
            val get = PocketFrameworkAccess.declaredMethods(singletonClass)
                .first { it.name == "get" && it.parameterTypes.isEmpty() }
                .apply { isAccessible = true }

            val bindings = targetsFor(Build.VERSION.SDK_INT).map { target ->
                val owner = Class.forName(target.ownerClass)
                val singleton = PocketFrameworkAccess.declaredField(owner, target.singletonField)
                    .apply { isAccessible = true }
                    .get(null)
                    ?: error("${target.ownerClass}.${target.singletonField} is unavailable")
                val knownField = if (target.hasKnownInstanceCache) {
                    runCatching {
                        PocketFrameworkAccess.declaredField(singleton.javaClass, "mKnownInstance")
                            .apply { isAccessible = true }
                    }.getOrNull()
                } else null
                val original = knownField?.get(singleton)
                    ?: instanceField.get(singleton)
                    ?: invoke(get, singleton)
                    ?: error("${target.interfaceClass} is unavailable")
                val interfaceClass = Class.forName(target.interfaceClass)
                val handler = InvocationHandler { proxy, method, rawArgs ->
                    val args = rawArgs ?: emptyArray()
                    when (method.name) {
                        "toString" -> "OeaPocketActivityClient(${original})"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args.firstOrNull()
                        else -> dispatch(original, method, args)
                    }
                }
                val proxy = Proxy.newProxyInstance(
                    PocketClientBridge::class.java.classLoader,
                    arrayOf(interfaceClass),
                    handler
                )
                Binding(singleton, instanceField, knownField, original, proxy)
            }

            try {
                bindings.forEach { binding ->
                    binding.instanceField.set(binding.singleton, binding.proxy)
                    binding.knownField?.set(binding.singleton, binding.proxy)
                }
            } catch (error: Throwable) {
                // Never leave a half-installed chain of proxies behind.
                bindings.forEach { binding ->
                    runCatching { binding.instanceField.set(binding.singleton, binding.original) }
                    runCatching { binding.knownField?.set(binding.singleton, binding.original) }
                }
                throw error
            }
            originalController = bindings.firstOrNull()?.original
            proxyController = bindings.firstOrNull()?.proxy
            installed = true
            true
        }.onFailure { installError = it }.getOrDefault(false)
    }

    fun register(
        token: PocketActivityToken,
        state: () -> PocketTokenState,
        handler: (PocketClientAction) -> Unit
    ) {
        states[token] = state
        handlers[token] = handler
    }

    fun unregister(token: IBinder) {
        handlers.remove(token)
        states.remove(token)
    }

    private fun dispatch(original: Any, method: Method, args: Array<Any?>): Any? {
        // Answered before the token check: this call has no token by design
        // (it arrives from Application.onCreate). Delegating it to the real
        // system is what crashed apps in Pocket with a SecurityException —
        // see [isTokenlessProcessHistoryQuery].
        if (isTokenlessProcessHistoryQuery(method.name)) return emptyList<Any>()
        val token = args.firstOrNull() as? PocketActivityToken
            ?: return invoke(method, original, *args)
        val state = states[token]?.invoke()
        when (method.name) {
            "finishActivity" -> {
                emit(
                    token,
                    PocketClientAction.Finish(
                        finishTask = args.getOrNull(3) as? Int ?: 0,
                        affinity = false,
                        resultCode = args.getOrNull(1) as? Int,
                        resultData = args.getOrNull(2) as? android.content.Intent
                    )
                )
                return true
            }
            "finishActivityAffinity" -> {
                emit(token, PocketClientAction.Finish(0, affinity = true))
                return true
            }
            "finishSubActivity" -> {
                emit(token, PocketClientAction.FinishChildren(args.getOrNull(2) as? Int ?: -1))
                return null
            }
            "moveActivityTaskToBack" -> {
                emit(token, PocketClientAction.Background)
                return true
            }
            "navigateUpTo" -> {
                val intent = args.getOrNull(1) as? android.content.Intent
                // The Activity stack's Instrumentation/context router owns
                // explicit in-Pocket navigation; report whether it resolved.
                emit(
                    token,
                    PocketClientAction.NavigateUp(
                        intent = intent,
                        resultCode = args.getOrNull(3) as? Int ?: android.app.Activity.RESULT_CANCELED,
                        resultData = args.getOrNull(4) as? android.content.Intent
                    )
                )
                return intent != null
            }
            "onBackPressed" -> {
                // Framework default Back has already given platform fragments
                // their chance. Complete Android's own callback; it posts
                // finishAfterTransition(), whose finish comes back above.
                val callback = args.getOrNull(1)
                val completed = runCatching {
                    val request = callback?.javaClass?.methods
                        ?.firstOrNull { it.name == "requestFinish" && it.parameterTypes.isEmpty() }
                        ?: return@runCatching false
                    request.invoke(callback)
                    true
                }.getOrDefault(false)
                if (!completed) emit(token, PocketClientAction.Finish(0, affinity = false))
                return null
            }
            "isTopOfTask" -> return state?.isTop == true
            "getTaskForActivity" -> {
                val onlyRoot = args.getOrNull(1) as? Boolean == true
                return if (!onlyRoot || state?.isRoot == true) state?.taskId ?: -1 else -1
            }
            "getTaskConfiguration" -> return state?.configuration
            "getDisplayId" -> return Display.DEFAULT_DISPLAY
            "getActivityTokenBelow" -> return state?.tokenBelow
            "getCallingActivity" -> return state?.callingComponent
            "getCallingPackage" -> return state?.callingPackage
            "getLaunchedFromPackage" -> return state?.launchedFromPackage
            "getLaunchedFromUid", "getActivityCallerUid" -> return android.os.Process.myUid()
            "getActivityCallerPackage" -> return state?.callingPackage
            "willActivityBeVisible" -> return true
            "releaseActivityInstance" -> return false
            "shouldUpRecreateTask" -> return false
            "convertFromTranslucent" -> return true
            "convertToTranslucent" -> return false
            "isRequestedToLaunchInTaskFragment" -> return false
            "isRootVoiceInteraction" -> return false
            "getRequestedOrientation" -> return -1
            else -> return defaultValue(method.returnType)
        }
    }

    private fun emit(token: PocketActivityToken, action: PocketClientAction) {
        handlers[token]?.invoke(action)
    }

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE, java.lang.Short.TYPE, java.lang.Byte.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Character.TYPE -> '\u0000'
        java.lang.Void.TYPE -> null
        else -> null
    }

    private fun invoke(method: Method, receiver: Any?, vararg args: Any?): Any? = try {
        method.isAccessible = true
        method.invoke(receiver, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }
}
