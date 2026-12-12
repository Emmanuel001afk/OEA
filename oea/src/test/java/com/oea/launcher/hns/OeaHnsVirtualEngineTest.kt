package com.oea.launcher.hns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A pocket-engine record must never reach an install path.
 *
 * [OeaHnsRuntime.howToShow] is the one decision every door reads: the mount
 * path branches on it (install notice vs real-app launcher vs pocket
 * notice), and the float and split surfaces route around the same answers.
 * If a virtual record ever maps to [OeaHnsRuntime.Hosted.NOT_INSTALLED] it
 * gets an Install button for a package that must never exist — the same lie
 * as the browser that once stood in for WhatsApp. If it maps to
 * [OeaHnsRuntime.Hosted.REAL_APP] it is sent to open a package that does
 * not exist. Both are asserted impossible here, whatever the record's
 * package fields say and whatever the pocket switch says (the switch gates
 * creation and starting, never identity).
 */
class OeaHnsVirtualEngineTest {

    private fun record(engine: OeaHnsStore.Engine, installedPackage: String = "") =
        OeaHnsStore.CloneRecord(
            id = "v1",
            sourcePackage = "com.whatsapp",
            sourceClass = "com.whatsapp.Main",
            label = "WhatsApp",
            installedPackage = installedPackage,
            engine = engine
        )

    /**
     * The acceptance for pocket slice 3: VIRTUAL records never hit install
     * paths — asserted through the one routing function every door consults.
     */
    @Test
    fun virtualRecordsNeverMapToAnInstallPath() {
        val fresh = record(OeaHnsStore.Engine.VIRTUAL)
        // Not installed, no own-app flag: for an INSTALL record this exact
        // shape is what earns the install notice. A virtual record must not.
        assertEquals(OeaHnsRuntime.Hosted.VIRTUAL, OeaHnsRuntime.howToShow(fresh))
        assertFalse(OeaHnsRuntime.howToShow(fresh) == OeaHnsRuntime.Hosted.NOT_INSTALLED)

        // Even a virtual record carrying a package string must not be treated
        // as installed: REAL_APP is the door that opens a real package on
        // a display, and there is no package to open.
        val withPackage = record(OeaHnsStore.Engine.VIRTUAL, installedPackage = "com.oea.hns.whatever")
        assertEquals(OeaHnsRuntime.Hosted.VIRTUAL, OeaHnsRuntime.howToShow(withPackage))
        assertFalse(OeaHnsRuntime.howToShow(withPackage) == OeaHnsRuntime.Hosted.REAL_APP)
        assertFalse("a stale clone package never makes a Pocket installed", withPackage.installed)
        assertEquals("", OeaHnsStore.normaliseRecord(withPackage).installedPackage)
    }

    /**
     * Every record that exists today constructs with the default engine and
     * must behave exactly as before — the new branch sits between ownApp and
     * installed, so this pins that the order did not change either answer.
     */
    @Test
    fun theDefaultEngineIsInstallAndExistingRecordsAreUntouched() {
        val plain = OeaHnsStore.CloneRecord(
            id = "c1",
            sourcePackage = "com.example.app",
            sourceClass = "com.example.app.Main",
            label = "Example"
        )
        assertEquals(OeaHnsStore.Engine.INSTALL, plain.engine)
        assertFalse(plain.virtual)
        assertEquals(OeaHnsRuntime.Hosted.NOT_INSTALLED, OeaHnsRuntime.howToShow(plain))
        assertEquals(
            OeaHnsRuntime.Hosted.REAL_APP,
            OeaHnsRuntime.howToShow(plain.copy(installedPackage = "com.oea.hns.example"))
        )
        assertEquals(OeaHnsRuntime.Hosted.OEA_VIEW, OeaHnsRuntime.howToShow(plain.copy(ownApp = true)))
    }

    /**
     * Pocket is the default OEA Multitask engine, and persisted records
     * round-trip their engine: a stored "virtual" comes back virtual (a
     * record written before the engine field existed comes back INSTALL).
     */
    @Test
    fun engineSurvivesPersistenceAndLegacyRecordsDefaultToInstall() {
        assertEquals(OeaHnsStore.Engine.VIRTUAL, OeaHnsStore.Engine.from("virtual"))
        assertEquals(OeaHnsStore.Engine.INSTALL, OeaHnsStore.Engine.from("install"))
        assertEquals(OeaHnsStore.Engine.INSTALL, OeaHnsStore.Engine.from(null))
        // A key written by an older build (absent) must read as INSTALL.
        assertEquals(OeaHnsStore.Engine.INSTALL, OeaHnsStore.Engine.from(""))
        assertTrue(OeaHnsStore.Engine.VIRTUAL.name.lowercase() == "virtual")
    }
}
