package com.oea.launcher.fault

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
}
