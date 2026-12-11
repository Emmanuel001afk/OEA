package com.oea.launcher.multitask.projection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The shell launch route's command builder.
 *
 * The route exists because the shell uid holds INTERNAL_SYSTEM_WINDOW and an
 * ordinary app uid does not, which is the whole difference between a third-party
 * activity reaching a private display and the SecurityException the user
 * photographed. It is also the one place OEA hands a caller-supplied string to a
 * shell, so the boundary is pinned here: a component name is a dotted identifier
 * and nothing else ever reaches `am start`.
 */
class OeaShellDisplayLaunchTest {

    // ------------------------------------------------------------------ the happy path

    @Test fun aPlainComponentBecomesTheExactCommand() {
        assertEquals(
            "am start --user 0 --display 7 -n com.whatsapp/com.whatsapp.Main",
            OeaShellDisplayLaunch.commandFor(7, "com.whatsapp", "com.whatsapp.Main")
        )
    }

    @Test fun aNonZeroDisplayIdIsRequired() {
        assertNull(OeaShellDisplayLaunch.commandFor(0, "com.whatsapp", "com.whatsapp.Main"))
        assertNull(OeaShellDisplayLaunch.commandFor(-3, "com.whatsapp", "com.whatsapp.Main"))
    }

    // ------------------------------------------------------------------ the injection boundary

    @Test fun aSecondCommandCannotBeAppendedToThePackage() {
        assertNull(OeaShellDisplayLaunch.commandFor(7, "com.whatsapp;reboot", "com.whatsapp.Main"))
    }

    @Test fun aSubshellCannotBeAppendedToTheClass() {
        assertNull(
            OeaShellDisplayLaunch.commandFor(7, "com.whatsapp", "com.whatsapp.Main$(id)")
        )
    }

    @Test fun spacesAreRefusedInBothParts() {
        assertNull(OeaShellDisplayLaunch.commandFor(7, "com.whats app", "com.whatsapp.Main"))
        assertNull(OeaShellDisplayLaunch.commandFor(7, "com.whatsapp", "com.whats app.Main"))
    }

    @Test fun quotesAndBackticksAreRefused() {
        assertNull(OeaShellDisplayLaunch.commandFor(7, "com.whatsapp\"x", "com.whatsapp.Main"))
        assertNull(OeaShellDisplayLaunch.commandFor(7, "com.whatsapp", "com.whatsapp.`id`"))
    }

    @Test fun slashesAndRedirectionsAreRefused() {
        assertNull(OeaShellDisplayLaunch.commandFor(7, "com/whatsapp", "com.whatsapp.Main"))
        assertNull(OeaShellDisplayLaunch.commandFor(7, "com.whatsapp", "com.whatsapp.Main>x"))
    }

    @Test fun anUndottedNameIsRefused() {
        assertNull(OeaShellDisplayLaunch.commandFor(7, "whatsapp", "com.whatsapp.Main"))
        assertNull(OeaShellDisplayLaunch.commandFor(7, "com.whatsapp", "Main"))
    }

    @Test fun anEmptyPartIsRefused() {
        assertNull(OeaShellDisplayLaunch.commandFor(7, "", "com.whatsapp.Main"))
        assertNull(OeaShellDisplayLaunch.commandFor(7, "com.whatsapp", ""))
    }
}
