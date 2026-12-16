package com.oea.launcher.fault

import android.content.Context
import android.util.Log
import java.io.File
import java.io.RandomAccessFile

/**
 * One contained fault, kept in a small ring file so the cause of a force-close
 * can still be read after Android restarts the process.
 *
 * Records are written as tab-separated text: no JSON library, readable with any
 * editor, and one broken line never hides the rest (parsing skips what it cannot
 * read instead of throwing).
 */
data class OeaFaultRecord(
    val at: Long,
    val process: String,
    val thread: String,
    val kind: ThreadKind,
    val subsystem: String,
    val errorClass: String,
    val message: String,
    val frames: List<String>,
    val action: FaultAction,
    val reason: String,
    val repeats: Int
) {
    /** One-line summary for a list row. */
    fun title(): String = "${subsystemLabel()} • $errorClass"

    fun subsystemLabel(): String = subsystem.substringBefore(':').replace('-', ' ').replaceFirstChar { it.uppercase() }

    /** Long-form text for the detail sheet and for sharing a report. */
    fun body(): String = buildString {
        append(subsystem)
        append(" on ").append(thread).append(" (").append(kind.name.lowercase())
        if (kind == ThreadKind.POCKET_GUEST) append(" · ").append(process)
        append(")\n")
        append(errorClass)
        if (message.isNotBlank()) append(": ").append(message)
        append('\n')
        frames.forEach { append("  ").append(it).append('\n') }
        append(action.name.lowercase().replace('_', ' ')).append(": ").append(reason)
        if (repeats > 1) append(" (x").append(repeats).append(')')
    }

    fun toLine(): String = listOf(
        at.toString(),
        process,
        clean(thread),
        kind.name,
        clean(subsystem),
        clean(errorClass),
        clean(message, if (kind == ThreadKind.POCKET_GUEST) 1_500 else MAX_MESSAGE),
        clean(frames.joinToString(" <- ") { it.replace(" <- ", " ← ") }, MAX_TRACE_CHARS),
        action.name,
        clean(reason),
        repeats.toString()
).joinToString("\t")

    companion object {
        private const val FIELDS = 11
        private const val MAX_MESSAGE = 240
        private const val MAX_FRAMES = 5
        private const val MAX_NATIVE_FRAMES = 10
        private const val MAX_TRACE_ENTRIES = 24
        private const val MAX_TRACE_CHARS = 10_000

        fun of(
            kind: ThreadKind,
            thread: Thread,
            subsystem: String,
            error: Throwable,
            action: FaultAction,
            reason: String,
            repeats: Int,
            process: String
): OeaFaultRecord = OeaFaultRecord(
            at = System.currentTimeMillis(),
            process = process,
            thread = thread.name,
            kind = kind,
            subsystem = subsystem,
            errorClass = error.javaClass.simpleName.ifBlank { error.javaClass.name },
            message = diagnosticMessage(error),
            frames = trace(error),
            action = action,
            reason = reason,
            repeats = repeats
)

        /** Wrapper messages (notably CoroutinesInternalError) must not hide the root cause. */
        internal fun diagnosticMessage(error: Throwable): String {
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            seen += error
            var root = error
            var depth = 0
            while (root.cause != null && root.cause !in seen && depth < 8) {
                root = root.cause!!
                seen += root
                depth++
            }
            val own = error.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            if (root === error) return own.take(MAX_MESSAGE)
            val rootDetail = root.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            val cause = root.javaClass.simpleName + (if (rootDetail.isEmpty()) "" else ": $rootDetail")
            return ("caused by $cause" + if (own.isBlank()) "" else " | $own").take(MAX_MESSAGE)
        }

        /** The caller's own frames, which is where the fault actually happened. */
        fun callerFrames(skip: Int = 3): List<String> {
            val all = Thread.currentThread().stackTrace
            val out = ArrayList<String>(MAX_FRAMES)
            var i = skip
            while (i < all.size && out.size < MAX_FRAMES) {
                val e = all[i]
                if (!e.className.startsWith("com.oea.launcher.fault.")) out += "${e.methodName}(${e.lineNumber})"
                i++
            }
            return out
        }

        internal fun trace(error: Throwable): List<String> {
            val out = ArrayList<String>(MAX_TRACE_ENTRIES)
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            var current: Throwable? = error
            var depth = 0
            while (current != null && current !in seen && depth < 6 && out.size < MAX_TRACE_ENTRIES) {
                seen += current
                if (depth > 0) {
                    val detail = current.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
                    out += "Caused by: ${current.javaClass.name}" + if (detail.isEmpty()) "" else ": $detail"
                }
                val nativeTrace = current.stackTrace.firstOrNull()?.fileName == "native-tombstone"
                val limit = if (depth == 0) {
                    if (nativeTrace) MAX_NATIVE_FRAMES else MAX_FRAMES
                } else 6
                current.stackTrace.take(limit).forEach { frame ->
                    if (out.size < MAX_TRACE_ENTRIES) {
                        out += if (frame.fileName == "native-tombstone") {
                            frame.methodName
                        } else {
                            "${frame.className}.${frame.methodName}(${frame.lineNumber})"
                        }
                    }
                }
                current = current.cause
                depth++
            }
            return out
        }

        private fun clean(value: String, maxChars: Int = MAX_MESSAGE): String =
            value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim().take(maxChars)

        fun parse(line: String): OeaFaultRecord? {
            val parts = line.split('\t')
            if (parts.size < FIELDS) return null
            return runCatching {
                OeaFaultRecord(
                    at = parts[0].toLong(),
                    process = parts[1],
                    thread = parts[2],
                    kind = ThreadKind.valueOf(parts[3]),
                    subsystem = parts[4],
                    errorClass = parts[5],
                    message = parts[6],
                    frames = if (parts[7].isBlank()) emptyList() else parts[7].split(" <- "),
                    action = FaultAction.valueOf(parts[8]),
                    reason = parts[9],
                    repeats = parts[10].toIntOrNull() ?: 1
)
            }.getOrNull()
        }
    }
}

