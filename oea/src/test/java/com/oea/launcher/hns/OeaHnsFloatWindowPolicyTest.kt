package com.oea.launcher.hns

import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OeaHnsFloatWindowPolicyTest {
    @Test
    fun pocketWindowDefaultsLeaveARealAreaOfTheScreenReachable() {
        val size = OeaHnsFloatWindowPolicy.defaultSize(isPocket = true)
        assertEquals(0.78f, size.widthFraction, 0f)
        assertEquals(0.56f, size.heightFraction, 0f)
        // Compared with the former 0.88 width, each side gutter grows from 6%
        // to 11% of the screen, while the app still gets a phone-sized viewport.
        assertTrue((1f - size.widthFraction) / 2f > 0.10f)
    }

    @Test
    fun nonPocketDefaultIsUnchanged() {
        val size = OeaHnsFloatWindowPolicy.defaultSize(isPocket = false)
        assertEquals(0.80f, size.widthFraction, 0f)
        assertEquals(0.58f, size.heightFraction, 0f)
    }

    @Test
    fun onlyIsolatedPocketCanMountWithoutTheTransparentActivityHost() {
        assertFalse(OeaHnsFloatWindowPolicy.requiresActivityHost(isPocket = true, isolatedPocketSurface = true))
        assertTrue(OeaHnsFloatWindowPolicy.requiresActivityHost(isPocket = true, isolatedPocketSurface = false))
        assertTrue(OeaHnsFloatWindowPolicy.requiresActivityHost(isPocket = false, isolatedPocketSurface = true))
    }

    @Test
    fun outsideTouchesRemainNonModalWhenKeyboardFocusIsTakenAndReleased() {
        val initial = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

        val whileTyping = OeaHnsFloatWindowPolicy.keyboardFocusFlags(initial, focusable = true)
        assertFalse((whileTyping and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)
        assertTrue((whileTyping and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) != 0)
        assertTrue((whileTyping and WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH) != 0)

        val afterOutsideTap = OeaHnsFloatWindowPolicy.keyboardFocusFlags(whileTyping, focusable = false)
        assertTrue((afterOutsideTap and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)
        assertTrue((afterOutsideTap and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) != 0)
        assertTrue((afterOutsideTap and WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH) != 0)
    }
}
