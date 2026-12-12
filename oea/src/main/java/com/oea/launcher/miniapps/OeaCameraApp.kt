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
import com.oea.launcher.camera.OeaCameraChrome
import com.oea.launcher.camera.OeaCameraOptics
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
    private const val KEY_FLASH = "flash"
    private const val KEY_TIMER = "timer"
    private const val KEY_GRID = "grid"
    private const val KEY_ASPECT = "aspect"
    private const val KEY_PERMISSION_ASKED = "permission_asked"
    private const val KEY_FILTER = "filter"
    private const val KEY_FACING = "facing_front"
    private const val KEY_ZOOM = "zoom"
    private const val KEY_HDR = "hdr"
    private const val KEY_LOCATION = "location"
    private const val KEY_SHUTTER_SOUND = "shutter_sound"
    private const val KEY_PRIVACY_BLUR = "privacy_blur"
    private const val KEY_BURST = "burst_frames"
    private const val KEY_PENDING_SYSTEM_CAPTURE = "pending_system_capture"
    private const val KEY_MIRROR_SELFIE = "mirror_selfie"
    private const val KEY_LEVEL = "level"
    private const val KEY_VIDEO_QUALITY = "video_quality"
    private const val KEY_EXPOSURE = "exposure_steps"

    private const val REQUEST_SYSTEM_PHOTO = 3001
    private const val REQUEST_SYSTEM_VIDEO = 3004
    private const val REQUEST_QR_PICTURE = 3002
    private const val REQUEST_CAMERA_PERMISSION = 2001
    private const val REQUEST_LOCATION_PERMISSION = 2002
    private const val REQUEST_MIC_PERMISSION = 2003

    private const val BURST_STEP_MS = 340L
    private const val TIME_LAPSE_RATE = 6f
    private const val MAX_JPEG_PIXELS = 12_000_000L
    /** A camera that accepts a capture and then says nothing must not hang the shutter. */
    private const val STILL_TIMEOUT_MS = 5000L

    /** The white-balance stops the WB bar walks through, in that order. */
    private val WB_NAMES = listOf("auto", "tungsten", "fluorescent", "daylight", "cloudy")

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

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun <T : Enum<T>> stored(context: Context, key: String, values: Array<T>, fallback: T): T {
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
    private fun outputUri(intent: Intent?): Uri? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java)
        else intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT)
    }

    private fun isExternalCapture(host: Activity): Boolean =
        host.intent?.action == MediaStore.ACTION_IMAGE_CAPTURE || host.intent?.action == MediaStore.ACTION_VIDEO_CAPTURE

    /** Copies a private file into a caller-owned output URI without ever exposing file://. */
    private fun copyToUri(context: Context, file: File, target: Uri): Boolean = try {
        context.contentResolver.openOutputStream(target)?.use { out -> file.inputStream().use { it.copyTo(out) } } != null
    } catch (_: Throwable) {
        false
    }

    private fun providerUri(context: Context, file: File): Uri? =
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
            decodeQrPicture(host, uri)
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
            showCapturedSheet(host, OeaKit(host, OeaTheme.resolve(host)), pendingFile)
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
            if (saved != null) showCapturedSheet(host, OeaKit(host, OeaTheme.resolve(host)), saved)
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

    // ------------------------------------------------------------------- the app

    /**
     * The Camera, full-screen: the viewfinder fills the window and the controls
     * sit over it in three clear bands — a top bar (aspect, flash, timer, grid,
     * filter, settings), a bottom band (pro controls, zoom, modes, shutter row).
     */
    fun build(host: Activity, palette: OeaPalette): View {
        val kit = OeaKit(host, palette)
        val p = prefs(host)
        var flash = stored(host, KEY_FLASH, FlashMode.values(), FlashMode.AUTO)
        var timer = stored(host, KEY_TIMER, TimerMode.values(), TimerMode.OFF)
        var grid = stored(host, KEY_GRID, GridMode.values(), GridMode.GRID_3X3)
        var filter = stored(host, KEY_FILTER, FilterMode.values(), FilterMode.NONE)
        var aspect = stored(host, KEY_ASPECT, AspectMode.values(), AspectMode.R_4_3)
        var front = p.getBoolean(KEY_FACING, false)
        var zoom = p.getFloat(KEY_ZOOM, 1f).coerceIn(1f, 8f)
        val captureTarget = outputUri(host.intent)
        val externalCapture = isExternalCapture(host)
        var captureMode = if (host.intent?.action == MediaStore.ACTION_VIDEO_CAPTURE) CaptureMode.VIDEO else CaptureMode.PHOTO
        var isRecording = false
        // One capture request at a time: a second tap during a slow capture used to
        // queue another shutter on top of the first.
        var capturing = false
        // Lambdas that the early-built parts of the screen call once the later
        // parts exist: the level's repaint and the last-shot thumbnail.
        var refreshLevelUi: () -> Unit = {}
        var refreshLastShot: (Int) -> Unit = {}
        // Repaints the capture-shape bar when the aspect chip changes.
        var refreshShapePreviewForChip: () -> Unit = {}
        // How many burst frames are still in the air; the shutter re-enables when
        // the last one has been handed back by the camera.
        var shotsOutstanding = 0
        val density = host.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        // Chips are styled when created; this repaints one when its selection changes.
        // The icon has to be tinted here too: setTextColor leaves a compound
        // drawable at whatever colour the chip was born with.
        fun styleChip(view: TextView, selected: Boolean) {
            val foreground = if (selected) palette.onAccent else Color.WHITE
            view.setTextColor(foreground)
            view.background = kit.ripple(
                kit.rounded(
                    if (selected) palette.accent else 0xC8161A22.toInt(),
                    18,
                    if (selected) 0 else 0x38FFFFFF,
                    if (selected) 0 else 1
                ),
                18
            )
            view.compoundDrawablesRelative.forEach { drawable -> drawable?.setTint(foreground) }
        }

        com.oea.launcher.ui.OeaInsets.edgeToEdge(host.window, lightBars = false)
        val root = FrameLayout(host).apply { setBackgroundColor(Color.BLACK) }

        val cameraGranted = host.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!cameraGranted) {
            // A refused permission is still a camera screen, not an error page: it
            // explains what is missing, offers the two ways forward, and points at
            // the system settings once Android stops showing its own dialog.
            val asked = p.getBoolean(KEY_PERMISSION_ASKED, false)
            val canAsk = !asked || ActivityCompat.shouldShowRequestPermissionRationale(host, Manifest.permission.CAMERA)
            val column = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(24), dp(24), dp(24))
            }
            column.addView(
                ImageView(host).apply {
                    setImageResource(R.drawable.oic_photo_camera)
                    setColorFilter(Color.WHITE)
                    background = kit.oval(0x1FFFFFFF)
                    setPadding(dp(16), dp(16), dp(16), dp(16))
                    contentDescription = null
                },
                LinearLayout.LayoutParams(dp(64), dp(64)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(16) }
            )
            column.addView(kit.text("Camera needs permission", 20f, Color.WHITE, OeaType.medium).apply { gravity = Gravity.CENTER })
            column.addView(
                kit.text(
                    if (canAsk) {
                        "Allow the camera to use OEA's own viewfinder, flash, zoom and pro controls. Without it, the system camera still takes photos."
                    } else {
                        "OEA's camera access is switched off in Android settings. Turn on Camera for OEA and come back, or keep using the system camera."
                    },
                    14f,
                    Color.LTGRAY
                ).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(20)) }
            )
            column.addView(kit.primaryButton(if (canAsk) "Allow camera" else "Open app settings", R.drawable.oic_photo_camera) {
                if (canAsk) {
                    p.edit().putBoolean(KEY_PERMISSION_ASKED, true).apply()
                    try {
                        host.requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA_PERMISSION)
                    } catch (_: Throwable) {
                    }
                } else {
                    openAppSettings(host)
                }
            }, LinearLayout.LayoutParams(-1, dp(50)))
            column.addView(
                kit.button("Open system camera", 0xC81C212B.toInt(), Color.WHITE, R.drawable.oic_photo_library) {
                    openSystemCamera(host, captureTarget, if (externalCapture && host.intent?.action == MediaStore.ACTION_VIDEO_CAPTURE) REQUEST_SYSTEM_VIDEO else REQUEST_SYSTEM_PHOTO)
                },
                LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(10) }
            )
            root.addView(column, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            // Granting the permission (or coming back from Android's settings page)
            // used to leave this card on screen forever: the mini-app host resumes
            // the camera helper it never built, and the camera is only built on a
            // fresh render. So the screen itself asks the host to rebuild once the
            // permission is really there. This is the whole first-run path — the
            // card is all a new install sees — so it has to end in a viewfinder.
            val miniApp = host as? OeaMiniAppActivity
            val rebuildWhenGranted: () -> Unit = {
                if (host.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    if (miniApp != null) miniApp.refresh() else runCatching { host.recreate() }
                }
            }
            if (miniApp != null) {
                miniApp.permissionHook = rebuildWhenGranted
                // "Open app settings" returns through onResume, not a permission
                // result, so this path needs the same re-check.
                miniApp.resumeHook = rebuildWhenGranted
            }
            return root
        }

        // ---- viewfinder: full-bleed, grid / filter / status layered on top
        val textureView = TextureView(host).apply {
            // A transformed camera buffer may not cover every view pixel on all
            // vendor TextureView implementations. Transparent uncovered pixels
            // let the root/background and overlays compose correctly instead of
            // TextureView's opaque black fill hiding the intended preview.
            isOpaque = false
        }
        root.addView(textureView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        /**
         * The grid and the crop guide, drawn over the preview panel.
         *
         * It used to be a full-window view. The window is the panel plus whatever
         * letterbox the panel's shape leaves, so the guide compared the still's
         * shape against the *window* and shaded bands the camera was never going to
         * crop — a "Saved area" line across a width the photograph did not have. On
         * the panel, the comparison is between the photograph and the frame it
         * actually comes from, and the two cannot disagree.
         *
         * The panel is the upright sensor frame, so the chip decides a crop *inside*
         * it and Full keeps the panel — which shades nothing, because the whole
         * panel is what gets saved.
         */
        val gridOverlay = GridOverlayView(host, grid)
        gridOverlay.setAspect(OeaCameraOptics.stillAspect(aspect.ratio, true))
        root.addView(gridOverlay, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        /**
         * The last buffer shape the camera reported, so the container can be the
         * upright shape of what the lens is actually sending.
         *
         * Without it the container was the *chip's* shape only, and the matrix
         * underneath turned a landscape buffer inside that container: a 4:3 chip
         * on a portrait phone meant a 3:4 hole holding a 4:3 buffer, showing the
         * middle of the frame while the chip claimed 4:3. The chip still decides
         * the *capture*; this decides what can truthfully be shown of it.
         */
        var previewBufferAspect = 0f
        /**
         * The turn the matrix is using, so the container asks the same question.
         *
         * The container and the matrix must not decide the orientation separately:
         * one sizing the panel for an upright buffer while the other turned that
         * buffer sideways is exactly how a viewfinder ends up showing a cropped
         * corner of the scene.
         */
        var previewTurn = 0
        fun layoutViewfinder() {
            if (root.width <= 0 || root.height <= 0) return
            val portraitWindow = root.height >= root.width
            val ratio = if (previewBufferAspect > 0f) {
                OeaCameraOptics.previewContainerAspect(previewBufferAspect, previewTurn, portraitWindow)
            } else {
                OeaCameraOptics.frameAspect(aspect.ratio, portraitWindow)
            }
            val rect = OeaCameraOptics.cropRect(root.width, root.height, ratio)
            val params = textureView.layoutParams as FrameLayout.LayoutParams
            val width = rect[2] - rect[0]
            val height = rect[3] - rect[1]
            if (params.width != width || params.height != height) {
                params.width = width
                params.height = height
                textureView.layoutParams = params
            }
            // The crop guide belongs on the preview panel, not on the window. The
            // panel is the upright sensor frame; the window is that panel plus the
            // letterbox around it. Drawing the guide across the window compared the
            // still's shape with a shape the lens never produced, so the line said
            // "saved area" across the whole width while the capture was a tall crop
            // of that frame — the guide and the photograph disagreed by exactly the
            // letterbox. Guarded against re-entrant layout: setLayoutParams on a
            // child triggers another layout pass.
            val guideParams = gridOverlay.layoutParams as FrameLayout.LayoutParams
            if (guideParams.width != width || guideParams.height != height) {
                guideParams.width = width
                guideParams.height = height
                gridOverlay.layoutParams = guideParams
            }
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutViewfinder() }

        val studioOverlay = com.oea.launcher.camera.OeaFrameStudio(host)
        var refreshStudio: () -> Unit = {}
        root.addView(studioOverlay, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        textureView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val params = studioOverlay.layoutParams as FrameLayout.LayoutParams
            params.width = textureView.width
            params.height = textureView.height
            studioOverlay.layoutParams = params
        }
        val filterOverlay = View(host).apply { alpha = 0f }
        root.addView(filterOverlay, FrameLayout.LayoutParams(-1, -1))
        val focusView = View(host).apply {
            background = kit.oval(Color.TRANSPARENT, Color.WHITE, dp(2))
            visibility = View.GONE
        }
        root.addView(focusView, FrameLayout.LayoutParams(dp(72), dp(72)))

        // The horizon level sits over the middle of the frame, where the eye is.
        val levelView = OeaLevelView(host)
        root.addView(levelView, FrameLayout.LayoutParams(dp(260), dp(64), Gravity.CENTER))

        val zoomBadge = OeaZoomBadge(host)
        root.addView(
            zoomBadge,
            FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(96) }
        )
        val recordingPill = OeaRecordingPill(host)
        root.addView(
            recordingPill,
            FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(96) }
        )
        // What the shutter is doing while a phone develops a picture; a still with
        // effects can take a second and a half, and a dead shutter reads as broken.
        val countdown = OeaCountdownOverlay(host)
        // What the viewfinder cannot show. A cover-fit crops the edges to fill the
        // panel; when that crop is large enough to compose against, it is stated
        // rather than left for the user to discover in the finished picture.
        val coverageNote = kit.text("", 11.5f, Color.WHITE).apply {
            background = kit.rounded(0xC0101216.toInt(), 100)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            visibility = View.GONE
        }
        root.addView(
            coverageNote,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(196)
            }
        )
        val savingPill = kit.text("Saving…", 12f, Color.WHITE).apply {
            background = kit.rounded(0xC0101216.toInt(), 100)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            visibility = View.GONE
        }
        root.addView(
            savingPill,
            FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(146) }
        )

        // A camera that cannot start says so, and one tap tries again — instead of
        // leaving the user looking at a black rectangle with working buttons.
        // The status card is created before the camera object, but its tap action
        // belongs to the camera object, so it is filled in a moment later.
        var retryAction: (() -> Unit)? = null
        val statusView = kit.text("", 13f, Color.WHITE).apply {
            setBackgroundColor(0xCC000000.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(12), dp(18), dp(12))
            visibility = View.GONE
            isClickable = true
        }
        root.addView(statusView, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        statusView.setOnClickListener {
            statusView.visibility = View.GONE
            retryAction?.invoke()
        }

        // A flat wash can never be the real colour matrix (that needs a shader on the
        // preview surface), but it can at least be *derived* from the same matrix the
        // saved file goes through, so the viewfinder never drifts away from the
        // picture it is promising. The tint and its strength are computed by pushing
        // a mid grey through the filter's matrix; desaturating filters have no tone
        // shift at all, so they get a neutral grey wash that visibly flattens colour.
        fun applyFilterOverlay() {
            val preview = filterPreview(filter)
            if (preview == null) {
                filterOverlay.alpha = 0f
                filterOverlay.setBackgroundColor(Color.TRANSPARENT)
            } else {
                filterOverlay.setBackgroundColor(preview.first)
                filterOverlay.alpha = preview.second
            }
        }
        applyFilterOverlay()

        val cameraHelper = AdvancedCameraHelper(
            activity = host,
            textureView = textureView,
            initialFront = front,
            initialZoom = zoom,
            initialFlash = flash,
            initialAspect = aspect,
            onStatus = { message ->
                if (message == null) {
                    statusView.visibility = View.GONE
                } else {
                    statusView.text = "$message · tap to try again"
                    statusView.visibility = View.VISIBLE
                }
            },
            onReady = { onViewfinderOpen(host); refreshStudio() },
            onCoverageChanged = { note -> host.runOnUiThread { coverageNote.text = note.orEmpty(); coverageNote.visibility = if (note == null) View.GONE else View.VISIBLE } },
            onPreviewBuffer = { aspectOfBuffer, turn ->
                host.runOnUiThread {
                    if (previewBufferAspect != aspectOfBuffer || previewTurn != turn) {
                        previewBufferAspect = aspectOfBuffer
                        previewTurn = turn
                        layoutViewfinder()
                        // A guide is about the saved file, so it is given the still's
                        // shape. Its own width/height is the viewfinder panel, which
                        // is where the comparison to the frame actually happens.
                        // The panel the guide sits on is always upright, so the
                        // still's shape is the chip's shape as the user sees it.
                        gridOverlay.setAspect(OeaCameraOptics.stillAspect(aspect.ratio, true))
                    }
                }
            }
        )

        retryAction = { cameraHelper.retry() }

        var qrDialog: Dialog? = null
        // The host's own pause/resume are the reliable points to release the
        // camera: a permission dialog, a share sheet or another app must not leave
        // the sensor open behind them.
        val miniApp = host as? OeaMiniAppActivity
        if (miniApp != null) {
            miniApp.pauseHook = {
                runCatching { qrDialog?.dismiss() }
                // A timer or a burst must not keep firing at a screen the user left.
                countdown.stopQuietly()
                capturing = false
                shotsOutstanding = 0
                cameraHelper.pauseNow()
            }
            miniApp.resumeHook = { cameraHelper.resumeNow() }
        }

        /**
         * Turning the phone turns the viewfinder with it.
         *
         * The transform is decided from the buffer and the window. On a window that
         * now rotates, the buffer's shape does not change while the window does — so
         * it has to be asked again, or the view keeps the turn it was built with and
         * a landscape window shows a portrait image. It is an orientation listener
         * rather than a layout listener because a 180 degree turn changes neither
         * the window's width nor its height and would otherwise be invisible.
         */
        var lastReportedQuarter = -1
        val rotationWatcher = runCatching {
            object : android.view.OrientationEventListener(host) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation == ORIENTATION_UNKNOWN) return
                    // Coarse on purpose: this fires on every degree, while the
                    // transform only cares about quarter turns.
                    val quarter = ((orientation + 45) / 90) % 4
                    if (quarter == lastReportedQuarter) return
                    lastReportedQuarter = quarter
                    host.runOnUiThread { runCatching { cameraHelper.refreshTransform() } }
                }
            }
        }.getOrNull()

        cameraHelper.start()
        rotationWatcher?.let { runCatching { it.enable() } }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                cameraHelper.start()
                rotationWatcher?.let { runCatching { it.enable() } }
                // The user may have deleted the last photo from EMAGE while the
                // camera was in the background.
                refreshLastShot(0)
            }

            override fun onViewDetachedFromWindow(v: View) {
                rotationWatcher?.let { runCatching { it.disable() } }
                cameraHelper.stop()
            }
        })

        // ---- touch: pinch to zoom, tap to focus
        // The zoom UI is built further down the screen, but the pinch gesture is
        // attached here, so the two talk through these forward references. Without
        // them a pinch could not update the chips or the readout.
        var zoomCeiling = cameraHelper.maxZoomFor(front).coerceIn(1f, 8f)
        var syncZoomUi: (Float) -> Unit = {}

        // A pinch is a zoom, so it moves the same state as the chips and the
        // slider — including the lens ceiling, which pinch used to ignore.
        val scaleDetector = ScaleGestureDetector(host, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val next = (zoom * detector.scaleFactor).coerceIn(1f, zoomCeiling)
                zoom = next
                p.edit().putFloat(KEY_ZOOM, zoom).apply()
                cameraHelper.setZoom(zoom)
                syncZoomUi(zoom)
                return true
            }
        })
        var pinching = false
        textureView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> pinching = false
                MotionEvent.ACTION_POINTER_DOWN -> pinching = true
                MotionEvent.ACTION_UP -> if (!pinching) {
                    focusView.x = textureView.x + event.x - dp(36)
                    focusView.y = textureView.y + event.y - dp(36)
                    focusView.visibility = View.VISIBLE
                    focusView.alpha = 1f
                    focusView.animate().alpha(0f).setStartDelay(800).setDuration(300)
                        .withEndAction { focusView.visibility = View.GONE }.start()
                    cameraHelper.focusAt(event.x, event.y, textureView.width, textureView.height)
                    if (captureMode == CaptureMode.PORTRAIT) {
                        toast(host, "Focus set · portrait softening is face-guided, not depth segmentation")
                    }
                }
                else -> Unit
            }
            // Keep receiving the moves of a pinch that started on this view.
            true
        }

        // ---- top bar
        val topBar = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // A real scrim, not a flat grey band: the controls fade into the
            // picture instead of cutting it in half, and stay readable over sky.
            background = OeaCameraChrome.scrim(forTop = true)
            setPadding(dp(10), dp(14), dp(10), dp(8))
        }
        // A camera's top strip is read at a glance, so each control is an icon and
        // its current value — not five sentences ("Aspect 4:3") competing with the
        // settings button for the width of the screen.
        fun flashLabel(): String = when (flash) {
            FlashMode.AUTO -> "Auto"
            FlashMode.ON -> "On"
            FlashMode.OFF -> "Off"
            FlashMode.TORCH -> "Torch"
        }
        val aspectChip = kit.chip(aspect.label, aspect != AspectMode.R_4_3, R.drawable.oic_aspect_ratio) {}
        val flashChip = kit.chip(flashLabel(), flash != FlashMode.OFF, R.drawable.oic_flash_on) {}
        val timerChip = kit.chip(timer.label, timer != TimerMode.OFF, R.drawable.oic_timer) {}
        val gridChip = kit.chip(grid.label, grid != GridMode.OFF, R.drawable.oic_grid_view) {}
        var exposure = exposureSteps(host)
        fun exposureLabel(): String =
            if (exposure == 0) "EV 0" else "EV %+d".format(exposure)
        val filterChip = kit.chip(filter.label, filter != FilterMode.NONE, R.drawable.oic_palette) {}
        val exposureChip = kit.chip(exposureLabel(), exposure != 0, R.drawable.oic_contrast) {}

        fun refreshChips() {
            aspectChip.text = aspect.label
            aspectChip.contentDescription = "Aspect ratio, ${aspect.label}"
            styleChip(aspectChip, aspect != AspectMode.R_4_3)
            flashChip.text = flashLabel()
            flashChip.contentDescription = "Flash, ${flashLabel()}"
            styleChip(flashChip, flash != FlashMode.OFF)
            timerChip.text = timer.label
            timerChip.contentDescription = "Self timer, ${timer.label}"
            styleChip(timerChip, timer != TimerMode.OFF)
            gridChip.text = grid.label
            gridChip.contentDescription = "Grid, ${grid.label}"
            styleChip(gridChip, grid != GridMode.OFF)
            filterChip.text = filter.label
            filterChip.contentDescription = "Filter, ${filter.label}"
            styleChip(filterChip, filter != FilterMode.NONE)
            exposureChip.text = exposureLabel()
            exposureChip.contentDescription = "Exposure, ${exposureLabel()}"
            styleChip(exposureChip, exposure != 0)
        }
        refreshChips()

        aspectChip.setOnClickListener {
            aspect = AspectMode.values()[(aspect.ordinal + 1) % AspectMode.values().size]
            p.edit().putString(KEY_ASPECT, aspect.name).apply()
            cameraHelper.setAspect(aspect)
            layoutViewfinder()
            gridOverlay.setAspect(OeaCameraOptics.stillAspect(aspect.ratio, true))
            refreshShapePreviewForChip()
            refreshChips()
        }
        flashChip.setOnClickListener {
            flash = FlashMode.values()[(flash.ordinal + 1) % FlashMode.values().size]
            p.edit().putString(KEY_FLASH, flash.name).apply()
            cameraHelper.setFlash(flash)
            if (flash == FlashMode.TORCH) {
                // With the viewfinder open the request owns the LED; without it (a
                // camera that refused to start) OEA's torch still works.
                if (cameraHelper.isOpen()) {
                    OeaTorch.off(host)
                } else if (!OeaTorch.set(host, true)) {
                    toast(host, "This phone has no torch OEA can switch on")
                }
            } else {
                OeaTorch.off(host)
            }
            refreshChips()
        }
        timerChip.setOnClickListener {
            timer = TimerMode.values()[(timer.ordinal + 1) % TimerMode.values().size]
            p.edit().putString(KEY_TIMER, timer.name).apply()
            refreshChips()
        }
        gridChip.setOnClickListener {
            grid = GridMode.values()[(grid.ordinal + 1) % GridMode.values().size]
            p.edit().putString(KEY_GRID, grid.name).apply()
            gridOverlay.setMode(grid)
            refreshChips()
        }
        filterChip.setOnClickListener {
            filter = FilterMode.values()[(filter.ordinal + 1) % FilterMode.values().size]
            p.edit().putString(KEY_FILTER, filter.name).apply()
            applyFilterOverlay()
            refreshChips()
        }
        exposureChip.setOnClickListener {
            // 0 → +1 → +2 → +3 → −3 → −2 → −1 → 0: brighten first, because
            // darkening is the direction people undo.
            exposure = when (exposure) {
                0 -> 1
                3 -> -3
                else -> exposure + 1
            }
            setExposureSteps(host, exposure)
            cameraHelper.refreshExposure()
            refreshChips()
        }
        val chipLp = { LinearLayout.LayoutParams(-2, dp(32)).apply { rightMargin = dp(6) } }
        val chips = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        chips.addView(aspectChip, chipLp())
        chips.addView(flashChip, chipLp())
        chips.addView(timerChip, chipLp())
        chips.addView(gridChip, chipLp())
        chips.addView(filterChip, chipLp())
        chips.addView(exposureChip, chipLp())
        topBar.addView(kit.hscroll(chips), LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(
            kit.circleIconButton(R.drawable.oic_settings, "Camera settings", 0x33FFFFFF, Color.WHITE) {
                showSettings(
                    host = host,
                    kit = kit,
                    palette = palette,
                    aspect = aspect,
                    onAspect = { chosen ->
                        aspect = chosen
                        p.edit().putString(KEY_ASPECT, chosen.name).apply()
                        cameraHelper.setAspect(chosen)
                        layoutViewfinder()
                        gridOverlay.setAspect(OeaCameraOptics.stillAspect(chosen.ratio, true))
                        refreshShapePreviewForChip()
                        refreshChips()
                    },
                    onVisualChange = { refreshLevelUi(); refreshStudio() },
                    qualities = cameraHelper.supportedVideoQualities()
                )
            },
            LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(6) }
        )
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // ---- bottom band: pro controls, zoom, modes, shutter row
        val bottom = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = OeaCameraChrome.scrim(forTop = false)
            setPadding(dp(12), dp(10), dp(12), dp(16))
        }
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // Pro controls: only in Pro mode.
        val proBox = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val isoBar = SeekBar(host).apply { max = 100 }
        val expBar = SeekBar(host).apply { max = 200; progress = 100 }
        val wbBar = SeekBar(host).apply { max = WB_NAMES.size - 1 }
        val focusBar = SeekBar(host).apply { max = 100 }
        val proCaption = kit.text("Pro", 10.5f, 0xB3FFFFFF.toInt())

        // The bars are not scenery: each one writes into the live repeating request,
        // and OEA says plainly which of them this particular lens obeys.
        fun pushPro() {
            cameraHelper.applyPro(
                isoPercent = isoBar.progress,
                evPercent = expBar.progress,
                awbPick = wbBar.progress,
                focusPercent = focusBar.progress
            )
            val ev = expBar.progress - 100
            proCaption.text = "ISO " + (if (isoBar.progress == 0) "auto" else isoBar.progress.toString() + "%") +
                " · EV " + (if (ev == 0) "auto" else ev.toString()) +
                " · WB " + WB_NAMES[wbBar.progress.coerceIn(0, WB_NAMES.size - 1)] +
                " · focus " + (if (focusBar.progress == 0) "auto" else focusBar.progress.toString() + "%")
        }

        fun addProRow(label: String, bar: SeekBar) {
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(kit.text(label, 12f, Color.WHITE), LinearLayout.LayoutParams(dp(40), -2))
            row.addView(bar, LinearLayout.LayoutParams(0, -2, 1f))
            proBox.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
        addProRow("ISO", isoBar)
        addProRow("EV", expBar)
        addProRow("WB", wbBar)
        addProRow("Focus", focusBar)
        proBox.addView(proCaption, LinearLayout.LayoutParams(-1, -2).apply { leftMargin = dp(44); topMargin = dp(2) })
        val proListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) pushPro()
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        }
        listOf(isoBar, expBar, wbBar, focusBar).forEach { it.setOnSeekBarChangeListener(proListener) }
        bottom.addView(proBox, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        /**
         * The bar the shutter takes, in the shape the file will be saved in.
         *
         * Strictly a preview: the capture uses the full pipeline and the aspect
         * chip, and nothing about this view reaches the file. It exists because a
         * camera should answer "what am I about to get" without a tap, and because
         * the file's shape was the one thing this screen never showed anywhere.
         *
         * It follows the panel on the next layout pass, because the panel's size is
         * only known once the window has been measured; until then it is the chip's
         * shape, which is what the file will be.
         */
        val shapePreview = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val shapeBar = View(host).apply {
            background = kit.rounded(0x66FFFFFF, 3)
        }
        shapePreview.addView(shapeBar, LinearLayout.LayoutParams(dp(72), dp(10)))
        bottom.addView(shapePreview, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        fun refreshShapePreview() {
            val still = OeaCameraOptics.stillAspect(aspect.ratio, true)
            val barAspect = if (still > 0f) still else {
                val w = textureView.width
                val h = textureView.height
                if (w > 0 && h > 0) w.toFloat() / h else 3f / 4f
            }
            val params = shapeBar.layoutParams as LinearLayout.LayoutParams
            val widthDp = 72
            val heightDp = (widthDp / barAspect).toInt().coerceIn(4, 72)
            if (params.width != dp(widthDp) || params.height != dp(heightDp)) {
                params.width = dp(widthDp)
                params.height = dp(heightDp)
                shapeBar.layoutParams = params
                shapeBar.background = kit.rounded(0x66FFFFFF, if (heightDp <= 12) 3 else 4)
            }
        }
        refreshShapePreview()
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> refreshShapePreview() }
        // The chip is the one control that changes the file's shape, so the bar
        // repaints with it rather than waiting for a layout that may never come.
        refreshShapePreviewForChip = { refreshShapePreview() }

        // Zoom presets and a fine slider share one row; pinching moves both.
        val zoomRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val zoomLabels = mutableListOf<Pair<Float, TextView>>()
        // How far this lens can actually crop. The old row offered 1×/2×/4× plus a
        // slider to 8× on every phone, so on a 2× camera half of it was decoration.
        val zoomBar = SeekBar(host).apply { max = 100; progress = 0 }
        fun refreshZoom() {
            zoomLabels.forEach { (level, view) ->
                styleChip(view, kotlin.math.abs(level - zoom) < 0.05f)
                val reachable = level <= zoomCeiling + 0.05f
                view.isEnabled = reachable
                view.alpha = if (reachable) 1f else 0.32f
            }
            val span = ((zoomCeiling - 1f) * 100f).toInt().coerceAtLeast(1)
            if (zoomBar.max != span) zoomBar.max = span
            val wanted = (((zoom - 1f) * 100f).toInt()).coerceIn(0, span)
            if (zoomBar.progress != wanted) zoomBar.progress = wanted
        }
        listOf(1f, 2f, 4f).forEach { level ->
            val chip = kit.chip("${level.toInt()}×", false) {
                if (level > zoomCeiling + 0.05f) {
                    toast(host, "This lens stops at ${String.format(Locale.US, "%.1f", zoomCeiling)}×")
                    return@chip
                }
                zoom = level
                p.edit().putFloat(KEY_ZOOM, zoom).apply()
                cameraHelper.setZoom(zoom)
                refreshZoom()
                zoomBadge.show(zoom)
                OeaCameraChrome.buzz(host, 8L)
            }
            chip.contentDescription = "Zoom ${level.toInt()} times"
            zoomLabels += level to chip
            zoomRow.addView(chip, LinearLayout.LayoutParams(dp(56), dp(34)).apply { rightMargin = dp(6) })
        }
        zoomBar.contentDescription = "Zoom"
        zoomBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    zoom = 1f + progress / 100f
                    p.edit().putFloat(KEY_ZOOM, zoom).apply()
                    cameraHelper.setZoom(zoom)
                    refreshZoom()
                    zoomBadge.show(zoom)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
        zoomRow.addView(zoomBar, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4) })
        bottom.addView(zoomRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        refreshZoom()
        syncZoomUi = { value ->
            zoomBadge.show(value)
            refreshZoom()
        }

        // The level belongs to the still modes: a video or a QR scan does not care
        // whether the horizon is straight, and the line would only be in the way.
        fun refreshLevel() {
            val wanted = levelEnabled(host) &&
                (captureMode == CaptureMode.PHOTO || captureMode == CaptureMode.PRO || captureMode == CaptureMode.DOC)
            levelView.setActive(wanted && !isRecording)
        }
        refreshLevel()
        refreshLevelUi = { refreshLevel() }

        // The shutter is built below the mode row, so the row talks to it through
        // this: a mode change has to repaint the button (still / red dot / stop).
        var syncShutterUi: () -> Unit = {}

        // Modes: one row of chips, selection updated in place.
        val modeRow = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        val modeChips = mutableListOf<Pair<CaptureMode, TextView>>()
        fun selectMode(mode: CaptureMode) {
            if (isRecording && mode != captureMode) {
                toast(host, "Stop the recording before changing mode")
                return
            }
            val previousMode = captureMode
            captureMode = mode
            proBox.visibility = if (mode == CaptureMode.PRO) View.VISIBLE else View.GONE
            if (mode == CaptureMode.PRO) {
                proCaption.text = cameraHelper.proStatus()
                pushPro()
            } else if (previousMode == CaptureMode.PRO) {
                // Manual ISO switches auto-exposure off. Leaving Pro must restore
                // automatic controls. Compare against the previous mode: comparing
                // captureMode after assigning mode makes this branch unreachable.
                isoBar.progress = 0
                expBar.progress = 100
                wbBar.progress = 0
                focusBar.progress = 0
                cameraHelper.applyPro(isoPercent = 0, evPercent = 100, awbPick = 0, focusPercent = 0)
            }
            modeChips.forEach { (m, view) -> styleChip(view, m == mode) }
            refreshLevel()
            syncShutterUi()
            when (mode) {
                // A scanner that cannot open must not leave the rail claiming QR
                // mode: put the previous mode back and let the toast explain why.
                CaptureMode.QR -> if (!openQrScanner(host, kit, palette) { dialog -> qrDialog = dialog }) selectMode(previousMode)
                CaptureMode.VIDEO, CaptureMode.TIMELAPSE -> {
                    if (host.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        runCatching { host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC_PERMISSION) }
                    }
                }
                CaptureMode.DOC -> toast(host, "Document: tap the shutter, OEA flattens the page")
                else -> Unit
            }
        }
        fun modeIcon(mode: CaptureMode): Int = when (mode) {
            CaptureMode.PHOTO -> R.drawable.oic_photo_camera
            CaptureMode.VIDEO -> R.drawable.oic_play_arrow
            CaptureMode.PORTRAIT -> R.drawable.oic_person
            CaptureMode.NIGHT -> R.drawable.oic_bedtime
            CaptureMode.PRO -> R.drawable.oic_tune
            CaptureMode.QR -> R.drawable.oic_qr_code
            CaptureMode.DOC -> R.drawable.oic_text_fields
            CaptureMode.TIMELAPSE -> R.drawable.oic_speed
        }
        CaptureMode.values().forEach { mode ->
            val chip = kit.chip(mode.label, mode == captureMode, modeIcon(mode)) { selectMode(mode) }
            chip.contentDescription = "${mode.label} mode — ${mode.desc}"
            modeChips += mode to chip
            modeRow.addView(chip, LinearLayout.LayoutParams(-2, dp(34)).apply { rightMargin = dp(6) })
        }
        val modeRail = kit.hscroll(modeRow)
        bottom.addView(modeRail, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        proBox.visibility = if (captureMode == CaptureMode.PRO) View.VISIBLE else View.GONE

        // Shutter row: the gallery thumb on one side, the camera switch on the other.
        val shutterRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val captureBtn = FrameLayout(host).apply {
            background = kit.oval(Color.WHITE, palette.accent, dp(4))
            isClickable = true
            isFocusable = true
            contentDescription = "Shutter"
        }
        val innerCapture = View(host).apply { background = kit.oval(Color.WHITE) }
        captureBtn.addView(innerCapture, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        // A shutter that does not move under the finger feels dead. The press is
        // visual only: the click listener still does the work.
        captureBtn.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.9f).scaleY(0.9f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                else -> Unit
            }
            false
        }
        fun renderShutter() {
            // Video is a red dot; recording turns it into the stop square the whole
            // world already knows, instead of only recolouring a circle.
            when {
                isRecording -> {
                    innerCapture.setBackgroundColor(Color.rgb(255, 72, 66))
                    (innerCapture.layoutParams as FrameLayout.LayoutParams).apply {
                        width = dp(34); height = dp(34); gravity = Gravity.CENTER
                    }.also { innerCapture.layoutParams = it }
                    captureBtn.contentDescription = "Stop recording"
                }
                captureMode == CaptureMode.VIDEO || captureMode == CaptureMode.TIMELAPSE -> {
                    innerCapture.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.rgb(255, 72, 66))
                    }
                    (innerCapture.layoutParams as FrameLayout.LayoutParams).apply {
                        width = dp(56); height = dp(56); gravity = Gravity.CENTER
                    }.also { innerCapture.layoutParams = it }
                    captureBtn.contentDescription = "Start recording"
                }
                captureMode == CaptureMode.QR -> {
                    innerCapture.background = kit.oval(Color.WHITE)
                    (innerCapture.layoutParams as FrameLayout.LayoutParams).apply {
                        width = dp(56); height = dp(56); gravity = Gravity.CENTER
                    }.also { innerCapture.layoutParams = it }
                    captureBtn.contentDescription = "Scan a code"
                }
                else -> {
                    innerCapture.background = kit.oval(Color.WHITE)
                    (innerCapture.layoutParams as FrameLayout.LayoutParams).apply {
                        width = dp(56); height = dp(56); gravity = Gravity.CENTER
                    }.also { innerCapture.layoutParams = it }
                    captureBtn.contentDescription = "Take a photo"
                }
            }
        }
        renderShutter()
        val switchBtn = kit.circleIconButton(R.drawable.oic_refresh, "Switch camera", 0x33FFFFFF, Color.WHITE) {
            if (isRecording) {
                toast(host, "Stop the recording before switching camera")
                return@circleIconButton
            }
            if (!cameraHelper.hasFacing(!front)) {
                toast(host, if (front) "This phone has only the front camera" else "This phone has only the rear camera")
                return@circleIconButton
            }
            front = !front
            p.edit().putBoolean(KEY_FACING, front).apply()
            cameraHelper.switchCamera(front)
            // A different sensor is a different lens: re-read its limit, then bring
            // the zoom back inside it instead of leaving a stale 4× selected.
            zoomCeiling = cameraHelper.maxZoomFor(front).coerceIn(1f, 8f)
            if (zoom > zoomCeiling) {
                zoom = zoomCeiling
                p.edit().putFloat(KEY_ZOOM, zoom).apply()
                cameraHelper.setZoom(zoom)
            }
            refreshZoom()
            OeaCameraChrome.buzz(host, 14L)
        }
        // One camera means the button is a lie; hide it rather than toast a refusal.
        if (!cameraHelper.hasFacing(!front)) switchBtn.visibility = View.GONE
        cameraHelper.onRecordingAbandoned = { file ->
            isRecording = false
            recordingPill.stop()
            renderShutter()
            modeChips.forEach { (_, view) -> view.alpha = 1f }
            refreshLevel()
            if (!externalCapture) {
                publishVideo(host, file)
                toast(host, "Recording stopped and saved: ${file.name}")
            }
        }
        // The shutter row's left slot shows the newest frame, so a burst has
        // somewhere to land and the user can check the shot without leaving. Before
        // the first photo there is nothing to preview, so the plain library button
        // holds the slot instead.
        val lastShot = LastShotButton(host, kit)
        val libraryBtn = photoLibraryButton(host, kit)
        val lastSlot = FrameLayout(host)
        fun paintLastSlot(extra: Int = 0) {
            val wanted: View = if (lastShot.refresh(extra)) lastShot else libraryBtn
            if (lastSlot.childCount == 1 && lastSlot.getChildAt(0) === wanted) return
            lastSlot.removeAllViews()
            lastSlot.addView(wanted, FrameLayout.LayoutParams(dp(52), dp(52)))
        }
        paintLastSlot()
        refreshLastShot = { extra -> paintLastSlot(extra) }
        shutterRow.addView(lastSlot, LinearLayout.LayoutParams(dp(52), dp(52)))
        shutterRow.addView(View(host), LinearLayout.LayoutParams(0, 1, 1f))
        shutterRow.addView(captureBtn, LinearLayout.LayoutParams(dp(80), dp(80)))
        shutterRow.addView(View(host), LinearLayout.LayoutParams(0, 1, 1f))
        shutterRow.addView(switchBtn, LinearLayout.LayoutParams(dp(52), dp(52)))
        bottom.addView(shutterRow, LinearLayout.LayoutParams(-1, -2))
        refreshStudio = {
            chips.visibility = if (p.getBoolean("hide_quick", false)) View.GONE else View.VISIBLE
            zoomRow.visibility = if (p.getBoolean("hide_zoom", false)) View.GONE else View.VISIBLE
            modeRail.visibility = if (p.getBoolean("hide_modes", false)) View.GONE else View.VISIBLE
            studioOverlay.configure(p, if (p.getBoolean("studio_echo", false)) cameraHelper.snapshot() else null)
        }
        refreshStudio()

        // ---- capture
        val mainHandler = Handler(Looper.getMainLooper())

        fun playShutterIfWanted() {
            if (!p.getBoolean(KEY_SHUTTER_SOUND, true)) return
            runCatching {
                val sound = MediaActionSound()
                sound.load(MediaActionSound.SHUTTER_CLICK)
                sound.play(MediaActionSound.SHUTTER_CLICK)
                mainHandler.postDelayed({ runCatching { sound.release() } }, 1200L)
            }
        }

        fun deliverStill(bytes: ByteArray?, ceremony: Boolean) {
            if (host.isDestroyed) return
            val snapshot = if (bytes == null) cameraHelper.snapshot() else null
            if (bytes == null && snapshot == null) {
                if (externalCapture) {
                    host.setResult(Activity.RESULT_CANCELED)
                    host.finish()
                } else {
                    toast(host, "Capture failed — the camera is busy")
                }
                return
            }
            playShutterIfWanted()
            savingPill.visibility = View.VISIBLE
            val orientationTag = if (bytes != null) cameraHelper.jpegOrientation() else 1
            val mirrorSelfie = front && mirrorSelfies(host)
            val mode = captureMode
            val tone = filter
            val smoothFaces = privacyBlur(host)
            val hdr = p.getBoolean(KEY_HDR, false)
            val withLocation = p.getBoolean(KEY_LOCATION, false)
            // The crop asked of the saved file: exactly the shape the guide over the
            // viewfinder drew, from the same function, so the shaded band and the
            // finished photograph cannot disagree.
            //
            // "Upright" here means upright on the *panel*, which is the sensor frame
            // stood on end. A tall panel showing a tall frame keeps the whole frame,
            // so Full is the panel's shape and needs no crop; a wide panel keeps its
            // width. Both were previously asked in the window's orientation, which
            // is what made a landscape-held capture crop a different slice from the
            // one the guide showed.
            val panelPortrait = textureView.height >= textureView.width
            val cropAspect = if (aspect == AspectMode.FULL && textureView.width > 0 && textureView.height > 0)
                OeaCameraOptics.frameAspect(textureView.width.toFloat() / textureView.height, panelPortrait)
            else OeaCameraOptics.stillAspect(aspect.ratio, true)
            CAPTURE.execute {
                val saved = saveFrame(
                    host = host,
                    jpeg = bytes,
                    upright = snapshot,
                    mode = mode,
                    filter = tone,
                    privacy = smoothFaces,
                    aspect = cropAspect,
                    hdr = hdr,
                    orientationTag = orientationTag,
                    withLocation = withLocation,
                    mirror = mirrorSelfie
                )
                host.runOnUiThread {
                    savingPill.visibility = View.GONE
                    if (host.isDestroyed) return@runOnUiThread
                    if (externalCapture) {
                        if (saved != null && finishExternalCapture(host, captureTarget, saved, "image/jpeg")) return@runOnUiThread
                        saved?.delete()
                        host.setResult(Activity.RESULT_CANCELED)
                        host.finish()
                        return@runOnUiThread
                    }
                    if (saved == null) {
                        toast(host, "Capture failed")
                        return@runOnUiThread
                    }
                    if (!ceremony) {
                        refreshLastShot(1)
                        toast(host, "Frame saved")
                        return@runOnUiThread
                    }
                    refreshLastShot(1)
                    val extra = if (mode == CaptureMode.PHOTO) "" else " · ${mode.label.lowercase(Locale.getDefault())} pass"
                    toast(host, "Saved ${saved.name}$extra")
                    showCapturedSheet(host, kit, saved)
                }
            }
        }

        fun releaseShutter() {
            shotsOutstanding = (shotsOutstanding - 1).coerceAtLeast(0)
            if (shotsOutstanding == 0) {
                capturing = false
                captureBtn.alpha = 1f
            }
        }

        fun takeOne(ceremony: Boolean) {
            shotsOutstanding += 1
            cameraHelper.captureStill { bytes ->
                deliverStill(bytes, ceremony)
                // The camera is free again as soon as it hands the frame over; the
                // file is still developing on the worker, which is what the pill says.
                releaseShutter()
            }
        }

        fun runBurst(shots: Int) {
            var index = 0
            fun next() {
                if (host.isDestroyed || !cameraHelper.isOpen()) {
                    capturing = false
                    captureBtn.alpha = 1f
                    return
                }
                val ceremony = index == shots - 1
                takeOne(ceremony)
                index += 1
                if (index < shots) mainHandler.postDelayed({ next() }, BURST_STEP_MS)
            }
            next()
        }

        fun capturePhotos() {
            if (capturing) return
            val shots = if (externalCapture) 1 else burstCount(host)
            capturing = true
            captureBtn.alpha = 0.62f
            OeaCameraChrome.buzz(host)
            if (timer.seconds > 0) {
                countdown.onFinished = {
                    if (shots > 1) toast(host, "$shots frames, $BURST_STEP_MS ms apart")
                    runBurst(shots)
                }
                countdown.onCancelled = {
                    capturing = false
                    captureBtn.alpha = 1f
                    toast(host, "Timer cancelled")
                }
                countdown.start(timer.seconds)
            } else {
                runBurst(shots)
            }
        }

        fun stopRecording() {
            isRecording = false
            recordingPill.stop()
            renderShutter()
            modeChips.forEach { (_, view) -> view.alpha = 1f }
            refreshLevel()
            cameraHelper.stopVideoRecording { file ->
                if (host.isDestroyed) return@stopVideoRecording
                if (file == null) {
                    toast(host, "Video failed")
                    if (externalCapture) {
                        host.setResult(Activity.RESULT_CANCELED)
                        host.finish()
                    }
                    return@stopVideoRecording
                }
                // Published before the external branch: a caller that asked for the
                // clip is not a reason for the recording to vanish from the user's
                // own gallery.
                publishVideo(host, file)
                if (externalCapture) {
                    if (!finishExternalCapture(host, captureTarget, file, "video/mp4")) {
                        file.delete()
                        host.setResult(Activity.RESULT_CANCELED)
                        host.finish()
                    }
                    return@stopVideoRecording
                }
                toast(host, "Video saved: ${file.name}")
            }
        }

        fun startRecording() {
            val withAudio = host.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (!withAudio) {
                runCatching { host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC_PERMISSION) }
                toast(host, "Recording without sound — allow the microphone for audio")
            }
            isRecording = true
            renderShutter()
            recordingPill.start()
            levelView.setActive(false)
            // While a clip is running the modes are locked, so say so instead of
            // waiting for a tap to explain it.
            modeChips.forEach { (_, view) -> view.alpha = 0.42f }
            cameraHelper.startVideoRecording(
                withAudio = withAudio,
                captureRateHz = if (captureMode == CaptureMode.TIMELAPSE) TIME_LAPSE_RATE else 0f,
                onError = { message ->
                    isRecording = false
                    recordingPill.stop()
                    renderShutter()
                    modeChips.forEach { (_, view) -> view.alpha = 1f }
                    refreshLevel()
                    toast(host, message)
                }
            )
        }

        captureBtn.setOnClickListener {
            OeaCameraChrome.buzz(host, if (captureMode == CaptureMode.VIDEO || captureMode == CaptureMode.TIMELAPSE) 22L else 12L)
            when (captureMode) {
                CaptureMode.VIDEO, CaptureMode.TIMELAPSE -> if (isRecording) stopRecording() else startRecording()
                CaptureMode.QR -> openQrScanner(host, kit, palette) { dialog -> qrDialog = dialog }
                else -> capturePhotos()
            }
        }
        // From here on a mode change can repaint the shutter as well.
        syncShutterUi = { renderShutter() }

        // ---- a fallback for phones whose camera refuses Camera2 entirely
        if (!cameraHelper.hasCamera()) {
            statusView.text = "OEA could not find a camera to open · tap to use the system camera"
            statusView.visibility = View.VISIBLE
            statusView.setOnClickListener {
                openSystemCamera(
                    host,
                    captureTarget,
                    if (externalCapture && host.intent?.action == MediaStore.ACTION_VIDEO_CAPTURE) REQUEST_SYSTEM_VIDEO else REQUEST_SYSTEM_PHOTO
                )
            }
        }

        // The countdown goes on last so a full-screen number sits above every
        // control, and a tap anywhere on it takes the shot back.
        root.addView(countdown, FrameLayout.LayoutParams(-1, -1))

        // ---- the window itself
        //
        // A camera is a viewfinder, not a settings page: the picture has to reach
        // under the status bar and beside the notch (the activity is edge-to-edge
        // and FullBleed, so nothing above this applies the insets), while the
        // controls must stay clear of both and of the gesture bar.
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = OeaInsets.bars(insets)
            topBar.setPadding(dp(10) + bars[0], dp(14) + bars[1], dp(10) + bars[2], dp(8))
            bottom.setPadding(dp(12) + bars[0], dp(10), dp(12) + bars[2], dp(14) + bars[3])
            val pillTop = dp(64) + bars[1]
            listOf(zoomBadge to pillTop, recordingPill to pillTop, savingPill to pillTop + dp(44)).forEach { (badge, top) ->
                (badge.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
                    if (params.topMargin != top) {
                        params.topMargin = top
                        badge.layoutParams = params
                    }
                }
            }
            insets
        }
        ViewCompat.requestApplyInsets(root)

        // Composing a shot should not be interrupted by the screen turning off.
        val keepAwake = runCatching {
            host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            true
        }.getOrDefault(false)

        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit

            override fun onViewDetachedFromWindow(v: View) {
                countdown.stopQuietly()
                recordingPill.stop()
                savingPill.visibility = View.GONE
                if (keepAwake) runCatching { host.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
        })

        return root
    }

    // --------------------------------------------------------------- the view bits

    /** The last picture, loaded through OEA's thumbnail pipeline rather than decoded whole. */
    /**
     * The last frame the camera saved, in the shutter row. It is a real preview of
     * the newest file (not a static icon), it counts a burst, and a tap opens
     * EMAGE — the same destination as the library button it replaced.
     */
    private class LastShotButton(private val host: Activity, private val kit: OeaKit) : FrameLayout(host) {
        private val image = ImageView(host).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Last photo"
        }
        private val edge = dpOf(host, 50)
        private var shown: String? = null

        init {
            background = kit.rounded(Color.BLACK, 12)
            clipToOutline = true
            isClickable = true
            isFocusable = true
            addView(image, LayoutParams(edge, edge))
            setOnClickListener { openGallery(host) }
        }

        /** Returns false when there is nothing to show yet. */
        fun refresh(extra: Int = 0): Boolean {
            val latest = latestPhoto(host)
            val uri = latest?.let { providerUri(host, it) }
            if (uri == null) {
                visibility = View.GONE
                return false
            }
            visibility = View.VISIBLE
            if (uri.toString() != shown) {
                shown = uri.toString()
                OeaThumbnails.load(image, uri, edge, tag = "camera-last")
            }
            contentDescription = when {
                extra > 1 -> "Last photo, $extra frames just captured. Open EMAGE"
                else -> "Last photo: ${latest.name}. Open EMAGE"
            }
            return true
        }
    }

    private fun photoLibraryButton(host: Activity, kit: OeaKit): View {
        val latest = latestPhoto(host)
        if (latest == null) {
            return kit.circleIconButton(R.drawable.oic_photo_library, "EMAGE", 0x33FFFFFF, Color.WHITE) { openGallery(host) }
        }
        val uri = providerUri(host, latest)
        if (uri == null) {
            return kit.circleIconButton(R.drawable.oic_photo_library, "EMAGE", 0x33FFFFFF, Color.WHITE) { openGallery(host) }
        }
        val frame = FrameLayout(host).apply {
            background = kit.rounded(Color.BLACK, 12)
            clipToOutline = true
            isClickable = true
            contentDescription = "Open EMAGE"
            setOnClickListener { openGallery(host) }
        }
        val image = ImageView(host).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Last photo"
        }
        frame.addView(image, FrameLayout.LayoutParams(dpOf(host, 48), dpOf(host, 48)))
        OeaThumbnails.load(image, uri, dpOf(host, 48), tag = "camera-last")
        return frame
    }

    private fun latestPhoto(host: Activity): File? = runCatching {
        val root = host.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES) ?: return@runCatching null
        File(root, "OEA")
            .listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            ?.maxByOrNull { it.lastModified() }
    }.getOrNull()

    private fun openAppSettings(host: Activity) {
        host.startActivity(
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", host.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun dpOf(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun openGallery(host: Activity) {
        OeaMiniApps.open(host, "emage")
    }

    private fun openSystemCamera(host: Activity, requestedOutput: Uri?, requestCode: Int) {
        openSystemCamera(host, requestedOutput, requestCode, video = requestCode == REQUEST_SYSTEM_VIDEO)
    }

    private fun openSystemCamera(host: Activity, requestedOutput: Uri?, requestCode: Int, video: Boolean) {
        try {
            val intent = Intent(if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE)
            val output = requestedOutput ?: run {
                val dir = File(
                    host.getExternalFilesDir(if (video) android.os.Environment.DIRECTORY_MOVIES else android.os.Environment.DIRECTORY_PICTURES),
                    "OEA"
                )
                dir.mkdirs()
                val file = File(dir, "OEA_FALLBACK_${System.currentTimeMillis()}.${if (video) "mp4" else "jpg"}")
                prefs(host).edit().putString(KEY_PENDING_SYSTEM_CAPTURE, file.absolutePath).apply()
                providerUri(host, file)
            }
            if (output != null) {
                intent.putExtra(MediaStore.EXTRA_OUTPUT, output)
                intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.clipData = ClipData.newRawUri("OEA capture", output)
            }
            host.startActivityForResult(intent, requestCode)
        } catch (_: Throwable) {
            prefs(host).edit().remove(KEY_PENDING_SYSTEM_CAPTURE).apply()
            if (isExternalCapture(host)) {
                host.setResult(Activity.RESULT_CANCELED)
                host.finish()
            } else {
                toast(host, "No camera app is available to fall back to")
            }
        }
    }

    // --------------------------------------------------------------- QR scanning

    /**
     * OEA reads QR codes itself: Camera2 frames into ZXing, entirely on the
     * phone. The previous version asked for the standalone zxing *client* app,
     * which is not installed on essentially any phone, so QR mode did nothing.
     */
    private fun openQrScanner(host: Activity, kit: OeaKit, palette: OeaPalette, onCreated: (Dialog) -> Unit): Boolean {
        if (host.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            toast(host, "Camera permission is needed to scan a code")
            return false
        }
        val dialog = Dialog(host, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = FrameLayout(host)
        val scanner = QrScannerView(host)
        root.addView(scanner, FrameLayout.LayoutParams(-1, -1))
        val top = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(16), kit.dp(36), kit.dp(16), kit.dp(12))
        }
        top.addView(
            kit.circleIconButton(R.drawable.oic_close, "Close scanner", 0x66000000, Color.WHITE) { dialog.dismiss() },
            LinearLayout.LayoutParams(kit.dp(44), kit.dp(44))
        )
        top.addView(kit.text("Scan a code", 18f, Color.WHITE, OeaType.medium).apply { setPadding(kit.dp(14), 0, 0, 0) })
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        val bottom = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(kit.dp(20), kit.dp(12), kit.dp(20), kit.dp(40))
        }
        bottom.addView(
            kit.quietButton("Torch") { scanner.setTorch(!scanner.torch) },
            LinearLayout.LayoutParams(0, kit.dp(48), 1f).apply { rightMargin = kit.dp(10) }
        )
        bottom.addView(
            kit.quietButton("From a picture") {
                dialog.dismiss()
                runCatching {
                    host.startActivityForResult(
                        Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE),
                        REQUEST_QR_PICTURE
                    )
                }.onFailure { toast(host, "No picture picker is available") }
            },
            LinearLayout.LayoutParams(0, kit.dp(48), 1f)
        )
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        scanner.onResult = { text ->
            dialog.dismiss()
            showScanResult(host, kit, palette, text)
        }
        scanner.onError = { message -> toast(host, message) }
        dialog.setContentView(root)
        dialog.setOnShowListener { scanner.start() }
        dialog.setOnDismissListener { scanner.stop() }
        val shown = runCatching { dialog.show() }.isSuccess
        if (!shown) {
            runCatching { scanner.stop() }
            return false
        }
        onCreated(dialog)
        return true
    }

    private fun decodeQrPicture(host: Activity, uri: Uri) {
        CAPTURE.execute {
            val text = runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                host.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 3000) sample *= 2
                val bitmap = host.contentResolver.openInputStream(uri)
                    ?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
                bitmap?.let { QrCodes.decode(it) }.also { bitmap?.recycle() }
            }.getOrNull()
            host.runOnUiThread {
                if (host.isDestroyed) return@runOnUiThread
                if (text.isNullOrBlank()) {
                    toast(host, "No QR code found in that picture")
                } else {
                    showScanResult(host, OeaKit(host, OeaTheme.resolve(host)), OeaTheme.resolve(host), text)
                }
            }
        }
    }

    private fun showScanResult(host: Activity, kit: OeaKit, palette: OeaPalette, text: String) {
        val clipboard = runCatching { host.getSystemService(ClipboardManager::class.java) }.getOrNull()
        runCatching { clipboard?.setPrimaryClip(ClipData.newPlainText("QR result", text)) }
        val link = runCatching { Uri.parse(text) }.getOrNull()?.takeIf { it.scheme == "http" || it.scheme == "https" }
        kit.sheet("Code read", if (link != null) "A link — copied to the clipboard" else "Copied to the clipboard") { panel, dialog ->
            panel.addView(
                kit.text(text, 15f, palette.text).apply {
                    setPadding(0, kit.dp(4), 0, kit.dp(12))
                    maxLines = 8
                }
            )
            panel.addView(
                kit.buttonRow(
                    kit.quietButton("Copy") {
                        runCatching { clipboard?.setPrimaryClip(ClipData.newPlainText("QR result", text)) }
                        toast(host, "Copied")
                        dialog.dismiss()
                    },
                    if (link != null) kit.tonalButton("Open link") {
                        dialog.dismiss()
                        runCatching {
                            host.startActivity(Intent(Intent.ACTION_VIEW, link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }.onFailure { toast(host, "Nothing can open that link") }
                    } else kit.tonalButton("Search") {
                        dialog.dismiss()
                        runCatching {
                            host.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(text)}"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure { toast(host, "No browser is available") }
                    },
                    kit.primaryButton("Done") { dialog.dismiss() }
                )
            )
        }
    }

    // ------------------------------------------------------------------ developing

    /**
     * The whole post-capture pipeline, on the develop thread: optional pixel
     * work, optional aspect crop, EXIF (orientation, maker, time, GPS), the file
     * itself, MediaStore and the scanner.
     *
     * [jpeg] is the camera's own still (full resolution, orientation in its
     * EXIF). [upright] is the fallback: the preview texture already rotated and
     * mirrored for display, so it needs orientation 1.
     */
    private fun saveFrame(
        host: Activity,
        jpeg: ByteArray?,
        upright: Bitmap?,
        mode: CaptureMode,
        filter: FilterMode,
        privacy: Boolean,
        aspect: Float,
        hdr: Boolean,
        orientationTag: Int,
        withLocation: Boolean,
        mirror: Boolean = false
    ): File? {
        // A still from the sensor is usually stored in the sensor's landscape frame,
        // and the EXIF tag is what stands the picture on end. Nothing here may assume
        // which of the two it got: the delivered buffer is measured, its own tag is
        // read, and the turn is decided from those two facts
        // (OeaCameraOptics.stillGeometry). Every pass that runs below — night,
        // portrait, document, the aspect crop, a selfie mirror — then works on
        // *upright* pixels, which is what keeps the crop in the shape the user framed
        // and keeps a portrait pass off a band 90° away from the face.
        //
        // When no pass is needed at all the file is written exactly as the camera
        // delivered it and its own tag turns it, which is what keeps a portrait still
        // at full resolution instead of the decoder's working size.
        //
        // The tag the JPEG actually carries — or null when it carries none. That
        // distinction is the whole point: `getAttributeInt(key, NORMAL)` answers 1
        // both for "this file is upright" and for "this file says nothing", and
        // treating silence as "upright" is what wrote a sideways photograph with an
        // orientation of 1. Every viewer then trusted the tag and showed it on its
        // side, while the viewfinder had shown it straight. Absent means OEA's own
        // request is the only thing that knows which way round the pixels are, so
        // that is what is written.
        // `getAttribute` answers null for a tag the file does not carry; asking for
        // an int with a default cannot tell "absent" from "1".
        val carriedTag = jpeg?.let { bytes -> runCatching {
            ExifInterface(java.io.ByteArrayInputStream(bytes))
                .getAttribute(ExifInterface.TAG_ORIENTATION)?.trim()?.toIntOrNull()
        }.getOrNull() }
        val deliveredTag = carriedTag ?: if (jpeg != null) orientationTag else 1
        val rotation = OeaCameraOptics.rotationForOrientationTag(deliveredTag)
        val uprightAspect = aspect
        // The buffer's own shape, measured from the JPEG header. This is the one
        // fact the crop cannot assume: the sensor's frame is often stored on its
        // side, and a crop asked in the sensor's coordinates takes a wide slice of
        // a picture the viewfinder showed as a tall one. See
        // OeaCameraOptics.stillGeometry.
        val deliveredBufferAspect = if (jpeg != null) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
                OeaCameraOptics.aspectOf(bounds.outWidth, bounds.outHeight)
            }.getOrDefault(0f)
        } else {
            0f
        }
        val geometry = OeaCameraOptics.stillGeometry(
            bufferAspect = deliveredBufferAspect,
            orientationTag = deliveredTag,
            mirrored = mirror,
        )
        // When the sensor never reported its shape (the fallback is a preview
        // snapshot, which is already upright) the tag is the only evidence left.
        val pixelRotation = if (deliveredBufferAspect > 0f) geometry.pixelRotation else rotation
        val mirrorPixels = geometry.pixelMirror && jpeg != null
        val needsTurn = pixelRotation != 0 || mirrorPixels
        // Has the device already delivered the shape that was asked for? Compared in
        // the buffer's own coordinates — a portrait 3:4 still is a 4:3 buffer turned
        // 90° — so a still the camera already shaped costs no pixel work at all.
        // The tolerance is relative to the wanted shape and no wider than the aspect
        // function's own, so a genuinely wrong shape is never mistaken for a right one.
        val jpegMatchesAspect = deliveredBufferAspect > 0f && uprightAspect > 0f &&
            OeaCameraOptics.bufferMatchesRequest(
                bufferAspect = deliveredBufferAspect,
                uprightAspect = uprightAspect,
                rotationDegrees = rotation,
                tolerance = 0.01f
            )
        // The crop is always asked in the shape the user chose. That is only the
        // right question for pixels that are already upright — and by the time this
        // crop runs, they are: below, a still stored on its side is turned first.
        // Getting this backwards is what cropped a wide slice out of a tall scene.
        val needsCrop = uprightAspect > 0f && !jpegMatchesAspect
        // A rotation that lives only in the JPEG's own EXIF tag costs nothing: the
        // file is already right, every viewer turns it, and decoding it here to write
        // the same picture back at the decoder's working size is how a 12 MP still
        // came out of this camera as a 5 MP one. A mirrored selfie is not expressible
        // in the tag the HAL wrote, so that still costs pixels.
        // A tag the camera wrote is authoritative. OEA decided what rotation to ask
        // for, but the HAL decides what it actually stored the pixels as, and it
        // records that in the file's own tag. When the two disagree the tag wins —
        // written back untouched. Re-tagging a delivered JPEG from the *requested*
        // rotation is how a photo tagged "already upright" could hold sideways
        // pixels; a wrong request must never become a wrong file.
        val deliveredAgrees = jpeg == null || deliveredTag == orientationTag
        val needsPixels = filter != FilterMode.NONE || hdr ||
            OeaCameraEffects.needed(mode, privacy) || needsCrop || mirrorPixels ||
            (!deliveredAgrees && rotation != 0)
        if (jpeg != null && !needsPixels) {
            // Nothing to develop: the camera's own JPEG is the best possible file.
            val file = newPhotoFile(host, filter)
            val written = runCatching { file.outputStream().use { it.write(jpeg) }; true }.getOrDefault(false)
            if (!written) {
                file.delete()
                return null
            }
            writeExif(host, file, deliveredTag, withLocation)
            publish(host, file)
            // What the file really is, said once, so a sideways result is visible
            // rather than discovered later in the gallery.
            if (!deliveredAgrees) {
                val shape = when (rotation) {
                    90, 270 -> "portrait"
                    else -> "landscape"
                }
                toast(host, "Saved using the camera's own orientation tag · $shape")
            }
            return file
        }
        // Turning pixels costs a second copy, so the decode target drops a little
        // when a turn is needed; 2600 px is still far more than a screen.
        val decoded = jpeg?.let { decodeJpeg(it, if (needsTurn) 2600 else 3000) }
        val source = decoded ?: upright ?: return null
        val turned = if (decoded != null && needsTurn) turnPixels(source, pixelRotation, mirrorPixels) else source
        // [turned] is upright whichever path produced it — the sensor pixels were
        // just rotated, and the snapshot fallback came from the viewfinder — so the
        // crop is taken in the shape the user chose.
        val result = saveProcessed(
            host = host,
            source = turned,
            mode = mode,
            filter = filter,
            privacy = privacy,
            aspect = uprightAspect,
            hdr = hdr,
            // Turned pixels are already upright, and the preview snapshot is too.
            orientationTag = 1,
            withLocation = withLocation
        )
        if (turned !== decoded && turned !== upright) turned.recycle()
        decoded?.recycle()
        upright?.recycle()
        return result
    }

    /**
     * Rotates and (optionally) mirrors pixels. The camera's own JPEG keeps its
     * orientation in a tag, which is free until something has to read the pixels.
     */
    private fun turnPixels(source: Bitmap, rotation: Int, mirror: Boolean): Bitmap = runCatching {
        val matrix = Matrix()
        if (rotation != 0) matrix.postRotate(rotation.toFloat())
        if (mirror) matrix.postScale(-1f, 1f)
        val turned = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        if (turned.width <= 0 || turned.height <= 0) source else turned
    }.getOrDefault(source)

    /** Effects + filter + aspect crop + JPEG encode, on whatever thread calls it. */
    private fun saveProcessed(
        host: Context,
        source: Bitmap,
        mode: CaptureMode,
        filter: FilterMode,
        privacy: Boolean,
        aspect: Float,
        hdr: Boolean,
        orientationTag: Int,
        withLocation: Boolean
    ): File? {
        var working = source
        if (OeaCameraEffects.needed(mode, privacy)) {
            val processed = runCatching { OeaCameraEffects.process(working, mode, privacy) }.getOrDefault(working)
            if (processed !== working && working !== source) working.recycle()
            working = processed
        }
        if (filter != FilterMode.NONE) {
            val filtered = applyFilter(working, filter)
            if (filtered !== working && working !== source) working.recycle()
            working = filtered
        }
        if (hdr) {
            val pushed = applyContrast(working)
            if (pushed !== working && working !== source) working.recycle()
            working = pushed
        }
        // [aspect] arrives in the pixels' own orientation: saveFrame turns a
        // sensor-sideways still upright first, so "4:3" means 4:3 of what the user
        // sees, not 4:3 of the buffer it came from.
        if (aspect > 0f) {
            val rect = OeaCameraOptics.cropRect(working.width, working.height, aspect)
            val croppedWidth = rect[2] - rect[0]
            val croppedHeight = rect[3] - rect[1]
            if (croppedWidth > 0 && croppedHeight > 0 && (croppedWidth != working.width || croppedHeight != working.height)) {
                val cropped = runCatching { Bitmap.createBitmap(working, rect[0], rect[1], croppedWidth, croppedHeight) }.getOrNull()
                if (cropped != null && cropped !== working) {
                    if (working !== source) working.recycle()
                    working = cropped
                }
            }
        }
        val file = newPhotoFile(host, filter)
        val written = runCatching {
            file.outputStream().use { out -> working.compress(Bitmap.CompressFormat.JPEG, 92, out) }
            true
        }.getOrDefault(false)
        if (working !== source) working.recycle()
        if (!written) {
            file.delete()
            return null
        }
        writeExif(host, file, orientationTag, withLocation)
        publish(host, file)
        return file
    }

    private fun newPhotoFile(context: Context, filter: FilterMode): File {
        val dir = File(context.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES), "OEA")
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        return File(dir, "OEA_${stamp}_${filter.name.lowercase(Locale.US)}.jpg")
    }

    private fun decodeJpeg(bytes: ByteArray, maxEdge: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxEdge) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    /**
     * The one place a filter's colour transform is defined. The saved file and the
     * viewfinder tint both read it, so the preview cannot drift from the output.
     * Returns null for "no filter", in which case the pixels are left alone.
     */
    private fun toneMatrix(filter: FilterMode): android.graphics.ColorMatrix? {
        val matrix = android.graphics.ColorMatrix()
        when (filter) {
            FilterMode.MONO -> matrix.setSaturation(0f)
            FilterMode.SEPIA -> matrix.set(
                floatArrayOf(
                    0.393f, 0.769f, 0.189f, 0f, 0f,
                    0.349f, 0.686f, 0.168f, 0f, 0f,
                    0.272f, 0.534f, 0.131f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            FilterMode.VIVID -> matrix.setScale(1.2f, 1.2f, 1.2f, 1f)
            FilterMode.COOL -> matrix.set(
                floatArrayOf(
                    1f, 0f, 0f, 0f, 0f,
                    0f, 1f, 0f, 0f, 0f,
                    0f, 0f, 1.2f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            FilterMode.WARM -> matrix.set(
                floatArrayOf(
                    1.2f, 0f, 0f, 0f, 0f,
                    0f, 1f, 0f, 0f, 0f,
                    0f, 0f, 0.8f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            FilterMode.NOIR -> {
                matrix.setSaturation(0f)
                matrix.postConcat(android.graphics.ColorMatrix().apply { setScale(1.1f, 1.1f, 1.1f, 1f) })
            }
            FilterMode.NONE -> return null
        }
        return matrix
    }

    /** Colour and alpha of the viewfinder wash that approximates [filter]. */
    private fun filterPreview(filter: FilterMode): Pair<Int, Float>? {
        val matrix = toneMatrix(filter) ?: return null
        // Push a mid grey through the matrix: that is the tone the filter shifts a
        // flat scene to. The wash then pulls the preview towards it. The matrix is
        // read as its 4×5 row-major array rather than through mapPoints, so the
        // arithmetic is explicit and can be reasoned about (and tested) on its own.
        val m = matrix.array
        fun row(r: Int): Float = m[r * 5] * 128f + m[r * 5 + 1] * 128f + m[r * 5 + 2] * 128f + m[r * 5 + 3] * 255f + m[r * 5 + 4]
        fun channel(v: Float) = v.toInt().coerceIn(0, 255)
        val red = channel(row(0))
        val green = channel(row(1))
        val blue = channel(row(2))
        val shift = maxOf(kotlin.math.abs(red - 128), kotlin.math.abs(green - 128), kotlin.math.abs(blue - 128))
        if (shift <= 2) {
            // No tone shift: the filter only removes colour (Mono, Noir). A neutral
            // grey wash is the closest a flat overlay can get to desaturation.
            return Color.argb(255, 128, 128, 128) to 0.22f
        }
        // Solve the wash so a mid grey lands on the filtered grey: grey + a*(tint - grey)
        // = filtered, with a fixed 0.35 strength, clamped to the channel range.
        val strength = 0.35f
        fun tintFor(filtered: Int): Int =
            (128f + (filtered - 128f) / strength).toInt().coerceIn(0, 255)
        val tint = Color.rgb(tintFor(red), tintFor(green), tintFor(blue))
        return tint to strength
    }

    private fun applyFilter(src: Bitmap, filter: FilterMode): Bitmap = runCatching {
        val matrix = toneMatrix(filter) ?: return src
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint()
        paint.colorFilter = android.graphics.ColorMatrixColorFilter(matrix)
        canvas.drawBitmap(src, 0f, 0f, paint)
        out
    }.getOrDefault(src)

    private fun applyContrast(src: Bitmap): Bitmap = runCatching {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            colorFilter = android.graphics.ColorMatrixColorFilter(
                android.graphics.ColorMatrix().apply { setScale(1.1f, 1.1f, 1.1f, 1f) }
            )
        }
        Canvas(out).drawBitmap(src, 0f, 0f, paint)
        out
    }.getOrDefault(src)

    private fun writeExif(context: Context, file: File, orientationTag: Int, withLocation: Boolean) {
        runCatching {
            val exif = ExifInterface(file.absolutePath)
            if (orientationTag != 1) {
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientationTag.toString())
            }
            exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER ?: "OEA")
            exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL ?: "OEA Camera")
            exif.setAttribute(
                ExifInterface.TAG_DATETIME,
                SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
            )
            if (withLocation) {
                lastKnownLocation(context)?.let { (latitude, longitude) -> exif.setLatLong(latitude, longitude) }
            }
            exif.saveAttributes()
        }
    }

    private fun lastKnownLocation(context: Context): Pair<Double, Double>? {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        return runCatching {
            val manager = context.getSystemService(android.location.LocationManager::class.java) ?: return null
            val location = manager.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                ?: manager.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
                ?: return null
            location.latitude to location.longitude
        }.getOrNull()
    }

    /**
     * The MediaStore row [publish] created for one saved file, if this phone has
     * one. Names carry a millisecond stamp, so a display name is unique to a shot.
     */
    private fun publishedCopy(context: Context, name: String): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null
        return runCatching {
            val selection = "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID),
                selection,
                arrayOf(name, "Pictures/OEA%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    /**
     * Removes a photo completely: the private file OEA develops *and* the copy
     * [publish] put in the device's Pictures collection.
     *
     * Deleting only the private one left the picture in every other gallery, and
     * EMAGE's merge (one picture from the two copies, keyed on the name) stopped
     * matching, so the "deleted" photo came back on the next scan.
     */
    private fun deleteSavedPhoto(context: Context, file: File) {
        val published = publishedCopy(context, file.name)
        runCatching { file.delete() }
        if (published != null) runCatching { context.contentResolver.delete(published, null, null) }
    }

    /** Keeps the published copy in step with a file a touch-up pass just rewrote. */
    private fun syncPublishedCopy(context: Context, file: File) {
        val published = publishedCopy(context, file.name) ?: return
        runCatching {
            context.contentResolver.openOutputStream(published, "wt")?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
        }
    }

    /** Makes the file visible to EMAGE, the system gallery and other apps, once. */
    private fun publish(context: Context, file: File) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/OEA")
                    put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                    resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                        null,
                        null
                    )
                }
            }
        }
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
        runCatching { OeaThumbnails.invalidateAll() }
        // The home-screen camera widget shows the newest photo, so it has to be
        // told that there is a new one.
        runCatching { OeaWidgetStudio.refreshWidgets(context, "camera") }
    }

    /**
     * Makes a finished clip visible to the phone's gallery, the way stills are.
     *
     * Recordings used to be handed to MediaScanner from OEA's app-private
     * `Android/data/…/Movies/OEA`, which Android 10+ does not index: the clip
     * existed inside OEA and in no other gallery, while a photo taken a second
     * later appeared everywhere. This is the same insert-then-publish dance
     * [publish] does for stills, against the video collection.
     */
    private fun publishVideo(context: Context, file: File) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/OEA")
                    put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                    resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                        null,
                        null
                    )
                }
            }
        }
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("video/mp4"), null)
    }

    private fun toast(host: Activity, message: String) {
        runCatching { android.widget.Toast.makeText(host, message, android.widget.Toast.LENGTH_SHORT).show() }
    }

    // ------------------------------------------------------------- captured sheet

    private fun showCapturedSheet(host: Activity, kit: OeaKit, file: File) {
        val fileUri = providerUri(host, file) ?: return
        // Say what was actually saved: a picture whose pixels are 4000×3000 but
        // which a viewer turns 90° is a portrait photo, so report the shape the
        // user will see and the size on disk.
        val facts = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val tag = ExifInterface(file.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val turned = OeaCameraOptics.rotationForOrientationTag(tag) == 90 ||
                OeaCameraOptics.rotationForOrientationTag(tag) == 270
            val width = if (turned) bounds.outHeight else bounds.outWidth
            val height = if (turned) bounds.outWidth else bounds.outHeight
            val megabytes = file.length() / (1024.0 * 1024.0)
            "$width×$height · ${String.format(Locale.US, "%.1f", megabytes)} MB"
        }.getOrNull()
        kit.sheet("Photo saved", facts ?: file.name) { panel, dialog ->
            val preview = ImageView(host).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = kit.rounded(Color.BLACK, 16)
                clipToOutline = true
            }
            panel.addView(preview, LinearLayout.LayoutParams(-1, kit.dp(240)).apply { bottomMargin = kit.dp(10) })
            OeaThumbnails.load(preview, fileUri, kit.dp(320), tag = "camera-sheet")
            panel.addView(
                kit.buttonRow(
                    kit.quietButton("Share") {
                        dialog.dismiss()
                        runCatching {
                            host.startActivity(
                                Intent.createChooser(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = "image/*"
                                        putExtra(Intent.EXTRA_STREAM, fileUri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    },
                                    "Share photo"
                                )
                            )
                        }.onFailure { toast(host, "No app can share that picture") }
                    },
                    kit.tonalButton("Edit in EMAGE") {
                        dialog.dismiss()
                        runCatching {
                            host.startActivity(
                                Intent(host, OeaImageActivity::class.java).apply {
                                    action = Intent.ACTION_EDIT
                                    setDataAndType(fileUri, "image/*")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                            )
                        }.onFailure { toast(host, "EMAGE could not open that picture") }
                    },
                    kit.primaryButton("Close") { dialog.dismiss() }
                )
            )
            panel.addView(
                kit.buttonRow(
                    kit.tonalButton("Open EMAGE") {
                        dialog.dismiss()
                        openGallery(host)
                    },
                    kit.tonalButton("Delete") {
                        dialog.dismiss()
                        kit.confirm("Delete photo?", file.name, "Delete", destructive = true) {
                            deleteSavedPhoto(host, file)
                            runCatching { OeaThumbnails.invalidateAll() }
                            runCatching { OeaWidgetStudio.refreshWidgets(host, "camera") }
                        }
                    }
                ),
                LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(8) }
            )
            // The modes that change pixels are also available after the fact, so a
            // picture taken in "Photo" is not stuck being a plain picture.
            val touchUps = kit.group(panel)
            kit.row(touchUps, R.drawable.oic_ac_unit, "Brighten the shadows", "Night pass, on this file") {
                applyEffectToFile(host, file, CaptureMode.NIGHT, false, preview)
            }
            kit.row(touchUps, R.drawable.oic_visibility_off, "Blur every face", "Android's own face detector, then a smudge") {
                applyEffectToFile(host, file, CaptureMode.PHOTO, true, preview)
            }
            kit.row(touchUps, R.drawable.oic_layers, "Soften the background", "Portrait pass, on this file") {
                applyEffectToFile(host, file, CaptureMode.PORTRAIT, false, preview)
            }
            kit.row(touchUps, R.drawable.oic_text_fields, "Flatten into a scan", "Document pass: white paper, dark ink") {
                applyEffectToFile(host, file, CaptureMode.DOC, false, preview)
            }
        }
    }

    private fun applyEffectToFile(host: Activity, file: File, mode: CaptureMode, blurFaces: Boolean, preview: ImageView) {
        CAPTURE.execute {
            val done = runCatching { OeaCameraEffects.applyToFile(file, mode, blurFaces) }.getOrDefault(false)
            // The file was rewritten: the copy in the device's collection still
            // holds the old pixels, so the gallery would show the un-touched photo.
            if (done) syncPublishedCopy(host, file)
            host.runOnUiThread {
                if (host.isDestroyed) return@runOnUiThread
                if (!done) {
                    toast(host, "OEA could not rewrite that file")
                    return@runOnUiThread
                }
                val uri = providerUri(host, file)
                if (uri != null) {
                    runCatching { OeaThumbnails.invalidateAll() }
                    OeaThumbnails.load(preview, uri, dpOf(host, 320), tag = "camera-sheet-${System.currentTimeMillis()}")
                }
                toast(host, "${mode.label} pass applied")
            }
        }
    }

    // ------------------------------------------------------------------- settings

    private fun showSettings(
        host: Activity,
        kit: OeaKit,
        palette: OeaPalette,
        aspect: AspectMode,
        onAspect: (AspectMode) -> Unit,
        onVisualChange: () -> Unit = {},
        qualities: List<VideoQuality> = emptyList()
    ) {
        kit.sheet("Camera settings", "OEA's own camera preferences") { panel, _ ->
            val p = prefs(host)
            val group = kit.group(panel)
            kit.switchRow(
                group,
                R.drawable.oic_visibility_off,
                "Blur faces on every shot",
                "OEA smudges each face it can find before saving",
                privacyBlur(host)
            ) { setPrivacyBlur(host, it) }
            kit.switchRow(
                group,
                R.drawable.oic_person,
                "Mirror selfies",
                "Save a front-camera photo the way the preview showed it, instead of flipped back",
                mirrorSelfies(host)
            ) { setMirrorSelfies(host, it) }
            kit.switchRow(
                group,
                R.drawable.oic_speed,
                "Horizon level",
                "A line across the middle of the still modes that turns green when the phone is straight",
                levelEnabled(host)
            ) { enabled ->
                setLevelEnabled(host, enabled)
                onVisualChange()
            }
            kit.switchRow(
                group,
                R.drawable.oic_volume_up,
                "Shutter sound",
                "Play the system shutter click when a frame is taken",
                p.getBoolean(KEY_SHUTTER_SOUND, true)
            ) { p.edit().putBoolean(KEY_SHUTTER_SOUND, it).apply() }
            kit.switchRow(
                group,
                R.drawable.oic_location_on,
                "Location tag",
                "Write GPS into the photo's EXIF (needs location permission)",
                p.getBoolean(KEY_LOCATION, false)
            ) { enabled ->
                if (enabled && host.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                    runCatching { host.requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQUEST_LOCATION_PERMISSION) }
                }
                p.edit().putBoolean(KEY_LOCATION, enabled).apply()
            }
            kit.switchRow(
                group,
                R.drawable.oic_contrast,
                "Contrast push (HDR-style)",
                "One frame, lifted contrast — no second exposure is taken, because a phone camera hands OEA one image at a time",
                p.getBoolean(KEY_HDR, false)
            ) { p.edit().putBoolean(KEY_HDR, it).apply() }
            kit.stepperRow(
                group,
                R.drawable.oic_layers,
                "Burst",
                "Frames per shutter tap, each saved on its own",
                burstCount(host),
                1,
                10,
                { frames -> if (frames == 1) "1 frame" else "$frames frames" }
            ) { setBurstCount(host, it) }
            if (qualities.isNotEmpty()) {
                val current = videoQuality(host)
                kit.row(
                    group,
                    R.drawable.oic_high_quality,
                    "Video quality",
                    "What this camera can record — size and frame rate",
                    value = if (current in qualities) current.label else qualities.first().label
                ) {
                    kit.sheet(
                        "Video quality",
                        "Only what this phone's camera can actually record is listed"
                    ) { list, dialog ->
                        val rows = kit.group(list)
                        qualities.forEach { quality ->
                            kit.row(
                                rows,
                                R.drawable.oic_high_quality,
                                quality.label,
                                if (quality == current) "Recording at this now" else null,
                                value = if (quality == current) "on" else null,
                                onClick = {
                                    setVideoQuality(host, quality)
                                    dialog.dismiss()
                                    showSettings(host, kit, palette, aspect, onAspect, onVisualChange, qualities)
                                }
                            )
                        }
                    }
                }
            }

            kit.sectionTitle(panel, "Screen & Frame Studio")
            listOf(
                Triple("hide_quick", "Hide quick chips", "Keep settings accessible; remove the quick-control strip"),
                Triple("hide_zoom", "Hide zoom rail", "Pinch to zoom still works"),
                Triple("hide_modes", "Hide mode rail", "Stay in the current capture mode"),
                Triple("studio_echo", "Frame Echo", "Freeze a faint reference when enabled or settings change; match your next composition"),
                Triple("studio_dual", "Two-Destination Frame", "See square and portrait delivery guides together"),
                Triple("studio_caption", "Caption Nest", "Reserve a lower caption zone without burning text into the photo"),
                Triple("studio_edge", "Edge Breathing Room", "Inset guides remind you to keep hands and heads away from the crop"),
                Triple("studio_orbit", "Subject Orbit", "Head and shoulder placement guide for consistent portrait series")
            ).forEach { (key, title, description) ->
                kit.switchRow(group, R.drawable.oic_photo_camera, title, description, p.getBoolean(key, false)) {
                    p.edit().putBoolean(key, it).apply()
                    onVisualChange()
                }
            }

            kit.sectionTitle(panel, "Aspect")
            val aspectRow = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(kit.dp(6), 0, kit.dp(6), kit.dp(10))
            }
            AspectMode.values().forEach { mode ->
                val chip = kit.chip(mode.label, mode == aspect) { onAspect(mode) }
                aspectRow.addView(chip, LinearLayout.LayoutParams(-2, kit.dp(38)).apply { rightMargin = kit.dp(6) })
            }
            panel.addView(kit.hscroll(aspectRow))
            kit.note(
                panel,
                "The aspect chip sets the preview buffer and crops the saved file from the sensor's own frame — it is a crop, never a stretch. Camera2 all the way down: the still is the camera's JPEG, the torch is OEA's, tap-to-focus uses the focus regions this lens declares, and Pro's ISO/EV/white-balance/focus only reach what this hardware exposes (OEA hides what it refuses). Filters are OEA's own ColorMatrix. Night, Portrait and Document rewrite the pixels themselves: Portrait uses conservative face-derived head/torso envelopes, not person segmentation or measured depth. No detected face means no portrait blur. Face blur is Android's FaceDetector over a small copy of the frame."
            )
        }
    }

    // ----------------------------------------------------------------- grid overlay

    private class GridOverlayView(ctx: Context, private var mode: GridMode) : View(ctx) {
        private val paint = Paint().apply {
            color = Color.WHITE
            alpha = 80
            strokeWidth = 1f
            style = Paint.Style.STROKE
        }
        // The dead band that the chosen aspect ratio will crop away. A camera that
        // silently cuts 4:3 into 1:1 after the fact is a camera that lied to the
        // viewfinder; this paints the truth over the preview.
        private val cropPaint = Paint().apply {
            color = Color.WHITE
            alpha = 150
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }
        private val shadePaint = Paint().apply {
            color = Color.BLACK
            alpha = 120
            style = Paint.Style.FILL
        }
        private val labelPaint = Paint().apply {
            color = Color.WHITE
            alpha = 210
            textSize = resources.displayMetrics.density * 11f
            isAntiAlias = true
        }
        private var aspectRatio = 4f / 3f

        fun setMode(m: GridMode) {
            mode = m
            invalidate()
        }

        /** [ratio] is the saved picture's width/height as the user sees it; 0 = full sensor. */
        fun setAspect(ratio: Float) {
            aspectRatio = ratio
            invalidate()
        }

        /**
         * Which part of *this panel* the still will keep, or null when it keeps it all.
         *
         * The panel is not the window and it is not the chip. It is the viewfinder —
         * the upright shape of the camera buffer — and the guide is a statement
         * about the file, so the two have to be compared to each other. They used
         * to be handed the same number, which made this question unanswerable: a
         * 9:16 panel under a 1:1 chip keeps the middle 56% of its height, and the
         * guide drew nothing, so the saved photograph lost the top and bottom of
         * what the user had framed.
         */
        private fun cropRect(w: Float, h: Float): RectF? {
            if (aspectRatio <= 0f || w <= 0f || h <= 0f) return null
            val rect = OeaCameraOptics.keptAreaPixels(w, h, w / h, aspectRatio) ?: return null
            return RectF(rect[0], rect[1], rect[2], rect[3])
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val crop = cropRect(w, h)
            if (crop != null) {
                canvas.drawRect(0f, 0f, w, crop.top, shadePaint)
                canvas.drawRect(0f, crop.bottom, w, h, shadePaint)
                canvas.drawRect(0f, crop.top, crop.left, crop.bottom, shadePaint)
                canvas.drawRect(crop.right, crop.top, w, crop.bottom, shadePaint)
                canvas.drawRect(crop, cropPaint)
                // A label written on the kept area is a label on top of the
                // photograph. It goes in the shaded band, and when neither band is
                // tall enough it is left out rather than covering the picture.
                OeaCameraOptics.guideLabelPosition(
                    width = w,
                    height = h,
                    keptTop = crop.top,
                    keptBottom = crop.bottom,
                    textSize = labelPaint.textSize,
                    margin = 10f * resources.displayMetrics.density
                )?.let { spot -> canvas.drawText("Saved area", spot[0], spot[1], labelPaint) }
            }
            // Grid guides belong to the picture. Drawing them over the shaded band
            // put the thirds of the photograph in the part that is thrown away.
            if (crop != null) {
                canvas.save()
                canvas.clipRect(crop)
            }
            drawGrid(canvas, w, h)
            if (crop != null) canvas.restore()
        }

        private fun drawGrid(canvas: Canvas, w: Float, h: Float) {
            if (mode == GridMode.OFF) return
            when (mode) {
                GridMode.GRID_3X3 -> {
                    for (i in 1..2) {
                        canvas.drawLine(w * i / 3f, 0f, w * i / 3f, h, paint)
                        canvas.drawLine(0f, h * i / 3f, w, h * i / 3f, paint)
                    }
                }
                GridMode.GRID_4X4 -> {
                    for (i in 1..3) {
                        canvas.drawLine(w * i / 4f, 0f, w * i / 4f, h, paint)
                        canvas.drawLine(0f, h * i / 4f, w, h * i / 4f, paint)
                    }
                }
                GridMode.GOLDEN -> {
                    val phi = 0.618f
                    canvas.drawLine(w * phi, 0f, w * phi, h, paint)
                    canvas.drawLine(w * (1 - phi), 0f, w * (1 - phi), h, paint)
                    canvas.drawLine(0f, h * phi, w, h * phi, paint)
                    canvas.drawLine(0f, h * (1 - phi), w, h * (1 - phi), paint)
                }
                GridMode.DIAGONAL -> {
                    canvas.drawLine(0f, 0f, w, h, paint)
                    canvas.drawLine(w, 0f, 0f, h, paint)
                    canvas.drawLine(w / 2f, 0f, w / 2f, h, paint)
                    canvas.drawLine(0f, h / 2f, w, h / 2f, paint)
                }
                else -> Unit
            }
        }
    }

    // ------------------------------------------------------------------- the camera

    /**
     * The Camera2 session: preview transform, still capture, focus, zoom, flash,
     * pro controls and video.
     *
     * Threading: every camera call is made from one dedicated thread, and every
     * callback that touches the UI is posted to the main thread. The old version
     * used the main thread for all of it and opened the camera without waiting
     * for the surface, which is how it ended up with a black preview on slower
     * devices.
     */
    private class AdvancedCameraHelper(
        private val activity: Activity,
        private val textureView: TextureView,
        initialFront: Boolean,
        initialZoom: Float,
        initialFlash: FlashMode,
        initialAspect: AspectMode,
        private val onStatus: (String?) -> Unit,
        private val onReady: () -> Unit,
        /**
         * The honest coverage line, or null when the viewfinder shows the whole
         * frame. Set from the camera thread, so the receiver posts to the UI.
         */
        private val onCoverageChanged: (String?) -> Unit = {},
        /**
         * The preview buffer the camera actually opened, so the container can be
         * sized from it. Called on the camera thread.
         */
        private val onPreviewBuffer: (Float, Int) -> Unit = { _, _ -> }
    ) {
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

        private val surfaceListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                // Opening and closing are queued on the camera thread so they keep
                // their order relative to a pause/resume teardown that is waiting.
                onCamera { openIfReady() }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                // setTransform is view state; this one is the UI thread's job.
                applyPreviewTransform()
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

        fun hasCamera(): Boolean = runCatching {
            val cm = activity.getSystemService(CameraManager::class.java)
            cm != null && cm.cameraIdList.isNotEmpty()
        }.getOrDefault(false)

        fun isOpen(): Boolean = device != null

        /**
         * The furthest this lens will crop, read from the camera service without
         * opening the camera. The zoom row is built from this, so it can stop
         * offering 4× on a lens that ends at 2×.
         */
        fun maxZoomFor(wantFront: Boolean): Float {
            val cm = manager ?: runCatching { activity.getSystemService(CameraManager::class.java) }.getOrNull() ?: return 4f
            val id = pickCameraId(cm, wantFront) ?: return 4f
            val zoom = runCatching {
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            }.getOrNull()
            return (zoom ?: 4f).coerceAtLeast(1f)
        }

        /** Whether this phone has a lens facing the way asked. */
        fun hasFacing(wantFront: Boolean): Boolean {
            val cm = manager ?: runCatching { activity.getSystemService(CameraManager::class.java) }.getOrNull() ?: return false
            return pickCameraId(cm, wantFront) != null
        }

        fun start() {
            if (running) return
            running = true
            manager = runCatching { activity.getSystemService(CameraManager::class.java) }.getOrNull()
            if (thread == null) {
                val created = HandlerThread("OeaCamera2")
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
                    applyPreviewTransform()
                }
                layoutTransformListenerInstalled = true
            }
            // Queued rather than called: after a pause the previous teardown may still
            // be waiting on the camera thread, and it has to close the old device
            // before this open asks for a new one.
            if (textureView.isAvailable) onCamera { openIfReady() }
        }

        /** Called when something ends a recording the user did not stop themselves. */
        var onRecordingAbandoned: ((File) -> Unit)? = null

        /** Releases the sensor and retires the camera thread: the view is going away. */
        fun stop() = release(quitThread = true)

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
        fun pauseNow() = release(quitThread = false)

        /**
         * Recomputes the preview transform after the *device* turned.
         *
         * Unlike a resize, this can change while the window keeps its shape (a 180
         * degree turn) and can change the answer while the buffer stays the same, so
         * it is a call rather than a side effect of re-layout. It also has to re-ask
         * the camera for the shape it is really delivering, because a rotated window
         * can change which preview size the device offers.
         */
        fun refreshTransform() {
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

        fun resumeNow() {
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
                if (abandoned != null) main.post { onRecordingAbandoned?.invoke(abandoned) }
                if (quitThread) runCatching { finished?.quitSafely() }
                main.post { onStatus(null) }
            }
            val target = activeHandler
            if (target == null || Looper.myLooper() == target.looper) {
                teardown.run()
            } else {
                target.post(teardown)
            }
        }

        fun retry() {
            main.post { onStatus(null) }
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
        fun switchCamera(wantFront: Boolean) {
            if (wantFront == front) return
            front = wantFront
            main.post { onStatus(null) }
            deliverPending(null)
            onCamera {
                closeCamera()
                openIfReady()
            }
        }

        fun setZoom(value: Float) {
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
        fun setFlash(mode: FlashMode) {
            flashMode = mode
            onCamera {
                val builder = previewRequest ?: return@onCamera
                set(builder, CaptureRequest.FLASH_MODE, if (mode == FlashMode.TORCH) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
                set(builder, CaptureRequest.CONTROL_AE_MODE, aeMode(mode))
                updateRepeating()
            }
        }

        fun setAspect(mode: AspectMode) {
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

        fun jpegOrientation(): Int {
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
        fun snapshot(): Bitmap? {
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
            val picked = OeaCameraOptics.bestAspectSize(sizes, aspectMode.ratio, MAX_JPEG_PIXELS) ?: (1920 to 1080)
            return Size(picked.first, picked.second)
        }

        private fun chooseVideoSize(): Size {
            val sizes = runCatching { streamConfig()?.getOutputSizes(MediaRecorder::class.java)?.map { it.width to it.height } }
                .getOrNull()
                .orEmpty()
            val wanted = videoQuality(activity)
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
        fun supportedVideoQualities(): List<VideoQuality> {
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
                        main.post {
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
        fun refreshExposure() = onCamera {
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

        fun captureStill(callback: (ByteArray?) -> Unit) = onCamera {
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
                            if (now - head.queuedAt < STILL_TIMEOUT_MS) break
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
        fun focusAt(viewX: Float, viewY: Float, viewWidth: Int, viewHeight: Int) = onCamera {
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
        fun proStatus(): String {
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
        fun applyPro(isoPercent: Int, evPercent: Int, awbPick: Int, focusPercent: Int) = onCamera {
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
            val steps = exposureSteps(activity)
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

        fun startVideoRecording(withAudio: Boolean, captureRateHz: Float, onError: (String) -> Unit) = onCamera {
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
                    val quality = videoQuality(activity)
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
        fun stopVideoRecording(onDone: (File?) -> Unit) {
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
            main.post { onStatus(message) }
        }

        private fun offerSystemCamera() {
            // Nothing to post: the screen shows "tap to use the system camera".
        }
    }
}
