package com.oea.launcher.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PocketClientPolicyTest {
    @Test
    fun frameworkAndControllerBridgesFollowTheirIntroducingSdks() {
        assertFalse(requiresHiddenApiBridge(26))
        assertFalse(requiresHiddenApiBridge(27))
        assertTrue(requiresHiddenApiBridge(28))
        assertTrue(requiresHiddenApiBridge(36))

        assertFalse(requiresActivityClientBridge(26))
        assertFalse(requiresActivityClientBridge(30))
        assertTrue(requiresActivityClientBridge(31))
        assertTrue(requiresActivityClientBridge(36))
    }

    @Test
    fun everySupportedSdkSelectsTheFrameworkServiceThatOwnsFinish() {
        listOf(26, 27).forEach { sdk ->
            val targets = PocketClientBridge.targetsFor(sdk)
            assertTrue(targets.single().ownerClass == "android.app.ActivityManagerNative")
            assertTrue(targets.single().singletonField == "gDefault")
        }
        assertTrue(
            PocketClientBridge.targetsFor(28).single().ownerClass == "android.app.ActivityManager"
        )
        listOf(29, 30).forEach { sdk ->
            assertTrue(
                PocketClientBridge.targetsFor(sdk).single().ownerClass ==
                    "android.app.ActivityTaskManager"
            )
        }
        listOf(31, 34, 36).forEach { sdk ->
            val targets = PocketClientBridge.targetsFor(sdk)
            assertTrue(targets.map { it.ownerClass } == listOf(
                "android.app.ActivityClient", "android.app.ActivityTaskManager"
            ))
            assertTrue(targets.first().hasKnownInstanceCache)
        }
    }

    @Test
    fun exemptedReflectionDoesNotDependOnTheRawArtFieldWalker() {
        var fallbackCalls = 0
        val field = platformReflectionFirst(
            platform = { SingletonShape::class.java.getDeclaredField("mInstance") },
            artFallback = {
                fallbackCalls++
                throw NoSuchFieldException("android.util.Singleton.mInstance")
            }
        )
        assertEquals("mInstance", field.name)
        assertEquals(0, fallbackCalls)
    }

    @Test
    fun rawArtLookupIsOnlyAFallbackAndRetainsThePlatformFailure() {
        val platformFailure = NoSuchFieldException("filtered by platform")
        val expected = Any()
        val fallback = platformReflectionFirst<Any>(
            platform = { throw platformFailure },
            artFallback = { expected }
        )
        assertSame(expected, fallback)

        val artFailure = NoSuchFieldException("android.util.Singleton.mInstance")
        try {
            platformReflectionFirst<Any>(
                platform = { throw platformFailure },
                artFallback = { throw artFailure }
            )
            fail("Both failed reflection paths must report failure")
        } catch (error: NoSuchFieldException) {
            assertSame(artFailure, error)
            assertTrue(platformFailure in error.suppressed)
        }
    }

    @Test
    fun bridgeFailurePreservesTheReflectionFaultAndAddsTheAndroidBoundary() {
        val cause = NoSuchFieldException("android.util.Singleton.mInstance")
        val failure = activityClientBridgeFailure(31, cause)
        assertSame(cause, failure)
        assertTrue(failure.suppressed.any {
            it.message == "Android API 31 Activity client bridge could not be prepared"
        })
        assertEquals(
            "Android API 31 Activity client bridge could not be prepared",
            activityClientBridgeFailure(31, null).message
        )
    }

    @Test
    fun ordinaryFinishPopsOnlyOneEntryButTaskAndAffinityFinishesCloseTheStack() {
        assertFalse(pocketFinishClosesStack(0, affinity = false))
        assertTrue(pocketFinishClosesStack(0, affinity = true))
        assertTrue(pocketFinishClosesStack(1, affinity = false)) // finishAndRemoveTask
        assertTrue(pocketFinishClosesStack(2, affinity = false)) // legacy finish(finishTask)
    }

    private class SingletonShape {
        @Suppress("unused")
        private var mInstance: Any? = null
    }
}
