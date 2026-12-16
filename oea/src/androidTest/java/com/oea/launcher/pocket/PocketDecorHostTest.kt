package com.oea.launcher.pocket

import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class PocketDecorHostTest {
    @Test fun restoresDirectDecorParamsBeforeEachMeasure() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val host = PocketDecorHost(instrumentation.targetContext)
            val decor = View(host.context)
            val initial = FrameLayout.LayoutParams(100, 120)
            host.addView(decor, initial)
            val size = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            host.measure(size, size)
            assertSame(initial, decor.layoutParams)

            // Simulate PhoneWindow replacing its attached decor's params after
            // the initial addView (including again after a subsequent measure).
            repeat(2) {
                decor.layoutParams = WindowManager.LayoutParams()
                host.measure(size, size)
                val repaired = decor.layoutParams
                assertTrue(repaired is FrameLayout.LayoutParams)
                assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, repaired.width)
                assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, repaired.height)
            }
        }
    }

    @Test fun doesNotRewriteGuestDescendants() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val host = PocketDecorHost(instrumentation.targetContext)
            val decor = FrameLayout(host.context)
            val child = View(host.context)
            val params = FrameLayout.LayoutParams(30, 40)
            decor.addView(child, params)
            host.addView(decor, FrameLayout.LayoutParams(-1, -1))
            val size = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            host.measure(size, size)
            assertSame(params, child.layoutParams)
        }
    }
}
