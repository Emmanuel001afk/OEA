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
        "Landroid/app/NotificationManager;",
        "Landroid/app/INotificationManager;",
        "Landroid/content/ContentProvider;",
        "Landroid/app/ActivityThread;",
        "Landroid/app/ActivityClient;",
        "Landroid/app/ActivityClient${'$'}ActivityClientControllerSingleton;",
        "Landroid/app/IActivityClientController;",
        "Landroid/app/ActivityTaskManager;",
        "Landroid/app/IActivityTaskManager;",
        "Landroid/app/ActivityManager;",
        "Landroid/app/IActivityManager;",
        "Landroid/util/Singleton;",
        "Landroid/window/WindowContext;",
        "Landroid/window/WindowContextController;",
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
        if (!requiresHiddenApiBridge(Build.VERSION.SDK_INT)) return type.declaredMethods.toList()
        return platformReflectionFirst(
            platform = { type.declaredMethods.toList() },
            artFallback = {
                // The library's API returns Executable (methods + constructors).
                HiddenApiBypass.getDeclaredMethods(type).filterIsInstance<Method>()
            }
        )
    }

    fun declaredField(type: Class<*>, name: String): Field {
        requireReady()
        if (!requiresHiddenApiBridge(Build.VERSION.SDK_INT)) return type.getDeclaredField(name)
        return platformReflectionFirst(
            platform = { type.getDeclaredField(name) },
            artFallback = {
                HiddenApiBypass.getInstanceFields(type).firstOrNull { it.name == name }
                    ?: HiddenApiBypass.getStaticFields(type).firstOrNull { it.name == name }
                    ?: throw NoSuchFieldException("${type.name}.$name")
            }
        )
    }
}

/**
 * Once [PocketFrameworkAccess.requireReady] has installed the scoped class
 * exemptions, ordinary Java reflection is both sufficient and preferable: ART
 * resolves the member itself and honours those exemptions.
 *
 * HiddenApiBypass's raw Class.iFields/sFields walk is retained only for an OEM
 * that still filters a member from regular reflection. Depending on it first
 * made Pocket fail in the first physical-device report with
 * `android.util.Singleton.mInstance`, even though that field exists in AOSP and
 * `Singleton` was already exempted.
 */
internal fun <T> platformReflectionFirst(platform: () -> T, artFallback: () -> T): T {
    val platformFailure = try {
        return platform()
    } catch (error: ReflectiveOperationException) {
        error
    } catch (error: SecurityException) {
        error
    }
    try {
        return artFallback()
    } catch (artFailure: Throwable) {
        if (artFailure !== platformFailure) artFailure.addSuppressed(platformFailure)
        throw artFailure
    }
}

/** Pure SDK gate: hidden-API enforcement begins on Android 9 (API 28). */
internal fun requiresHiddenApiBridge(sdkInt: Int): Boolean = sdkInt >= 28
