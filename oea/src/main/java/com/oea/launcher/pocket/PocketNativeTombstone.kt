package com.oea.launcher.pocket

import java.io.IOException
import java.io.InputStream

/** One frame from Android's protobuf tombstone (debuggerd/proto/tombstone.proto). */
internal data class PocketNativeFrame(
    val relativePc: Long,
    val pc: Long,
    val functionName: String,
    val functionOffset: Long,
    val fileName: String
) {
    val libraryName: String
        get() = fileName.substringAfterLast('/').ifBlank { "unknown-library" }

    fun diagnosticLine(index: Int): String {
        val address = unsignedHex(if (relativePc != 0L) relativePc else pc).padStart(8, '0')
        val library = nativeClean(libraryName, 180).ifBlank { "unknown-library" }
        val function = nativeClean(functionName, 140).ifBlank { "<unknown>" } +
            if (functionOffset != 0L) "+0x" + unsignedHex(functionOffset) else ""
        return "#${index.toString().padStart(2, '0')} pc $address $library ($function)"
    }

    fun exportLine(index: Int): String = "native: " + diagnosticLine(index)
}

/** Bounded, structured evidence decoded from Android's native tombstone. */
internal data class PocketNativeCrashSummary(
    val pid: Int,
    val tid: Int,
    val architecture: String,
    val signalNumber: Int,
    val signalName: String,
    val signalCode: Int,
    val signalCodeName: String,
    val faultAddressHex: String?,
    val threadName: String,
    val abortMessage: String,
    val causes: List<String>,
    val frames: List<PocketNativeFrame>,
    val warning: String = ""
) {
    fun threadLabel(): String {
        val name = nativeClean(threadName, 64)
        return when {
            tid > 0 && name.isNotEmpty() -> "$name (tid $tid)"
            tid > 0 -> "native tid $tid"
            else -> "native crash thread not reported"
        }
    }
}

/** Provenance for a Home-synthesized Stage.PROCESS report; never pretend Home's stack is the guest's. */
internal data class PocketGuestProcessOrigin(
    val threadName: String,
    val frames: List<String>,
    val component: String
)

internal fun pocketGuestProcessOrigin(evidence: PocketGuestExitEvidence?): PocketGuestProcessOrigin {
    val native = evidence?.nativeCrash
    return if (native != null) {
        val frames = native.frames.mapIndexed { index, frame -> frame.exportLine(index) }
        val top = native.frames.firstOrNull()?.diagnosticLine(0)
        PocketGuestProcessOrigin(
            threadName = native.threadLabel(),
            frames = frames,
            component = "process · ${native.threadLabel()}" +
                if (top == null) " · native backtrace unavailable" else " at $top"
        )
    } else {
        PocketGuestProcessOrigin(
            threadName = "process exit (guest thread not reported)",
            frames = emptyList(),
            component = "process · Home lifecycle observation only; guest stack unavailable"
        )
    }
}

/** Compact enough that the fault log's 240-character wrapper still retains the top library. */
internal fun pocketNativeCrashMessage(native: PocketNativeCrashSummary, fallbackSignal: Int): String {
    val number = if (native.signalNumber != 0) native.signalNumber else fallbackSignal
    val signal = nativeClean(native.signalName, 24).ifBlank { pocketExitSignalName(number) }
    val code = nativeClean(native.signalCodeName, 28)
    val signalDetail = signal + if (code.isEmpty()) "" else "/$code"
    val fault = native.faultAddressHex?.let { " fault=$it" }.orEmpty()
    val thread = if (native.tid > 0) {
        " tid=${native.tid}" + nativeClean(native.threadName, 20).let {
            if (it.isEmpty()) "" else "($it)"
        }
    } else ""
    val first = native.frames.firstOrNull()
    val top = when {
        first != null -> {
            val function = nativeClean(first.functionName, 44)
            " top=${nativeClean(first.libraryName, 42)}" + if (function.isEmpty()) "" else "!$function"
        }
        native.abortMessage.isNotBlank() -> " abort=\"${nativeClean(native.abortMessage, 72)}\""
        else -> " native-stack-unavailable"
    }
    return "$signalDetail$fault$thread$top. Home stayed alive; Android's native tombstone was decoded."
}

