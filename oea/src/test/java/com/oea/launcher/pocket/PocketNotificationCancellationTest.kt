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
}
