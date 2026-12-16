package com.oea.launcher.fault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OeaFaultRecordTest {
    @Test
    fun sharedIncidentNamesTheExceptionClassAsWellAsItsMessage() {
        val record = OeaFaultRecord.of(
            kind = ThreadKind.WORKER,
            thread = Thread.currentThread(),
            subsystem = "pocket:r1:attach",
            error = NoSuchFieldException("android.util.Singleton.mInstance"),
            action = FaultAction.CONTAIN,
            reason = "handled with a fallback",
            repeats = 1,
            process = "com.oea.launcher"
        )
        assertTrue(record.body().contains("NoSuchFieldException: android.util.Singleton.mInstance"))
    }

    @Test
    fun nestedCauseMessageAndFramesSurviveTheElevenColumnTsvRoundTrip() {
        val root = IllegalStateException("guest database could not open\nline two")
        val middle = RuntimeException("initialising main-process components", root)
        val wrapper = RuntimeException("Fatal exception in coroutines machinery. " + "x".repeat(500), middle)
        val record = OeaFaultRecord.of(
            kind = ThreadKind.WORKER,
            thread = Thread.currentThread(),
            subsystem = "pocket:bili:thread",
            error = wrapper,
            action = FaultAction.CONTAIN,
            reason = "guest worker contained",
            repeats = 1,
            process = "com.oea.launcher"
        )
        assertTrue(record.message, record.message.startsWith("caused by IllegalStateException: guest database"))
        assertTrue(record.frames.any { it.startsWith("Caused by: java.lang.IllegalStateException") })
        val line = record.toLine()
        assertEquals(11, line.split('\t').size)
        val restored = OeaFaultRecord.parse(line)
        assertNotNull(restored)
        assertEquals(record.message, restored!!.message)
        assertEquals(record.frames, restored.frames)
        assertTrue(restored.body().contains("Caused by: java.lang.IllegalStateException"))
    }

    @Test
    fun pocketGuestRoundTripSeparatesOriginFromHomeObserver() {
        val record = OeaFaultRecord.of(
            kind = ThreadKind.POCKET_GUEST,
            thread = Thread("guest-binder"),
            subsystem = "pocket:r1:process",
            error = IllegalStateException("[SIGNALED status=9 phase=after-first-frame] guest ended"),
            action = FaultAction.CONTAIN,
            reason = "guest origin; observed and contained by main (com.oea.launcher) with a fallback",
            repeats = 1,
            process = "com.oea.launcher:pocket0(pid 426)"
        )
        val line = record.toLine()
        assertEquals(11, line.split('\t').size)
        val restored = OeaFaultRecord.parse(line)!!
        val header = restored.body().lineSequence().first()
        assertTrue(header, header.contains("guest-binder"))
        assertTrue(header, header.contains("pocket_guest"))
        assertTrue(header, header.contains("com.oea.launcher:pocket0(pid 426)"))
        assertFalse(header, header.contains("main_home"))
        assertTrue(restored.body().contains("observed and contained by main"))
    }

    @Test
    fun nativeTombstoneFrameRendersAsNativeEvidenceWithoutFakeJavaLineNumber() {
        val nativeLine = "#00 pc 00001234 /data/app/example/libvendor.so (vendor_entry+0x18)"
        val error = RuntimeException("native guest death").apply {
            stackTrace = arrayOf(
                StackTraceElement("PocketGuestNative", nativeLine, "native-tombstone", -1)
            )
        }
        val record = OeaFaultRecord.of(
            kind = ThreadKind.POCKET_GUEST,
            thread = Thread("vendor.native"),
            subsystem = "pocket:r1:process",
            error = error,
            action = FaultAction.CONTAIN,
            reason = "guest origin",
            repeats = 1,
            process = "com.oea.launcher:pocket0(pid 20981)"
        )
        assertTrue(record.body(), record.body().contains(nativeLine))
        assertFalse(record.body().contains("PocketGuestNative.#00"))
        assertFalse(record.body().contains("vendor_entry+0x18)(-1)"))
    }
    @Test
    fun guestDetailsSurvivePersistentRoundTrip() {
        val message = "guest failure " + "x".repeat(700)
        val frames = (0 until 24).map { "frame$it(Source.kt:$it)" }
        val record = OeaFaultRecord.of(
            ThreadKind.POCKET_GUEST, Thread.currentThread(), "pocket:r1:load",
            IllegalStateException("wrapper"), FaultAction.CONTAIN, "guest origin", 1, "guest"
        ).copy(errorClass = "example.GuestError", message = message, frames = frames)
        val restored = OeaFaultRecord.parse(record.toLine())!!
        assertEquals(message, restored.message)
        assertEquals(frames, restored.frames)
        assertEquals("example.GuestError", restored.errorClass)
    }

}
