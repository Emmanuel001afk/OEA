package com.oea.launcher.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How an app's permissions are explained.
 *
 * The screen this feeds is the one a person opens when they want to check an app by
 * hand, so the rules are pinned: dangerous access is separated from the ordinary, a
 * permission OEA does not know is still shown, and nothing on the screen calls an app
 * malicious for holding something ordinary.
 */
class OeaAppPermissionDetailTest {

    private fun facts(
        permissions: Set<String> = emptySet(),
        granted: Set<String> = permissions,
        accessibility: Boolean = false,
        accessibilityEnabled: Boolean = false,
        overlay: Boolean = false,
        admin: Boolean = false,
    ) = OeaThreatEngine.AppFacts(
        packageName = "com.example.app",
        label = "Example",
        permissions = permissions,
        grantedPermissions = granted,
        declaresAccessibility = accessibility,
        enabledAccessibility = accessibilityEnabled,
        drawsOverOtherApps = overlay,
        deviceAdmin = admin,
    )

    @Test fun theTiersAreInDangerOrder() {
        // The screen draws them in this order, so the enum order is the sort order.
        assertEquals(
            listOf("DANGEROUS", "SENSITIVE", "ACCESS"),
            OeaAppPermissionDetail.Tier.entries.map { it.name }
        )
    }

    @Test fun smsReadingIsTopTier() {
        val lines = OeaAppPermissionDetail.lines(
            facts(setOf("android.permission.READ_SMS", "android.permission.SEND_SMS"))
        )
        assertTrue(lines.all { it.tier == OeaAppPermissionDetail.Tier.DANGEROUS })
        assertTrue(lines.any { it.explanation.contains("text messages") })
    }

    @Test fun theCameraIsNotADangerousPermission() {
        // A camera app needs the camera. Calling that dangerous teaches the user to
        // ignore the tier that actually matters.
        val line = OeaAppPermissionDetail.lines(facts(setOf("android.permission.CAMERA"))).single()
        assertEquals(OeaAppPermissionDetail.Tier.SENSITIVE, line.tier)
        assertEquals("CAMERA", line.shortName)
    }

    @Test fun systemPowersAreTheirOwnTier() {
        val lines = OeaAppPermissionDetail.lines(facts(overlay = true, admin = true))
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.all { it.tier == OeaAppPermissionDetail.Tier.ACCESS })
        assertTrue(lines.any { it.shortName == "Draw over other apps" })
        assertTrue(lines.any { it.shortName == "Device administrator" })
    }

    @Test fun aDeclaredButDisabledPowersSaysSo() {
        // Accessibility declared and not switched on is a different fact from it being
        // on, and saying so is the difference between useful and alarming.
        val declared = OeaAppPermissionDetail.lines(facts(accessibility = true, accessibilityEnabled = false))
        val line = declared.single { it.shortName == "Accessibility" }
        assertFalse(line.granted)
        assertTrue(line.explanation.contains("not currently on"))

        val enabled = OeaAppPermissionDetail.lines(facts(accessibility = true, accessibilityEnabled = true))
        val on = enabled.single { it.shortName == "Accessibility" }
        assertTrue(on.granted)
        assertFalse(on.explanation.contains("not currently on"))
    }

    @Test fun anUnknownPermissionIsStillShown() {
        // Dropping what OEA does not recognise would make the list look shorter than
        // the truth, which is the worst thing this screen could do.
        val lines = OeaAppPermissionDetail.lines(
            facts(setOf("com.vendor.permission.SOMETHING_NEW"))
        )
        val line = lines.single()
        assertEquals("SOMETHING_NEW", line.shortName)
        assertEquals("SOMETHING_NEW", line.explanation)
    }

    @Test fun aPermissionThatIsOnlyDeclaredIsMarkedAsSuch() {
        val lines = OeaAppPermissionDetail.lines(
            facts(
                permissions = setOf("android.permission.READ_SMS"),
                granted = emptySet()
            )
        )
        assertFalse(lines.single().granted)
    }

    @Test fun theSortIsStableAndDangerousFirst() {
        val lines = OeaAppPermissionDetail.lines(
            facts(
                setOf(
                    "android.permission.CAMERA",
                    "android.permission.READ_SMS",
                    "android.permission.REQUEST_INSTALL_PACKAGES",
                ),
                overlay = true,
            )
        )
        val order = lines.map { it.tier }
        assertEquals(order.sorted(), order)
        // Both dangerous entries come before the camera.
        assertTrue(lines.indexOfFirst { it.shortName == "CAMERA" } >
            lines.indexOfLast { it.tier == OeaAppPermissionDetail.Tier.DANGEROUS })
    }

    @Test fun countsAddUpToTheNumberOfLines() {
        val lines = OeaAppPermissionDetail.lines(
            facts(setOf("android.permission.CAMERA", "android.permission.READ_SMS"), overlay = true)
        )
        val counts = OeaAppPermissionDetail.counts(lines)
        assertEquals(lines.size, counts.values.sum())
    }

    @Test fun anAppWithNoPermissionsSaysSoRatherThanShowingAnEmptyList() {
        val lines = OeaAppPermissionDetail.lines(facts(emptySet()))
        assertTrue(lines.isEmpty())
        assertTrue(OeaAppPermissionDetail.summary(0).contains("asks for no permissions"))
    }

    @Test fun theSummaryNeverCallsAPermissionAFinding() {
        // The one claim this screen must not make: holding a permission is not evidence.
        val summary = OeaAppPermissionDetail.summary(4)
        assertTrue(summary.contains("not evidence"))
        assertFalse(summary.contains("malicious"))
        assertFalse(summary.contains("safe"))
    }

    @Test fun theShortNameIsTheLastSegment() {
        assertEquals("READ_CALENDAR", OeaAppPermissionDetail.shortName("android.permission.READ_CALENDAR"))
        assertEquals("SOMETHING", OeaAppPermissionDetail.shortName("SOMETHING"))
    }
}
