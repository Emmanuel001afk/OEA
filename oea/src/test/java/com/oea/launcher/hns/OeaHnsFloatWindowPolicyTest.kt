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
    fun initialPositionStaysValidWhenAvailableSpaceIsShorterThanTheTopInset() {
        val position = OeaHnsFloatWindowPolicy.clampPosition(
            x = 20,
            y = -40,
            width = 300,
            height = 380,
            screenWidth = 320,
            screenHeight = 400,
            topInset = 48
        )
        assertEquals(20, position.x)
        assertEquals(20, position.y)
        assertTrue(position.y + 380 <= 400)
    }

    @Test
    fun resizeNeverRequestsAnInvalidRangeOnASmallScreen() {
        val size = OeaHnsFloatWindowPolicy.clampSize(
            requestedWidth = 900,
            requestedHeight = 900,
            x = 250,
            y = 300,
            screenWidth = 320,
            screenHeight = 400,
            minWidth = 220,
            minHeight = 240
        )
        // Only 70x100 pixels remain. The old coerceIn(min, max) threw here;
        // the window must instead use the available bounds safely.
        assertEquals(70, size.width)
        assertEquals(100, size.height)
    }

    @Test
    fun resizeKeepsANormalWindowInsideTheDisplay() {
        val size = OeaHnsFloatWindowPolicy.clampSize(
            requestedWidth = 500,
            requestedHeight = 700,
            x = 20,
            y = 30,
            screenWidth = 400,
            screenHeight = 800,
            minWidth = 220,
            minHeight = 240
        )
        // A resize request never grows the window: 500x700 is capped only by
        // the available 380x770 area.
        assertEquals(380, size.width)
        assertEquals(700, size.height)
        val position = OeaHnsFloatWindowPolicy.clampPosition(
            20, 30, size.width, size.height, 400, 800
        )
        assertEquals(20, position.x)
        assertEquals(30, position.y)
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
