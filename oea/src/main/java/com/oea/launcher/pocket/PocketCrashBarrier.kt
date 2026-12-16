package com.oea.launcher.pocket

import android.util.Log
import com.oea.launcher.fault.OeaFaultShield
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Which step of opening a pocket instance a guard or report is about.
 *
 * The stage is the first thing a report says: "where it died" is the answer
 * to the only question that matters when a pocket app misbehaves, and it is
 * recorded before any detail that might itself be misleading.
 */
internal enum class Stage {
    RESOLVE,
    LOAD,
    APPLICATION,
    CREATE_ACTIVITY,
    ATTACH,
    CREATE_VIEW,
    START,
    RESUME,
    MOUNT,
    NAVIGATE,
    INPUT,
    THREAD,
    WATCHDOG,
    PROCESS,
    BRIDGE,
    WEBVIEW,
    WINDOW_CONTEXT,
    SURFACE_HOST,
    VIEW_ATTACH,
    SURFACE_TRANSFER
}

private val pocketInstalledApkPath = Regex(
    """/(?:data/app|mnt/expand/[^/\s]+/app)/[^\s"'\[\](),;<>]+"""
)

/** Keeps split/library/cause text ahead of Android's noisy random install directories. */
internal fun compactPocketInstallPaths(raw: String): String =
    pocketInstalledApkPath.replace(raw) { match ->
        val value = match.value
        val archive = value.substringBefore("!/")
        val owner = archive.substringBeforeLast('/').substringAfterLast('/').substringBefore('-')
        val leaf = archive.substringAfterLast('/')
        val embedded = value.substringAfter("!/", "").takeIf { "!/" in value }
        buildString {
            append("…/")
            if (owner.isNotBlank()) append(owner).append('/')
            append(leaf)
            if (!embedded.isNullOrBlank()) append("!/").append(embedded)
        }
    }

/** Keeps the real root cause visible beneath coroutine/framework wrapper errors. */
internal fun pocketFaultMessage(error: Throwable): String {
    val base = compactPocketInstallPaths(error.message.orEmpty())
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    seen += error
    val causes = ArrayList<String>()
    var current = error.cause
    while (current != null && current !in seen && causes.size < 6) {
        seen += current
        val detail = compactPocketInstallPaths(
            current.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        )
        causes += current.javaClass.name + if (detail.isEmpty()) "" else ": $detail"
        current = current.cause
    }
    val message = if (causes.isEmpty()) base else {
        val root = "caused by " + causes.last()
        val chain = if (causes.size > 1) " (" + causes.dropLast(1).joinToString(" <- ") + ")" else ""
        root + chain + (if (base.isBlank()) "" else " | $base")
    }
    return message.take(1_500)
}

/**
 * One contained pocket failure: what crashed, where, and in whose code.
 *
 * [component] names the crashing part the way the user's containment rule
 * demands — the stage plus the top stack frame — so a fault list row reads
 * "attach at com.whatsapp.Main.attach" instead of a bare class name with no
 * context. [frames] keeps a bounded slice for the detail sheet; the report is
 * data, never a formatting concern of its caller.
 */
internal data class CrashReport(
    val recordId: String,
    val stage: Stage,
    val component: String,
    val errorClass: String,
    val message: String,
    val frames: List<String>,
    /** Thread that actually executed the guest code, not Home's observing thread. */
    val threadName: String = ""
) {
    companion object {
        fun of(recordId: String, stage: Stage, error: Throwable, threadName: String? = null): CrashReport {
            val frames = diagnosticFrames(error)
            val detail = pocketFaultMessage(error)
            val notificationCall = frames.firstOrNull { it.contains("INotificationManager") }
                ?.substringBefore('(')?.substringAfterLast('.')
            val diagnosis = if (notificationCall != null && detail.contains("cannot post for pkg")) {
                "[Android API ${android.os.Build.VERSION.SDK_INT} · ${stage.name} · notification UID/package mismatch · $notificationCall] "
            } else ""
            val top = frames.firstOrNull()?.let { " at $it" } ?: ""
            val where = stage.name.lowercase()
            return CrashReport(
                recordId = recordId,
                stage = stage,
                component = (threadName?.let { "thread $it · " } ?: "") + where + top,
                errorClass = error.javaClass.name,
                message = diagnosis + detail,
                frames = frames,
                threadName = (threadName ?: Thread.currentThread().name).take(120)
            )
        }

        private fun diagnosticFrames(error: Throwable): List<String> {
            val out = ArrayList<String>(24)
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            var current: Throwable? = error
            var depth = 0
            while (current != null && current !in seen && depth < 6 && out.size < 24) {
                seen += current
                if (depth > 0) out += "Caused by: ${current.javaClass.name}"
                current.stackTrace.take(if (depth == 0) 8 else 6).forEach { frame ->
                    if (out.size < 24) {
                        out += "${frame.className}.${frame.methodName}(${frame.fileName}:${frame.lineNumber})"
                    }
                }
                current = current.cause
                depth++
            }
            return out
        }
    }
}

