package com.oea.launcher.pocket

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketGuestFailureGuidanceTest {
    private val spotify = "The process name com.oea.launcher:pocket0 is not allowed to start"
    private val whatsapp = "Permission Denial: getIntentSender() from pid=31784, uid=10477, " +
        "(need uid=10204) is not allowed to send as package com.whatsapp"

    @Test
    fun spotifyProcessAssertionIsAnIdentityBoundaryNotAnAppBug() {
        assertTrue(PocketGuestFailureGuidance.isProcessNameRejection("java.lang.AssertionError", spotify))
        assertTrue(PocketGuestFailureGuidance.isIdentityBoundaryFailure(
            "java.lang.AssertionError", spotify, "com.spotify.music"
        ))
        assertNotNull(PocketGuestFailureGuidance.identityBoundarySentence(
            "Spotify", "com.spotify.music", "java.lang.AssertionError", spotify
        ))
    }

    @Test
    fun pendingIntentRejectionMustNameTheGuestsOwnPackage() {
        assertTrue(PocketGuestFailureGuidance.isPendingIntentUidRejection(
            "java.lang.SecurityException", whatsapp, "com.whatsapp"
        ))
        assertFalse(PocketGuestFailureGuidance.isPendingIntentUidRejection(
            "java.lang.SecurityException", whatsapp, "com.spotify.music"
        ))
        assertFalse(PocketGuestFailureGuidance.isIdentityBoundaryFailure(
            "java.lang.SecurityException", whatsapp, "com.spotify.music"
        ))
    }

    @Test
    fun genericFailuresKeepNormalRetryGuidance() {
        assertFalse(PocketGuestFailureGuidance.isIdentityBoundaryFailure(
            "java.lang.AssertionError", "unexpected assertion", "com.spotify.music"
        ))
        assertFalse(PocketGuestFailureGuidance.isIdentityBoundaryFailure(
            "java.lang.SecurityException", "Permission Denial: another operation", "com.whatsapp"
        ))
        assertNull(PocketGuestFailureGuidance.identityBoundarySentence(
            "App", "com.example.app", "java.lang.SecurityException", "Permission Denial"
        ))
    }
}
