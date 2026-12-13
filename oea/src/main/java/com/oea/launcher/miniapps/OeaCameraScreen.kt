package com.oea.launcher.miniapps

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.media.MediaActionSound
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.exifinterface.media.ExifInterface
import com.oea.engine.net.qr.QrCodes
import com.oea.engine.net.qr.QrScannerView
import com.oea.launcher.R
import com.oea.launcher.camera.OeaCameraCallbacks
import com.oea.launcher.camera.OeaCameraChrome
import com.oea.launcher.camera.OeaCameraOptics
import com.oea.launcher.camera.OeaCameraPipeline
import com.oea.launcher.camera.OeaCameraPublisher
import com.oea.launcher.camera.OeaCameraSession
import com.oea.launcher.camera.OeaCameraWorker
import com.oea.launcher.camera.OeaCountdownOverlay
import com.oea.launcher.camera.OeaFrameStudio
import com.oea.launcher.camera.OeaLevelView
import com.oea.launcher.camera.OeaRecordingPill
import com.oea.launcher.camera.OeaTorch
import com.oea.launcher.camera.OeaZoomBadge
import com.oea.launcher.miniapps.OeaCameraApp.AspectMode
import com.oea.launcher.miniapps.OeaCameraApp.CaptureMode
import com.oea.launcher.miniapps.OeaCameraApp.FilterMode
import com.oea.launcher.miniapps.OeaCameraApp.FlashMode
import com.oea.launcher.miniapps.OeaCameraApp.GridMode
import com.oea.launcher.miniapps.OeaCameraApp.TimerMode
import com.oea.launcher.miniapps.OeaCameraApp.VideoQuality
import com.oea.launcher.ui.OeaInsets
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaThumbnails
import com.oea.launcher.ui.OeaType
import com.oea.launcher.widgets.OeaWidgetStudio
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The camera screen: the viewfinder, the controls, and what the user's fingers do.
 *
 * This was 2,500 lines inside `OeaCameraApp`, sharing an object with the Camera2
 * session, the still pipeline and the settings sheet. That is how a fault on the
 * `OeaCamera2` thread could be recorded three layers away from the line that caused it,
 * and why nobody could tell a layout bug from a capture bug. The screen now owns only
 * views and gesture state; every camera call goes through [OeaCameraSession] and every
 * finished file through [OeaCameraPipeline].
 *
 * Threading, which is the whole reason for the split: **everything here runs on the main
 * thread.** The session posts its callbacks here, and nothing in this file is allowed to
 * be invoked from the session's thread.
 */
object OeaCameraScreen {

    /** The gap between frames of a burst; short enough to read as one gesture. */
    private const val BURST_STEP_MS = 340L

    /** Time-lapse: the encoder is told frames arrive this slowly and plays them at 30. */
    private const val TIME_LAPSE_RATE = 6f

    /** Develop work runs here, off the UI thread and off the camera thread. */
    private val CAPTURE = Executors.newSingleThreadExecutor { task ->
       Thread(task, "oea-camera-develop").apply { isDaemon = true }
    }

    // ------------------------------------------------------------------ app support
    //
    // The screen reads and writes the same preferences the app entry does, and it is
    // the only caller of this handful of helpers.

    private fun prefs(host: Activity) = OeaCameraApp.prefs(host)

    private fun <T : Enum<T>> stored(context: Activity, key: String, values: Array<T>, fallback: T): T =
        OeaCameraApp.stored(context, key, values, fallback)

    private fun burstCount(host: Activity): Int = OeaCameraApp.burstCount(host)

    private fun privacyBlur(host: Activity): Boolean = OeaCameraApp.privacyBlur(host)

    private fun mirrorSelfies(host: Activity): Boolean = OeaCameraApp.mirrorSelfies(host)

    private fun levelEnabled(host: Activity): Boolean = OeaCameraApp.levelEnabled(host)

    private fun videoQuality(host: Activity): VideoQuality = OeaCameraApp.videoQuality(host)

    private fun exposureSteps(host: Activity): Int = OeaCameraApp.exposureSteps(host)

    private fun toast(host: Activity, message: String) = OeaCameraApp.toast(host, message)

    private fun providerUri(context: Context, file: File): Uri? = OeaCameraApp.providerUri(context, file)

