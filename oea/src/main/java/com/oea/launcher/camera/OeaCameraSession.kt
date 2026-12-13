package com.oea.launcher.camera

import android.graphics.Bitmap
import com.oea.launcher.miniapps.OeaCameraApp
import java.io.File

/**
 * What the camera screen is allowed to ask of the camera, and nothing else.
 *
 * This exists because the screen and the sensor were one **3,900-line file** with one
 * **1,150-line class nested inside it**, and that is where the fault log's
 * `CalledFromWrongThreadException: Only the original thread that created a view
 * hierarchy can touch its views` came from: with the session and the buttons in the
 * same object, it was impossible to see from any one call which thread it was on or
 * whether the line below it touched a view. The log named `OeaCamera2` — the thread
 * this session runs on — so the whole camera was implicated and nothing could be
 * tested.
 *
 * The split is now three pieces, joined only by this interface:
 *
 *  * [OeaCameraSession] — every Camera2 call, its own `HandlerThread`, no views.
 *  * [com.oea.launcher.miniapps.OeaCameraScreen] — the viewfinder and the controls,
 *    main thread only, no camera objects.
 *  * [com.oea.launcher.miniapps.OeaCameraApp] — the app entry: preferences, results.
 *
 * Everything a callback can carry across the boundary from the session thread is
 * delivered through [OeaCameraCallbacks], whose members the session calls **on the
 * main thread**. The threading contract is therefore a type, not a comment.
 */
interface OeaCameraCallbacks {
    /** A blocking problem, or null when the camera is working. Main thread. */
    fun onStatus(message: String?)

    /** The preview started. Main thread, once. */
    fun onReady()

    /**
     * What the cover-fit is throwing away, or null when it shows the whole frame.
     * Main thread — the session may be holding the value while it is on its own thread.
     */
    fun onCoverageChanged(note: String?)

    /** The buffer shape the camera actually opened, and the turn it needs. Main thread. */
    fun onPreviewBuffer(bufferAspect: Float, turn: Int)

    /** A recording ended without the user stopping it. Main thread. */
    fun onRecordingAbandoned(file: File)
}

/**
 * The camera, as the screen sees it: sizes in, states set, callbacks out.
 *
 * Every method here is safe to call from the UI thread. Implementations queue the
 * work onto their own thread and deliver [OeaCameraCallbacks] back on the main one.
 */
interface OeaCameraSession {
    fun hasCamera(): Boolean
    fun isOpen(): Boolean

    /** How far this lens crops; read without opening the camera. */
    fun maxZoomFor(wantFront: Boolean): Float

    /** Whether this phone has a lens facing the way asked. */
    fun hasFacing(wantFront: Boolean): Boolean

    /** Every video size this camera offers, so the settings can stop offering 4K. */
    fun supportedVideoQualities(): List<OeaCameraApp.VideoQuality>

    fun start()
    fun stop()
    fun pauseNow()
    fun resumeNow()

    /** Recompute the preview after the device turned. Called on the main thread. */
    fun refreshTransform()
    fun retry()
    fun switchCamera(wantFront: Boolean)
    fun setZoom(value: Float)
    fun setFlash(mode: OeaCameraApp.FlashMode)
    fun setAspect(mode: OeaCameraApp.AspectMode)

    /** The EXIF tag the delivered still needs. */
    fun jpegOrientation(): Int

    /** The preview exactly as it looks on screen, for the fallback path. */
    fun snapshot(): Bitmap?

    fun refreshExposure()

    /** A still. The callback arrives on the main thread, with null on failure. */
    fun captureStill(callback: (ByteArray?) -> Unit)

    /** Tap to focus, in view coordinates. */
    fun focusAt(viewX: Float, viewY: Float, viewWidth: Int, viewHeight: Int)

    fun proStatus(): String
    fun applyPro(isoPercent: Int, evPercent: Int, awbPick: Int, focusPercent: Int)

    fun startVideoRecording(withAudio: Boolean, captureRateHz: Float, onError: (String) -> Unit)
    fun stopVideoRecording(onDone: (File?) -> Unit)
}

/**
 * Where the camera is, said as a value the screen can print and a test can assert.
 *
 * The screen used to hold "opening/camera/session/reader" as four nullable fields and
 * decide readiness by reading all four, so a half-open camera reported itself as ready
 * and every call afterwards returned early and silently. One state, one sentence.
 */
enum class CameraStage(val label: String) {
    IDLE("not started"),
    OPENING("opening"),
    READY("ready"),
    PAUSED("paused"),
    FAILED("failed");

    val canCapture: Boolean get() = this == READY
}
