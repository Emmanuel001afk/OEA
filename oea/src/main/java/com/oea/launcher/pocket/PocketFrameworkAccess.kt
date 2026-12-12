package com.oea.launcher.pocket

import android.os.Build
import java.lang.reflect.Field
import java.lang.reflect.Method
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Narrow non-SDK bridge required to construct an in-process Activity.
 *
 * Android 11+ blocks Activity.attach for apps targeting API 31+ (the method is
 * annotated maxTargetSdk=R). Exempting every platform class ("L") would weaken
 * the whole OEA process, so Pocket requests only the exact framework classes
 * whose attach, lifecycle and token-filtered activity-service entry points it
 * uses. API 26–27 have no hidden-API enforcement and need no exemption bridge.
 */
internal object PocketFrameworkAccess {
    private val exemptions = arrayOf(
        "Landroid/app/Activity;",
        "Landroid/app/Application;",
        "Landroid/app/ActivityThread;",
        "Landroid/app/ActivityClient;",
        "Landroid/app/ActivityClient${'$'}ActivityClientControllerSingleton;",
        "Landroid/app/IActivityClientController;",
        "Landroid/app/ActivityTaskManager;",
        "Landroid/app/IActivityTaskManager;",
        "Landroid/app/ActivityManager;",
        "Landroid/app/IActivityManager;",
        "Landroid/util/Singleton;",
        "Landroid/content/pm/ApplicationInfo;",
        "Landroid/content/res/AssetManager;"
    )

    @Volatile
    private var initialised = false

    @Volatile
    private var available = false

    @Volatile
    private var initialisationError: Throwable? = null

    @Synchronized
    fun ensureReady(): Boolean {
        if (!requiresHiddenApiBridge(Build.VERSION.SDK_INT)) return true
        if (!initialised) {
            available = runCatching {
                HiddenApiBypass.addHiddenApiExemptions(*exemptions)
            }.onFailure { initialisationError = it }.getOrDefault(false)
            initialised = true
        }
        return available
    }

    fun requireReady() {
        check(ensureReady()) {
            "Android ${Build.VERSION.SDK_INT} refused Pocket's scoped Activity framework access" +
                (initialisationError?.message?.let { ": $it" } ?: "")
        }
    }

    fun declaredMethods(type: Class<*>): List<Method> {
        requireReady()
        return if (requiresHiddenApiBridge(Build.VERSION.SDK_INT)) {
            // The library's API returns Executable (methods + constructors).
            HiddenApiBypass.getDeclaredMethods(type).filterIsInstance<Method>()
        } else {
            type.declaredMethods.toList()
        }
    }

    fun declaredField(type: Class<*>, name: String): Field {
        requireReady()
        return if (requiresHiddenApiBridge(Build.VERSION.SDK_INT)) {
            HiddenApiBypass.getInstanceFields(type).firstOrNull { it.name == name }
                ?: HiddenApiBypass.getStaticFields(type).firstOrNull { it.name == name }
                ?: throw NoSuchFieldException("${type.name}.$name")
        } else {
            type.getDeclaredField(name)
        }
    }
}

/** Pure SDK gate: hidden-API enforcement begins on Android 9 (API 28). */
internal fun requiresHiddenApiBridge(sdkInt: Int): Boolean = sdkInt >= 28
