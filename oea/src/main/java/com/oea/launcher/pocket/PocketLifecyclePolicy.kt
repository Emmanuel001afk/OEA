package com.oea.launcher.pocket

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import java.lang.reflect.Method

/** Version-independent argument construction for Activity's private attach/perform methods. */
internal object PocketLifecyclePolicy {
    fun attachArguments(
        method: Method,
        context: Context,
        thread: Any,
        instrumentation: Instrumentation,
        token: Any,
        ident: Int,
        application: Application,
        intent: Intent,
        info: ActivityInfo,
        label: CharSequence,
        embeddedId: String,
        referrer: String,
        configuration: Configuration
    ): List<Any?> {
        var stringIndex = 0
        var binderIndex = 0
        return method.parameterTypes.map { type ->
            when (type) {
                Context::class.java -> context
                Application::class.java -> application
                Instrumentation::class.java -> instrumentation
                Intent::class.java -> intent
                ActivityInfo::class.java -> info
                CharSequence::class.java -> label
                String::class.java -> stringArgument(stringIndex++, embeddedId, referrer)
                Configuration::class.java -> configuration
                Int::class.javaPrimitiveType -> ident
                Long::class.javaPrimitiveType -> 0L
                Boolean::class.javaPrimitiveType -> false
                Float::class.javaPrimitiveType -> 0f
                Double::class.javaPrimitiveType -> 0.0
                else -> when (type.name) {
                    "android.app.ActivityThread" -> thread
                    "android.os.IBinder" -> binderArgument(binderIndex++, token)
                    else -> null
                }
            }
        }
    }

    fun lifecycleArguments(performName: String, method: Method): List<Any?> =
        method.parameterTypes.map { type ->
            when (type) {
                // A Pocket decor View is re-parented into OEA's host, not
                // registered as a system Activity window. Preserving its window
                // avoids WindowManagerGlobal stopped-token IPC while still
                // running FragmentController/AndroidX stop dispatch.
                Boolean::class.javaPrimitiveType -> lifecycleBoolean(performName)
                Int::class.javaPrimitiveType -> 0
                String::class.java -> "pocket:$performName"
                else -> null
            }
        }


    fun stringArgument(index: Int, embeddedId: String, referrer: String): String =
        if (index == 0) embeddedId else referrer

    fun binderArgument(index: Int, token: Any): Any? = if (index == 0) token else null

    fun lifecycleBoolean(performName: String): Boolean =
        performName == "performStop" || performName == "performRestart"

    fun selectAttachMethod(methods: List<Method>): Method? = methods
        .filter { it.name == "attach" && it.parameterTypes.firstOrNull() == Context::class.java }
        .maxByOrNull { it.parameterTypes.size }

    fun selectLifecycleMethod(methods: List<Method>, performName: String): Method? = methods
        .filter { it.name == performName }
        // performCreate(Bundle) delegates to the PersistableBundle overload;
        // other perform* operations use their shortest public-runtime shape.
        .minByOrNull { it.parameterTypes.size }
}