internal fun pocketNativeCrashDetail(native: PocketNativeCrashSummary): String = buildString {
    append(" nativeSignal=").append(nativeClean(native.signalName, 32)).append('(').append(native.signalNumber).append(')')
    if (native.signalCodeName.isNotBlank()) {
        append('/').append(nativeClean(native.signalCodeName, 40)).append('(').append(native.signalCode).append(')')
    }
    native.faultAddressHex?.let { append(" faultAddress=").append(it) }
    append(" arch=").append(native.architecture)
    append(" crashThread=\"").append(nativeClean(native.threadLabel(), 100)).append('"')
    if (native.abortMessage.isNotBlank()) {
        append(" abort=\"").append(nativeClean(native.abortMessage, 400)).append('"')
    }
    native.causes.take(2).forEachIndexed { index, cause ->
        append(" cause").append(index + 1).append("=\"").append(nativeClean(cause, 400)).append('"')
    }
    if (native.frames.isNotEmpty()) {
        append(" nativeBacktrace=\"")
        append(native.frames.take(10).mapIndexed { index, frame -> frame.diagnosticLine(index) }
            .joinToString(" <- ").take(1_500))
        append('"')
    }
    if (native.warning.isNotBlank()) append(" nativeWarning=\"").append(nativeClean(native.warning, 180)).append('"')
}

private fun unsignedHex(value: Long): String = java.lang.Long.toUnsignedString(value, 16)

private fun nativeClean(raw: String, limit: Int): String =
    raw.replace(Regex("\\s+"), " ").replace('"', '\'').trim().take(limit)

/**
 * Minimal streaming reader for Android 13's `debuggerd/proto/tombstone.proto`.
 *
 * ApplicationExitInfo already decompresses the trace stream. Unknown fields,
 * registers, other threads and memory dumps are skipped without allocating
 * them; at most 8 MiB is consumed and only ten frames are retained. A malformed
 * or truncated stream returns partial evidence with an explicit warning, and a
 * different PID is always rejected so an overwritten global tombstone cannot
 * be attributed to this guest.
 */
internal object PocketNativeTombstoneParser {
    internal const val MAX_INPUT_BYTES = 8 * 1024 * 1024
    private const val MAX_MAP_ENTRY_BYTES = 1024 * 1024
    private const val MAX_MESSAGE_BYTES = 64 * 1024
    private const val MAX_FRAMES = 10

    private class Malformed(message: String) : Exception(message)
    private class BudgetExceeded(message: String) : Exception(message)

    private data class SignalAcc(
        var number: Int = 0,
        var name: String = "",
        var code: Int = 0,
        var codeName: String = "",
        var hasFaultAddress: Boolean = false,
        var faultAddress: Long = 0L
    )

    private data class ThreadAcc(
        var id: Int = 0,
        var name: String = "",
        val frames: ArrayList<PocketNativeFrame> = ArrayList(),
        val notes: ArrayList<String> = ArrayList()
    )

    fun parse(input: InputStream, expectedPid: Int): PocketNativeCrashSummary? {
        require(expectedPid > 0) { "A native tombstone must be tied to its exact guest PID" }
        val root = Wire(input, MAX_INPUT_BYTES.toLong(), null)
        var pid = 0
        var tid = 0
        var architecture = "ARM32" // proto3's zero/default Architecture enum value
        var signal: SignalAcc? = null
        var crashingThread: ThreadAcc? = null
        var abortMessage = ""
        val causes = ArrayList<String>(2)
        var warning = ""
        try {
            while (true) {
                val tag = root.nextTag()
                if (tag == 0) break
                when (tag ushr 3) {
                    1 -> architecture = when (root.readVarint(tag).toInt()) {
                        0 -> "ARM32"
                        1 -> "ARM64"
                        2 -> "X86"
                        3 -> "X86_64"
                        else -> "UNKNOWN"
                    }
                    5 -> {
                        pid = root.readVarint(tag).toInt()
                        if (pid != expectedPid) return null
                    }
                    6 -> tid = root.readVarint(tag).toInt()
                    10 -> signal = readMessage(root, tag) { wire -> parseSignal(wire) }
                    14 -> abortMessage = root.readString(tag, 4_096)
                    15 -> if (causes.size < 2) {
                        val cause = readMessage(root, tag, MAX_MESSAGE_BYTES) { wire -> parseCause(wire) }
                        if (cause.isNotBlank()) causes += cause
                    } else root.skipField(tag and 7)
                    16 -> {
                        val found = readMessage(root, tag, MAX_MAP_ENTRY_BYTES) { wire ->
                            parseThreadEntry(wire, tid)
                        }
                        if (found != null) {
                            crashingThread = found
                            // All identity/signal fields have smaller field
                            // numbers and precede the thread map in debuggerd.
                            // Do not read megabytes of mappings/logs after we
                            // already have the crashing thread and backtrace.
                            if (pid == expectedPid && signal != null) break
                        }
                    }
                    else -> root.skipField(tag and 7)
                }
            }
        } catch (error: BudgetExceeded) {
            warning = error.message ?: "native tombstone exceeded its diagnostic budget"
        } catch (error: Malformed) {
            warning = "native tombstone truncated/unsupported: ${error.message.orEmpty().take(100)}"
        } catch (error: IOException) {
            warning = "native tombstone read failed: ${error.javaClass.simpleName}"
        }
        if (pid != expectedPid) return null
        val sig = signal
        val thread = crashingThread
        if (sig == null && thread == null && abortMessage.isBlank() && causes.isEmpty()) return null
        if (thread == null && warning.isEmpty()) warning = "crashing thread $tid was not present in the bounded tombstone"
        val unwindNote = if (thread?.frames?.isEmpty() == true) {
            thread?.notes?.firstOrNull()?.let { "; " + nativeClean(it, 120) }.orEmpty()
        } else ""
        return PocketNativeCrashSummary(
            pid = pid,
            tid = tid,
            architecture = architecture,
            signalNumber = sig?.number ?: 0,
            signalName = sig?.name.orEmpty(),
            signalCode = sig?.code ?: 0,
            signalCodeName = sig?.codeName.orEmpty(),
            faultAddressHex = if (sig != null && (sig.hasFaultAddress || sig.faultAddress != 0L)) {
                "0x" + unsignedHex(sig.faultAddress)
            } else null,
            threadName = thread?.name.orEmpty(),
            abortMessage = abortMessage,
            causes = causes,
            frames = thread?.frames?.toList().orEmpty(),
            warning = warning + unwindNote
        )
    }

