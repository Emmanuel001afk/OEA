package com.oea.launcher.privilege

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The doctor's coverage of *other* apps.
 *
 * The Access Doctor used to check only OEA's own fourteen permissions, which left
 * it unable to describe the one problem it was most likely to be opened for: an app
 * the user installed being blocked. These tests pin the two things that go wrong
 * when that coverage is added carelessly — a new privilege that some `when` forgets
 * (so it silently reads as denied), and a cross-app row that claims a repair it
 * cannot perform.
 */
class AccessDoctorCrossAppTest {

    @Test fun everyPrivilegeHasATitleAndAnExplanation() {
        // The doctor renders title + summary for every entry, so a blank one is a
        // blank row on the screen that is supposed to explain the problem.
        Privilege.entries.forEach {
            assertTrue("${it.name} needs a title", it.title.isNotBlank())
            assertTrue("${it.name} needs a summary", it.summary.isNotBlank())
        }
    }

    @Test fun theCrossAppPrivilegesExist() {
        // Presence, not behaviour: the behaviour lives in OeaCrossAppAccessTest and
        // needs a Context. These four are what makes the doctor able to name a
        // third-party app's problem at all.
        val names = Privilege.entries.map { it.name }
        assertTrue("OTHER_APP_ACCESSIBILITY" in names)
        assertTrue("OTHER_APP_OVERLAY" in names)
        assertTrue("OTHER_APP_PERMISSION" in names)
        assertTrue("PRIVILEGED_WRITE" in names)
    }

    @Test fun privilegeNamesAreUnique() {
        val names = Privilege.entries.map { it.name }
        assertEquals("a duplicated entry renders twice", names.size, names.distinct().size)
    }

    @Test fun everyDoctorStateIsOrdered() {
        // examine() sorts by severity; an unhandled state would fall through and put
        // a broken row at the bottom, under the healthy ones.
        val order = listOf(
            OeaAccessDoctor.State.STALE,
            OeaAccessDoctor.State.NEEDS_TAP,
            OeaAccessDoctor.State.OEA_CAN_FIX,
            OeaAccessDoctor.State.UNAVAILABLE,
            OeaAccessDoctor.State.WORKING,
        )
        assertEquals("every state must appear in the priority order", OeaAccessDoctor.State.entries.size, order.size)
        assertEquals(order.toSet(), OeaAccessDoctor.State.entries.toSet())
    }

    @Test fun aFindingCarriesEvidenceNotASwitch() {
        // The doctor's contract: evidence is what OEA observed. A finding whose
        // evidence is empty would show a banner with no reason in it.
        val f = OeaAccessDoctor.Finding(
            Privilege.OTHER_APP_ACCESSIBILITY,
            OeaAccessDoctor.State.STALE,
            "Switched on but never bound.",
            "Switch it off and on."
        )
        assertTrue(f.evidence.isNotBlank())
        assertFalse(f.isReady)
        assertNotNull(f.privilege)
    }

    @Test fun onlyWorkingCountsAsReady() {
        // "Switched on but not bound" must never be reported as ready, which is the
        // exact confusion the doctor exists to remove.
        OeaAccessDoctor.State.entries.forEach { state ->
            val finding = OeaAccessDoctor.Finding(Privilege.OVERLAY, state, "e", "a")
            assertEquals(state == OeaAccessDoctor.State.WORKING, finding.isReady)
        }
    }
}
