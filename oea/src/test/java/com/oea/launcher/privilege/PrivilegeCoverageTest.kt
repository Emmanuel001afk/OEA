package com.oea.launcher.privilege

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A static guard for the defect that reached CI twice.
 *
 * Adding enum values to `Privilege` broke three `when` blocks in two releases.
 * Kotlin only reports a non-exhaustive `when` when it is used as an *expression*;
 * a `when` used as a statement compiles clean and silently does nothing for the new
 * member. That is how `pageFor()` shipped returning null for four privileges.
 *
 * The compiler is still the authority — this only asserts the things the compiler
 * cannot see: that the cross-app set matches the enum, and that nothing has been
 * added to the enum without being categorised.
 */
class PrivilegeCoverageTest {

    @Test fun everyCrossAppPrivilegeIsInTheSet() {
        // CROSS_APP is what apply() and selfGrantable() branch on. A cross-app
        // privilege missing from it would fall through to "no command can do it",
        // which is false, or be treated as grantable, which is worse.
        assertEquals(4, CROSS_APP.size)
        assertTrue(Privilege.OTHER_APP_ACCESSIBILITY in CROSS_APP)
        assertTrue(Privilege.OTHER_APP_OVERLAY in CROSS_APP)
        assertTrue(Privilege.OTHER_APP_PERMISSION in CROSS_APP)
        assertTrue(Privilege.PRIVILEGED_WRITE in CROSS_APP)
    }

    @Test fun noOeaOwnPrivilegeIsInTheCrossAppSet() {
        // A cross-app entry in CROSS_APP is refused by apply(), so putting an
        // own-privilege there would quietly disable its Fix button.
        val own = Privilege.entries.filterNot { it in CROSS_APP }
        assertEquals(Privilege.entries.size - 4, own.size)
        assertTrue(Privilege.ACCESSIBILITY !in CROSS_APP)
        assertTrue(Privilege.OVERLAY !in CROSS_APP)
        assertTrue(Privilege.ROOT !in CROSS_APP)
    }

    @Test fun theEnumSizeIsPinned() {
        // A deliberate tripwire. Adding a privilege is fine; adding one without
        // checking every `when` over Privilege is what broke. Update this number in
        // the same commit as the new entry, having looked at each `when`.
        assertEquals("privilege count changed: audit every `when (privilege)`", 19, Privilege.entries.size)
    }
}
