package com.oea.launcher.pocket

import com.oea.launcher.fault.FaultAction
import com.oea.launcher.fault.OeaFaultRecord
import com.oea.launcher.fault.ThreadKind
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketNativeTombstoneTest {
    @Test
    fun api33TombstoneDecodesExactCrashingThreadSignalAndNativeFrames() {
        val summary = requireNotNull(PocketNativeTombstoneParser.parse(
            ByteArrayInputStream(sampleTombstone()), expectedPid = 20_981
        ))
        assertEquals(20_981, summary.pid)
        assertEquals(20_981, summary.tid)
        assertEquals("ARM64", summary.architecture)
        assertEquals(11, summary.signalNumber)
        assertEquals("SIGSEGV", summary.signalName)
        assertEquals(1, summary.signalCode)
        assertEquals("SEGV_MAPERR", summary.signalCodeName)
        assertEquals("0x0", summary.faultAddressHex)
        assertEquals("vendor.native (tid 20981)", summary.threadLabel())
        assertEquals("vendor assertion", summary.abortMessage)
        assertEquals(listOf("GWP-ASan buffer overflow"), summary.causes)
        assertEquals(2, summary.frames.size)
        assertEquals("libvendor.so", summary.frames[0].libraryName)
        assertFalse(summary.frames[0].exportLine(0).contains("/data/app/"))
        assertTrue(summary.frames[0].exportLine(0).contains("libvendor.so"))
        assertTrue(summary.frames[0].diagnosticLine(0).contains("#00 pc 00001234"))
        assertTrue(summary.frames[0].diagnosticLine(0).contains("vendor_entry+0x18"))
        assertTrue(summary.warning, summary.warning.isEmpty())
    }

    @Test
    fun anotherPidOrPlainTextCanNeverBeAttributedToTheGuest() {
        val otherPid = PocketNativeTombstoneParser.parse(
            ByteArrayInputStream(sampleTombstone(pid = 20_980)), expectedPid = 20_981
        )
        val text = PocketNativeTombstoneParser.parse(
            ByteArrayInputStream("*** *** *** SIGSEGV text tombstone".toByteArray()), expectedPid = 20_981
        )
        assertNull(otherPid)
        assertNull(text)
    }

    @Test
    fun truncatedProtobufKeepsBoundedSignalEvidenceAndSaysStackIsIncomplete() {
        val bytes = sampleTombstone()
        val summary = requireNotNull(PocketNativeTombstoneParser.parse(
            ByteArrayInputStream(bytes.copyOf(bytes.size - 19)), expectedPid = 20_981
        ))
        assertEquals(20_981, summary.pid)
        assertEquals("SIGSEGV", summary.signalName)
        assertTrue(summary.frames.isEmpty())
        assertTrue(summary.warning, summary.warning.contains("truncated") || summary.warning.contains("budget"))
        assertTrue(pocketNativeCrashDetail(summary).length <= 3_000)
    }

    @Test
    fun compactReportAndProcessOriginExposeGuestLibraryNotHomeObserverStack() {
        val native = PocketNativeTombstoneParser.parse(
            ByteArrayInputStream(sampleTombstone()), expectedPid = 20_981
        )!!
        val evidence = PocketGuestExitEvidence(
            pid = 20_981,
            processName = "com.oea.launcher:pocket0",
            kind = PocketGuestExitKind.CRASH_NATIVE,
            rawReason = 5,
            status = 11,
            description = "native crash",
            importance = 100,
            pssKb = 10_000,
            rssKb = 20_000,
            timestampMs = 1_000L,
            nativeCrash = native
        )
        val message = pocketGuestExitMessage(evidence, "guest-load")
        // OeaFaultRecord adds roughly 56 chars of PocketRemoteException/errorClass
        // wrapper before its 240-char cap. Both library and symbol precede that.
        assertTrue(message, message.take(180).contains("libvendor.so"))
        assertTrue(message, message.take(180).contains("vendor_entry"))
        assertTrue(message.startsWith("[CRASH_NATIVE status=11 phase=guest-load] SIGSEGV/SEGV_MAPERR"))

        val origin = pocketGuestProcessOrigin(evidence)
        assertEquals("vendor.native (tid 20981)", origin.threadName)
        assertEquals(2, origin.frames.size)
        assertTrue(origin.frames.all { it.startsWith("native: #") })
        assertFalse(origin.frames.any { it.contains("processEnded") })
        assertTrue(origin.component, origin.component.contains("libvendor.so"))
        val remote = PocketRemoteException(
            PocketGuestFailure(
                CrashReport(
                    "r", Stage.PROCESS, origin.component, "PocketGuestProcessExit",
                    message, origin.frames, origin.threadName
                ),
                evidence.processName,
                evidence.pid
            )
        )
        assertEquals("native-tombstone", remote.stackTrace[0].fileName)
        assertTrue(remote.stackTrace[0].methodName.contains("libvendor.so"))
        val exported = OeaFaultRecord.of(
            kind = ThreadKind.POCKET_GUEST,
            thread = Thread("main"),
            subsystem = "pocket:r:process",
            error = remote,
            action = FaultAction.CONTAIN,
            reason = "guest origin; observed and contained by main",
            repeats = 1,
            process = "com.oea.launcher:pocket0(pid 20981)"
        ).copy(thread = origin.threadName)
        assertTrue(exported.message, exported.message.contains("libvendor.so"))
        assertTrue(exported.message, exported.message.contains("vendor_entry"))
        assertTrue(exported.body().startsWith("pocket:r:process on vendor.native (tid 20981)"))
        assertEquals(2, exported.frames.size)
        assertTrue(exported.frames[0].startsWith("#00 pc"))

        val mountDetail = pocketTerminalMountDiagnostics(
            prior = "startup=" + "x".repeat(4_000),
            exitDetail = pocketGuestExitDetail(evidence),
            fault = "fault=PROCESS:PocketGuestProcessExit: $message"
        )
        assertTrue(mountDetail.length <= POCKET_MOUNT_DIAGNOSTIC_LIMIT)
        assertTrue(mountDetail.startsWith("androidExit=CRASH_NATIVE"))
        assertTrue(mountDetail, mountDetail.contains("nativeBacktrace="))
        assertTrue(mountDetail, mountDetail.contains("libvendor.so"))

        val unknown = pocketGuestProcessOrigin(null)
        assertFalse(unknown.threadName.contains("main"))
        assertTrue(unknown.component.contains("Home lifecycle observation only"))
        assertTrue(unknown.frames.isEmpty())
    }

    @Test
    fun oversizedOemLengthNeverAllocatesAndKeepsAlreadyDecodedSignal() {
        val bytes = proto {
            varint(5, 20_981)
            varint(6, 20_981)
            message(10) {
                varint(1, 11)
                string(2, "SIGSEGV")
            }
            declaredBytes(900, Int.MAX_VALUE) // OEM-reserved field with hostile length
        }
        val summary = requireNotNull(PocketNativeTombstoneParser.parse(
            ByteArrayInputStream(bytes), expectedPid = 20_981
        ))
        assertEquals("SIGSEGV", summary.signalName)
        assertTrue(summary.frames.isEmpty())
        assertTrue(summary.warning, summary.warning.isNotBlank())
    }

    @Test
    fun faultExportKeepsTenNativeFramesRatherThanFiveJvmFrames() {
        val native = requireNotNull(PocketNativeTombstoneParser.parse(
            ByteArrayInputStream(sampleTombstone()), expectedPid = 20_981
        )).copy(
            frames = (0 until 14).map { index ->
                PocketNativeFrame(index.toLong(), index.toLong(), "native_$index", 0L, "/system/lib64/libx.so")
            }
        )
        val origin = pocketGuestProcessOrigin(PocketGuestExitEvidence(
            pid = native.pid, processName = "com.oea.launcher:pocket0",
            kind = PocketGuestExitKind.CRASH_NATIVE, rawReason = 5, status = 11,
            description = "", importance = 100, pssKb = 0, rssKb = 0, timestampMs = 1,
            nativeCrash = native
        ))
        val remote = PocketRemoteException(PocketGuestFailure(
            CrashReport("r", Stage.PROCESS, origin.component, "PocketGuestProcessExit", "native", origin.frames),
            "com.oea.launcher:pocket0", native.pid
        ))
        val exported = OeaFaultRecord.of(
            ThreadKind.POCKET_GUEST, Thread("main"), "pocket:r:process", remote,
            FaultAction.CONTAIN, "guest origin", 1, "com.oea.launcher:pocket0(pid 20981)"
        )
        assertEquals(10, exported.frames.size)
        assertTrue(exported.frames.last().contains("native_9"))
        assertFalse(exported.frames.any { it.contains("native_10") })
    }

    private fun sampleTombstone(pid: Int = 20_981, tid: Int = 20_981): ByteArray = proto {
        varint(1, 1) // Architecture.ARM64
        string(2, "infinix/test/build")
        varint(5, pid.toLong())
        varint(6, tid.toLong())
        message(10) {
            varint(1, 11)
            string(2, "SIGSEGV")
            varint(3, 1)
            string(4, "SEGV_MAPERR")
            varint(8, 1) // has_fault_address: null pointer is still explicit evidence
            varint(9, 0)
        }
        fixed64(11, 0x1122334455667788L) // unknown fields of every protobuf wire type
        fixed32(12, 0x12345678)
        varint(13, 99)
        string(14, "vendor assertion")
        message(15) { string(1, "GWP-ASan buffer overflow") }
        message(16) {
            varint(1, 7)
            message(2) {
                varint(1, 7)
                string(2, "Jit thread")
                bytes(5, ByteArray(32_768)) // other thread's memory dump is skipped
            }
        }
        message(16) {
            varint(1, tid.toLong())
            message(2) {
                varint(1, tid.toLong())
                string(2, "vendor.native")
                message(3) { string(1, "x0"); varint(2, 0) } // registers skipped
                message(4) {
                    varint(1, 0x1234)
                    varint(2, 0x7000001234)
                    string(4, "vendor_entry")
                    varint(5, 0x18)
                    string(6, "/data/app/example/lib/arm64/libvendor.so")
                }
                message(4) {
                    varint(1, 0x9876)
                    varint(2, 0x7000009876)
                    string(4, "JavaVM_Call")
                    string(6, "/system/lib64/libandroid_runtime.so")
                }
                bytes(5, ByteArray(16_384)) // crashing thread's memory dump is skipped too
            }
        }
        varint(20, 3)
    }

    private fun proto(block: Proto.() -> Unit): ByteArray = Proto().apply(block).bytes()

    /** Tiny independent encoder so tests do not merely mirror the reader's assumptions. */
    private class Proto {
        private val out = ByteArrayOutputStream()
        fun bytes(): ByteArray = out.toByteArray()

        fun varint(field: Int, value: Long) {
            tag(field, 0)
            rawVarint(value)
        }

        fun fixed64(field: Int, value: Long) {
            tag(field, 1)
            repeat(8) { index -> out.write((value ushr (index * 8)).toInt() and 0xff) }
        }

        fun fixed32(field: Int, value: Int) {
            tag(field, 5)
            repeat(4) { index -> out.write((value ushr (index * 8)) and 0xff) }
        }

        fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

        fun bytes(field: Int, value: ByteArray) {
            tag(field, 2)
            rawVarint(value.size.toLong())
            out.write(value)
        }

        fun declaredBytes(field: Int, declaredSize: Int) {
            tag(field, 2)
            rawVarint(declaredSize.toLong())
        }

        fun message(field: Int, block: Proto.() -> Unit) =
            bytes(field, Proto().apply(block).bytes())

        private fun tag(field: Int, wire: Int) = rawVarint(((field shl 3) or wire).toLong())

        private fun rawVarint(value: Long) {
            var current = value
            while ((current and 0x7fL.inv()) != 0L) {
                out.write((current.toInt() and 0x7f) or 0x80)
                current = current ushr 7
            }
            out.write(current.toInt())
        }
    }
}
