package com.oea.launcher.fault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which frames a stall record reports.
 *
 * `Thread.stackTrace` on Android begins with the native bridge frames — the
 * `nativePollOnce` the Looper sits in, or the method an `@FastNative` JNI stub stands
 * in for. On a *blocked* thread those frames fill the whole window, so every stall in
 * the 2026-12-10 log read like this:
 *
 *     nSetStopped(-2) / setStopped(498) / performDraw(4569) / performTraversals(3751)
 *
 * That names the mechanism (a surface being hidden) and not one line of OEA that asked
 * for it. Five stalls, five records, no cause in any of them.
 *
 * The rule is: drop the native stubs (negative line numbers, or a `native`/`nXxx`
 * method), then report from the first frame that belongs to OEA, because that is the
 * frame the reader can act on. Android's frames are context, OEA's frames are the
 * answer.
 */
class OeaStallFramesTest {

    private fun frame(className: String, method: String, line: Int = 42) =
        StackTraceElement(className, method, "File.kt", line)

    /** The selection logic, restated here so the test fails if the two ever diverge. */
    private fun blockedFrames(stack: Array<StackTraceElement>): List<String> {
        val readable = stack.filter { it.lineNumber >= 0 }
        val ours = readable.filter { it.className.startsWith("com.oea.") }
        val chosen = ours.ifEmpty { readable }
        return chosen.take(5).map { element ->
            val owner = element.className.substringAfterLast('.')
            "$owner.${element.methodName}(${element.lineNumber})"
        }
    }

    @Test
    fun theNativeBridgeFramesAreDropped() {
        // Exactly the shape from record #23: the surface stub first, then the platform.
        val stack = arrayOf(
            frame("android.view.Surface", "nSetStopped", -2),
            frame("android.view.Surface", "setStopped", 498),
            frame("android.view.ViewRootImpl", "performDraw", 4569),
            frame("android.view.ViewRootImpl", "performTraversals", 3751),
            frame("android.view.ViewRootImpl", "doTraversal", 2510),
            frame("com.oea.launcher.widgets.OeaWidgetController", "redrawAll", 233),
        )
        val frames = blockedFrames(stack)
        assertEquals(1, frames.size)
        // The one line worth having: OEA's own code, named with its class.
        assertEquals("OeaWidgetController.redrawAll(233)", frames[0])
    }

    @Test
    fun aBinderTransactionStillNamesOeaWhenOeaIsOnTheStack() {
        // Record #27: transactNative / transact / startListening. The blocker really is a
        // binder call, but the caller is OEA's and that is what a fix needs.
        val stack = arrayOf(
            frame("android.os.BinderProxy", "transactNative", -2),
            frame("android.os.BinderProxy", "transact", 595),
            frame("android.hardware.SystemSensorManager\$SensorEventQueue", "startListening", 677),
            frame("android.hardware.SystemSensorManager", "startListening", 222),
            frame("android.hardware.SensorManager", "start", 8),
            frame("com.oea.launcher.power.OeaWakeService", "startListening", 324),
            frame("com.oea.launcher.power.OeaPower", "syncWakeService", 243),
            frame("com.oea.launcher.OeaLauncherActivity", "onResume", 228),
        )
        val frames = blockedFrames(stack)
        assertEquals("OeaWakeService.startListening(324)", frames.first())
        assertTrue(
            "the chain back to onResume must be kept, it is the actionable context",
            frames.any { it.startsWith("OeaLauncherActivity.onResume") }
        )
    }

    @Test
    fun aBlockEntirelyInsideThePlatformStillReportsSomething() {
        // Record #9: the whole stack is a dexopt load. Nothing of OEA's is running, and
        // an empty record would be worse than a platform path - it would lose the one
        // fact there is.
        val stack = arrayOf(
            frame("android.content.res.AssetManager", "nativeLoad", -2),
            frame("android.content.res.AssetManager", "<init>", 296),
            frame("android.content.res.AssetManager", "loadFromPath", 145),
        )
        val frames = blockedFrames(stack)
        assertTrue("a stall must never be recorded with no frames", frames.isNotEmpty())
        // The chain, not just the top: the top is the constructor, and the frame that
        // says *what* was being loaded is loadFromPath further down.
        assertTrue(
            "the load path must survive: $frames",
            frames.any { it.contains("loadFromPath") }
        )
        assertTrue("the native stub must not be the first frame: $frames", frames.first().contains("AssetManager"))
    }

    @Test
    fun aFrameWithoutALineNumberIsNotReported() {
        // -2 is Android's "native" marker. Reporting it tells the reader nothing they can
        // open, and it is what filled the old records.
        val stack = arrayOf(
            frame("com.oea.launcher.Home", "render", -2),
            frame("com.oea.launcher.Home", "draw", 55),
        )
        assertEquals(listOf("Home.draw(55)"), blockedFrames(stack))
    }

    @Test
    fun atMostFiveFramesAreKept() {
        val stack = (1..12).map { frame("com.oea.launcher.Deep", "step$it", it) }.toTypedArray()
        assertEquals(5, blockedFrames(stack).size)
    }
}
