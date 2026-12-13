package com.oea.launcher.miniapps

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.MediaActionSound
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.exifinterface.media.ExifInterface
import com.oea.engine.net.qr.QrCodes
import com.oea.engine.net.qr.QrScannerView
import com.oea.launcher.R
import com.oea.launcher.camera.OeaCameraCallbacks
import com.oea.launcher.camera.OeaCameraChrome
import com.oea.launcher.camera.OeaCameraOptics
import com.oea.launcher.camera.OeaCameraPipeline
import com.oea.launcher.camera.OeaCameraSession
import com.oea.launcher.camera.OeaCameraWorker
import com.oea.launcher.camera.OeaCountdownOverlay
import com.oea.launcher.camera.OeaLevelView
import com.oea.launcher.camera.OeaRecordingPill
import com.oea.launcher.camera.OeaTorch
import com.oea.launcher.camera.OeaZoomBadge
import com.oea.launcher.ui.OeaInsets
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaThumbnails
import com.oea.launcher.ui.OeaType
import com.oea.launcher.widgets.OeaWidgetStudio
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import java.util.concurrent.Executors

/**
 * OEA Camera — a real Camera2 app, not a wrapper around somebody else's.
 *
 * What changed from the first version (all of it was found by comparing this
 * screen against what `CameraCharacteristics` and the rest of OEA already do):
 *
 * - **The preview is upright.** The texture was drawn raw, so on a portrait
 *   phone the picture was sideways and stretched to the window's shape. It is
 *   now rotated by the sensor/display difference and centre-cropped to cover,
 *   using the same arithmetic Android's own samples use (and the engine's QR
 *   scanner already used), with the front camera mirrored.
 * - **A still is a photo, not a screenshot.** The shutter used to save whatever
 *   the preview texture held — 1280×720, already distorted. It now captures
 *   through a JPEG [ImageReader] at the sensor's own resolution, carries the
 *   correct EXIF orientation, and only falls back to the texture if the camera
 *   refuses the request.
 * - **The settings do what they say.** Location tag writes GPS into the EXIF,
 *   the shutter sound is playable, flash and zoom reach the running request,
 *   the aspect chip really changes the buffer and crops the file, and the Pro
 *   focus bar no longer pushes the lens to infinity when you ask for close.
 * - **Tap-to-focus lands where you tapped** (view space → sensor space, crop
 *   region and rotation included) and returns to continuous focus instead of
 *   latching.
 * - **Video is rotated and audited.** `setOrientationHint` is written from the
 *   same maths as the stills, a bit rate is chosen for the size, and the
 *   microphone is requested instead of silently leaving every clip mute.
 * - **QR works offline.** It used to ask for a third-party zxing *client* that
 *   almost no phone has; it now uses OEA's own engine scanner (Camera2 + ZXing,
 *   already shipped for game invite codes) and can also read a code out of a
 *   picture. Nothing is uploaded anywhere.
 * - **Document mode is a scan.** It used to hand over to the phone's camera; it
 *   now captures and runs a real paper-scan pass (white and black levels found
 *   from the frame's own histogram).
 * - **The camera is released when you leave**, errors are shown with a retry
 *   instead of a black rectangle, and the torch is owned by [OeaTorch] like
 *   every other torch in OEA.
 *
 * Modes: Photo, Video, Portrait (face-guided softening), Night (shadow lift), Pro,
 * QR, Document, Time-lapse. Flash Auto/On/Off/Torch, timer 0–10 s, a real burst,
 * grid, aspect, filters, pinch and slider zoom, a captured-photo sheet with
 * Share / Edit in EMAGE / Night pass / face blur / background softening, and a
 * settings sheet where every switch is wired to something.
 */
object OeaCameraApp {

    private const val PREFS = "oea_camera_v2"
    const val KEY_FLASH = "flash"
    const val KEY_TIMER = "timer"
    const val KEY_GRID = "grid"
    const val KEY_ASPECT = "aspect"
    const val KEY_PERMISSION_ASKED = "permission_asked"
    const val KEY_FILTER = "filter"
    const val KEY_FACING = "facing_front"
    const val KEY_ZOOM = "zoom"
    const val KEY_HDR = "hdr"
    const val KEY_LOCATION = "location"
    const val KEY_SHUTTER_SOUND = "shutter_sound"
    private const val KEY_PRIVACY_BLUR = "privacy_blur"
    private const val KEY_BURST = "burst_frames"
    const val KEY_PENDING_SYSTEM_CAPTURE = "pending_system_capture"
    private const val KEY_MIRROR_SELFIE = "mirror_selfie"
    private const val KEY_LEVEL = "level"
    private const val KEY_VIDEO_QUALITY = "video_quality"
    private const val KEY_EXPOSURE = "exposure_steps"

