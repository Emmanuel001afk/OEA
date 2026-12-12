package com.oea.launcher.hns

import com.oea.launcher.model.OeaAppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Separation and complete-original-app rules shared by Clone, Pocket, Float and Split. */
class PocketUiRulesTest {
    private fun app(index: Int, pkg: String = "com.example.app$index", cls: String = "$pkg.Main") =
        OeaAppInfo(pkg, cls, "App %03d".format(index))

    @Test
    fun everyOriginalAppBeyondTheOld45LimitRemainsVisibleIncludingWhatsApp() {
        val input = (1..140).map(::app) + OeaAppInfo(
            "com.whatsapp", "com.whatsapp.Main", "WhatsApp"
        )
        for (purpose in OeaAppPickPurpose.entries) {
            val prepared = OeaOriginalAppCatalogue.prepare(input, "com.oea.launcher", purpose)
            assertEquals(purpose.name, 141, prepared.size)
            assertTrue(prepared.any { it.packageName == "com.whatsapp" && it.label == "WhatsApp" })
            assertEquals("App 001", prepared.first().label)
        }
    }

    @Test
    fun generatedClonesOeaAndCloneHostComponentsNeverEnterOriginalAppPickers() {
        val input = listOf(
            app(1),
            OeaAppInfo("com.oea.hns.c_1234_whatsapp", "com.whatsapp.Main", "WhatsApp #1"),
            OeaAppInfo("com.oea.launcher", OeaHnsStore.VIRTUAL_CLASS_PREFIX + "c1", "WhatsApp #1"),
            OeaAppInfo("com.oea.launcher", "com.oea.launcher.hns.OeaHnsHostActivity", "Pocket host"),
            OeaAppInfo("com.oea.launcher", "com.oea.launcher.miniapps.OeaNotesActivity", "Notes"),
            OeaAppInfo("com.oea.launcher", "com.oea.launcher.miniapps.OeaClockActivity", "Clock"),
            // A second launcher alias of one phone package is not a second Pocket/clone source.
            app(1, cls = "com.example.app1.Alias")
        )
        val clones = OeaOriginalAppCatalogue.prepare(input, "com.oea.launcher", OeaAppPickPurpose.CLONE)
        val pockets = OeaOriginalAppCatalogue.prepare(input, "com.oea.launcher", OeaAppPickPurpose.POCKET)
        assertEquals(listOf("com.example.app1"), clones.map { it.packageName })
        assertEquals(listOf("com.example.app1"), pockets.map { it.packageName })

        val multitask = OeaOriginalAppCatalogue.prepare(
            input, "com.oea.launcher", OeaAppPickPurpose.MULTITASK,
            mountableOeaClasses = setOf(
                "com.oea.launcher.miniapps.OeaNotesActivity",
                "com.oea.launcher.miniapps.OeaClockActivity"
            )
        )
        assertEquals(3, multitask.size)
        assertTrue(multitask.none { it.packageName.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT) })
        assertTrue(multitask.none { it.className.endsWith("OeaHnsHostActivity") })
    }

    @Test
    fun searchChecksBothLabelAndFullPackageWithoutTruncatingResults() {
        val whatsapp = OeaAppInfo("com.whatsapp", "com.whatsapp.Main", "WhatsApp Messenger")
        assertTrue(OeaOriginalAppCatalogue.matches(whatsapp, "whatsapp"))
        assertTrue(OeaOriginalAppCatalogue.matches(whatsapp, "com.what"))
        assertFalse(OeaOriginalAppCatalogue.matches(whatsapp, "telegram"))
        assertEquals("#", OeaOriginalAppCatalogue.section("123 Installer"))
        assertEquals("W", OeaOriginalAppCatalogue.section("whatsapp"))
    }

    @Test
    fun realCloneHomeAndDrawerAreIndependentAndSecretNeverPollutesEither() {
        val record = OeaHnsStore.CloneRecord(
            id = "c1", sourcePackage = "com.whatsapp", sourceClass = "com.whatsapp.Main",
            label = "WhatsApp", showInLauncher = false, homePinned = true,
            installedPackage = "com.oea.hns.c_abc_whatsapp"
        )
        assertTrue(record.installed)
        assertTrue(record.inOeaCatalogue) // Home tile still needs its synthetic binding.
        assertFalse(record.visibleOnLauncher)
        val secret = OeaHnsStore.normaliseRecord(record.copy(secret = true))
        assertFalse(secret.homePinned)
        assertFalse(secret.showInLauncher)
        assertFalse(secret.inOeaCatalogue)
    }

    @Test
    fun automaticCloneNamingSupportsBothSharedStylesWithoutTouchingCustomNames() {
        assertEquals("WhatsApp #2", OeaHnsStore.automaticLabel("WhatsApp", 2, OeaHnsStore.CloneNaming.HASH))
        assertEquals("WhatsApp (Clone 2)", OeaHnsStore.automaticLabel("WhatsApp", 2, OeaHnsStore.CloneNaming.BRACKETS))
    }
}
