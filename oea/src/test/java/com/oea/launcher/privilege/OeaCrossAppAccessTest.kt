package com.oea.launcher.privilege

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-app access is the one place OEA writes another app's state, so the parsing
 * and the merge matter more than the plumbing: a wrong merge silently switches off
 * TalkBack, and a wrong comparison reports a repair that never happened.
 */
class OeaCrossAppAccessTest {

    // ------------------------------------------------------- reading the setting

    @Test fun emptyAndBlankSettingsParseToNothing() {
        assertTrue(OeaAccessibilityServices.parse(null).isEmpty())
        assertTrue(OeaAccessibilityServices.parse("").isEmpty())
        assertTrue(OeaAccessibilityServices.parse("   ").isEmpty())
        assertTrue(OeaAccessibilityServices.parse(":::").isEmpty())
    }

    @Test fun aColonSeparatedListSplitsIntoComponents() {
        val list = OeaAccessibilityServices.parse(
            "com.oea.launcher/.OeaAccessibility:com.other.app/com.other.app.Svc"
        )
        assertEquals(2, list.size)
        assertEquals("com.oea.launcher/.OeaAccessibility", list[0])
        assertEquals("com.other.app/com.other.app.Svc", list[1])
    }

    @Test fun malformedEntriesAreDroppedRatherThanKept() {
        // A repair must never write back something it could not read.
        val list = OeaAccessibilityServices.parse("com.good.app/.Svc:nonsense:com.bad/: /x:com.ok.app/.Svc2")
        assertEquals(listOf("com.good.app/.Svc", "com.ok.app/.Svc2"), list)
    }

    @Test fun duplicatesCollapseRegardlessOfSpelling() {
        val list = OeaAccessibilityServices.parse(
            "com.app/.Svc:com.app/com.app.Svc"
        )
        assertEquals(1, list.size)
    }

    // ------------------------------------------------------ comparing spellings

    @Test fun shortAndLongSpellingsNameTheSameService() {
        assertTrue(OeaAccessibilityServices.sameComponent("com.a/.B", "com.a/com.a.B"))
        assertTrue(OeaAccessibilityServices.sameComponent("com.a/com.a.B", "com.a/.B"))
        assertEquals("com.a/com.a.B", OeaAccessibilityServices.normalise("com.a/.B"))
        assertEquals("com.a/com.a.B", OeaAccessibilityServices.normalise("com.a/com.a.B"))
    }

    @Test fun differentServicesAreNotConfused() {
        assertFalse(OeaAccessibilityServices.sameComponent("com.a/.B", "com.a/.C"))
        assertFalse(OeaAccessibilityServices.sameComponent("com.a/.B", "com.b/.B"))
    }

    @Test fun aLeadingDotIsShorthandNotPartOfTheClassName() {
        // ".B" means com.a.B; it does not mean a class literally named ".B".
        assertEquals("com.a/com.a.B", OeaAccessibilityServices.normalise("com.a/.B"))
    }

    // ------------------------------------------------------------- the merge

    @Test fun appendingKeepsEveryExistingEntry() {
        val before = "com.talkback/.TalkBackService:com.oea.launcher/.OeaAccessibility"
        val after = OeaAccessibilityServices.append(before, "com.other/.TheirService")
        val parts = after.split(':')
        assertEquals(3, parts.size)
        // Order is preserved and existing entries are written back untouched.
        assertEquals("com.talkback/.TalkBackService", parts[0])
        assertEquals("com.oea.launcher/.OeaAccessibility", parts[1])
        assertEquals("com.other/.TheirService", parts[2])
    }

    @Test fun appendingAnAlreadyEnabledServiceChangesNothing() {
        val before = "com.other/.TheirService"
        assertEquals(before, OeaAccessibilityServices.append(before, "com.other/com.other.TheirService"))
    }

    @Test fun appendingToAnEmptySettingStartsTheList() {
        assertEquals("com.other/.TheirService", OeaAccessibilityServices.append("", "com.other/.TheirService"))
        assertEquals("com.other/.TheirService", OeaAccessibilityServices.append(null, "com.other/.TheirService"))
    }

    @Test fun removingTakesOnlyTheNamedService() {
        val before = "com.a/.One:com.b/.Two:com.c/.Three"
        assertEquals("com.a/.One:com.c/.Three", OeaAccessibilityServices.remove(before, "com.b/.Two"))
        assertEquals("com.a/.One:com.c/.Three", OeaAccessibilityServices.remove(before, "com.b/com.b.Two"))
    }

    @Test fun removingTheLastServiceLeavesAnEmptyString() {
        assertEquals("", OeaAccessibilityServices.remove("com.a/.One", "com.a/.One"))
        assertEquals("", OeaAccessibilityServices.remove("", "com.a/.One"))
    }

    @Test fun containsSeesEitherSpelling() {
        val current = "com.a/.One"
        assertTrue(OeaAccessibilityServices.contains(current, "com.a/com.a.One"))
        assertFalse(OeaAccessibilityServices.contains(current, "com.a/.Two"))
    }

    // ------------------------------------------------------------- the commands

    @Test fun enablingWritesTheListAndSwitchesAccessibilityOn() {
        // Both writes, one command: the list alone does nothing unless accessibility
        // is on, and a partial apply would leave the phone half-configured.
        assertEquals(
            "settings put secure enabled_accessibility_services com.a/.One && " +
                "settings put secure accessibility_enabled 1",
            OeaAccessibilityServices.enableCommand("com.a/.One")
        )
    }

