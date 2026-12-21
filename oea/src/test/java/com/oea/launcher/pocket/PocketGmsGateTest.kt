package com.oea.launcher.pocket

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketGmsGateTest {
    @Test
    fun gmsPackageIsRecognised() {
        assertTrue(PocketGmsGate.isGmsPackage("com.google.android.gms"))
        assertFalse(PocketGmsGate.isGmsPackage("com.google.android.gsf"))
        assertFalse(PocketGmsGate.isGmsPackage("com.zhiliaoapp.musically"))
        assertFalse(PocketGmsGate.isGmsPackage(null))
        assertFalse(PocketGmsGate.isGmsPackage(""))
    }

    @Test
    fun anyOfTheThreeIntentSurfacesTargetsGms() {
        assertTrue(
            PocketGmsGate.isGmsService("com.google.android.gms", null, null)
        )
        assertTrue(
            PocketGmsGate.isGmsService(null, "com.google.android.gms", null)
        )
        assertTrue(
            PocketGmsGate.isGmsService(null, null, "com.google.android.gms")
        )
    }

    @Test
    fun ordinaryServiceIntentsPassThrough() {
        assertFalse(
            PocketGmsGate.isGmsService(
                "com.whatsapp",
                "com.whatsapp",
                "com.whatsapp"
            )
        )
        assertFalse(PocketGmsGate.isGmsService(null, null, null))
    }
}
