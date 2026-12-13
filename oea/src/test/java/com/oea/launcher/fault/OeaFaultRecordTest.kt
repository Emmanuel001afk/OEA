package com.oea.launcher.fault

import org.junit.Assert.assertEquals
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
}
