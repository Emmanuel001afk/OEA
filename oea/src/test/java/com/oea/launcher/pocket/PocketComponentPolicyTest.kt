package com.oea.launcher.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketComponentPolicyTest {
    @Test
    fun chromeLauncherAliasRemainsOnIntentButTargetClassIsInstantiated() {
        val target = PocketComponentPolicy.launchTarget(
            packageName = "com.android.chrome",
            requested = "com.google.android.apps.chrome.Main",
            targetActivity = "org.chromium.chrome.browser.ChromeTabbedActivity"
        )
        assertEquals("com.google.android.apps.chrome.Main", target.requestedClassName)
        assertEquals("org.chromium.chrome.browser.ChromeTabbedActivity", target.instanceClassName)
    }

    @Test
    fun realActivitiesAndRelativeManifestNamesResolveNormally() {
        assertEquals(
            "com.example.app.MainActivity",
            PocketComponentPolicy.launchTarget("com.example.app", ".MainActivity").instanceClassName
        )
        assertEquals("com.example.app.Start", PocketComponentPolicy.className("com.example.app", "Start"))
        assertEquals(
            "other.pkg.Activity",
            PocketComponentPolicy.className("com.example.app", "other.pkg.Activity")
        )
    }

    @Test
    fun onlyEnabledMainProcessProvidersRunInsideThePocket() {
        val main = PocketStartupPolicy.ProviderContract(
            packageName = "com.example.app",
            className = "androidx.startup.InitializationProvider",
            processName = null,
            enabled = true,
            applicationEnabled = true
        )
        assertTrue(PocketStartupPolicy.shouldStartInMainProcess(main, "com.example.app"))
        assertTrue(
            PocketStartupPolicy.shouldStartInMainProcess(
                main.copy(processName = "com.example.app"), "com.example.app"
            )
        )
        assertFalse(
            PocketStartupPolicy.shouldStartInMainProcess(
                main.copy(processName = "com.example.app:push"), "com.example.app"
            )
        )
        assertFalse(
            PocketStartupPolicy.shouldStartInMainProcess(
                main.copy(processName = "com.example.remote"), "com.example.app"
            )
        )
        assertFalse(
            PocketStartupPolicy.shouldStartInMainProcess(main.copy(enabled = false), "com.example.app")
        )
        assertFalse(
            PocketStartupPolicy.shouldStartInMainProcess(
                main.copy(applicationEnabled = false), "com.example.app"
            )
        )
        assertFalse(
            PocketStartupPolicy.shouldStartInMainProcess(
                main.copy(multiprocess = true), "com.example.app"
            )
        )
    }
}
