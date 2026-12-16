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
 * This process-wide framework hook MUST only be installed in a disposable
 * single-record :pocketN process. API 26–32 share Home and do not use it.
 * Posting, channels and other notification operations are not supported by
 * this shim and still have Android's original behaviour.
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
                    throw error.targetException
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
