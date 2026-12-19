package com.oea.launcher.camera

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.TextureView
import com.oea.launcher.miniapps.OeaCameraApp
import com.oea.launcher.miniapps.OeaCameraApp.AspectMode
import com.oea.launcher.miniapps.OeaCameraApp.FlashMode
import com.oea.launcher.miniapps.OeaCameraApp.VideoQuality
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The Camera2 session: preview transform, still capture, focus, zoom, flash,
 * pro controls and video.
 *
 * This is the **only** file that talks to Camera2. It owns every camera object and one
 * `HandlerThread`; it owns no view but the `TextureView` it must transform, and it
 * imports no widget at all.
 *
 * ## Threading
 *
 * Every camera call is queued onto that thread. Every callback leaves through one
 * function, [deliver], which posts to the main looper — so a view can only ever be
 * touched from the thread that created it. That is not decoration: the fault log once
 * recorded `CalledFromWrongThreadException` inside `ViewRootImpl.requestLayout` on this
 * thread, because one callback reached a view directly. See
 * [OeaCameraCallbacks] and `OeaCameraStructureTest`.
 */
class OeaCameraWorker(
    private val activity: Activity,
    private val textureView: TextureView,
    initialFront: Boolean,
    initialZoom: Float,
    initialFlash: FlashMode,
    initialAspect: AspectMode,
    private val events: OeaCameraCallbacks
) : OeaCameraSession {

    // The callbacks, in the vocabulary this class was written in, so the body below
    // reads the same as it did — but every one of them now crosses the thread
    // boundary through `deliver`, and none of them may touch a view.
    private val onStatus: (String?) -> Unit get() = { message -> deliver { events.onStatus(message) } }
    private val onReady: () -> Unit get() = { deliver { events.onReady() } }
    private val onCoverageChanged: (String?) -> Unit get() = { note -> deliver { events.onCoverageChanged(note) } }
    private val onPreviewBuffer: (Float, Int) -> Unit get() = { aspect, turn -> deliver { events.onPreviewBuffer(aspect, turn) } }
    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var manager: CameraManager? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewRequest: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    /** The still buffer currently registered, so the EXIF tag describes it. */
    private var stillSize: Size? = null
    private var previewSize: Size? = null
    private var sensorOrientation = 90
    private var cameraId: String? = null
    private var opening = false
    private var running = false

    private class PendingCapture(val queuedAt: Long, val callback: (ByteArray?) -> Unit)

    private val captures = ArrayDeque<PendingCapture>()
    private var watchdog: Runnable? = null
    private val teardownLock = Any()

    private var front: Boolean = initialFront
    private var zoomValue: Float = initialZoom.coerceIn(1f, 8f)
    private var flashMode: FlashMode = initialFlash
    private var aspectMode: AspectMode = initialAspect
    private var layoutTransformListenerInstalled = false

    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null

    /**
     * The single place this class crosses onto the UI thread.
     *
     * Everything below runs on the [HandlerThread] this class created — the fault log
     * names it `OeaCamera2`. A view touched from there throws inside
     * `ViewRootImpl.checkThread`, which is exactly the recorded
     * `CalledFromWrongThreadException`. So no callback here is invoked directly: it is
     * handed to `events` on the main thread, and this class holds no view of its own
     * except the TextureView it must transform.
     */
    private fun deliver(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            // Opening and closing are queued on the camera thread so they keep
            // their order relative to a pause/resume teardown that is waiting.
            onCamera { openIfReady() }
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            // setTransform and the coverage line are both view state, and this
            // callback arrives on whichever thread the texture is handled on.
            // Asking for the transform from *this* thread is the crash the
            // fault log recorded — a ViewRootImpl.checkThread inside
            // requestLayout — so it is posted to the UI thread instead.
            deliver { applyPreviewTransform() }
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            onCamera { closeCamera() }
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    /**
     * Camera objects belong to the camera thread. Every entry point that
     * changes a request hops onto it, so a slider drag and the session
     * callback can never rewrite the same builder at the same moment.
     */
    private fun onCamera(block: () -> Unit) {
        val h = handler
        if (h == null || Looper.myLooper() == h.looper) block() else h.post(block)
    }

    override fun hasCamera(): Boolean = runCatching {
        val cm = activity.getSystemService(CameraManager::class.java)
        cm != null && cm.cameraIdList.isNotEmpty()
    }.getOrDefault(false)

    override fun isOpen(): Boolean = device != null

    private val maxZoomCache = java.util.concurrent.ConcurrentHashMap<Boolean, Float>()
    private val hasFacingCache = java.util.concurrent.ConcurrentHashMap<Boolean, Boolean>()

    /**
     * The furthest this lens will crop, read from the camera service without
     * opening the camera. The zoom row is built from this, so it can stop
     * offering 4× on a lens that ends at 2×.
     */
    override fun maxZoomFor(wantFront: Boolean): Float {
        maxZoomCache[wantFront]?.let { return it }
        val cm = manager ?: runCatching { activity.getSystemService(CameraManager::class.java) }.getOrNull() ?: return 4f
        val id = pickCameraId(cm, wantFront) ?: return 4f
        val zoom = runCatching {
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
        }.getOrNull()
        return (zoom ?: 4f).coerceAtLeast(1f).also { if (zoom != null) maxZoomCache[wantFront] = it }
    }

    /** Whether this phone has a lens facing the way asked. */
    override fun hasFacing(wantFront: Boolean): Boolean {
        hasFacingCache[wantFront]?.let { return it }
        val cm = manager ?: runCatching { activity.getSystemService(CameraManager::class.java) }.getOrNull() ?: return false
        return (pickCameraId(cm, wantFront) != null).also { hasFacingCache[wantFront] = it }
    }

    override fun start() {
        if (running) return
        running = true
        manager = runCatching { activity.getSystemService(CameraManager::class.java) }.getOrNull()
        if (thread == null) {
            // Named under the prefix the fault shield understands. It used to be
            // "OeaCamera2", which matched none of the known prefixes, so a fault on
            // this thread — including the wrong-thread one this split removed — was
            // recorded against "system", where nothing points at the camera.
            val created = HandlerThread("oea-camera")
            created.start()
            thread = created
            handler = Handler(created.looper)
        }
        textureView.surfaceTextureListener = surfaceListener
        // Recompute when the actual View bounds change as well as when the
        // SurfaceTexture reports a buffer-size change. Install this once;
        // resume cycles must not accumulate duplicate listeners.
        if (!layoutTransformListenerInstalled) {
            textureView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                deliver { applyPreviewTransform() }
            }
            layoutTransformListenerInstalled = true
        }
        // Queued rather than called: after a pause the previous teardown may still
        // be waiting on the camera thread, and it has to close the old device
        // before this open asks for a new one.
        if (textureView.isAvailable) onCamera { openIfReady() }
    }

    /** Releases the sensor and retires the camera thread: the view is going away. */
    override fun stop() = release(quitThread = true)

    /**
     * Called when the screen goes to the background: release the sensor, keep the
     * UI — and keep the camera thread.
     *
     * The teardown is posted onto that thread instead of being run here. Closing a
     * session, a reader or a recorder from the UI thread happens *while* session
     * callbacks are queued on the camera thread, which is how a camera comes back
     * as "another app is using the camera" after a pause, or a clip is lost. With
     * one thread owning the objects and the queue, a resume's open is ordered
     * behind the pause's close and the two can no longer overlap.
     */
    override fun pauseNow() = release(quitThread = false)

    /**
     * Recomputes the preview transform after the *device* turned.
     *
     * Unlike a resize, this can change while the window keeps its shape (a 180
     * degree turn) and can change the answer while the buffer stays the same, so
     * it is a call rather than a side effect of re-layout. It also has to re-ask
     * the camera for the shape it is really delivering, because a rotated window
     * can change which preview size the device offers.
     */
    override fun refreshTransform() {
        applyPreviewTransform()
        previewSize?.let { size ->
            onPreviewBuffer(
                OeaCameraOptics.aspectOf(size.width, size.height),
                OeaCameraOptics.previewRotation(
                    bufferAspect = OeaCameraOptics.aspectOf(size.width, size.height),
                    sensorRotation = OeaCameraOptics.rotationDegrees(
                        sensorOrientation, deviceRotationDegrees(), front
                    ),
                    portraitWindow = textureView.height >= textureView.width
                )
            )
        }
    }

    override fun resumeNow() {
        start()
    }

    private fun release(quitThread: Boolean) {
        running = false
        val activeHandler = handler
        val finished = if (quitThread) thread else null
        if (quitThread) {
            // No new work may be queued on the thread that is about to go.
            handler = null
            thread = null
        }
        val teardown = Runnable {
            // The recorder first: it is the only thing holding a file the user
            // asked for, and the callback has to run even if the close fails.
            val abandoned = endRecording(keepFile = true)
            closeCamera()
            deliverPending(null)
            if (abandoned != null) deliver { events.onRecordingAbandoned(abandoned) }
            if (quitThread) runCatching { finished?.quitSafely() }
            deliver { onStatus(null) }
        }
        val target = activeHandler
        if (target == null || Looper.myLooper() == target.looper) {
            teardown.run()
        } else {
            target.post(teardown)
        }
    }

    override fun retry() {
        deliver { onStatus(null) }
        onCamera {
            closeCamera()
            openIfReady()
        }
    }

    /**
     * Front/rear swap. The old camera is closed first — a phone will refuse to
     * open the second lens while the first still holds it — and the zoom is
     * re-applied to whichever lens answers, because the new sensor has its own
     * crop limits.
     */
    override fun switchCamera(wantFront: Boolean) {
        if (wantFront == front) return
        front = wantFront
        deliver { onStatus(null) }
        deliverPending(null)
        onCamera {
            closeCamera()
            openIfReady()
        }
    }

    override fun setZoom(value: Float) {
        zoomValue = value.coerceIn(1f, 8f)
        onCamera {
            val builder = previewRequest ?: return@onCamera
            applyZoom(builder)
            updateRepeating()
        }
    }

    /**
     * Flash AUTO/ON reach the preview as a metering mode (AE decides the
     * exposure knowing a flash may fire), while the LED only lights for TORCH or
     * for the still capture itself. This is what Google's Camera2 sample does;
     * if a vendor HAL ever strobes on the repeating request, the fix is to leave
     * this request at AE_MODE_ON and send the flash decision only with the still.
     */
    override fun setFlash(mode: FlashMode) {
        flashMode = mode
        onCamera {
            val builder = previewRequest ?: return@onCamera
            set(builder, CaptureRequest.FLASH_MODE, if (mode == FlashMode.TORCH) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
            set(builder, CaptureRequest.CONTROL_AE_MODE, aeMode(mode))
            updateRepeating()
        }
    }

    override fun setAspect(mode: AspectMode) {
        if (mode == aspectMode) return
        aspectMode = mode
        // The preview buffer and the still size follow the aspect, so the
        // session has to be rebuilt; the camera stays open.
        onCamera { recreateSession() }
    }

    /**
     * The EXIF tag to ask for, from the same measured turn the preview uses.
     *
     * When the buffer is already the window's shape no turn is wanted, so the
     * tag must say "already upright" — asking for a rotation here is what let a
     * still be labelled one way while its pixels served another.
     */
    private fun jpegOrientationDegrees(): Int = when (jpegOrientation()) {
        6 -> 90
        3 -> 180
        8 -> 270
        else -> 0
    }

    override fun jpegOrientation(): Int {
        // The still's own buffer decides, not the preview's: they are different
        // sizes, and a landscape crop of a portrait scene can differ between
        // them. Asking the preview was how a still got tagged for the shape of a
        // different buffer and then read sideways in every other gallery.
        val size = stillSize ?: previewSize
        val turn = if (size == null) {
            OeaCameraOptics.rotationDegrees(sensorOrientation, deviceRotationDegrees(), front)
        } else {
            OeaCameraOptics.previewRotation(
                bufferAspect = OeaCameraOptics.aspectOf(size.width, size.height),
                sensorRotation = OeaCameraOptics.rotationDegrees(sensorOrientation, deviceRotationDegrees(), front),
                portraitWindow = textureView.height >= textureView.width
            )
        }
        return when (turn) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }
    }

    /** The preview as it looks on screen, for the fallback path. */
    override fun snapshot(): Bitmap? {
        // getBitmap copies the displayed TextureView, including setTransform.
        // Applying that matrix again rotates/crops the fallback and Frame Echo twice.
        return runCatching { textureView.bitmap }.getOrNull()
    }

    // ------------------------------------------------------------- opening

    private fun openIfReady() {
        if (!running) return
        if (device != null || opening) return
        if (textureView.surfaceTexture == null) return
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            report("Camera permission is needed")
            return
        }
        val cm = manager ?: activity.getSystemService(CameraManager::class.java) ?: run {
            report("This phone has no camera service")
            return
        }
        manager = cm
        val id = pickCameraId(cm, front) ?: run {
            report(if (front) "This phone has no front camera" else "This phone has no rear camera")
            return
        }
        cameraId = id
        sensorOrientation = runCatching { cm.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) }.getOrNull() ?: 90
        opening = true
        try {
            cm.openCamera(id, deviceCallback, handler)
        } catch (error: Throwable) {
            opening = false
            report("The camera could not be opened: ${error.message ?: "unknown error"}")
            offerSystemCamera()
        }
    }

    private fun pickCameraId(manager: CameraManager, wantFront: Boolean): String? {
        val wanted = if (wantFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val ids = runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())
        val matching = ids.filter { id ->
            runCatching { manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == wanted }.getOrDefault(false)
        }
        // Several rear cameras can exist (ultra-wide, telephoto, a logical
        // multi-camera). Taking the first id the service lists is how a "1x"
        // viewfinder ends up on an ultra-wide: the ids are not ordered by
        // focal length. Prefer the lens whose field of view is closest to
        // normal, then the physically largest sensor, which is the main one on
        // every phone that names them.
        if (matching.size <= 1) return matching.firstOrNull()
        return matching.maxByOrNull { id ->
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull()
            val focal = chars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull() ?: 0f
            val sensorWidth = chars?.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 0f
            val pixels = chars?.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                ?.let { it.width.toLong() * it.height } ?: 0L
            OeaCameraOptics.mainLensRank(focal, sensorWidth, pixels)
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            opening = false
            device = camera
            createSession()
        }

        override fun onClosed(camera: CameraDevice) {
            opening = false
            if (device === camera) device = null
        }

        override fun onDisconnected(camera: CameraDevice) {
            opening = false
            if (device === camera) device = null
            runCatching { camera.close() }
            report("Another app took the camera")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            opening = false
            if (device === camera) device = null
            runCatching { camera.close() }
            report(
                // These constants are declared on CameraDevice.StateCallback, which
                // this object implements, so they are visible unqualified.
                when (error) {
                    ERROR_CAMERA_IN_USE -> "Another app is using the camera"
                    ERROR_MAX_CAMERAS_IN_USE -> "This phone cannot open another camera right now"
                    ERROR_CAMERA_DISABLED -> "The camera is disabled on this phone"
                    ERROR_CAMERA_DEVICE -> "The camera reported a hardware fault"
                    ERROR_CAMERA_SERVICE -> "The camera service stopped responding"
                    else -> "The camera could not start (error $error)"
                }
            )
        }
    }

    /**
     * Closes everything the camera holds.
     *
     * Normally the camera thread's job, but a destroyed surface arrives on the UI
     * thread while a queued teardown may still be running, so the body is guarded:
     * two closes of the same objects must not interleave and leave the device open.
     */
    private fun closeCamera() {
        synchronized(teardownLock) {
            runCatching { session?.close() }
            session = null
            previewRequest = null
            runCatching { device?.close() }
            device = null
            closeReader()
            runCatching { previewSurface?.release() }
            previewSurface = null
            opening = false
        }
    }

    private fun closeReader() {
        runCatching { jpegReader?.close() }
        jpegReader = null
        stillSize = null
    }

    private fun characteristics(): CameraCharacteristics? {
        val id = cameraId ?: return null
        return runCatching { manager?.getCameraCharacteristics(id) }.getOrNull()
    }

    private fun streamConfig(): android.hardware.camera2.params.StreamConfigurationMap? =
        runCatching { characteristics()?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) }.getOrNull()

    private fun choosePreviewSize(): Size {
        val sizes = runCatching { streamConfig()?.getOutputSizes(SurfaceTexture::class.java)?.map { it.width to it.height } }
            .getOrNull()
            .orEmpty()
        val picked = OeaCameraOptics.bestAspectSize(sizes, aspectMode.ratio, 1920L * 1080L) ?: (1280 to 720)
        return Size(picked.first, picked.second)
    }

    /**
     * The still buffer to register.
     *
     * The chip and Camera2 speak the same language here, and it is the sensor's:
     * every size a camera lists is expressed in the sensor's own coordinates, and
     * "4:3" is the shape of the frame whichever way the phone is held. So the
     * chip's ratio is asked for as it stands. A phone held upright then saves
     * that frame stood on end, and the EXIF tag on the delivered JPEG is what
     * turns it — no transposition belongs at this point.
     *
     * (Transposing here would be the tempting mistake: every size a camera
     * offers is wider than it is tall, so a 3:4 request matches nothing at all
     * and the aspect helper falls back to whichever shape is nearest.)
     */
    private fun chooseJpegSize(): Size {
        val sizes = runCatching { streamConfig()?.getOutputSizes(ImageFormat.JPEG)?.map { it.width to it.height } }
            .getOrNull()
            .orEmpty()
        val picked = OeaCameraOptics.bestAspectSize(sizes, aspectMode.ratio, OeaCameraApp.MAX_JPEG_PIXELS) ?: (1920 to 1080)
        return Size(picked.first, picked.second)
    }

    private fun chooseVideoSize(): Size {
        val sizes = runCatching { streamConfig()?.getOutputSizes(MediaRecorder::class.java)?.map { it.width to it.height } }
            .getOrNull()
            .orEmpty()
        val wanted = OeaCameraApp.videoQuality(activity)
        // The quality preset is a 16:9 size, so it used to win outright and the
        // aspect chip was ignored for video on every phone: recording with 1:1
        // selected produced a 9:16 clip whose top and bottom were never in the
        // frame. The chip now decides the shape and the preset decides how big
        // that shape is - a 4:3 chip records 4:3 at the preset's height rather
        // than a 16:9 clip the viewfinder never showed.
        if (aspectMode == AspectMode.FULL) {
            if (sizes.any { it.first == wanted.width && it.second == wanted.height }) {
                return Size(wanted.width, wanted.height)
            }
            val picked = OeaCameraOptics.bestAspectSize(sizes, 0f, 1920L * 1080L) ?: (1280 to 720)
            return Size(picked.first, picked.second)
        }
        // The biggest size the camera offers at the chip's shape.
        val chosen = sizes
            .filter { it.first > 0 && it.second > 0 }
            .filter { OeaCameraOptics.matchesAspect(it.first, it.second, aspectMode.ratio, 0.02f) }
            .maxByOrNull { it.first.toLong() * it.second }
        if (chosen != null) return Size(chosen.first, chosen.second)
        // No offered size has this shape. Record what the camera can actually
        // do rather than a size it will refuse - the viewfinder's coverage note
        // is what keeps that from being a silent surprise.
        val picked = OeaCameraOptics.bestAspectSize(sizes, 0f, 4_000_000L) ?: (1280 to 720)
        return Size(picked.first, picked.second)
    }

    /**
     * The qualities this camera can really record: a size the sensor
     * offers, at a frame rate its auto-exposure can actually run.
     */
    override fun supportedVideoQualities(): List<VideoQuality> {
        val sizes = runCatching { streamConfig()?.getOutputSizes(MediaRecorder::class.java)?.toList() }
            .getOrNull().orEmpty()
        val ranges = runCatching {
            characteristics()?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList()
        }.getOrNull().orEmpty()
        val ceiling = ranges.maxOfOrNull { it.upper } ?: 30
        return VideoQuality.values().filter { quality ->
            quality.fps <= ceiling && sizes.any { it.width == quality.width && it.height == quality.height }
        }.ifEmpty { listOf(VideoQuality.FHD_30, VideoQuality.HD_30) }
    }

    // ------------------------------------------------------------- session

    private fun recreateSession() {
        val camera = device ?: return
        if (textureView.surfaceTexture == null) return
        runCatching { session?.close() }
        session = null
        createSession(camera)
    }

    private fun createSession() {
        val camera = device ?: return
        createSession(camera)
    }

    @Suppress("DEPRECATION")
    private fun createSession(camera: CameraDevice) {
        val texture = textureView.surfaceTexture ?: return
        val preview = choosePreviewSize()
        previewSize = preview
        texture.setDefaultBufferSize(preview.width, preview.height)
        onPreviewBuffer(
            OeaCameraOptics.aspectOf(preview.width, preview.height),
            OeaCameraOptics.previewRotation(
                bufferAspect = OeaCameraOptics.aspectOf(preview.width, preview.height),
                sensorRotation = OeaCameraOptics.rotationDegrees(sensorOrientation, deviceRotationDegrees(), front),
                portraitWindow = textureView.height >= textureView.width
            )
        )
        val surface = Surface(texture)
        runCatching { previewSurface?.release() }
        previewSurface = surface
        closeReader()
        val jpegSize = chooseJpegSize()
        val reader = runCatching { ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2) }.getOrNull()
        jpegReader = reader
        stillSize = if (reader != null) jpegSize else null
        if (reader != null) {
            reader.setOnImageAvailableListener({ r -> onJpegAvailable(r) }, handler)
        }
        var builder = runCatching { camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW) }.getOrNull()
        if (builder == null) {
            report("The camera refused a preview request")
            return
        }
        // The repeating request is preview-only. Sending every preview frame
        // to the JPEG ImageReader wastes bandwidth and can trigger unstable
        // vendor flash/AE behaviour; the reader remains a session output for
        // explicit still-capture requests below.
        builder.addTarget(surface)
        val previewBuilder = builder
        set(previewBuilder, CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        applyFocusDefaults(previewBuilder)
        // The LED itself is decided per capture: this repeating request can ask
        // for flash *metering* (the flash chip sets AE_MODE_ON_AUTO_FLASH or
        // _ON_ALWAYS_FLASH through setFlash), and only TORCH, set below, keeps the
        // light on. A still capture repeats the same decision, because that is
        // the request that can actually fire.
        set(previewBuilder, CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        set(previewBuilder, CaptureRequest.FLASH_MODE, if (flashMode == FlashMode.TORCH) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
        applyZoom(previewBuilder)
        applyExposure(previewBuilder)
        previewRequest = previewBuilder
        val targets = ArrayList<Surface>()
        targets.add(surface)
        if (reader != null) targets.add(reader.surface)
        try {
            camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (!running) {
                        runCatching { configured.close() }
                        return
                    }
                    session = configured
                    val started = runCatching { configured.setRepeatingRequest(previewBuilder.build(), null, handler) }
                    if (started.isFailure) {
                        report("The preview could not start: ${started.exceptionOrNull()?.message ?: "camera busy"}")
                        return
                    }
                    deliver {
                        onStatus(null)
                        applyPreviewTransform()
                        onReady()
                    }
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    report("The camera refused this preview size")
                }
            }, handler)
        } catch (error: Throwable) {
            report("The preview could not be created: ${error.message ?: "camera busy"}")
        }
    }

    /** Puts a changed exposure onto the running preview. */
    override fun refreshExposure() = onCamera {
        val builder = previewRequest ?: return@onCamera
        applyExposure(builder)
        updateRepeating()
    }

    private fun updateRepeating() {
        val builder = previewRequest ?: return
        val active = session ?: return
        runCatching { active.setRepeatingRequest(builder.build(), null, handler) }
    }

    /**
     * How the *phone* is being held, in degrees.
     *
     * This used to return a hard 0 whenever the activity was locked to
     * portrait, on the reasoning that "the window never rotates". The window
     * does not, but the sensor correction is not about the window: it is how
     * far the delivered frame has to be turned to be upright, and that depends
     * on how the phone is physically held. Feeding in a constant 0 meant the
     * viewfinder turned a landscape buffer inside a portrait window and hid
     * most of it, and the same wrong value went into JPEG_ORIENTATION, so a
     * still could be tagged "already upright" while its pixels were sideways.
     *
     * Reading the real rotation is correct for both cases the lock produces:
     * held upright it is 0 and nothing changes, and held sideways the buffer is
     * turned so the preview reads right in the portrait window - which is what
     * the window lock was trying to approximate.
     */
    private fun deviceRotationDegrees(): Int {
        val rotation = runCatching {
            (textureView.display ?: activity.windowManager.defaultDisplay).rotation
        }.getOrDefault(Surface.ROTATION_0)
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    /**
     * The preview transform. Without this the buffer is stretched into the
     * window's shape and, on a portrait phone, drawn sideways — which is
     * exactly what the first version did.
     */
    private fun applyPreviewTransform() {
        val size = previewSize ?: return
        val viewWidth = textureView.width.toFloat()
        val viewHeight = textureView.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return
        // The turn is decided by the buffer that actually arrived, not by the
        // sensor's mounting plus an assumption about how frames are delivered.
        val rotation = OeaCameraOptics.previewRotation(
            bufferAspect = OeaCameraOptics.aspectOf(size.width, size.height),
            sensorRotation = OeaCameraOptics.rotationDegrees(sensorOrientation, deviceRotationDegrees(), front),
            portraitWindow = viewHeight >= viewWidth
        )
        val values = OeaCameraOptics.previewMatrix(
            viewWidth, viewHeight,
            size.width.toFloat(), size.height.toFloat(),
            rotation, front
        )
        val matrix = Matrix()
        matrix.setValues(values)
        runCatching { textureView.setTransform(matrix) }
        // What the cover-fit is throwing away, when it is throwing away enough
        // to matter. Silence here was the second half of the sideways-preview
        // defect: the frame was mostly cropped and nothing on screen said so.
        onCoverageChanged(OeaCameraOptics.coverageNote(
            OeaCameraOptics.visibleFraction(
                viewWidth, viewHeight,
                size.width.toFloat(), size.height.toFloat(),
                rotation
            )
        ))
        // The focus square and the portrait band are placed in view space, so
        // they stay correct; the still is cropped from the buffer itself.
    }

    // ---------------------------------------------------------- still capture

    override fun captureStill(callback: (ByteArray?) -> Unit) = onCamera {
        val camera = device
        val active = session
        val reader = jpegReader
        if (camera == null || active == null || reader == null) {
            main.post { callback(null) }
            return@onCamera
        }
        val builder = runCatching { camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE) }.getOrNull()
        if (builder == null) {
            main.post { callback(null) }
            return@onCamera
        }
        builder.addTarget(reader.surface)
        set(builder, CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        set(
            builder,
            CaptureRequest.CONTROL_AE_MODE,
            when (flashMode) {
                FlashMode.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                FlashMode.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                else -> CameraMetadata.CONTROL_AE_MODE_ON
            }
        )
        applyFocusDefaults(builder)
        set(builder, CaptureRequest.FLASH_MODE, if (flashMode == FlashMode.TORCH) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
        // Same turn the viewfinder was built from, so the file matches what was
        // composed on screen. jpegOrientation() measures the buffer and leaves
        // an already-turned device alone.
        set(builder, CaptureRequest.JPEG_ORIENTATION, jpegOrientationDegrees())
        set(builder, CaptureRequest.JPEG_QUALITY, 94.toByte())
        applyZoom(builder)
        applyExposure(builder)
        synchronized(captures) { captures.addLast(PendingCapture(SystemClock.elapsedRealtime(), callback)) }
        armWatchdog()
        val request = builder.build()
        try {
            active.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    deliverImage(null)
                }
            }, handler)
        } catch (error: Throwable) {
            deliverImage(null)
        }
    }

    /**
     * Gives up on a capture that produced no image. It is a queue rather than
     * one timer per shot, because a burst queues several and a single late
     * timer would fail the wrong frame.
     */
    private fun armWatchdog() {
        if (watchdog != null) return
        val tick = object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                val expired = ArrayList<(ByteArray?) -> Unit>()
                synchronized(captures) {
                    while (true) {
                        val head = captures.firstOrNull() ?: break
                        if (now - head.queuedAt < OeaCameraApp.STILL_TIMEOUT_MS) break
                        expired += captures.removeFirst().callback
                    }
                }
                expired.forEach { late -> main.post { late(null) } }
                if (synchronized(captures) { captures.isNotEmpty() }) {
                    handler?.postDelayed(this, 250L)
                } else {
                    watchdog = null
                }
            }
        }
        watchdog = tick
        handler?.postDelayed(tick, 250L)
    }

    private fun onJpegAvailable(reader: ImageReader) {
        val image = runCatching { reader.acquireNextImage() }.getOrNull()
        if (image == null) {
            deliverImage(null)
            return
        }
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { image.close() }
        }
        deliverImage(bytes)
    }

    private fun deliverImage(bytes: ByteArray?) {
        val pending = synchronized(captures) { captures.removeFirstOrNull() } ?: return
        main.post { pending.callback(bytes) }
    }

    private fun deliverPending(bytes: ByteArray?) {
        while (true) {
            val pending = synchronized(captures) { captures.removeFirstOrNull() } ?: return
            main.post { pending.callback(bytes) }
        }
    }

    // ------------------------------------------------------------- focus / pro

    private fun applyFocusDefaults(builder: CaptureRequest.Builder) {
        val modes = runCatching { characteristics()?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) }.getOrNull()
        val wanted = when {
            modes == null -> CameraMetadata.CONTROL_AF_MODE_AUTO
            modes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            modes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) -> CameraMetadata.CONTROL_AF_MODE_AUTO
            else -> modes.firstOrNull() ?: CameraMetadata.CONTROL_AF_MODE_OFF
        }
        set(builder, CaptureRequest.CONTROL_AF_MODE, wanted)
    }

    /**
     * Focus on the point under the finger. The tap is in view space; the
     * metering rectangle is in sensor space, inside the current zoom crop and
     * turned by the same rotation the preview uses.
     */
    override fun focusAt(viewX: Float, viewY: Float, viewWidth: Int, viewHeight: Int) = onCamera {
        if (viewWidth <= 0 || viewHeight <= 0) return@onCamera
        val builder = previewRequest ?: return@onCamera
        val active = session ?: return@onCamera
        val chars = characteristics() ?: return@onCamera
        val sensor = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) }.getOrNull() ?: return@onCamera
        val crop = runCatching { builder.get(CaptureRequest.SCALER_CROP_REGION) }.getOrNull() ?: sensor
        val rotation = OeaCameraOptics.rotationDegrees(sensorOrientation, deviceRotationDegrees(), front)
        val quarterTurn = rotation == 90 || rotation == 270
        val rotatedWidth = if (quarterTurn) (previewSize?.height ?: sensor.height()).toFloat() else (previewSize?.width ?: sensor.width()).toFloat()
        val rotatedHeight = if (quarterTurn) (previewSize?.width ?: sensor.width()).toFloat() else (previewSize?.height ?: sensor.height()).toFloat()
        val scale = OeaCameraOptics.coverScale(
            viewWidth.toFloat(),
            viewHeight.toFloat(),
            (previewSize?.width ?: sensor.width()).toFloat(),
            (previewSize?.height ?: sensor.height()).toFloat(),
            rotation
        )
        // How much of the (rotated, scaled) buffer is actually on screen.
        val visibleFractionX = (viewWidth / (scale * rotatedWidth)).coerceIn(0.05f, 1f)
        val visibleFractionY = (viewHeight / (scale * rotatedHeight)).coerceIn(0.05f, 1f)
        var nx = (viewX / viewWidth - 0.5f) * visibleFractionX
        var ny = (viewY / viewHeight - 0.5f) * visibleFractionY
        // Undo the preview rotation to get back into buffer space.
        val bufferX: Float
        val bufferY: Float
        when (rotation) {
            90 -> {
                bufferX = -ny
                bufferY = nx
            }
            180 -> {
                bufferX = -nx
                bufferY = -ny
            }
            270 -> {
                bufferX = ny
                bufferY = -nx
            }
            else -> {
                bufferX = nx
                bufferY = ny
            }
        }
        val mirrored = if (front) -bufferX else bufferX
        val half = minOf(crop.width(), crop.height()) * 0.07f
        val centreX = crop.left + (mirrored + 0.5f) * crop.width()
        val centreY = crop.top + (bufferY + 0.5f) * crop.height()
        val left = (centreX - half).toInt().coerceIn(crop.left, crop.right - 1)
        val top = (centreY - half).toInt().coerceIn(crop.top, crop.bottom - 1)
        val right = (centreX + half).toInt().coerceIn(crop.left + 1, crop.right)
        val bottom = (centreY + half).toInt().coerceIn(crop.top + 1, crop.bottom)
        val metering = android.hardware.camera2.params.MeteringRectangle(Rect(left, top, right, bottom), 800)
        set(builder, CaptureRequest.CONTROL_AF_REGIONS, arrayOf(metering))
        set(builder, CaptureRequest.CONTROL_AE_REGIONS, arrayOf(metering))
        set(builder, CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
        set(builder, CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
        runCatching { active.capture(builder.build(), null, handler) }
        // Clear the trigger and go back to continuous focus, or the lens stays
        // locked where it last focused for the rest of the session.
        handler?.postDelayed({
            set(builder, CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            applyFocusDefaults(builder)
            updateRepeating()
        }, 1200L)
    }

    /**
     * What this lens lets OEA touch. The answer comes from the camera's own
     * characteristics, so the label under the Pro bars is a fact about this
     * device rather than a promise about cameras in general.
     */
    override fun proStatus(): String {
        val chars = characteristics() ?: return "Camera is still opening"
        val ae = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val iso = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val awb = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        val near = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val parts = ArrayList<String>()
        parts += if (iso == null) "ISO locked by the camera" else "ISO ${iso.lower}–${iso.upper}"
        parts += if (ae == null) "no exposure compensation" else "EV ${ae.lower} to ${ae.upper}"
        parts += if ((awb?.size ?: 0) <= 2) "white balance fixed" else "white balance: ${awb?.size ?: 0} modes"
        parts += if (near <= 0f) "no manual focus" else "focus to ${"%.0f".format(100f / near)} cm"
        return parts.joinToString(" · ")
    }

    /** Writes the Pro values into the running request; unsupported values are skipped, not faked. */
    override fun applyPro(isoPercent: Int, evPercent: Int, awbPick: Int, focusPercent: Int) = onCamera {
        val builder = previewRequest ?: return@onCamera
        val chars = characteristics() ?: return@onCamera
        val isoRange = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) }.getOrNull()
        val aeRange = runCatching { chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) }.getOrNull()
        val timeRange = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) }.getOrNull()
        val near = runCatching { chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) }.getOrNull() ?: 0f
        if (isoPercent > 0 && isoRange != null) {
            val span = isoRange.upper - isoRange.lower
            set(builder, CaptureRequest.SENSOR_SENSITIVITY, isoRange.lower + span * isoPercent / 100)
            if (timeRange != null) {
                val fraction = 0.03 + 0.97 * (evPercent.coerceIn(0, 200) / 200f)
                set(
                    builder,
                    CaptureRequest.SENSOR_EXPOSURE_TIME,
                    timeRange.lower + ((timeRange.upper - timeRange.lower) * fraction).toLong()
                )
            }
            // Manual sensitivity means the auto-exposure loop has to be off, or
            // it simply overwrites what the slider asked for.
            set(builder, CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        } else {
            set(builder, CaptureRequest.CONTROL_AE_MODE, if (flashMode == FlashMode.AUTO) CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH else CameraMetadata.CONTROL_AE_MODE_ON)
            if (aeRange != null) {
                val steps = aeRange.upper - aeRange.lower
                set(builder, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, aeRange.lower + steps * evPercent / 200)
            }
        }
        val wantedAwb = when (awbPick) {
            1 -> CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT
            2 -> CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT
            3 -> CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT
            4 -> CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
            else -> CameraMetadata.CONTROL_AWB_MODE_AUTO
        }
        val awbModes = runCatching { chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) }.getOrNull()
        val awb = if (awbPick == 0 || awbModes == null || awbModes.contains(wantedAwb)) wantedAwb else CameraMetadata.CONTROL_AWB_MODE_AUTO
        set(builder, CaptureRequest.CONTROL_AWB_MODE, awb)
        if (focusPercent > 0 && near > 0f) {
            set(builder, CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            set(builder, CaptureRequest.LENS_FOCUS_DISTANCE, OeaCameraOptics.focusDioptres(near, focusPercent))
        } else {
            applyFocusDefaults(builder)
        }
        updateRepeating()
    }

    private fun applyZoom(builder: CaptureRequest.Builder) {
        val chars = characteristics() ?: return
        val sensor = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) }.getOrNull() ?: return
        val maxZoom = runCatching { chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) }.getOrNull() ?: 4f
        val applied = zoomValue.coerceIn(1f, if (maxZoom > 1f) maxZoom else 1f)
        if (applied <= 1.001f) {
            set(builder, CaptureRequest.SCALER_CROP_REGION, sensor)
            return
        }
        val width = (sensor.width() / applied).toInt().coerceAtLeast(1)
        val height = (sensor.height() / applied).toInt().coerceAtLeast(1)
        val cx = sensor.centerX()
        val cy = sensor.centerY()
        val crop = Rect(cx - width / 2, cy - height / 2, cx + width / 2, cy + height / 2)
        set(builder, CaptureRequest.SCALER_CROP_REGION, crop)
    }

    /**
     * Puts the chosen exposure on a request, in the units this lens
     * counts: [CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP] says how
     * many raw steps make one stop, and the range is in those same steps.
     */
    private fun applyExposure(builder: CaptureRequest.Builder) {
        val steps = OeaCameraApp.exposureSteps(activity)
        val chars = characteristics() ?: return
        val range = runCatching { chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) }.getOrNull() ?: return
        if (steps == 0) {
            // The builder outlives one frame: it is the repeating preview
            // request. Returning early here left the previous compensation on
            // it, so the chip said "EV 0" while the camera stayed at "+3".
            set(builder, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0.coerceIn(range.lower, range.upper))
            return
        }
        val step = runCatching { chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) }.getOrNull() ?: return
        val denominator = step.denominator.toDouble()
        if (step.numerator == 0 || denominator == 0.0) return
        val perStop = (denominator / step.numerator.toDouble()).roundToInt().coerceAtLeast(1)
        val wanted = (steps * perStop).coerceIn(range.lower, range.upper)
        set(builder, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, wanted)
    }

    private fun aeMode(mode: FlashMode): Int = when (mode) {
        FlashMode.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
        FlashMode.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
        else -> CameraMetadata.CONTROL_AE_MODE_ON
    }

    /** A request key this phone does not support is skipped, not fatal. */
    private fun <T> set(builder: CaptureRequest.Builder, key: CaptureRequest.Key<T>, value: T) {
        runCatching { builder.set(key, value) }
    }

    // ------------------------------------------------------------------ video

    override fun startVideoRecording(withAudio: Boolean, captureRateHz: Float, onError: (String) -> Unit) = onCamera {
        val camera = device ?: run {
            onError("The camera is not ready")
            return@onCamera
        }
        val texture = textureView.surfaceTexture ?: run {
            onError("The preview is not ready")
            return@onCamera
        }
        try {
            val dir = File(activity.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES), "OEA")
            dir.mkdirs()
            val file = File(dir, "OEA_VID_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4")
            recordingFile = file
            val size = chooseVideoSize()
            @Suppress("DEPRECATION")
            val created = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(activity) else MediaRecorder()
            created.apply {
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                if (withAudio) setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                if (withAudio) {
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioEncodingBitRate(128_000)
                    setAudioSamplingRate(44_100)
                }
                val quality = OeaCameraApp.videoQuality(activity)
                val sameSize = quality.width == size.width && quality.height == size.height
                setVideoSize(size.width, size.height)
                setVideoFrameRate(if (sameSize) quality.fps else 30)
                setVideoEncodingBitRate(if (sameSize) quality.bitRate else if (size.width >= 1920) 16_000_000 else 9_000_000)
                // Without this a portrait recording plays on its side forever.
                setOrientationHint(OeaCameraOptics.rotationDegrees(sensorOrientation, deviceRotationDegrees(), front))
                if (captureRateHz > 0f) {
                    // The documented time-lapse pair: the encoder is told frames
                    // arrive at captureRateHz while the track is stamped at the
                    // normal frame rate, so the file plays back accelerated.
                    runCatching { setCaptureRate(captureRateHz.toDouble()) }
                }
                setOutputFile(file.absolutePath)
                prepare()
            }
            recorder = created
            val recorderSurface = created.surface
            // The record session previews through the viewfinder's own surface,
            // at the viewfinder's own buffer size. Resizing the texture to the
            // video size here left the preview stretched for the whole clip:
            // setTransform had been computed for the old buffer dimensions and
            // was only recomputed when the still session came back.
            val previewSurfaceForRecording = previewSurface ?: Surface(texture).also { previewSurface = it }
            runCatching { session?.close() }
            session = null
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            builder.addTarget(previewSurfaceForRecording)
            builder.addTarget(recorderSurface)
            set(builder, CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            applyFocusDefaults(builder)
            if (captureRateHz > 0f) {
                set(
                    builder,
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    android.util.Range(captureRateHz.toInt().coerceAtLeast(1), 30)
                )
            }
            applyZoom(builder)
            val request = builder.build()
            camera.createCaptureSession(listOf(previewSurfaceForRecording, recorderSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    session = configured
                    val started = runCatching {
                        configured.setRepeatingRequest(request, null, handler)
                        created.start()
                    }
                    if (started.isFailure) {
                        endRecording(keepFile = false)
                        onError("Recording could not start")
                    }
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    endRecording(keepFile = false)
                    onError("The camera refused to record at this size")
                }
            }, handler)
        } catch (error: Throwable) {
            endRecording(keepFile = false)
            onError("Recording could not start: ${error.message ?: "unknown error"}")
        }
    }

    /**
     * Closes the recorder on the camera thread and rebuilds the still session,
     * then hands the finished file back on the main thread. The UI never waits
     * for it, so a slow encoder cannot freeze the shutter.
     */
    override fun stopVideoRecording(onDone: (File?) -> Unit) {
        onCamera {
            val finished = endRecording(keepFile = true)
            if (device != null) createSession()
            main.post { onDone(finished) }
        }
    }

    /** Returns the finished file when [keepFile] is true and something was recording. */
    private fun endRecording(keepFile: Boolean): File? {
        val active = recorder
        recorder = null
        if (active != null) {
            // stop() throws when no frames were ever written; the file is then
            // empty and is dropped by the caller's length check.
            runCatching { active.stop() }
            runCatching { active.reset() }
            runCatching { active.release() }
        }
        runCatching { session?.close() }
        session = null
        val file = recordingFile
        recordingFile = null
        if (!keepFile) {
            file?.delete()
            return null
        }
        if (active == null) return null
        return file?.takeIf { it.isFile && it.length() > 0L } ?: run {
            file?.delete()
            null
        }
    }

    // ----------------------------------------------------------------- status

    private fun report(message: String) {
        deliver { onStatus(message) }
    }

    private fun offerSystemCamera() {
        // Nothing to post: the screen shows "tap to use the system camera".
    }
}