    private fun dpOf(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    /**
     * The torch belongs to the rest of OEA, not to this screen: it is switched off when
     * the viewfinder opens so two owners never fight over the LED.
     */
    private fun onViewfinderOpen(host: Activity) = OeaCameraApp.onViewfinderOpen(host)

    /**
     * Hands a finished file to the app that asked for one, through the URI it supplied
     * or OEA's own provider — never a `file://` path.
     */
    private fun finishExternalCapture(host: Activity, target: Uri?, file: File, mime: String): Boolean {
        if (target != null) {
            val copied = runCatching {
                host.contentResolver.openOutputStream(target)?.use { out -> file.inputStream().use { it.copyTo(out) } }
            }.isSuccess
            if (!copied) return false
            host.setResult(Activity.RESULT_OK, Intent().setDataAndType(target, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            host.finish()
            return true
        }
        val uri = providerUri(host, file) ?: return false
        host.setResult(Activity.RESULT_OK, Intent().setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        host.finish()
        return true
    }

    /**
     * The Camera, full-screen: the viewfinder fills the window and the controls
     * sit over it in three clear bands — a top bar (aspect, flash, timer, grid,
     * filter, settings), a bottom band (pro controls, zoom, modes, shutter row).
     */
    fun build(host: Activity, palette: OeaPalette): View {
        val kit = OeaKit(host, palette)
        val p = prefs(host)
        var flash = stored(host, OeaCameraApp.KEY_FLASH, FlashMode.values(), FlashMode.AUTO)
        var timer = stored(host, OeaCameraApp.KEY_TIMER, TimerMode.values(), TimerMode.OFF)
        var grid = stored(host, OeaCameraApp.KEY_GRID, GridMode.values(), GridMode.GRID_3X3)
        var filter = stored(host, OeaCameraApp.KEY_FILTER, FilterMode.values(), FilterMode.NONE)
        var aspect = stored(host, OeaCameraApp.KEY_ASPECT, AspectMode.values(), AspectMode.R_4_3)
        var front = p.getBoolean(OeaCameraApp.KEY_FACING, false)
        var zoom = p.getFloat(OeaCameraApp.KEY_ZOOM, 1f).coerceIn(1f, 8f)
        val captureTarget = OeaCameraApp.outputUri(host.intent)
        val externalCapture = OeaCameraApp.isExternalCapture(host)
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
            val asked = p.getBoolean(OeaCameraApp.KEY_PERMISSION_ASKED, false)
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
                    p.edit().putBoolean(OeaCameraApp.KEY_PERMISSION_ASKED, true).apply()
                    try {
                        host.requestPermissions(arrayOf(Manifest.permission.CAMERA), OeaCameraApp.REQUEST_CAMERA_PERMISSION)
                    } catch (_: Throwable) {
                    }
                } else {
                    openAppSettings(host)
                }
            }, LinearLayout.LayoutParams(-1, dp(50)))
            column.addView(
                kit.button("Open system camera", 0xC81C212B.toInt(), Color.WHITE, R.drawable.oic_photo_library) {
                    openSystemCamera(host, captureTarget, if (externalCapture && host.intent?.action == MediaStore.ACTION_VIDEO_CAPTURE) OeaCameraApp.REQUEST_SYSTEM_VIDEO else OeaCameraApp.REQUEST_SYSTEM_PHOTO)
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
            val preview = OeaCameraPipeline.filterPreview(filter)
            if (preview == null) {
                filterOverlay.alpha = 0f
                filterOverlay.setBackgroundColor(Color.TRANSPARENT)
            } else {
                filterOverlay.setBackgroundColor(preview.first)
                filterOverlay.alpha = preview.second
            }
        }
        applyFilterOverlay()

        // The session and the screen are separate classes now; the only things that
        // cross between them are these four callbacks, and every one arrives on the
        // main thread — so none of this has to defend itself with runOnUiThread, and
        // none of it can be reached from the camera thread by mistake.
        var onRecordingAbandoned: ((File) -> Unit)? = null
        val cameraHelper: OeaCameraSession = OeaCameraWorker(
            activity = host,
            textureView = textureView,
            initialFront = front,
            initialZoom = zoom,
            initialFlash = flash,
            initialAspect = aspect,
            events = object : OeaCameraCallbacks {
                override fun onStatus(message: String?) {
                    if (message == null) {
                        statusView.visibility = View.GONE
                    } else {
                        statusView.text = "$message · tap to try again"
                        statusView.visibility = View.VISIBLE
                    }
                }

                override fun onReady() {
                    onViewfinderOpen(host)
                    refreshStudio()
                }

                override fun onCoverageChanged(note: String?) {
                    coverageNote.text = note.orEmpty()
                    coverageNote.visibility = if (note == null) View.GONE else View.VISIBLE
                }

                override fun onPreviewBuffer(bufferAspect: Float, turn: Int) {
                    if (previewBufferAspect == bufferAspect && previewTurn == turn) return
                    previewBufferAspect = bufferAspect
                    previewTurn = turn
                    layoutViewfinder()
                    // A guide is about the saved file, so it is given the still's shape.
                    // Its own width/height is the viewfinder panel, which is where the
                    // comparison to the frame actually happens. The panel the guide
                    // sits on is always upright, so the still's shape is the chip's
                    // shape as the user sees it.
                    gridOverlay.setAspect(OeaCameraOptics.stillAspect(aspect.ratio, true))
                }

                override fun onRecordingAbandoned(file: File) {
                    onRecordingAbandoned?.invoke(file)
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
                p.edit().putFloat(OeaCameraApp.KEY_ZOOM, zoom).apply()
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
            p.edit().putString(OeaCameraApp.KEY_ASPECT, aspect.name).apply()
            cameraHelper.setAspect(aspect)
            layoutViewfinder()
            gridOverlay.setAspect(OeaCameraOptics.stillAspect(aspect.ratio, true))
            refreshShapePreviewForChip()
            refreshChips()
        }
        flashChip.setOnClickListener {
            flash = FlashMode.values()[(flash.ordinal + 1) % FlashMode.values().size]
            p.edit().putString(OeaCameraApp.KEY_FLASH, flash.name).apply()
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
            p.edit().putString(OeaCameraApp.KEY_TIMER, timer.name).apply()
            refreshChips()
        }
        gridChip.setOnClickListener {
            grid = GridMode.values()[(grid.ordinal + 1) % GridMode.values().size]
            p.edit().putString(OeaCameraApp.KEY_GRID, grid.name).apply()
            gridOverlay.setMode(grid)
            refreshChips()
        }
        filterChip.setOnClickListener {
            filter = FilterMode.values()[(filter.ordinal + 1) % FilterMode.values().size]
            p.edit().putString(OeaCameraApp.KEY_FILTER, filter.name).apply()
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
            OeaCameraApp.setExposureSteps(host, exposure)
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
                        p.edit().putString(OeaCameraApp.KEY_ASPECT, chosen.name).apply()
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
        val wbBar = SeekBar(host).apply { max = OeaCameraApp.WB_NAMES.size - 1 }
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
                " · WB " + OeaCameraApp.WB_NAMES[wbBar.progress.coerceIn(0, OeaCameraApp.WB_NAMES.size - 1)] +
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
                p.edit().putFloat(OeaCameraApp.KEY_ZOOM, zoom).apply()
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
                    p.edit().putFloat(OeaCameraApp.KEY_ZOOM, zoom).apply()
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
                        runCatching { host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), OeaCameraApp.REQUEST_MIC_PERMISSION) }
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
            p.edit().putBoolean(OeaCameraApp.KEY_FACING, front).apply()
            cameraHelper.switchCamera(front)
            // A different sensor is a different lens: re-read its limit, then bring
            // the zoom back inside it instead of leaving a stale 4× selected.
            zoomCeiling = cameraHelper.maxZoomFor(front).coerceIn(1f, 8f)
            if (zoom > zoomCeiling) {
                zoom = zoomCeiling
                p.edit().putFloat(OeaCameraApp.KEY_ZOOM, zoom).apply()
                cameraHelper.setZoom(zoom)
            }
            refreshZoom()
            OeaCameraChrome.buzz(host, 14L)
        }
        // One camera means the button is a lie; hide it rather than toast a refusal.
        if (!cameraHelper.hasFacing(!front)) switchBtn.visibility = View.GONE
        onRecordingAbandoned = { file ->
            isRecording = false
            recordingPill.stop()
            renderShutter()
            modeChips.forEach { (_, view) -> view.alpha = 1f }
            refreshLevel()
            if (!externalCapture) {
                OeaCameraPublisher.publishVideo(host, file)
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
            if (!p.getBoolean(OeaCameraApp.KEY_SHUTTER_SOUND, true)) return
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
            val hdr = p.getBoolean(OeaCameraApp.KEY_HDR, false)
            val withLocation = p.getBoolean(OeaCameraApp.KEY_LOCATION, false)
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
                val saved = OeaCameraPipeline.saveFrame(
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
                OeaCameraPublisher.publishVideo(host, file)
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
                runCatching { host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), OeaCameraApp.REQUEST_MIC_PERMISSION) }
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
                    if (externalCapture && host.intent?.action == MediaStore.ACTION_VIDEO_CAPTURE) OeaCameraApp.REQUEST_SYSTEM_VIDEO else OeaCameraApp.REQUEST_SYSTEM_PHOTO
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



    private fun openGallery(host: Activity) {
        OeaMiniApps.open(host, "emage")
    }



    private fun openSystemCamera(host: Activity, requestedOutput: Uri?, requestCode: Int) {
        openSystemCamera(host, requestedOutput, requestCode, video = requestCode == OeaCameraApp.REQUEST_SYSTEM_VIDEO)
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
                prefs(host).edit().putString(OeaCameraApp.KEY_PENDING_SYSTEM_CAPTURE, file.absolutePath).apply()
                providerUri(host, file)
            }
            if (output != null) {
                intent.putExtra(MediaStore.EXTRA_OUTPUT, output)
                intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.clipData = ClipData.newRawUri("OEA capture", output)
            }
            host.startActivityForResult(intent, requestCode)
        } catch (_: Throwable) {
            prefs(host).edit().remove(OeaCameraApp.KEY_PENDING_SYSTEM_CAPTURE).apply()
            if (OeaCameraApp.isExternalCapture(host)) {
                host.setResult(Activity.RESULT_CANCELED)
                host.finish()
            } else {
                toast(host, "No camera app is available to fall back to")
            }
        }
    }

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
                        OeaCameraApp.REQUEST_QR_PICTURE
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

    internal fun decodeQrPicture(host: Activity, uri: Uri) {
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

    // ------------------------------------------------------------- captured sheet
    internal fun showCapturedSheet(host: Activity, kit: OeaKit, file: File) {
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
                            OeaCameraPipeline.delete(host, file)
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
            if (done) OeaCameraPublisher.syncPublishedCopy(host, file)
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

    internal fun showSettings(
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
            ) { OeaCameraApp.setPrivacyBlur(host, it) }
            kit.switchRow(
                group,
                R.drawable.oic_person,
                "Mirror selfies",
                "Save a front-camera photo the way the preview showed it, instead of flipped back",
                mirrorSelfies(host)
            ) { OeaCameraApp.setMirrorSelfies(host, it) }
            kit.switchRow(
                group,
                R.drawable.oic_speed,
                "Horizon level",
                "A line across the middle of the still modes that turns green when the phone is straight",
                levelEnabled(host)
            ) { enabled ->
                OeaCameraApp.setLevelEnabled(host, enabled)
                onVisualChange()
            }
            kit.switchRow(
                group,
                R.drawable.oic_volume_up,
                "Shutter sound",
                "Play the system shutter click when a frame is taken",
                p.getBoolean(OeaCameraApp.KEY_SHUTTER_SOUND, true)
            ) { p.edit().putBoolean(OeaCameraApp.KEY_SHUTTER_SOUND, it).apply() }
            kit.switchRow(
                group,
                R.drawable.oic_location_on,
                "Location tag",
                "Write GPS into the photo's EXIF (needs location permission)",
                p.getBoolean(OeaCameraApp.KEY_LOCATION, false)
            ) { enabled ->
                if (enabled && host.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                    runCatching { host.requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), OeaCameraApp.REQUEST_LOCATION_PERMISSION) }
                }
                p.edit().putBoolean(OeaCameraApp.KEY_LOCATION, enabled).apply()
            }
            kit.switchRow(
                group,
                R.drawable.oic_contrast,
                "Contrast push (HDR-style)",
                "One frame, lifted contrast — no second exposure is taken, because a phone camera hands OEA one image at a time",
                p.getBoolean(OeaCameraApp.KEY_HDR, false)
            ) { p.edit().putBoolean(OeaCameraApp.KEY_HDR, it).apply() }
            kit.stepperRow(
                group,
                R.drawable.oic_layers,
                "Burst",
                "Frames per shutter tap, each saved on its own",
                burstCount(host),
                1,
                10,
                { frames -> if (frames == 1) "1 frame" else "$frames frames" }
            ) { OeaCameraApp.setBurstCount(host, it) }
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
                                    OeaCameraApp.setVideoQuality(host, quality)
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
}