/**
 * The metal plate around a pocket instance: every entry point runs here, and
 * a throw never leaves it.
 *
 * The contract, in one sentence each:
 *
 *  - [contain] runs [block]; a [Throwable] becomes a [CrashReport] handed to
 *    [sink] and the caller keeps going — the launcher does not die because a
 *    pocket app did.
 *  - [publish] is the production sink: logcat always, the fault shield's ring
 *    so the cause survives a restart, both wrapped so even the logging of a
 *    crash cannot itself crash the launcher.
 *  - [threadHandler] is installed on pocket-spawned threads: it reports and
 *    closes that window, and deliberately does NOT delegate to the default
 *    handler — delegation ends the process, which is the exact failure this
 *    object exists to prevent. The thread dies; OEA lives.
 *
 * This barrier contains JVM faults and formats remote reports. On API 33+ the
 * guest also runs in a disposable per-Pocket UI process, so native crashes die
 * outside Home. API 26–32 use the compatibility renderer, where native code
 * still shares Home's process and no runCatching pretends that is containable.
 */
internal object PocketCrashBarrier {

    private const val TAG = "PocketCrash"

    private data class SessionListener(
        val recordId: String,
        val callback: (CrashReport, Throwable) -> Unit
    )

    private val sessionListeners = ConcurrentHashMap<ClassLoader, CopyOnWriteArraySet<SessionListener>>()

    /** Registers one live window; the returned action removes only that window. */
    fun registerSession(
        loader: ClassLoader,
        recordId: String,
        callback: (CrashReport, Throwable) -> Unit
    ): () -> Unit {
        val listener = SessionListener(recordId, callback)
        val listeners = sessionListeners.computeIfAbsent(loader) { CopyOnWriteArraySet() }
        listeners += listener
        return {
            listeners.remove(listener)
            if (listeners.isEmpty()) sessionListeners.remove(loader, listeners)
        }
    }

    fun unregisterSession(loader: ClassLoader) {
        sessionListeners.remove(loader)
    }

    /**
     * Called before OeaFaultShield classifies an uncaught worker fault. Guest
     * coroutine/executor threads inherit the Pocket TCCL; an app-specific stack
     * class is a conservative fallback when an OEM/library resets that TCCL.
     * Returns false for every ordinary OEA/system thread.
     */
    fun handleUncaught(thread: Thread, error: Throwable): Boolean = runCatching {
        val loader = findSessionLoader(thread, error) ?: return false
        val listeners = sessionListeners[loader]?.toList().orEmpty()
        if (listeners.isEmpty()) return false
        val published = HashSet<String>()
        listeners.forEach { listener ->
            val report = CrashReport.of(listener.recordId, Stage.THREAD, error, thread.name)
            if (published.add(listener.recordId)) publish(report, error)
            runCatching { listener.callback(report, error) }
        }
        true
    }.getOrDefault(false)

    private fun findSessionLoader(thread: Thread, error: Throwable): ClassLoader? {
        var contextLoader = thread.contextClassLoader
        while (contextLoader != null) {
            if (sessionListeners.containsKey(contextLoader)) return contextLoader
            contextLoader = contextLoader.parent
        }
        if (sessionListeners.isEmpty()) return null
        val sharedPrefixes = listOf(
            "java.", "javax.", "kotlin.", "kotlinx.", "android.", "androidx.",
            "dalvik.", "libcore.", "com.oea.", "org.json.", "okhttp3.", "okio."
        )
        val frames = generateSequence(error) { it.cause }
            .take(6).flatMap { it.stackTrace.asSequence() }.take(32)
        for (frame in frames) {
            val name = frame.className
            if (sharedPrefixes.any(name::startsWith)) continue
            val matches = sessionListeners.keys.filter { loader ->
                runCatching { Class.forName(name, false, loader); true }.getOrDefault(false)
            }
            if (matches.size == 1) return matches.first()
        }
        return null
    }

    /**
     * Runs [block] and returns null on success, or the contained report.
     * [sink] receives the report and the original throwable; the default is
     * [publish]. A sink that itself throws is swallowed — reporting a crash
     * must never become a second crash.
     */
    fun contain(
        recordId: String,
        stage: Stage,
        sink: (CrashReport, Throwable) -> Unit = ::publish,
        block: () -> Unit
    ): CrashReport? = try {
        block()
        null
    } catch (error: Throwable) {
        val report = CrashReport.of(recordId, stage, error)
        runCatching { sink(report, error) }
        report
    }

    /** Logcat + fault shield, neither of which may take the launcher down. */
    fun publish(report: CrashReport, error: Throwable, originProcess: String = "", originPid: Int = 0) {
        runCatching {
            Log.w(
                TAG,
                "contained pocket fault — record=${report.recordId} " +
                    "component=${report.component} ${report.errorClass}: ${report.message}",
                error
            )
        }
        runCatching {
            OeaFaultShield.noteGuest(
                owner = "pocket:${report.recordId}:${report.stage.name.lowercase()}",
                error = error,
                originProcess = originProcess,
                originPid = originPid,
                originThread = report.threadName,
                guestErrorClass = report.errorClass,
                guestMessage = report.message,
                guestFrames = report.frames
            )
        }
    }

    /**
     * The handler for a thread a pocket session spawned. Reports through
     * [sink], closes the window through [onClose], and swallows — the
     * default handler would end the whole process for one app's bad thread.
     */
    fun threadHandler(
        recordId: String,
        sink: (CrashReport, Throwable) -> Unit = ::publish,
        onClose: (CrashReport) -> Unit
    ): Thread.UncaughtExceptionHandler =
        Thread.UncaughtExceptionHandler { thread, error ->
            val report = CrashReport.of(recordId, Stage.THREAD, error, threadName = thread.name)
            runCatching { sink(report, error) }
            runCatching { onClose(report) }
        }
}
