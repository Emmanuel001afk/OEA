package com.oea.launcher.camera

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * The camera's shape, asserted as text.
 *
 * The fault this is written against, from the stability log on a real phone:
 *
 * ```
 * system on OeaCamera2 (worker)
 * CalledFromWrongThreadException: Only the original thread that created a view
 * hierarchy can touch its views.
 *   android.view.ViewRootImpl.checkThread
 *   android.view.ViewRootImpl.requestLayout
 * ```
 *
 * The reported subsystem was `system`, not the camera, because the exception came from
 * a worker whose stack named no OEA class further up — and nobody could find the line
 * because the session, the screen, the develop pipeline and the settings sheet were all
 * one object in one 3,900-line file. The camera thread could therefore reach a view, and
 * nothing in the code made that impossible; the split is what makes it impossible.
 *
 * These tests are cheap and they are the regression net for that split: they fail if the
 * layers are joined back together, or if view work is ever invoked directly from a
 * session callback again.
 */
class OeaCameraStructureTest {

    /**
     * Reads a launcher source file from wherever the test happens to run.
     *
     * Gradle runs module tests with the module as the working directory and CI may run
     * them from the repository root, so both are tried before walking upwards.
     */
    private fun source(path: String): String {
        val relative = "src/main/java/com/oea/launcher/$path"
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            listOf(File(dir, "oea/$relative"), File(dir, relative)).firstOrNull { it.isFile }
                ?.let { return it.readText() }
            dir = dir.parentFile
        }
        error("could not find $path from ${File(".").absolutePath}")
    }

    @Test fun theSessionKnowsNoViewsOtherThanTheOneItTransforms() {
        val session = source("camera/OeaCameraWorker.kt")
        // It may hold the TextureView (it must transform it) and nothing else.
        assertTrue("the session must not hold a View field", !session.contains(": View field"))
        val declaredViews = Regex("private val \\w+: (View|FrameLayout|LinearLayout|TextView|ImageView|SeekBar)\\b")
            .findAll(session).toList()
        assertEquals("the session must declare no view of its own: $declaredViews", 0, declaredViews.size)
        // And no compound view type may appear in its imports.
        assertTrue(
            "the session must not import widgets",
            !session.contains("import android.widget.")
        )
    }

    @Test fun theCameraThreadIsNamedForTheFaultLog() {
        val session = source("camera/OeaCameraWorker.kt")
        val shield = source("fault/OeaFaultShield.kt")
        // The original report said "system on OeaCamera2": a camera fault recorded
        // against the whole phone, because that thread name matched no prefix in the
        // shield. The name and the mapping have to agree.
        assertTrue(session.contains("HandlerThread(\"oea-camera\")"))
        assertTrue(shield.contains("name.startsWith(\"oea-camera\") -> \"miniapps:camera\""))
    }

    @Test fun everySessionCallbackCrossesOneBoundary() {
        val session = source("camera/OeaCameraWorker.kt")
        // One delivery function, used for all four callbacks.
        assertTrue(session.contains("private fun deliver(block: () -> Unit)"))
        assertTrue(session.contains("private val events: OeaCameraCallbacks"))
        // A direct call to the callback object would skip the main-thread hop.
        assertTrue(
            "events must only be reached through deliver { }",
            Regex("events\\.on[A-Za-z]+\\(").findAll(session).all { match ->
                // Each must sit inside a `deliver {` on the same line.
                val line = session.lineSequence().first { it.contains(match.value) }
                line.contains("deliver {")
            }
        )
    }

    @Test fun theScreenTouchesNoCameraObject() {
        val screen = source("miniapps/OeaCameraScreen.kt")
        // The screen may name the session interface and the callbacks it implements; it
        // must never reach the Camera2 classes themselves.
        listOf("android.hardware.camera2.", "ImageReader", "MediaRecorder", "CameraDevice").forEach { forbidden ->
            assertTrue("the screen must not use $forbidden", !screen.contains(forbidden))
        }
        assertTrue(screen.contains("OeaCameraSession"))
    }

    @Test fun thePipelineNeverTouchesAViewOrACamera() {
        val pipeline = source("camera/OeaCameraPipeline.kt")
        assertTrue(!pipeline.contains("android.view.View"))
        assertTrue(!pipeline.contains("android.hardware.camera2."))
        // Publishing is not the pipeline's job any more; it is the publisher's.
        assertTrue(pipeline.contains("OeaCameraPublisher."))
    }

    @Test fun aStillAndAVideoArePublishedTheSameWay() {
        val publisher = source("camera/OeaCameraPublisher.kt")
        // Both go through MediaStore's insert-then-publish dance; a scanner alone left
        // a clip that existed inside OEA and in no other gallery.
        assertTrue(publisher.contains("fun publishStill("))
        assertTrue(publisher.contains("fun publishVideo("))
        assertTrue(publisher.contains("IS_PENDING"))
        assertTrue(publisher.contains("MediaScannerConnection.scanFile"))
        // A published copy is found by name, because it was written under the same one.
        assertTrue(publisher.contains("DISPLAY_NAME"))
    }

    @Test fun theCameraIsNoLongerOneEnormousFile() {
        val app = source("miniapps/OeaCameraApp.kt")
        // The entry point is preferences, results and delegation. Anything approaching the
        // old size means the layers have been merged back into one place.
        assertTrue(
            "OeaCameraApp has grown back into a monolith (${app.lines().size} lines)",
            app.lines().size < 600
        )
        assertTrue(app.contains("fun build(host: Activity, palette: OeaPalette): View = OeaCameraScreen.build(host, palette)"))
    }

    @Test fun theSessionContractStaysHonest() {
        val contract = source("camera/OeaCameraSession.kt")
        val session = source("camera/OeaCameraWorker.kt")
        // Only the session interface: the file also declares the callback interface,
        // whose members the worker fulfils with lambdas rather than overrides.
        val body = contract.substringAfter("interface OeaCameraSession").substringBefore("\n}")
        val declared = Regex("fun ([A-Za-z_][A-Za-z0-9_]*)\\(").findAll(body).map { it.groupValues[1] }.toSet()
        val implemented = Regex("override fun ([A-Za-z_][A-Za-z0-9_]*)\\(").findAll(session).map { it.groupValues[1] }.toSet()
        assertTrue("nothing declared in the session contract", declared.size > 10)
        assertTrue("unimplemented contract methods: ${declared - implemented}", implemented.containsAll(declared))
        assertTrue("there are stages a camera can be in, and a screen can print them", contract.contains("enum class CameraStage"))
    }
}
