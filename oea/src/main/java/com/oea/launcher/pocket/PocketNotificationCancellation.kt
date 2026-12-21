package com.oea.launcher.pocket

import android.app.NotificationManager
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * Pocket does not provide guest notifications. A guest's attempt to cancel its
 * own notifications therefore has nothing to cancel in Pocket; forwarding it
 * with the guest package under OEA's UID is rejected by Android. Suppress only
 * those void cancellation methods, never rewrite identity, post notifications,
 * or cancel anything on behalf of the real installed app or OEA.
 *
 * The same rejection used to reach the app itself: channel creation in
 * `Application.onCreate` (Phormi, Find Hub) and channel reads during static
 * init (Telegram) threw a SecurityException the guest could not catch around
 * a framework call, and the session died before first frame. A
 * package-scoped call the system refuses for lack of UID ownership is now
 * answered as absent instead — an empty list, a null channel, a failed
 * enqueue the app already cannot observe — and logged. Calls the system
 * accepts still pass through untouched, and a rejection whose first argument
 * is not the guest's own package still throws: that is not identity.
 *
 * This process-wide framework hook MUST only be installed in a disposable
 * single-record :pocketN process. API 26–32 share Home and do not use it.
 * Posting, channels and other notification operations are not supported by
 * this shim beyond surviving the rejection.
 */
internal object PocketNotificationCancellation {
    private const val TAG = "PocketNotifications"
    private var original: Any? = null
    private var installedPackage: String? = null
    private var proxy: Any? = null

    @Synchronized
    fun install(sourcePackage: String) {
        require(sourcePackage.isNotBlank())
        if (installedPackage != null) {
            check(installedPackage == sourcePackage) { "Pocket notification hook belongs to another app" }
            return
        }
        PocketFrameworkAccess.requireReady()
        val owner = NotificationManager::class.java
        val field = PocketFrameworkAccess.declaredField(owner, "sService").apply { isAccessible = true }
        val getService = PocketFrameworkAccess.declaredMethods(owner)
            .first { it.name == "getService" && it.parameterTypes.isEmpty() }
            .apply { isAccessible = true }
        val actual = try { getService.invoke(null) } catch (error: InvocationTargetException) {
            throw error.targetException
        } ?: error("Android notification service unavailable")
        val serviceInterface = Class.forName("android.app.INotificationManager")
        val wrapper = Proxy.newProxyInstance(
            PocketNotificationCancellation::class.java.classLoader,
            arrayOf(serviceInterface)
        ) { _, method, rawArgs ->
            val args = rawArgs ?: emptyArray()
            if (suppressPocketNotificationCancellation(sourcePackage, method.name, args.firstOrNull(), method.returnType)) {
                Log.i(TAG, "Ignored unsupported Pocket notification cancellation: ${method.name}")
                null
            } else {
                try { method.invoke(actual, *args) } catch (error: InvocationTargetException) {
                    val target = error.targetException
                    if (shouldSwallowIdentityRejection(sourcePackage, args.firstOrNull(), target)) {
                        Log.i(TAG, "Ignored identity-rejected Pocket notification call: ${method.name}")
                        emptyNotificationValue(method.returnType)
                    } else {
                        throw target
                    }
                }
            }
        }
        field.set(null, wrapper)
        original = actual
        proxy = wrapper
        installedPackage = sourcePackage
    }

    /** Instrumentation cleanup; production relies on disposable-process teardown. */
    @Synchronized
    fun uninstallForTest() {
        val old = original ?: return
        val field = PocketFrameworkAccess.declaredField(NotificationManager::class.java, "sService")
            .apply { isAccessible = true }
        if (field.get(null) === proxy) field.set(null, old)
        original = null
        proxy = null
        installedPackage = null
    }
}

internal fun suppressPocketNotificationCancellation(
    sourcePackage: String,
    method: String,
    firstArgument: Any?,
    returnType: Class<*>
): Boolean = sourcePackage.isNotBlank() && firstArgument == sourcePackage &&
    returnType == Void.TYPE &&
    (method == "cancelNotificationWithTag" || method == "cancelAllNotifications")

/**
 * True for a SecurityException on a call scoped to the guest's own package:
 * under OEA's UID the system can only refuse it (Phormi/Find Hub channel
 * creation, Telegram channel reads), and the guest has no honest answer left
 * but absence. Anything else — a different package's arguments, a non-identity
 * failure — keeps Android's original behaviour and throws.
 */
internal fun shouldSwallowIdentityRejection(
    sourcePackage: String,
    firstArgument: Any?,
    error: Throwable
): Boolean = error is SecurityException &&
    sourcePackage.isNotBlank() &&
    firstArgument == sourcePackage

/** The answer "this does not exist in Pocket": absent channel, empty list, zero. */
internal fun emptyNotificationValue(returnType: Class<*>): Any? = when (returnType) {
    Void.TYPE -> null
    java.lang.Boolean.TYPE -> false
    java.lang.Integer.TYPE -> 0
    java.lang.Long.TYPE -> 0L
    java.lang.Float.TYPE -> 0f
    java.lang.Double.TYPE -> 0.0
    java.lang.Short.TYPE -> 0.toShort()
    java.lang.Byte.TYPE -> 0.toByte()
    Character.TYPE -> ' '
    java.util.List::class.java -> java.util.Collections.emptyList<Any>()
    else -> null
}