/**
 * In-memory view of recent faults plus the persisted file that survives a
 * process restart. Writes are best effort and never throw: this is called from
 * inside fault handling, sometimes from a thread that is about to die.
 */
object OeaFaultLog {
    private const val TAG = "OeaFault"
    private const val FILE = "diagnostics/faults.tsv"
    private const val MAX_LINES = 240
    private const val MAX_BYTES = 160 * 1024
    /** Lines that may wait for the writer; Logcat keeps the rest of any burst. */
    private const val MAX_QUEUED = 64

    private val lock = Any()
    private val memory = ArrayDeque<OeaFaultRecord>()
    private var app: Context? = null

    /** When false, faults stay in memory only (no file writes). */
    @Volatile
    var persistence = true

    fun init(context: Context) {
        synchronized(lock) {
            app = context.applicationContext
            val target = file(context)
            if (!target.exists()) return
            val lines = runCatching { target.readLines() }.getOrDefault(emptyList())
            lines.mapNotNull { OeaFaultRecord.parse(it.trim()) }.forEach { memory.addLast(it) }
            while (memory.size > MAX_LINES) memory.removeFirst()
        }
        // The file read above happens once, before Home's first frame, so it is
        // done the slow way; everything after it is appended on a worker.
        ensureWriterStarted()
    }

    /**
     * Records are also mirrored to Logcat so a device connected to a PC shows them live.
     *
     * This is called from inside fault handling — sometimes from a frame that is
     * already late, sometimes from a thread that is about to die — so it never
     * touches the disk itself. The line is queued and a single writer thread
     * appends it, fsync included, off the main thread. That fsync is what made a
     * contained fault cost a visible frame: Home's own fault handler runs on the
     * UI thread, and `fd.sync()` on a busy phone is tens of milliseconds.
     */
    fun record(entry: OeaFaultRecord) {
        Log.println(if (entry.action == FaultAction.ESCALATE) Log.ASSERT else Log.ERROR, TAG, "${entry.title()} — ${entry.reason}")
        val context = synchronized(lock) {
            memory.addLast(entry)
            while (memory.size > MAX_LINES) memory.removeFirst()
            app
        }
        // Persistence is a preference the user can turn off; when it is on the
        // line is queued. Logcat above is unconditional, so nothing is ever lost.
        if (persistence) {
            context?.let { ctx -> pending.offer { append(ctx, entry.toLine()) } }
            ensureWriterStarted()
        }
    }

    /** Newest first, for the Stability screen. */
    fun history(): List<OeaFaultRecord> = synchronized(lock) { memory.toList().asReversed() }

    fun count(): Int = synchronized(lock) { memory.size }

    fun clear(context: Context) {
        synchronized(lock) { memory.clear() }
        pending.clear()
        runCatching { file(context).delete() }
    }

    /** Timestamp of the newest fault with [action], or 0 when there is none. */
    fun latest(action: FaultAction): Long = synchronized(lock) {
        memory.lastOrNull { it.action == action }?.at ?: 0L
    }

    fun text(): String = synchronized(lock) { memory.toList().asReversed().joinToString("\n\n") { it.body() } }

    private fun file(context: Context): File {
        val dir = File(context.filesDir, "diagnostics")
        if (!dir.exists()) runCatching { dir.mkdirs() }
        return File(dir, "faults.tsv")
    }

    private fun append(context: Context, line: String) {
        runCatching {
            val target = file(context)
            if (target.length() > MAX_BYTES) {
                // Keep the newer half of the log rather than growing forever.
                val all = target.readLines()
                target.writeText(all.drop(all.size / 2).joinToString("\n") + "\n")
            }
            RandomAccessFile(target, "rw").use { raf ->
                raf.seek(raf.length())
                raf.write((line + "\n").toByteArray())
                runCatching { raf.fd.sync() }
            }
        }
    }

    // --------------------------------------------------------------- writer

    /**
     * One daemon thread appends queued lines and exits when the queue is empty.
     * A fault storm therefore cannot spawn threads or grow the queue without
     * bound: past [MAX_QUEUED] the newest line is still written to Logcat (see
     * [record]) and the disk copy simply skips it.
     */
    private val pending = java.util.concurrent.LinkedBlockingQueue<() -> Unit>(MAX_QUEUED)
    private val writerRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun ensureWriterStarted() {
        if (pending.isEmpty()) return
        if (!writerRunning.compareAndSet(false, true)) return
        val worker = Thread({
            try {
                // Drain, then linger briefly so a burst of faults shares one
                // thread instead of starting one per record.
                var idle = 0
                while (idle < 10) {
                    val work = pending.poll(300L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (work == null) idle++ else { idle = 0; runCatching { work() } }
                }
            } catch (_: InterruptedException) {
                // Shutdown: whatever is queued is already in memory and in Logcat.
            } finally {
                writerRunning.set(false)
            }
        }, "oea-fault-log").apply { isDaemon = true }
        val ok = runCatching { worker.start() }.isSuccess
        // If the thread could not start at all, release the flag so the next
        // record tries again instead of the queue stalling for the process.
        if (!ok) writerRunning.set(false)
    }
}
