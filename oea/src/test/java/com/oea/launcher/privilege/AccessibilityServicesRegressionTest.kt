package com.oea.launcher.privilege

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regressions found by auditing the shipped code, not by reading the spec.
 *
 * Each test states the behaviour that was broken and now is not.
 */
class AccessibilityServicesRegressionTest {

    // ---------------------------------------------------------------- shell safety

    /**
     * A component list must never be sent to a shell as a bare word.
     *
     * `settings put secure <key> <value>` is split on whitespace by the shell, so a
     * value containing a space is silently truncated. The empty list is the case that
     * bites: disabling the last enabled service produces an empty string, and
     * `settings put secure enabled_accessibility_services ` with nothing after it is a
     * *usage error* — so the write failed and the service stayed switched on while
     * OEA reported it removed.
     */
    @Test fun anEmptyListIsQuotedSoTheCommandStillParses() {
        val command = OeaAccessibilityServices.disableCommand("")
        assertEquals(
            "settings put secure enabled_accessibility_services ''",
            command
        )
        // The unquoted form is a usage error, which is what shipped.
        assertFalse(command.endsWith(" "))
    }

    @Test fun aNormalListIsNotQuoted() {
        // Quoting a plain list would change what the setting holds on some builds,
        // so the fix must be limited to the value that needs it.
        assertEquals(
            "settings put secure enabled_accessibility_services com.a/.B",
            OeaAccessibilityServices.disableCommand("com.a/.B")
        )
    }

    @Test fun enableStillWritesBothKeysForAnEmptyList() {
        assertEquals(
            "settings put secure enabled_accessibility_services '' && " +
                "settings put secure accessibility_enabled 1",
            OeaAccessibilityServices.enableCommand("")
        )
    }

    // ------------------------------------------------------------ the merge audit

    /**
     * Appending switches on accessibility; it does not turn it *off*.
     *
     * This is the one that would have hurt: enabling a second service produced
     * exactly the same list, `append` returned the existing entries unchanged, and
     * the caller wrote the list without `accessibility_enabled 1` — so a phone whose
     * accessibility master switch was off stayed off while OEA said the service was
     * enabled.
     */
    @Test fun aNoOpAppendIsDetectedSoTheFlagIsStillWritten() {
        val current = "com.a/.One"
        val after = OeaAccessibilityServices.append(current, "com.a/com.a.One")
        assertEquals(current, after)
        assertTrue("the caller must know nothing changed", OeaAccessibilityServices.appendChanged(current, "com.a/com.a.One").not())
        assertTrue("a real add must report a change", OeaAccessibilityServices.appendChanged(current, "com.b/.Two"))
    }

    @Test fun theNeedsRefreshPredicateDrivesTheFlagWrite() {
        // Accessibility is switched on by OEA only when it was off, or when nothing
        // was actually added but the master switch is off.
        assertTrue(OeaAccessibilityServices.shouldSetEnabledFlag("0", changed = true))
        assertTrue(OeaAccessibilityServices.shouldSetEnabledFlag("0", changed = false))
        // Already on: writing 1 again is harmless but pointless, and on some builds
        // re-writing the flag re-binds every service, which drops live sessions.
        assertFalse(OeaAccessibilityServices.shouldSetEnabledFlag("1", changed = true))
        assertFalse(OeaAccessibilityServices.shouldSetEnabledFlag("1", changed = false))
    }
}