    @Test fun disablingWritesOnlyTheList() {
        // Android's own Settings leaves accessibility_enabled at 1 with an empty list.
        assertEquals(
            "settings put secure enabled_accessibility_services com.a/.One",
            OeaAccessibilityServices.disableCommand("com.a/.One")
        )
    }

    // ------------------------------------------------------ flattening a service

    @Test fun aServiceInTheAppPackageFlattensToTheShortForm() {
        val s = OeaAccessibilityServices.Service("com.a", "com.a.B", "B")
        assertEquals("com.a/.B", s.flattened)
    }

    @Test fun aServiceInAnotherPackageKeepsItsFullName() {
        val s = OeaAccessibilityServices.Service("com.a", "com.b.C", "C")
        assertEquals("com.a/com.b.C", s.flattened)
    }

    @Test fun aFlattenedServiceParsesBackToItself() {
        listOf("com.a/.B", "com.a/com.b.C").forEach {
            assertTrue("$it should be well formed", OeaAccessibilityServices.isWellFormed(it))
            assertEquals(1, OeaAccessibilityServices.parse(it).size)
        }
    }

    @Test fun aLabelFallsBackToThePackageName() {
        assertEquals("com.a", OeaAccessibilityServices.Service("com.a", "com.a.B", "").display)
        assertEquals("Nice name", OeaAccessibilityServices.Service("com.a", "com.a.B", "Nice name").display)
    }

    // ------------------------------------------------------------ what is safe

    @Test fun aWellFormedPackageIsAccepted() {
        assertTrue(OeaCrossAppAccess.isSafePackage("com.other.app"))
        assertTrue(OeaCrossAppAccess.isSafePackage("com.other.app_free2"))
    }

    @Test fun shellMetacharactersAreRefused() {
        // These are the reason the allowlist can be widened at all: none of them can
        // reach a shell, because the package name is checked before the command is built.
        listOf(
            "com.other; rm -rf /", "com.other && reboot", "com.other|cat", "com.other`id`",
            "com.other\$(id)", "com.other app", "com.other/../x", "com.other\nid",
            "", "com", "a", "com..b", "-com.other"
        ).forEach {
            assertFalse("should refuse <$it>", OeaCrossAppAccess.isSafePackage(it))
        }
    }

    @Test fun theGrantableListIsAllRuntimePermissions() {
        // A `pm grant` box that could name any permission is a way to hand out camera
        // access to an unknown app; the list is narrow on purpose.
        assertTrue(OeaCrossAppAccess.GRANTABLE.all { it.startsWith("android.permission.") })
        assertEquals(OeaCrossAppAccess.GRANTABLE.size, OeaCrossAppAccess.GRANTABLE.distinct().size)
        assertFalse("WRITE_SECURE_SETTINGS is not a runtime permission",
            "android.permission.WRITE_SECURE_SETTINGS" in OeaCrossAppAccess.GRANTABLE)
    }

    @Test fun everyGrantablePermissionSurvivesTheShellNameCheck() {
        OeaCrossAppAccess.GRANTABLE.forEach {
            assertTrue("$it is not a plain dotted permission name",
                it.matches(Regex("android\\.permission\\.[A-Z0-9_]+")))
        }
    }

    // -------------------------------------------------------- what channels can

    @Test fun everyChannelThatCanWriteIsNamed() {
        assertTrue(OeaCrossAppAccess.Channel.SELF_WRITE.canWrite)
        assertTrue(OeaCrossAppAccess.Channel.WIRELESS_DEBUGGING.canWrite)
        assertTrue(OeaCrossAppAccess.Channel.ROOT.canWrite)
        // Device owner lets OEA grant itself, not another package.
        assertFalse(OeaCrossAppAccess.Channel.DEVICE_OWNER.canWrite)
        assertFalse(OeaCrossAppAccess.Channel.NONE.canWrite)
    }

    @Test fun onlyTheShellChannelsNeedASessionToStayUp() {
        // The direct write is the one path that survives a reboot or a dropped link,
        // so the screen can say which repairs keep working afterwards.
        assertFalse(OeaCrossAppAccess.Channel.SELF_WRITE.needsShell)
        assertTrue(OeaCrossAppAccess.Channel.WIRELESS_DEBUGGING.needsShell)
        assertTrue(OeaCrossAppAccess.Channel.ROOT.needsShell)
        assertFalse(OeaCrossAppAccess.Channel.NONE.needsShell)
    }

    @Test fun theDirectWriteChannelCannotRunAShellCommand() {
        // Holding WRITE_SECURE_SETTINGS lets OEA write Settings.Secure directly, but it
        // does not let OEA set another app's AppOps or run `pm grant` for it. Those rows
        // must therefore resolve to a shell channel, never to SELF_WRITE — otherwise the
        // screen reports a device refusal for something it never asked the device.
        assertFalse(OeaCrossAppAccess.Channel.SELF_WRITE.needsShell)
        assertTrue(OeaCrossAppAccess.Channel.WIRELESS_DEBUGGING.needsShell)
        assertTrue(OeaCrossAppAccess.Channel.ROOT.needsShell)
    }

    @Test fun everyChannelExplainsItself() {
        OeaCrossAppAccess.Channel.values().forEach {
            assertTrue("${it.name} needs a label", it.label.isNotBlank())
            assertTrue("${it.name} needs a detail line", it.detail.isNotBlank())
        }
    }
}