    const val REQUEST_SYSTEM_PHOTO = 3001
    const val REQUEST_SYSTEM_VIDEO = 3004
    const val REQUEST_QR_PICTURE = 3002
    const val REQUEST_CAMERA_PERMISSION = 2001
    const val REQUEST_LOCATION_PERMISSION = 2002
    const val REQUEST_MIC_PERMISSION = 2003

    /** The largest still OEA will ask for. Read by the session, which owns the request. */
    internal const val MAX_JPEG_PIXELS = 12_000_000L
    /**
     * How long a queued still may wait for its JPEG before it is answered as failed.
     *
     * A camera that accepts a capture and then says nothing must not hang the shutter.
     */
    internal const val STILL_TIMEOUT_MS = 5000L

    /** The white-balance stops the WB bar walks through, in that order. */
    internal val WB_NAMES = listOf("auto", "tungsten", "fluorescent", "daylight", "cloudy")

    /** Developing a frame (filters, night pass, face blur, encode) never runs on the UI thread. */
    private val CAPTURE = Executors.newSingleThreadExecutor { task ->
        Thread(task, "OeaCameraDevelop").apply { isDaemon = true }
    }

    // ------------------------------------------------------------------ settings

    fun burstCount(host: Activity): Int = prefs(host).getInt(KEY_BURST, 1).coerceIn(1, 10)

    fun setBurstCount(host: Activity, frames: Int) {
        prefs(host).edit().putInt(KEY_BURST, frames.coerceIn(1, 10)).apply()
    }

    /** OEA's own shutter effect: blur every face Android can find. */
    fun privacyBlur(host: Activity): Boolean = prefs(host).getBoolean(KEY_PRIVACY_BLUR, false)

    fun setPrivacyBlur(host: Activity, value: Boolean) {
        prefs(host).edit().putBoolean(KEY_PRIVACY_BLUR, value).apply()
    }

    /**
     * Whether a front-camera photo is saved the way the preview showed it.
     *
     * Camera2 delivers the front sensor's image un-mirrored while every preview
     * mirrors it, so a selfie used to flip between the screen and the file. On by
     * default, because that is what the user framed.
     */
    fun mirrorSelfies(host: Activity): Boolean = prefs(host).getBoolean(KEY_MIRROR_SELFIE, true)

    fun setMirrorSelfies(host: Activity, value: Boolean) {
        prefs(host).edit().putBoolean(KEY_MIRROR_SELFIE, value).apply()
    }

    /** The horizon level, shown in the still modes. */
    fun levelEnabled(host: Activity): Boolean = prefs(host).getBoolean(KEY_LEVEL, true)

    fun setLevelEnabled(host: Activity, value: Boolean) {
        prefs(host).edit().putBoolean(KEY_LEVEL, value).apply()
    }

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** A short message. Never throws: a toast on a dying activity is not a crash. */
    fun toast(host: Activity, message: String) {
        runCatching { android.widget.Toast.makeText(host, message, android.widget.Toast.LENGTH_SHORT).show() }
    }

    /**
     * Develops a bitmap that did not come from the camera — a system-camera thumbnail.
     * The pipeline is the only thing that writes a file, so this is a doorway to it
     * rather than a second copy of the same code.
     */
    fun saveProcessed(
        host: Activity,
        source: Bitmap,
        mode: CaptureMode,
        filter: FilterMode,
        privacy: Boolean,
        aspect: Float,
        hdr: Boolean,
        orientationTag: Int,
        withLocation: Boolean
    ): File? = OeaCameraPipeline.saveProcessed(
        host = host,
        source = source,
        mode = mode,
        filter = filter,
        privacy = privacy,
        aspect = aspect,
        hdr = hdr,
        orientationTag = orientationTag,
        withLocation = withLocation
    )

    /** One stored enum, falling back when the saved name is gone or unknown. */
    fun <T : Enum<T>> stored(context: Context, key: String, values: Array<T>, fallback: T): T {
        val saved = prefs(context).getString(key, null) ?: return fallback
        return values.firstOrNull { it.name == saved } ?: fallback
    }

    // -------------------------------------------------------------------- enums

