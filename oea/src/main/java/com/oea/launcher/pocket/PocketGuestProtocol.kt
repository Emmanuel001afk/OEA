package com.oea.launcher.pocket

import android.app.Application
import android.os.Bundle

internal const val POCKET_HOST_STARTED = 1
internal const val POCKET_HOST_RESUMED = 2
internal const val POCKET_HOST_PAUSED = 3
internal const val POCKET_HOST_STOPPED = 4

internal data class PocketGuestFailure(
    val report: CrashReport,
    val processName: String,
    val pid: Int
) {
    fun sanitised(expectedRecordId: String? = null): PocketGuestFailure {
        val safeReport = if (expectedRecordId == null || report.recordId == expectedRecordId) {
            report
        } else {
            report.copy(recordId = expectedRecordId ?: report.recordId)
        }
        return copy(
            report = safeReport.copy(
                recordId = safeReport.recordId.take(96),
                component = safeReport.component.take(600),
                errorClass = safeReport.errorClass.take(300),
                message = safeReport.message.take(1_500),
                frames = safeReport.frames.take(24).map { it.take(400) },
                threadName = safeReport.threadName.take(120)
            ),
            processName = processName.take(160),
            pid = pid.coerceAtLeast(0)
        )
    }
}

internal object PocketGuestFailureCodec {
    private const val RECORD = "record"
    private const val STAGE = "stage"
    private const val COMPONENT = "component"
    private const val ERROR = "error"
    private const val MESSAGE = "message"
    private const val FRAMES = "frames"
    private const val THREAD = "thread"
    private const val PROCESS = "process"
    private const val PID = "pid"

    fun encode(value: PocketGuestFailure): Bundle {
        val safe = value.sanitised()
        return Bundle().apply {
            putString(RECORD, safe.report.recordId)
            putString(STAGE, safe.report.stage.name)
            putString(COMPONENT, safe.report.component)
            putString(ERROR, safe.report.errorClass)
            putString(MESSAGE, safe.report.message)
            putStringArrayList(FRAMES, ArrayList(safe.report.frames))
            putString(THREAD, safe.report.threadName)
            putString(PROCESS, safe.processName)
            putInt(PID, safe.pid)
        }
    }

    fun decode(bundle: Bundle?, fallbackRecordId: String): PocketGuestFailure {
        val stage = bundle?.getString(STAGE)?.let { name ->
            Stage.entries.firstOrNull { it.name == name }
        } ?: Stage.PROCESS
        val report = CrashReport(
            recordId = bundle?.getString(RECORD)?.takeIf { it.isNotBlank() } ?: fallbackRecordId,
            stage = stage,
            component = bundle?.getString(COMPONENT)?.takeIf { it.isNotBlank() } ?: stage.name.lowercase(),
            errorClass = bundle?.getString(ERROR)?.takeIf { it.isNotBlank() }
                ?: "PocketGuestProcessException",
            message = bundle?.getString(MESSAGE).orEmpty().ifBlank { "The isolated Pocket process stopped." },
            frames = bundle?.getStringArrayList(FRAMES)?.filterIsInstance<String>().orEmpty(),
            threadName = bundle?.getString(THREAD).orEmpty()
        )
        return PocketGuestFailure(
            report = report,
            processName = bundle?.getString(PROCESS).orEmpty(),
            pid = bundle?.getInt(PID, 0) ?: 0
        ).sanitised(fallbackRecordId)
    }

    fun currentProcessName(): String = runCatching { Application.getProcessName() }.getOrDefault("")
}

/** Rebuilds a useful guest stack in Home's fault export without pretending it is a local frame. */
internal class PocketRemoteException(failure: PocketGuestFailure) : RuntimeException(
    "${failure.report.errorClass}: ${failure.report.message} " +
        "[guest=${failure.processName.ifBlank { "unknown" }} pid=${failure.pid}]"
) {
    init {
        stackTrace = failure.report.frames.mapNotNull(::parseFrame).toTypedArray()
    }

    private fun parseFrame(raw: String): StackTraceElement? {
        if (raw.startsWith("native: ")) {
            return StackTraceElement(
                "PocketGuestNative",
                raw.removePrefix("native: ").take(360),
                "native-tombstone",
                -1
            )
        }
        if (raw.startsWith("Caused by:")) return null
        val open = raw.lastIndexOf('(')
        if (open <= 0 || !raw.endsWith(')')) return StackTraceElement("PocketGuest", raw.take(180), null, -1)
        val ownerMethod = raw.substring(0, open)
        val dot = ownerMethod.lastIndexOf('.')
        if (dot <= 0) return null
        val location = raw.substring(open + 1, raw.length - 1)
        val colon = location.lastIndexOf(':')
        val line = if (colon > 0) location.substring(colon + 1).toIntOrNull() ?: -1 else -1
        val file = if (colon > 0) location.substring(0, colon) else location.takeUnless { it == "Unknown Source" }
        return StackTraceElement(
            ownerMethod.substring(0, dot).take(220),
            ownerMethod.substring(dot + 1).take(120),
            file?.take(120),
            line
        )
    }
}