    private fun parseSignal(wire: Wire): SignalAcc {
        val out = SignalAcc()
        while (true) {
            val tag = wire.nextTag()
            if (tag == 0) break
            when (tag ushr 3) {
                1 -> out.number = wire.readVarint(tag).toInt()
                2 -> out.name = wire.readString(tag, 64)
                3 -> out.code = wire.readVarint(tag).toInt()
                4 -> out.codeName = wire.readString(tag, 80)
                5 -> wire.readVarint(tag) // has_sender; not needed for SIGSEGV attribution
                8 -> out.hasFaultAddress = wire.readVarint(tag) != 0L
                9 -> out.faultAddress = wire.readVarint(tag)
                else -> wire.skipField(tag and 7)
            }
        }
        return out
    }

    private fun parseCause(wire: Wire): String {
        var text = ""
        while (true) {
            val tag = wire.nextTag()
            if (tag == 0) break
            if ((tag ushr 3) == 1) text = wire.readString(tag, 1_024) else wire.skipField(tag and 7)
        }
        return text
    }

    private fun parseThreadEntry(wire: Wire, wantedTid: Int): ThreadAcc? {
        var key: Int? = null
        var candidate: ThreadAcc? = null
        while (true) {
            val tag = wire.nextTag()
            if (tag == 0) break
            when (tag ushr 3) {
                1 -> key = wire.readVarint(tag).toInt()
                2 -> {
                    val knownKey = key
                    if (wantedTid > 0 && (knownKey == null || knownKey == wantedTid)) {
                        candidate = readMessage(wire, tag, MAX_MAP_ENTRY_BYTES) { threadWire ->
                            parseThread(threadWire)
                        }
                    } else {
                        wire.skipField(tag and 7)
                    }
                }
                else -> wire.skipField(tag and 7)
            }
        }
        val value = candidate ?: return null
        return if ((key != null && key == wantedTid) || (key == null && value.id == wantedTid)) value else null
    }

    private fun parseThread(wire: Wire): ThreadAcc {
        val out = ThreadAcc()
        while (true) {
            val tag = wire.nextTag()
            if (tag == 0) break
            when (tag ushr 3) {
                1 -> out.id = wire.readVarint(tag).toInt()
                2 -> out.name = wire.readString(tag, 160)
                4 -> if (out.frames.size < MAX_FRAMES) {
                    out.frames += readMessage(wire, tag) { frameWire -> parseFrame(frameWire) }
                } else wire.skipField(tag and 7)
                7 -> if (out.notes.size < 2) out.notes += wire.readString(tag, 240)
                    else wire.skipField(tag and 7)
                else -> wire.skipField(tag and 7)
            }
        }
        return out
    }

    private fun parseFrame(wire: Wire): PocketNativeFrame {
        var relPc = 0L
        var pc = 0L
        var function = ""
        var offset = 0L
        var file = ""
        while (true) {
            val tag = wire.nextTag()
            if (tag == 0) break
            when (tag ushr 3) {
                1 -> relPc = wire.readVarint(tag).toLong()
                2 -> pc = wire.readVarint(tag).toLong()
                4 -> function = wire.readString(tag, 320)
                5 -> offset = wire.readVarint(tag).toLong()
                6 -> file = wire.readString(tag, 400)
                else -> wire.skipField(tag and 7)
            }
        }
        return PocketNativeFrame(relPc, pc, function, offset, file)
    }