    enum class FlashMode { AUTO, ON, OFF, TORCH }

    enum class TimerMode(val seconds: Int, val label: String) { OFF(0, "Off"), S3(3, "3s"), S5(5, "5s"), S10(10, "10s") }

    enum class GridMode(val label: String) { OFF("Off"), GRID_3X3("3×3"), GRID_4X4("4×4"), GOLDEN("Golden"), DIAGONAL("Diagonal") }

    enum class AspectMode(val label: String, val ratio: Float) {
        R_4_3("4:3", 4f / 3f),
        R_16_9("16:9", 16f / 9f),
        R_1_1("1:1", 1f),
        FULL("Full", 0f)
    }

    enum class FilterMode(val label: String) { NONE("None"), MONO("Mono"), SEPIA("Sepia"), VIVID("Vivid"), COOL("Cool"), WARM("Warm"), NOIR("Noir") }

    /**
     * Recording sizes and frame rates OEA will offer.
     *
     * Video used to be fixed at one size and 30fps whatever the phone could
     * do, so a camera that records 4K or 60fps was held to the lowest common
     * denominator, and a slow one was asked for more than it had.
     */
    enum class VideoQuality(val label: String, val width: Int, val height: Int, val fps: Int, val bitRate: Int) {
        UHD_30("4K · 30 fps", 3840, 2160, 30, 45_000_000),
        FHD_60("1080p · 60 fps", 1920, 1080, 60, 24_000_000),
        FHD_30("1080p · 30 fps", 1920, 1080, 30, 16_000_000),
        HD_60("720p · 60 fps", 1280, 720, 60, 12_000_000),
        HD_30("720p · 30 fps", 1280, 720, 30, 9_000_000),
        SD_30("480p · 30 fps", 854, 480, 30, 5_000_000);

        companion object {
            fun of(name: String?): VideoQuality? = values().firstOrNull { it.name == name }
        }
    }

    /** The recording quality to use, falling back to 1080p 30. */
    fun videoQuality(host: Activity): VideoQuality =
        VideoQuality.of(prefs(host).getString(KEY_VIDEO_QUALITY, VideoQuality.FHD_30.name))
            ?: VideoQuality.FHD_30

    fun setVideoQuality(host: Activity, value: VideoQuality) =
        prefs(host).edit().putString(KEY_VIDEO_QUALITY, value.name).apply()

    /**
     * Exposure compensation in stops, for every mode — not just Pro.
     *
     * Brightening or darkening a picture is the control people reach for
     * after tapping to focus, and it used to exist only inside Pro's sliders,
     * so a backlit scene in Photo had no answer but to move.
     */
    fun exposureSteps(host: Activity): Int = prefs(host).getInt(KEY_EXPOSURE, 0).coerceIn(-3, 3)

    fun setExposureSteps(host: Activity, steps: Int) =
        prefs(host).edit().putInt(KEY_EXPOSURE, steps.coerceIn(-3, 3)).apply()

    enum class CaptureMode(val label: String, val desc: String) {
        PHOTO("Photo", "Standard capture · the contrast push is in settings"),
        VIDEO("Video", "Record with stabilization and mic control"),
        PORTRAIT("Portrait", "Gentle face-guided softening · not depth segmentation"),
        NIGHT("Night", "Lifts shadows and calms colour noise in the dark"),
        PRO("Pro", "ISO, exposure, white balance, focus — as far as this lens obeys"),
        QR("QR", "Scan a QR code with OEA's own camera, or from a picture"),
        DOC("Document", "Captures and flattens the page into a clean scan"),
        TIMELAPSE("Time-lapse", "Records at 6 fps, plays at 30 — five times faster")
    }

    // ------------------------------------------------------- outside-caller support

