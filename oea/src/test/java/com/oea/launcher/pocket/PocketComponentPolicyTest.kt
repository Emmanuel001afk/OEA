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
    fun installedLauncherReplacesStaleHistoryButLookupFailurePreservesIt() {
        assertEquals(
            "com.ebay.mobile.new.LaunchActivity",
            PocketComponentPolicy.reconciledClassName(
                "com.ebay.mobile", "com.ebay.mobile.MainActivity", ".new.LaunchActivity"
            )
        )
        assertEquals(
            "com.ebay.mobile.MainActivity",
            PocketComponentPolicy.reconciledClassName(
                "com.ebay.mobile", "com.ebay.mobile.MainActivity", null
            )
        )
        assertEquals(
            "com.ebay.mobile.MainActivity",
            PocketComponentPolicy.reconciledClassName(
                "com.ebay.mobile", "com.ebay.mobile.MainActivity", "  "
            )
        )
        assertEquals(
            "com.aem.store.MainActivity",
            PocketComponentPolicy.reconciledClassName("com.aem.store", "", ".MainActivity")
        )
    }

    @Test
    fun aStartupProviderAlwaysCarriesANonEmptyAuthority() {
        // androidx's FileProvider does `info.authority.split(";")[0]` in
        // attachInfo. A ProviderInfo built without an authority threw
        // NullPointerException and killed AEM Store before its
        // Application.onCreate ran, so the fallback must never be null or blank.
        assertEquals(
            "com.example.app.files",
            PocketProviderAuthority.forProvider(
                "com.example.app.files", "com.example.app", "com.example.app.Files"
            )
        )
        // A manifest may declare several; Android uses the first.
        assertEquals(
            "com.example.app.files",
            PocketProviderAuthority.forProvider(
                "com.example.app.files;com.example.app.legacy", "com.example.app", "com.example.app.Files"
            )
        )
        // Missing or blank: the class name is the last resort, and never blank
        // because a provider with a blank class never starts.
        listOf(null, "", "   ").forEach { missing ->
            assertEquals(
                "com.example.app.Files",
                PocketProviderAuthority.forProvider(missing, "com.example.app", "com.example.app.Files")
            )
        }
    }

    @Test
    fun aVendorAppThatThrowsInItsOwnOnCreateIsNotReportedAsAPocketFault() {
        // Infinite's Clock: NPE inside com.transsion.deskclock.DeskClock.onCreate,
        // no OEA frame anywhere in the trace.
        val clockFrames = listOf(
            "e1.i.j",
            "com.transsion.deskclock.DeskClock.Z",
            "com.transsion.deskclock.DeskClock.onCreate",
            "android.app.Activity.performCreate"
        )
        assertTrue(
            PocketGuestFailureGuidance.isAppInternalCrash(
                "com.transsion.deskclock",
                "java.lang.NullPointerException",
                // The $ is escaped: 'e1.i$a' would start a template reference.
                "Attempt to invoke virtual method 'e1.i\$a e1.g.b()' on a null object reference",
                clockFrames
            )
        )
        val said = PocketGuestFailureGuidance.sentence("Clock", "com.transsion.deskclock")
        assertTrue(said.contains("inside the app"))
        assertTrue(said.contains("not a Pocket startup fault"))
    }

    @Test
    fun anOeaFaultOrANonVendorAppKeepsTheDiagnosticMessage() {
        val ours = listOf("com.oea.launcher.pocket.PocketActivityStack.attach", "android.app.Activity.performCreate")
        assertFalse(
            PocketGuestFailureGuidance.isAppInternalCrash(
                "com.transsion.deskclock", "java.lang.NullPointerException", "x is null", ours
            )
        )
        // A Play Store crash is still worth diagnosing, not excusing.
        assertFalse(
            PocketGuestFailureGuidance.isAppInternalCrash(
                "com.android.vending", "java.lang.NullPointerException", "x is null",
                listOf("com.android.vending.Foo.bar")
            )
        )
        assertFalse(
            PocketGuestFailureGuidance.isAppInternalCrash(
                "com.transsion.deskclock", "java.lang.IllegalStateException", "boom",
                listOf("com.transsion.deskclock.DeskClock.onCreate")
            )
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
