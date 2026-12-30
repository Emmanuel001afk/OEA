package com.oea.launcher.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Startup-recovery rules: identity-rejection answers and native-load retries. */
class PocketStartupRecoveryTest {

    @Test
    fun identityRejectionsAreRecognised() {
        assertTrue(
            PocketPackageManagerPolicy.isIdentityRejection(
                SecurityException("Caller uid 10476 does not own package com.mtv.sai")
            )
        )
        assertTrue(
            PocketPackageManagerPolicy.isIdentityRejection(
                SecurityException(
                    "Attempt to change component state; pid=10947, uid=10476, " +
                        "component=ComponentInfo{com.google.android.apps.bard/…}"
                )
            )
        )
        assertTrue(
            PocketPackageManagerPolicy.isIdentityRejection(
                SecurityException("Notification not owned by uid 10476")
            )
        )
        assertFalse(
            PocketPackageManagerPolicy.isIdentityRejection(
                SecurityException("Permission denial: not allowed to install packages")
            )
        )
        assertFalse(PocketPackageManagerPolicy.isIdentityRejection(SecurityException()))
    }

    @Test
    fun emptyValuesMatchReturnTypes() {
        assertEquals(false, PocketPackageManagerPolicy.emptyValue(java.lang.Boolean.TYPE))
        assertEquals(0, PocketPackageManagerPolicy.emptyValue(java.lang.Integer.TYPE))
        assertEquals(0L, PocketPackageManagerPolicy.emptyValue(java.lang.Long.TYPE))
        assertNull(PocketPackageManagerPolicy.emptyValue(Void.TYPE))
        assertNull(PocketPackageManagerPolicy.emptyValue(String::class.java))
    }

    @Test
    fun nativeLoadRetryBudgetIsBounded() {
        assertEquals(500L, nativeLoadRetryDelayMs(0))
        assertEquals(1_000L, nativeLoadRetryDelayMs(1))
        assertEquals(1_500L, nativeLoadRetryDelayMs(2))
        assertEquals(2_500L, nativeLoadRetryDelayMs(3))
        assertNull(nativeLoadRetryDelayMs(4))
        assertNull(nativeLoadRetryDelayMs(-1))
    }
}
