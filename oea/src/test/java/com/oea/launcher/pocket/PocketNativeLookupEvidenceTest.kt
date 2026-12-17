package com.oea.launcher.pocket

import org.junit.Assert.*
import org.junit.Test

class PocketNativeLookupEvidenceTest {
    @Test fun boundedAndClearAboutWhatWasObserved() {
        val id = "evidence-test"
        try {
            PocketNativeLookupEvidence.start(id, "processBits=64 splits=base")
            repeat(7) { PocketNativeLookupEvidence.lookup(id, "lib$it", "source-path") }
            val lines = PocketNativeLookupEvidence.lines(id)
            assertTrue(lines[0].contains("processBits=64"))
            assertTrue(lines[1].contains("does not prove loading or JNI registration"))
            assertFalse(lines[1].contains("lib0="))
            assertTrue(lines[1].contains("lib6=source-path"))
            PocketNativeLookupEvidence.lookup(id, "/private/user/file", "lookup-error")
            assertTrue(PocketNativeLookupEvidence.lines(id)[1].contains("<redacted>=lookup-error"))
            assertFalse(PocketNativeLookupEvidence.lines(id)[1].contains("/private"))
        } finally { PocketNativeLookupEvidence.clear(id) }
    }

    @Test fun missingEvidenceIsExplicit() {
        assertTrue(PocketNativeLookupEvidence.lines("nonexistent-test-id")[0].contains("unavailable"))
    }
}
