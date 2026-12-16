package com.oea.launcher.pocket

import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class PocketDecorFrameLayoutTest {
    @Test fun decorWindowParamsAreNormalizedBeforeAndDuringMeasure() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val root = PocketDecorFrameLayout(context)
            var changeDuringMeasure = false
            val child = object : View(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    if (changeDuringMeasure) layoutParams = WindowManager.LayoutParams()
                }
            }
            root.addView(child, FrameLayout.LayoutParams(-1, -1))
            val spec = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            child.layoutParams = WindowManager.LayoutParams()
            root.measure(spec, spec)
            root.layout(0, 0, 400, 400)
            assertTrue(child.layoutParams is FrameLayout.LayoutParams)
            assertEquals(400, child.width)
            assertEquals(400, child.height)

            changeDuringMeasure = true
            child.requestLayout()
            root.measure(spec, spec)
            root.layout(0, 0, 400, 400)
            assertTrue(child.layoutParams is FrameLayout.LayoutParams)
        }
    }

    @Test fun leavesValidFrameLayoutParametersAndNestedViewsAlone() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val root = PocketDecorFrameLayout(context)
            val decor = FrameLayout(context)
            val params = FrameLayout.LayoutParams(120, 140)
            root.addView(decor, params)
            val spec = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            root.measure(spec, spec)
            root.layout(0, 0, 400, 400)
            assertSame(params, decor.layoutParams)
            assertEquals(120, decor.width)
            assertEquals(140, decor.height)
        }
    }
}
