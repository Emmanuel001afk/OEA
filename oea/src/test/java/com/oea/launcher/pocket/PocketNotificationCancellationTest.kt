package com.oea.launcher.pocket

import org.junit.Assert.*
import org.junit.Test

class PocketNotificationCancellationTest {
    @Test fun onlyGuestVoidCancellationsAreSuppressed() {
        val guest = "org.example.guest"
        assertTrue(suppressPocketNotificationCancellation(guest, "cancelNotificationWithTag", guest, Void.TYPE))
        assertTrue(suppressPocketNotificationCancellation(guest, "cancelAllNotifications", guest, Void.TYPE))
        assertFalse(suppressPocketNotificationCancellation(guest, "cancelNotificationWithTag", "com.oea.launcher", Void.TYPE))
        assertFalse(suppressPocketNotificationCancellation(guest, "enqueueNotificationWithTag", guest, Void.TYPE))
        assertFalse(suppressPocketNotificationCancellation(guest, "cancelAllNotifications", guest, Boolean::class.javaPrimitiveType!!))
        assertFalse(suppressPocketNotificationCancellation("", "cancelAllNotifications", "", Void.TYPE))
    }

    @Test fun onlyIdentityRejectionsOnTheGuestsOwnPackageAreSwallowed() {
        val guest = "org.example.guest"
        val rejected = SecurityException("Package $guest is not owned by uid 10475")
        assertTrue(shouldSwallowIdentityRejection(guest, guest, rejected))
        // Not the guest's own package: not identity, rethrown as before.
        assertFalse(shouldSwallowIdentityRejection(guest, "com.other.app", rejected))
        // A non-identity failure on the guest's package keeps Android's behaviour.
        assertFalse(shouldSwallowIdentityRejection(guest, guest, IllegalStateException("boom")))
        assertFalse(shouldSwallowIdentityRejection("", "", rejected))
        assertFalse(shouldSwallowIdentityRejection(guest, null, rejected))
    }

    @Test fun swallowedCallsAnswerAsAbsence() {
        assertNull(emptyNotificationValue(Void.TYPE))
        assertNull(emptyNotificationValue(String::class.java))
        assertEquals(false, emptyNotificationValue(Boolean::class.javaPrimitiveType!!))
        assertEquals(0, emptyNotificationValue(Int::class.javaPrimitiveType!!))
        assertEquals(0L, emptyNotificationValue(Long::class.javaPrimitiveType!!))
        assertEquals(emptyList<Any>(), emptyNotificationValue(java.util.List::class.java))
    }
}
