package com.oea.launcher.pocket

import android.util.Log
import com.oea.launcher.fault.OeaFaultShield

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
    WATCHDOG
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
    val frames: List<String>
) {
    companion object {
        fun of(recordId: String, stage: Stage, error: Throwable, threadName: String? = null): CrashReport {
            val frames = error.stackTrace.map { "${it.className}.${it.methodName}(${it.fileName}:${it.lineNumber})" }
            val top = frames.firstOrNull()?.let { " at $it" } ?: ""
            val where = stage.name.lowercase()
            return CrashReport(
                recordId = recordId,
                stage = stage,
                component = (threadName?.let { "thread $it · " } ?: "") + where + top,
                errorClass = error.javaClass.name,
                message = error.message.orEmpty(),
                frames = frames.take(12)
            )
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
 * Honest limit (stated in the enable-copy too): this contains JVM faults. A
 * crash in native code inside the shared process is not containable, and no
 * amount of runCatching pretends otherwise.
 */
internal object PocketCrashBarrier {

    private const val TAG = "PocketCrash"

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
    fun publish(report: CrashReport, error: Throwable) {
        runCatching {
            Log.w(
                TAG,
                "contained pocket fault — record=${report.recordId} " +
                    "component=${report.component} ${report.errorClass}: ${report.message}",
                error
            )
        }
        runCatching {
            OeaFaultShield.note("pocket:${report.recordId}:${report.stage.name.lowercase()}", error)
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
