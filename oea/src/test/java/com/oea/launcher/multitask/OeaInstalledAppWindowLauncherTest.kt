package com.oea.launcher.multitask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OeaInstalledAppWindowLauncherTest {
    @Test
    fun floatingBoundsLeaveTheOutsideTouchRegion() {
        val bounds = OeaMultitaskWindowPolicy.floatBounds(1080, 1920, marginPx = 24)
        assertNotNull(bounds)
        val value = bounds!!
        assertTrue(value.isValid())
        assertTrue(value.left >= 24 && value.top >= 24)
        assertTrue(value.right <= 1080 - 24 && value.bottom <= 1920 - 24)
        assertTrue(value.right - value.left <= 864)
        assertTrue(value.bottom - value.top <= 1152)
    }

    @Test
    fun tinyScreensNeverCreateAnInvalidCoerceRange() {
        listOf(
            OeaMultitaskWindowPolicy.floatBounds(1, 1, marginPx = 100),
            OeaMultitaskWindowPolicy.floatBounds(40, 30, marginPx = 100),
            OeaMultitaskWindowPolicy.floatBounds(320, 0)
        ).forEach { bounds ->
            if (bounds != null) {
                assertTrue(bounds.isValid())
                assertTrue(bounds.left >= 0 && bounds.top >= 0)
            }
        }
        assertNull(OeaMultitaskWindowPolicy.floatBounds(320, 0))
    }

    @Test
    fun splitBoundsFollowOeaOrientationAndRemainValidOnTinyScreens() {
        val portrait = OeaMultitaskWindowPolicy.splitBounds(1080, 1920, landscape = false)
        val landscape = OeaMultitaskWindowPolicy.splitBounds(1920, 1080, landscape = true)
        assertEquals(OeaWindowBounds(0, 0, 1080, 960), portrait)
        assertEquals(OeaWindowBounds(0, 0, 960, 1080), landscape)
        assertTrue(OeaMultitaskWindowPolicy.splitBounds(1, 1, false)!!.isValid())
        assertNull(OeaMultitaskWindowPolicy.splitBounds(0, 100, false))
    }

    @Test
    fun invalidBoundsAreNeverConvertedIntoALaunchRequest() {
        assertFalse(OeaWindowBounds(10, 10, 10, 20).isValid())
        assertFalse(OeaWindowBounds(10, 10, 20, 10).isValid())
    }
}