    @Suppress("DEPRECATION")
    fun outputUri(intent: Intent?): Uri? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java)
        else intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT)
    }

    fun isExternalCapture(host: Activity): Boolean =
        host.intent?.action == MediaStore.ACTION_IMAGE_CAPTURE || host.intent?.action == MediaStore.ACTION_VIDEO_CAPTURE

    /** Copies a private file into a caller-owned output URI without ever exposing file://. */
    private fun copyToUri(context: Context, file: File, target: Uri): Boolean = try {
        context.contentResolver.openOutputStream(target)?.use { out -> file.inputStream().use { it.copyTo(out) } } != null
    } catch (_: Throwable) {
        false
    }

    fun providerUri(context: Context, file: File): Uri? =
        runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file) }.getOrNull()

    private fun finishExternalCapture(host: Activity, target: Uri?, file: File, mime: String): Boolean {
        val resultUri = if (target != null) {
            if (!copyToUri(host, file, target)) return false
            target
        } else {
            providerUri(host, file) ?: return false
        }
        host.setResult(Activity.RESULT_OK, Intent().setDataAndType(resultUri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        host.finish()
        return true
    }

    /**
     * Results from the two things the camera hands to another app: the system
     * camera fallback and the picture a QR code is read out of. Keeping this in
     * the camera app means an incoming ACTION_IMAGE_CAPTURE flow and an in-app
     * fallback use the same provider-safe result path.
     */
    fun handleActivityResult(host: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode == REQUEST_QR_PICTURE) {
            val uri = data?.data
            if (resultCode != Activity.RESULT_OK || uri == null) {
                toast(host, "No picture selected")
                return true
            }
            OeaCameraScreen.decodeQrPicture(host, uri)
            return true
        }
        if (requestCode != REQUEST_SYSTEM_PHOTO && requestCode != REQUEST_SYSTEM_VIDEO) return false

        val p = prefs(host)
        val pendingPath = p.getString(KEY_PENDING_SYSTEM_CAPTURE, null)
        p.edit().remove(KEY_PENDING_SYSTEM_CAPTURE).apply()
        val pendingFile = pendingPath?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L }
        val target = outputUri(host.intent)
        if (resultCode != Activity.RESULT_OK) {
            pendingFile?.delete()
            if (isExternalCapture(host)) {
                host.setResult(Activity.RESULT_CANCELED)
                host.finish()
            }
            return true
        }
        val video = host.intent?.action == MediaStore.ACTION_VIDEO_CAPTURE && requestCode == REQUEST_SYSTEM_VIDEO
        if (isExternalCapture(host)) {
            val resultMime = if (video) "video/mp4" else "image/jpeg"
            // If the caller supplied EXTRA_OUTPUT, the system camera already
            // wrote to it. Return that content URI, never a raw path.
            if (target != null) {
                host.setResult(Activity.RESULT_OK, Intent().setDataAndType(target, resultMime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                host.finish()
                return true
            }
            if (pendingFile != null) {
                val uri = providerUri(host, pendingFile)
                if (uri != null) {
                    host.setResult(Activity.RESULT_OK, Intent().setDataAndType(uri, resultMime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    host.finish()
                    return true
                }
            }
            // No output URI and no provider-backed fallback: pass through a
            // camera thumbnail only when one was actually returned. Video
            // callers must never receive a successful empty result.
            if (data != null) host.setResult(Activity.RESULT_OK, data) else host.setResult(Activity.RESULT_CANCELED)
            host.finish()
            return true
        }
        if (pendingFile != null) {
            MediaScannerConnection.scanFile(host, arrayOf(pendingFile.absolutePath), arrayOf("image/jpeg"), null)
            OeaCameraScreen.showCapturedSheet(host, OeaKit(host, OeaTheme.resolve(host)), pendingFile)
            return true
        }
        val thumb = data?.extras?.get("data") as? Bitmap
        if (thumb != null) {
            val saved = saveProcessed(
                host = host,
                source = thumb,
                mode = CaptureMode.PHOTO,
                filter = FilterMode.NONE,
                privacy = false,
                aspect = AspectMode.FULL.ratio,
                hdr = false,
                orientationTag = 1,
                withLocation = false
            )
            thumb.recycle()
            if (saved != null) OeaCameraScreen.showCapturedSheet(host, OeaKit(host, OeaTheme.resolve(host)), saved)
        } else {
            toast(host, "Capture failed")
        }
        return true
    }

    /** Puts the torch out when the camera screen goes to the background. */
    fun onHostPaused(ctx: Context) {
        OeaTorch.off(ctx)
    }

    /** Keeps the torch off while the camera's own viewfinder owns the LED. */
    fun onViewfinderOpen(ctx: Context) {
        OeaTorch.off(ctx)
    }

    /**
     * The camera screen. It lives in [OeaCameraScreen] — the viewfinder and the
     * controls are a different job from this entry point, and keeping them in one
     * object is what made a camera-thread fault look like a screen bug.
     */
    fun build(host: Activity, palette: OeaPalette): View = OeaCameraScreen.build(host, palette)

    // --------------------------------------------------------------- the view bits
}
