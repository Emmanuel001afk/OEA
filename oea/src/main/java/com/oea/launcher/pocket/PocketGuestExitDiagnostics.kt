package com.oea.launcher.pocket

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Reads Android's own exit record for a dead same-UID `:pocketN` process.
 *
 * A ServiceConnection disconnect says THAT a process died, not why. Android 13
 * exposes the reason/status/description through ApplicationExitInfo without
 * DUMP permission for OEA's own UID. All Binder/trace I/O stays on a daemon
 * worker; cancellation makes a Retry/Close win over every late probe.
 */
@RequiresApi(33)
internal object PocketGuestExitDiagnostics {
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "pocket-exit-info").apply { isDaemon = true }
    }

    /**
     * Probes at roughly 100 ms, 350 ms and 850 ms because AMS may commit the
     * record just after the death recipient. The caller keeps an independent
     * 1.3 s UI deadline and cancels this handle if the system call stalls.
     */
    fun lookup(
        context: Context,
        pid: Int,
        processName: String,
        disconnectedAtMs: Long,
        processStartedAtMs: Long,
        callback: (PocketGuestExitEvidence?) -> Unit
    ): () -> Unit {
        require(pid > 0) { "ApplicationExitInfo lookup requires a concrete guest PID" }
        val app = context.applicationContext
        val cancelled = AtomicBoolean(false)
        val delivered = AtomicBoolean(false)
        val attempts = AtomicInteger(0)
        val future = AtomicReference<ScheduledFuture<*>?>(null)

        fun deliver(evidence: PocketGuestExitEvidence?) {
            if (!delivered.compareAndSet(false, true)) return
            main.post { if (!cancelled.get()) callback(evidence) }
        }

        fun schedule(task: Runnable, delayMs: Long) {
            if (cancelled.get()) return
            val scheduled = runCatching { executor.schedule(task, delayMs, TimeUnit.MILLISECONDS) }
                .getOrNull()
            if (scheduled == null) deliver(null) else future.set(scheduled)
        }

        val probe = object : Runnable {
            override fun run() {
                if (cancelled.get()) return
                val attempt = attempts.incrementAndGet()
                val evidence = runCatching {
                    read(app, pid, processName, disconnectedAtMs, processStartedAtMs)
                }.getOrNull()
                when {
                    evidence != null || attempt >= 3 -> deliver(evidence)
                    else -> schedule(this, if (attempt == 1) 250L else 500L)
                }
            }
        }
        schedule(probe, 100L)
        return {
            cancelled.set(true)
            future.get()?.cancel(false)
        }
    }

    private fun read(
        context: Context,
        pid: Int,
        processName: String,
        disconnectedAtMs: Long,
        processStartedAtMs: Long
    ): PocketGuestExitEvidence? {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        val records = manager.getHistoricalProcessExitReasons(context.packageName, pid, 8)
        val candidates = records.map { info ->
            val systemSummary = runCatching { info.toString() }.getOrDefault("")
            info to PocketGuestExitEvidence(
                pid = info.pid,
                processName = info.processName.orEmpty(),
                kind = info.reason.toPocketExitKind(),
                rawReason = info.reason,
                status = info.status,
                description = info.description.orEmpty(),
                importance = info.importance,
                pssKb = info.pss.coerceAtLeast(0L),
                rssKb = info.rss.coerceAtLeast(0L),
                timestampMs = info.timestamp,
                subReason = pocketExitSubReasonFromSummary(systemSummary),
                systemSummary = systemSummary
            )
        }
        val selected = selectPocketGuestExitEvidence(
            candidates.map { it.second }, pid, processName, disconnectedAtMs, processStartedAtMs
        ) ?: return null
        // Trace I/O is potentially expensive: open exactly one stream, and only
        // after PID + process + death-window precedence has selected the record.
        val info = candidates.firstOrNull { it.second === selected }?.first ?: return null
        return selected.copy(
            traceSummary = if (info.reason == ApplicationExitInfo.REASON_ANR) anrTrace(info) else "",
            nativeCrash = if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                nativeTrace(info)
            } else null
        )
    }

    private fun nativeTrace(info: ApplicationExitInfo): PocketNativeCrashSummary? = runCatching {
        info.traceInputStream?.use { input ->
            PocketNativeTombstoneParser.parse(input, info.pid)
        }
    }.getOrNull()

    private fun anrTrace(info: ApplicationExitInfo): String = runCatching {
        info.traceInputStream?.use { input ->
            val bytes = ByteArray(2_048)
            val count = input.read(bytes)
            if (count <= 0) "" else String(bytes, 0, count, Charsets.UTF_8)
                .lineSequence().take(18).joinToString("\n").take(600)
        }.orEmpty()
    }.getOrDefault("")
}

private fun Int.toPocketExitKind(): PocketGuestExitKind = when (this) {
    ApplicationExitInfo.REASON_EXIT_SELF -> PocketGuestExitKind.EXIT_SELF
    ApplicationExitInfo.REASON_SIGNALED -> PocketGuestExitKind.SIGNALED
    ApplicationExitInfo.REASON_LOW_MEMORY -> PocketGuestExitKind.LOW_MEMORY
    ApplicationExitInfo.REASON_CRASH -> PocketGuestExitKind.CRASH
    ApplicationExitInfo.REASON_CRASH_NATIVE -> PocketGuestExitKind.CRASH_NATIVE
    ApplicationExitInfo.REASON_ANR -> PocketGuestExitKind.ANR
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> PocketGuestExitKind.INITIALIZATION_FAILURE
    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> PocketGuestExitKind.PERMISSION_CHANGE
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> PocketGuestExitKind.EXCESSIVE_RESOURCE_USAGE
    ApplicationExitInfo.REASON_USER_REQUESTED -> PocketGuestExitKind.USER_REQUESTED
    ApplicationExitInfo.REASON_USER_STOPPED -> PocketGuestExitKind.USER_STOPPED
    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> PocketGuestExitKind.DEPENDENCY_DIED
    ApplicationExitInfo.REASON_OTHER -> PocketGuestExitKind.OTHER
    ApplicationExitInfo.REASON_FREEZER -> PocketGuestExitKind.FREEZER
    else -> PocketGuestExitKind.UNKNOWN
}