    private inline fun <T> readMessage(
        parent: Wire,
        tag: Int,
        maxBytes: Int = MAX_MESSAGE_BYTES,
        block: (Wire) -> T
    ): T {
        parent.expect(tag, 2)
        val child = parent.slice(maxBytes)
        val value = block(child)
        child.drain()
        return value
    }

    /** Nested slices share the stream and decrement every ancestor's byte budget. */
    private class Wire(
        private val input: InputStream,
        private var remaining: Long,
        private val parent: Wire?
    ) {
        private val rootScratch = if (parent == null) ByteArray(8_192) else null
        private val scratch: ByteArray get() = rootScratch ?: parent!!.scratch

        fun nextTag(): Int {
            if (remaining == 0L) {
                if (parent == null) throw BudgetExceeded("native tombstone exceeded 8 MiB before completion")
                return 0
            }
            val first = readByte(allowTopEof = parent == null)
            if (first < 0) return 0
            var tag = first and 0x7f
            var shift = 7
            var current = first
            while ((current and 0x80) != 0) {
                if (shift > 28) throw Malformed("tag overflow")
                current = readByte()
                tag = tag or ((current and 0x7f) shl shift)
                shift += 7
            }
            if ((tag ushr 3) == 0) throw Malformed("field zero")
            val wireType = tag and 7
            if (wireType != 0 && wireType != 1 && wireType != 2 && wireType != 5) {
                throw Malformed("wire type $wireType")
            }
            return tag
        }

        fun expect(tag: Int, wireType: Int) {
            if ((tag and 7) != wireType) throw Malformed("field ${tag ushr 3} has wrong wire type")
        }

        fun readVarint(tag: Int? = null): Long {
            tag?.let { expect(it, 0) }
            var result = 0L
            for (index in 0 until 10) {
                val byte = readByte()
                if (index == 9 && (byte and 0x7e) != 0) throw Malformed("varint overflow")
                result = result or ((byte and 0x7f).toLong() shl (index * 7))
                if ((byte and 0x80) == 0) return result
            }
            throw Malformed("varint overflow")
        }

        fun readString(tag: Int, maxBytes: Int): String {
            expect(tag, 2)
            val size = readLength()
            val keep = minOf(size, maxBytes)
            val bytes = ByteArray(keep)
            readFully(bytes)
            skip((size - keep).toLong())
            return String(bytes, Charsets.UTF_8)
        }

        fun slice(maxBytes: Int): Wire {
            val size = readLength()
            if (size > maxBytes) throw BudgetExceeded("native tombstone message exceeded $maxBytes bytes")
            return Wire(input, size.toLong(), this)
        }

        fun skipField(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> skip(8L)
                2 -> skip(readLength().toLong())
                5 -> skip(4L)
                else -> throw Malformed("wire type $wireType")
            }
        }

        fun drain() {
            if (remaining > 0L) skip(remaining)
        }

        private fun readLength(): Int {
            val size = readVarint()
            if (size < 0L || size > Int.MAX_VALUE || size > remaining) {
                throw Malformed("invalid length")
            }
            return size.toInt()
        }

        private fun skip(count: Long) {
            if (count < 0L || count > remaining) throw Malformed("skip outside message")
            var left = count
            while (left > 0L) {
                val wanted = minOf(left, scratch.size.toLong()).toInt()
                val read = input.read(scratch, 0, wanted)
                if (read <= 0) throw Malformed("unexpected EOF")
                consume(read)
                left -= read
            }
        }

        private fun readFully(target: ByteArray) {
            var offset = 0
            while (offset < target.size) {
                val read = input.read(target, offset, target.size - offset)
                if (read <= 0) throw Malformed("unexpected EOF")
                consume(read)
                offset += read
            }
        }

        private fun readByte(allowTopEof: Boolean = false): Int {
            if (remaining <= 0L) throw Malformed("read outside message")
            val value = input.read()
            if (value < 0) {
                if (allowTopEof && parent == null) {
                    remaining = 0L
                    return -1
                }
                throw Malformed("unexpected EOF")
            }
            consume(1)
            return value
        }

        private fun consume(count: Int) {
            if (count > remaining) throw BudgetExceeded("native tombstone exceeded its byte budget")
            remaining -= count
            parent?.consume(count)
        }
    }
}
