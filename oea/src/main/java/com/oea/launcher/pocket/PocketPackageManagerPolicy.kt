package com.oea.launcher.pocket

import android.content.pm.PackageManager
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * The guest runs as OEA's UID, so system-server identity checks reject calls
 * the original app's own UID would pass. Gemini died fifteen times on
 * `setComponentEnabledSetting` and SAI on `canRequestPackageInstalls` (log
 * 2026-12-21): the SecurityException is thrown from inside a framework
 * PackageManager call the app cannot wrap in its own try/catch.
 *
 * [wrapIdentityRejections] swaps only the named methods' identity rejections
 * for the answer the app would get from its own identity — a no-op, a false —
 * and only when the error is an identity rejection. Every other method, every
 * other error, and OEA's own PackageManager are untouched: this is a rejection
 * shim, not an identity rewrite. The dataDir/static-cache rewrite that
 * PocketContext documents as out of scope stays out of scope — those reads
 * never reach this binder field anyway.
 */
internal object PocketPackageManagerPolicy {
    private const val TAG = "PocketPmIdentity"

    private val swallowedMethods = setOf(
        "setComponentEnabledSetting",
        "setApplicationEnabledSetting",
        "canRequestPackageInstalls"
    )

    private val identityMarkers = listOf(
        "does not own package",
        "attempt to change component state",
        "not owned by uid"
    )

    fun isIdentityRejection(error: SecurityException): Boolean {
        val message = error.message.orEmpty().lowercase()
        return identityMarkers.any(message::contains)
    }

    /** void → null, boolean → false, int → 0: the empty answer for the type. */
    fun emptyValue(returnType: Class<*>): Any? = when (returnType) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        else -> null
    }

    /**
     * Install the shim on this PackageManager instance's binder field. Any
     * reflection failure returns the manager unchanged, so a hidden-API
     * refusal degrades to today's behaviour instead of failing startup.
     */
    fun wrapIdentityRejections(manager: PackageManager): PackageManager = runCatching {
        val field = PocketFrameworkAccess.declaredField(manager.javaClass, "mPM")
            .apply { isAccessible = true }
        val actual = field.get(manager) ?: return manager
        if (Proxy.isProxyClass(actual.javaClass)) return manager
        val serviceInterface = Class.forName("android.content.pm.IPackageManager")
        if (!serviceInterface.isInstance(actual)) return manager
        val wrapper = Proxy.newProxyInstance(
            PocketPackageManagerPolicy::class.java.classLoader,
            arrayOf(serviceInterface)
        ) { _, method, rawArgs ->
            val args = rawArgs ?: emptyArray()
            try {
                method.invoke(actual, *args)
            } catch (error: InvocationTargetException) {
                val target = error.targetException
                if (target is SecurityException &&
                    method.name in swallowedMethods &&
                    isIdentityRejection(target)
                ) {
                    Log.i(TAG, "Answered identity-rejected Pocket package call: ${method.name}")
                    emptyValue(method.returnType)
                } else {
                    throw target
                }
            }
        }
        field.set(manager, wrapper)
        manager
    }.getOrElse { error ->
        Log.w("PocketPmIdentity", "Package manager identity shim unavailable", error)
        manager
    }
}
