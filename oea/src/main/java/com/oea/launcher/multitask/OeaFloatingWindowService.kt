package com.oea.launcher.multitask

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.ScrollView
import android.widget.LinearLayout
import com.oea.launcher.R
import com.oea.launcher.hns.OeaHnsFloatManager
import com.oea.launcher.model.OeaAppInfo
import kotlin.math.abs

/**
 * OEA Floating Window: a custom, draggable and resizable floating
 * multitasking container for Android Go devices (e.g. Infinix
 * Smart 8) whose native multi-window frameworks are disabled.
 *
 * WHY AN ACCESSIBILITY SERVICE?
 * ----------------------------
 * On these devices the OS multi-window APIs are switched off, so
 * the only reliable way to keep an interactive window above every
 * app (including games) is a system overlay. An AccessibilityService
 * is used because:
 *   1. It is a user-granted, explicit opt-in (Android Settings >
 *      Accessibility), which keeps OEA honest about it;
 *   2. It survives while other apps are in front, and can filter
 *      key events (flagRequestFilterKeyEvents) so the floating
 *      window can react to hardware keys without reading screen
 *      content;
 *   3. TYPE_ACCESSIBILITY_OVERLAY lets this service draw its own
 *      touchable window without the separate Display-over-other-apps
 *      special access; it does not grant control of other apps' tasks.
 *
 * The service hosts an OEA-owned floating workspace with launchable shortcuts.
 * Phone apps open through OeaHnsFloatManager's in-process Pocket controller;
 * OEA mini-apps mount their real in-process Views. No Android freeform task or
 * VirtualDisplay projection is used.
 *
 * THE CONTAINER (vertical stack)
 * ------------------------------
 *   [ TITLE BAR ]      <- drag anywhere here to move the window
 *   [ CONTENT AREA ]   <- the floating workspace itself
 *   (bottom-right corner handle) <- drag to resize the box live
 */
class OeaFloatingWindowService : AccessibilityService() {

    // ------------------------------------------------------------------ state

    private val handler = Handler(Looper.getMainLooper())
    private val appLoadExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "oea-float-apps").apply { isDaemon = true }
    }
    private var workspaceLoadGeneration = 0

    /** The single window this service owns. Null while hidden/removed. */
    private var windowRoot: FrameLayout? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var fadingWindowRoot: View? = null

    /**
     * The small round ball shown while the workspace is COLLAPSED (the
     * down-symbol / double-tap). Collapsing must not make the workspace
     * look like it vanished: it shrinks into this draggable ball, in the
     * same visual language as Game Boost's floating control, and one tap
     * brings the full window back. Null while the ball is not on screen.
     */
    private var ballRoot: FrameLayout? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var fadingBallRoot: View? = null

    /** Title bar (the drag area) and the resize handle. */
    private var titleBar: View? = null
    private var resizeHandle: View? = null

    /** Current size in pixels, remembered across show/hide cycles. */
    private var windowWidth = 0
    private var windowHeight = 0

    /** Resting position restored from the previous session. */
    private var pendingX: Int? = null
    private var pendingY: Int? = null

    /** True while a drag or resize gesture is recognised (not a tap). */
    private var dragging = false

    /** Last tap on the title bar / handle, for double-tap gestures. */
    private var lastTitleTap = 0L
    private var lastHandleTap = 0L

    // ------------------------------------------------------------------ lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // This service consumes neither accessibility events nor hardware keys.
        // Drop both subscriptions so Android never proxies every key press or
        // non-important view tree through OEA's main thread.
        runCatching {
            serviceInfo?.let { info ->
                info.eventTypes = 0
                info.flags = info.flags and
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv() and
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS.inv()
                serviceInfo = info
            }
        }
        // Restore the size/position the user last dragged/resized to.
        OeaFloatingWindows.restoreGeometry(this) { width, height, x, y ->
            windowWidth = width
            windowHeight = height
            pendingX = x
            pendingY = y
        }
        // Show the window only when the user turned the feature on in
        // OEA Settings. Android binds the service whenever it is enabled
        // in Accessibility, so the two switches stay separate: the
        // accessibility switch is the *permission*, the OEA switch is
        // the *preference*.
        if (OeaFloatingWindows.enabled(this)) showWindow(animate = true)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        hideAll()
        handler.removeCallbacksAndMessages(null)
        if (instance === this) instance = null
        // Android unbinds this service when the switch is turned off or the
        // system stops it. Float sessions hosted on its overlay window would
        // otherwise survive as invisible zombies holding slots, keep-alive and
        // guests; "Display over other apps" floats do not depend on it.
        OeaHnsFloatManager.closeAccessibilityHosted(applicationContext)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        hideAll()
        handler.removeCallbacksAndMessages(null)
        appLoadExecutor.shutdownNow()
        if (instance === this) instance = null
        OeaHnsFloatManager.closeAccessibilityHosted(applicationContext)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Pocket floats can be hosted here without OeaHnsFloatHostActivity
        // (notably isolated API 33+ apps), so relay the change to every live
        // float as well as to this service's own workspace.
        OeaHnsFloatManager.onConfigurationChanged(newConfig)
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val metrics = resources.displayMetrics
        windowRoot?.let { root ->
            windowParams?.let { params ->
                windowWidth = windowWidth.coerceIn(
                    minWindowWidth().coerceAtMost(metrics.widthPixels), metrics.widthPixels
                )
                windowHeight = windowHeight.coerceIn(
                    minWindowHeight().coerceAtMost(metrics.heightPixels), metrics.heightPixels
                )
                params.width = windowWidth
                params.height = windowHeight
                params.x = params.x.coerceIn(0, (metrics.widthPixels - windowWidth).coerceAtLeast(0))
                params.y = params.y.coerceIn(0, (metrics.heightPixels - windowHeight).coerceAtLeast(0))
                if (root.parent != null) runCatching { wm.updateViewLayout(root, params) }
            }
        }
        ballRoot?.let { ball ->
            ballParams?.let { params ->
                params.x = params.x.coerceIn(0, (metrics.widthPixels - params.width).coerceAtLeast(0))
                params.y = params.y.coerceIn(0, (metrics.heightPixels - params.height).coerceAtLeast(0))
                if (ball.parent != null) runCatching { wm.updateViewLayout(ball, params) }
            }
        }
    }

    override fun onInterrupt() = Unit

    /**
     * Pocket needs no window-content events from other apps. Stage-B
     * diagnostics queries Accessibility explicitly only while it is running.
     */
    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) = Unit

    /**
     * Hardware-key filter (enabled by flagRequestFilterKeyEvents).
     * Returns false so keys are never swallowed: the app or game
     * underneath keeps its input. Override the body to react to,
     * e.g., volume keys while the floating window is visible.
     */
    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean = false

    // ------------------------------------------------------------------ window construction

    /**
     * Builds and attaches the floating window.
     *
     * LayoutParams notes (exactly as specified for this feature):
     *  - TYPE_ACCESSIBILITY_OVERLAY: an overlay owned by this enabled
     *    AccessibilityService; no separate overlay special access is needed;
     *  - FLAG_NOT_TOUCH_MODAL: touches OUTSIDE this window fall
     *    through to the app/game underneath — the floating window
     *    never blocks the app beneath it;
     *  - FLAG_LAYOUT_IN_SCREEN: the window is laid out against the
     *    whole screen, ignoring system decor insets, so it can be
     *    dragged edge to edge;
     *  - FLAG_NOT_FOCUSABLE: the underlying app keeps focus and
     *    keyboard input; the overlay is touch-only.
     */
    private fun showWindow(animate: Boolean) {
        if (windowRoot != null) {
            // Already showing; just make sure it is visible.
            windowRoot?.visibility = View.VISIBLE
            return
        }
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val metrics = resources.displayMetrics

        // Remember the last size, or start at a comfortable default
        // for small Go-device screens: 60% width, 45% height.
        val defaultWidth = (metrics.widthPixels * 0.60f).toInt()
        val defaultHeight = (metrics.heightPixels * 0.45f).toInt()
        if (windowWidth <= 0) windowWidth = defaultWidth
        if (windowHeight <= 0) windowHeight = defaultHeight
        windowWidth = windowWidth.coerceIn(minWindowWidth(), metrics.widthPixels)
        windowHeight = windowHeight.coerceIn(minWindowHeight(), metrics.heightPixels)

        val root = buildContainer()

        val params = WindowManager.LayoutParams(
            windowWidth,
            windowHeight,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Start at the restored position, or docked towards the
            // lower right; the user can drag it anywhere afterwards.
            gravity = Gravity.TOP or Gravity.START
            x = pendingX?.coerceIn(0, metrics.widthPixels - windowWidth)
                ?: (metrics.widthPixels - windowWidth)
            y = pendingY?.coerceIn(0, metrics.heightPixels - windowHeight)
                ?: (metrics.heightPixels - windowHeight) / 3
            // Smooth window-level transitions where the platform allows.
            if (Build.VERSION.SDK_INT >= 24) {
                windowAnimations = android.R.style.Animation_Dialog
            }
        }

        windowRoot = root
        windowParams = params

        runCatching { wm.addView(root, params) }.onFailure { error ->
            android.util.Log.w("OeaFloatingWindow", "attach failed", error)
            windowRoot = null
            windowParams = null
            return
        }

        if (animate) {
            // Premium entrance: fade + gentle rise + slight scale,
            // with an ease-out curve so it feels physical, not linear.
            root.alpha = 0f
            root.translationY = dp(24).toFloat()
            root.scaleX = 0.96f
            root.scaleY = 0.96f
            root.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(240L)
                .setInterpolator(PathInterpolator(0.18f, 0.9f, 0.2f, 1f))
                .start()
        }
    }

    /** Removes the window with a short fade, then detaches it. */
    private fun hideWindow(animate: Boolean) {
        workspaceLoadGeneration++
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        fadingWindowRoot?.let { stale ->
            fadingWindowRoot = null
            stale.animate().setListener(null).cancel()
            if (stale.parent != null) runCatching { wm?.removeView(stale) }
        }
        val root = windowRoot ?: return
        val params = windowParams
        windowRoot = null
        windowParams = null
        titleBar = null
        resizeHandle = null
        root.animate().setListener(null).cancel()
        var detached = false
        val detach = {
            if (!detached) {
                detached = true
                if (fadingWindowRoot === root) fadingWindowRoot = null
                if (root.parent != null) runCatching { wm?.removeView(root) }
            }
        }
        if (animate && root.parent != null) {
            if (params != null) {
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                runCatching { wm?.updateViewLayout(root, params) }
            }
            fadingWindowRoot = root
            root.animate()
                .alpha(0f)
                .translationY(dp(12).toFloat())
                .setDuration(160L)
                .setInterpolator(DecelerateInterpolator())
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = detach()
                    override fun onAnimationCancel(animation: Animator) = detach()
                })
                .start()
        } else {
            detach()
        }
    }

    /**
     * The whole floating window: a vertical container with the
     * title bar on top, one content area, and a bottom-right
     * resize handle floating over the last corner.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun buildContainer(): FrameLayout {
        val root = FrameLayout(this).apply {
            // A dark glass card with a subtle blue rim, matching OEA.
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xF2131C2E.toInt(), 0xEE0C1220.toInt())
            ).apply {
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), 0x8855BFFF.toInt())
            }
            // Clip children so content never paints past the rounded
            // corners while the box is being resized.
            clipChildren = true
            clipToOutline = true
        }

        // ---- title bar (the drag handle of the whole window) ----------
        val title = TextView(this).apply {
            text = "◈  OEA FLOAT"
            setTextColor(0xFFF1F8FF.toInt())
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(dp(4).toFloat(), 0f, 0f, 0x6657C8FF)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            contentDescription = "Floating window title bar. Drag to move the window."
        }
        val titleLayout = FrameLayout(this).apply {
            // Tall enough for a comfortable one-finger grip.
            setPadding(0, dp(4), 0, dp(4))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF182238.toInt(), 0x00182238.toInt())
            )
            addView(title, FrameLayout.LayoutParams(-2, dp(34), Gravity.START or Gravity.CENTER_VERTICAL))
        }
        root.addView(titleLayout, FrameLayout.LayoutParams(-1, dp(42), Gravity.TOP))
        titleBar = titleLayout

        // ---- content area: the floating workspace itself --------------
        val content = FrameLayout(this).apply {
            id = R.id.oea_floating_content_slot
            setBackgroundColor(0x0AFFFFFF)
        }
        // Fills everything between the title bar and the bottom edge.
        root.addView(content, FrameLayout.LayoutParams(-1, -1, Gravity.TOP).apply {
            topMargin = dp(42)
            bottomMargin = dp(6)
        })
        buildWorkspaceContent(content)

        // ---- bottom-right resize handle --------------------------------
        val handle = View(this).apply {
            id = R.id.oea_floating_resize_handle
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF2357FF.toInt(), 0xFF0B1735.toInt())
            ).apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setStroke(dp(1), 0xAA4D74FF.toInt())
            }
            contentDescription = "Resize handle. Drag to change the window size."
        }
        root.addView(handle, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.BOTTOM))
        resizeHandle = handle

        // ---- title-bar actions: collapse and close ------------------
        // Two small round buttons at the end of the title bar. They
        // share nothing: each gets its own LayoutParams, because a
        // single shared instance would move both views at once.
        val collapseBtn = iconButton(
            R.drawable.oic_expand_more,
            "Collapse into a small floating ball; tap the ball to reopen"
        ) { collapse() }
        titleLayout.addView(collapseBtn, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(42)
        })
        val closeBtn = iconButton(
            R.drawable.oic_close,
            "Close the floating window until it is turned on again"
        ) { closeWindow() }
        titleLayout.addView(closeBtn, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(2)
        })

        // Wire the physics: title bar moves the window, the corner
        // handle resizes it.
        titleLayout.setOnTouchListener(TitleDragTouchListener(root))
        handle.setOnTouchListener(ResizeTouchListener(root))

        return root
    }

    /**
     * OEA's overlay workspace. Tapping a phone app opens its single in-process
     * Pocket window above the current app; tapping an OEA app mounts its real
     * mini-app View. The workspace itself is only a launcher surface.
     *
     * The list contains OEA's OWN launchable apps first (mini-apps, tools,
     * games — everything the phone's app drawer can also open, except the
     * OEA home screen itself), then the other installed apps.
     */
    private class WorkspaceAppEntry(
        val packageName: String,
        val className: String,
        val label: String,
        val icon: Drawable?
    )

    private fun buildWorkspaceContent(content: FrameLayout) {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(28))
        }
        body.addView(TextView(this).apply {
            text = "OEA FLOATING WORKSPACE"
            setTextColor(0xFF9CCEFF.toInt())
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(2), dp(4), dp(6))
        })
        body.addView(TextView(this).apply {
            text = "Tap a phone app to open or create its single Pocket instance inside OEA. No projection or Android freeform is used."
            setTextColor(0xFFD6E2F3.toInt())
            textSize = 11f
            setPadding(dp(4), 0, dp(4), dp(8))
        })
        buildPocketHeader(body)

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(TextView(this).apply {
            text = "Loading apps…"
            setTextColor(0xFF9FB4CC.toInt())
            textSize = 12f
            setPadding(dp(8), dp(12), dp(8), dp(12))
        })
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(body) }
        body.addView(list, LinearLayout.LayoutParams(-1, -2))
        content.addView(scroll, FrameLayout.LayoutParams(-1, -1))

        val generation = ++workspaceLoadGeneration
        val appContext = applicationContext
        val pm = appContext.packageManager
        val selfPackage = appContext.packageName
        runCatching {
            appLoadExecutor.execute {
                val launchIntent = android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                val resolved = runCatching {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(launchIntent, 0)
                }.getOrDefault(emptyList())
                val homeComponents = runCatching {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(
                        android.content.Intent(android.content.Intent.ACTION_MAIN)
                            .addCategory(android.content.Intent.CATEGORY_HOME), 0
                    )
                }.getOrDefault(emptyList()).mapNotNull { r ->
                    r.activityInfo?.let { android.content.ComponentName(it.packageName, it.name) }
                }.toHashSet()
                val isHome = { info: android.content.pm.ResolveInfo ->
                    homeComponents.contains(
                        android.content.ComponentName(info.activityInfo.packageName, info.activityInfo.name)
                    )
                }
                val mountableOea = com.oea.launcher.miniapps.OeaMiniApps.all.mapTo(HashSet()) { it.activity.name }
                val mine = resolved
                    .filter { it.activityInfo.packageName == selfPackage && !isHome(it) && it.activityInfo.name in mountableOea }
                    .distinctBy { it.activityInfo.name }
                    .map { info ->
                        val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(info.activityInfo.name)
                        WorkspaceAppEntry(
                            info.activityInfo.packageName,
                            info.activityInfo.name,
                            label,
                            runCatching { info.loadIcon(pm) }.getOrNull()
                        )
                    }
                    .sortedBy { it.label.lowercase() }
                val clonePackages = runCatching {
                    com.oea.launcher.hns.OeaHnsStore.list(appContext)
                        .map { it.installedPackage.ifBlank { com.oea.launcher.hns.OeaHnsCloneInstall.clonePackageOf(it) } }
                        .toHashSet()
                }.getOrDefault(emptySet())
                val others = resolved
                    .filter {
                        it.activityInfo.packageName != selfPackage &&
                            !it.activityInfo.packageName.startsWith(com.oea.launcher.hns.OeaAxmlPatcher.CLONE_PACKAGE_ROOT) &&
                            it.activityInfo.packageName !in clonePackages
                    }
                    .distinctBy { it.activityInfo.packageName }
                    .map { info ->
                        val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(info.activityInfo.packageName)
                        WorkspaceAppEntry(
                            info.activityInfo.packageName,
                            info.activityInfo.name,
                            label,
                            runCatching { info.loadIcon(pm) }.getOrNull()
                        )
                    }
                    .sortedBy { it.label.lowercase() }

                handler.post {
                    if (generation != workspaceLoadGeneration || windowRoot == null) return@post
                    populateWorkspaceList(list, mine, others)
                }
            }
        }
    }

    private fun populateWorkspaceList(
        list: LinearLayout,
        mine: List<WorkspaceAppEntry>,
        others: List<WorkspaceAppEntry>
    ) {
        list.removeAllViews()
        fun sectionLabel(title: String) {
            list.addView(TextView(this).apply {
                text = title
                setTextColor(0xFF7AE7C7.toInt())
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(4), dp(8), dp(4), dp(4))
            })
        }

        fun addAppRow(entry: WorkspaceAppEntry) {
            val own = entry.packageName == packageName
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0x182F80ED)
                    cornerRadius = dp(12).toFloat()
                }
                setPadding(dp(10), dp(8), dp(10), dp(8))
                contentDescription = if (own) "Float OEA app ${entry.label}"
                else "Open ${entry.label} in its Pocket window"
            }
            row.addView(
                ImageView(this).apply {
                    setImageDrawable(entry.icon)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                },
                LinearLayout.LayoutParams(dp(36), dp(36))
            )
            val labels = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), 0, 0, 0)
            }
            labels.addView(TextView(this).apply {
                text = entry.label
                setTextColor(0xFFF1F8FF.toInt())
                textSize = 13f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            labels.addView(TextView(this).apply {
                text = if (own) "OEA app · in-process window" else "One Pocket · its own saved account"
                setTextColor(0xFF9FB4CC.toInt())
                textSize = 10.5f
                maxLines = 1
            })
            row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            row.setOnClickListener {
                haptic()
                val result = OeaFloatingWindows.launchInOea(
                    this,
                    OeaAppInfo(entry.packageName, entry.className, entry.label)
                )
                android.widget.Toast.makeText(this, result.message, android.widget.Toast.LENGTH_LONG).show()
                if (result.success) hideWindow(animate = true)
            }
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }

        if (mine.isEmpty() && others.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "No launchable apps were found. Check Android app visibility and try again."
                setTextColor(0xFFD6E2F3.toInt())
                textSize = 12f
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
        } else {
            if (mine.isNotEmpty()) {
                sectionLabel("OEA APPS")
                mine.forEach { addAppRow(it) }
            }
            if (others.isNotEmpty()) {
                sectionLabel("APPS ON THIS PHONE")
                others.forEach { addAppRow(it) }
            }
        }
    }

    /** Compact status for direct Pocket windows — no projection mode or status footer. */
    private fun buildPocketHeader(body: LinearLayout) {
        val count = com.oea.launcher.hns.OeaHnsFloatManager.count()
        val max = com.oea.launcher.hns.OeaHnsFloatManager.MAX_WINDOWS
        body.addView(TextView(this).apply {
            text = "POCKET WINDOWS  •  $count/$max OPEN"
            setTextColor(0xFF7AE7C7.toInt())
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(2), dp(4), dp(7))
        })
    }

    private fun iconButton(res: Int, description: String, onClick: () -> Unit): ImageView = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(0xFFF1F8FF.toInt())
        contentDescription = description
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(6), dp(6), dp(6), dp(6))
        isClickable = true
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(0x33FFFFFF)
        }
        setOnClickListener { haptic(); runCatching { onClick() } }
    }

    // ------------------------------------------------------------------ drag physics (title bar)

    /**
     * Drag the whole window by its title bar.
     *
     * Physics: raw screen deltas move the window immediately (no
     * smoothing on the way down — lag feels cheap); on release, a
     * fling is computed from the VelocityTracker and the window
     * glides to the nearest screen edge with a decelerating
     * animator. Everything is clamped to the screen so the window
     * can never be lost off-screen.
     */
    private inner class TitleDragTouchListener(private val root: View) : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var velocity: VelocityTracker? = null
        private val touchSlop = ViewConfiguration.get(this@OeaFloatingWindowService).scaledTouchSlop

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    val lp = root.layoutParams as? WindowManager.LayoutParams ?: return false
                    startX = lp.x
                    startY = lp.y
                    velocity = VelocityTracker.obtain()
                    velocity?.addMovement(event)
                    dragging = false
                    root.animate().cancel()
                    haptic()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocity?.addMovement(event)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return true
                        val bounds = screenBounds(root)
                        lp.x = (startX + dx).toInt().coerceIn(bounds[0], bounds[2])
                        lp.y = (startY + dy).toInt().coerceIn(bounds[1], bounds[3])
                        updateWindow(root, lp)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    velocity?.addMovement(event)
                    if (dragging) {
                        velocity?.computeCurrentVelocity(1000)
                        val vx = velocity?.xVelocity ?: 0f
                        val vy = velocity?.yVelocity ?: 0f
                        flingWindow(root, vx, vy)
                    } else {
                        // A clean lift: two of these inside the
                        // double-tap window collapse the floating
                        // window, the way the title bar's own
                        // button does.
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastTitleTap < DOUBLE_TAP_MS) {
                            lastTitleTap = 0L
                            haptic()
                            collapse()
                        } else {
                            lastTitleTap = now
                        }
                    }
                    velocity?.recycle()
                    velocity = null
                    dragging = false
                    return true
                }
            }
            return false
        }
    }

    /**
     * A fling carries the window towards the nearest screen edge
     * and settles there with a smooth decelerating glide. Slow
     * releases simply snap to the closest edge instead of travelling.
     */
    private fun flingWindow(root: View, vx: Float, vy: Float) {
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return
        val bounds = screenBounds(root)

        // Decide the destination: use velocity when it is meaningful,
        // otherwise snap to whichever edge is nearer.
        val targetX = when {
            abs(vx) > FLING_MIN_VELOCITY -> if (vx > 0) bounds[2] else bounds[0]
            else -> if (lp.x < bounds[2] / 2) bounds[0] else bounds[2]
        }
        val targetY = when {
            abs(vy) > FLING_MIN_VELOCITY -> if (vy > 0) bounds[3] else bounds[1]
            else -> if (lp.y < bounds[3] / 2) bounds[1] else bounds[3]
        }

        val startX = lp.x
        val startY = lp.y
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = FLING_DURATION_MS
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { animation ->
                val t = animation.animatedValue as Float
                // Interpolate from the release point to the destination,
                // re-clamping every frame so the glide can never leave
                // the screen.
                lp.x = (startX + (targetX - startX) * t).toInt().coerceIn(bounds[0], bounds[2])
                lp.y = (startY + (targetY - startY) * t).toInt().coerceIn(bounds[1], bounds[3])
                updateWindow(root, lp)
            }
            addListener(object : android.animation.Animator.AnimatorListener {
                override fun onAnimationStart(animation: android.animation.Animator) = Unit
                override fun onAnimationCancel(animation: android.animation.Animator) = Unit
                override fun onAnimationRepeat(animation: android.animation.Animator) = Unit
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    // Persist the resting position for the next show.
                    OeaFloatingWindows.savePosition(this@OeaFloatingWindowService, lp.x, lp.y)
                }
            })
        }
        anim.start()
    }

    // ------------------------------------------------------------------ resize physics (corner handle)

    /**
     * Drag the bottom-right corner to resize the window live.
     *
     * Width and height grow/shrink with the finger, clamped to sane
     * minimums (so the title bar never collapses) and to the screen
     * size (so the box can never exceed the display). Every move is
     * applied with updateViewLayout, which is cheap and keeps the
     * content area reflowing in real time.
     */
    private inner class ResizeTouchListener(private val root: View) : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startWidth = 0
        private var startHeight = 0
        private var resizing = false
        private val touchSlop = ViewConfiguration.get(this@OeaFloatingWindowService).scaledTouchSlop

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startWidth = root.width
                    startHeight = root.height
                    resizing = false
                    root.animate().cancel()
                    haptic()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!resizing && (abs(dx) >= touchSlop || abs(dy) >= touchSlop)) resizing = true
                    if (!resizing) return true
                    val lp = root.layoutParams as? WindowManager.LayoutParams ?: return true
                    val metrics = resources.displayMetrics
                    val newWidth = (startWidth + dx).toInt()
                        .coerceIn(minWindowWidth(), metrics.widthPixels)
                    val newHeight = (startHeight + dy).toInt()
                        .coerceIn(minWindowHeight(), metrics.heightPixels)
                    if (newWidth != lp.width || newHeight != lp.height) {
                        lp.width = newWidth
                        lp.height = newHeight
                        // Keep the top-left anchored: resizing from the
                        // bottom-right corner must not shift the window.
                        val bounds = screenBounds(root)
                        lp.x = lp.x.coerceIn(bounds[0], bounds[2])
                        lp.y = lp.y.coerceIn(bounds[1], bounds[3])
                        updateWindow(root, lp)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    windowWidth = root.width
                    windowHeight = root.height
                    OeaFloatingWindows.saveSize(this@OeaFloatingWindowService, windowWidth, windowHeight)
                    if (!resizing) {
                        // Two taps on the corner put the box back to
                        // the size it starts at: 60% × 45% of the
                        // screen, the comfortable default on Go devices.
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastHandleTap < DOUBLE_TAP_MS) {
                            lastHandleTap = 0L
                            haptic()
                            resetSize()
                        } else {
                            lastHandleTap = now
                        }
                    }
                    resizing = false
                    return true
                }
            }
            return false
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun updateWindow(root: View, params: WindowManager.LayoutParams) {
        windowParams = params
        runCatching {
            (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.updateViewLayout(root, params)
        }.onFailure { android.util.Log.w("OeaFloatingWindow", "updateViewLayout failed", it) }
    }

    /** Left, top, maxLeft, maxTop for the window, in pixels. */
    private fun screenBounds(root: View): IntArray {
        val metrics = resources.displayMetrics
        val width = root.width.takeIf { it > 0 } ?: windowWidth
        val height = root.height.takeIf { it > 0 } ?: windowHeight
        return intArrayOf(
            0,
            0,
            (metrics.widthPixels - width).coerceAtLeast(0),
            (metrics.heightPixels - height).coerceAtLeast(0)
        )
    }

    private fun minWindowWidth(): Int = dp(240)
    private fun minWindowHeight(): Int = dp(200)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    // ------------------------------------------------------------------ gestures

    /**
     * Back to the starting size: 60% of the screen wide, 45% tall.
     * Reached by double-tapping the resize handle; the window is
     * re-clamped to the screen and the new size is remembered.
     */
    private fun resetSize() {
        val root = windowRoot ?: return
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return
        val metrics = resources.displayMetrics
        windowWidth = (metrics.widthPixels * 0.60f).toInt()
        windowHeight = (metrics.heightPixels * 0.45f).toInt()
        lp.width = windowWidth
        lp.height = windowHeight
        val bounds = screenBounds(root)
        lp.x = lp.x.coerceIn(bounds[0], bounds[2])
        lp.y = lp.y.coerceIn(bounds[1], bounds[3])
        updateWindow(root, lp)
        OeaFloatingWindows.saveSize(this, windowWidth, windowHeight)
    }

    /** A short tick, so gestures and buttons confirm themselves. */
    private fun haptic() {
        runCatching {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(8, 40))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(12)
            }
        }
    }

    // ------------------------------------------------------------------ public API

    /**
     * Collapse the floating workspace into a small round floating ball
     * (Game Boost's floating-control pattern): draggable, snapping to the
     * nearest screen edge, restored by a single tap. The service stays
     * alive and live app windows keep running.
     */
    fun collapse() {
        // Remember exactly where the window was, so expand() returns to it
        // even if the user only dragged (never flung) before collapsing.
        windowParams?.let { lp ->
            pendingX = lp.x
            pendingY = lp.y
            OeaFloatingWindows.savePosition(this, lp.x, lp.y)
        }
        hideWindow(animate = true)
        showBall()
    }

    /** Expand (show) the floating window again, removing the ball. */
    fun expand() {
        removeBall(animate = false)
        showWindow(animate = true)
    }

    /** Opens [app] through Pocket and dismisses the picker workspace on success. */
    fun openApp(app: OeaAppInfo): String {
        val result = OeaFloatingWindows.launchInOea(this, app)
        if (result.success) hideWindow(animate = true)
        return result.message
    }

    /**
     * Removes EVERYTHING this service draws: the window and the collapsed
     * ball. Used when the feature is switched off (Android's unbind, or the
     * OEA settings switch) — off means nothing above other apps, not even
     * a ball.
     */
    fun hideAll() {
        hideWindow(animate = false)
        removeBall(animate = false)
    }

    /**
     * Close the window and switch the feature off, so it stays
     * closed until the user turns it back on in OEA Settings.
     * The accessibility service itself stays enabled — that is
     * Android's switch, not OEA's.
     */
    fun closeWindow() {
        OeaFloatingWindows.setEnabled(this, false)
        hideAll()
    }

    fun isWindowShowing(): Boolean = windowRoot?.parent != null

    // ------------------------------------------------------------------ collapsed ball

    /**
     * Builds and attaches the collapsed ball: a small round, draggable
     * button in Game Boost's floating-control style. One tap expands the
     * workspace again; a drag moves it; on release it glides to the nearest
     * screen edge and that position is remembered.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun showBall() {
        if (ballRoot != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val metrics = resources.displayMetrics
        val size = dp(48)
        val ball = FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF0A1020.toInt(), 0xFF2357FF.toInt(), 0xFF0B1735.toInt())
            ).apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setStroke(dp(1), 0xAA4D74FF.toInt())
            }
            elevation = dp(7).toFloat()
            contentDescription = "OEA floating workspace, collapsed. Tap to reopen it; drag to move."
            isClickable = true
            isFocusable = true
        }
        val label = TextView(this).apply {
            text = "OEA\nAPPS"
            gravity = Gravity.CENTER
            setTextColor(0xFFF1F8FF.toInt())
            textSize = 9f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setShadowLayer(dp(4).toFloat(), 0f, 0f, 0xCC6FB8FF.toInt())
        }
        ball.addView(label, FrameLayout.LayoutParams(size, size).apply {
            gravity = Gravity.CENTER
        })
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            OeaFloatingWindows.restoreBallPosition(this@OeaFloatingWindowService) { x, y ->
                this.x = x?.coerceIn(0, (metrics.widthPixels - size).coerceAtLeast(0))
                    ?: (metrics.widthPixels - size).coerceAtLeast(0)
                this.y = y?.coerceIn(0, (metrics.heightPixels - size).coerceAtLeast(0))
                    ?: (metrics.heightPixels * 0.38f).toInt()
            }
        }
        ballRoot = ball
        ballParams = params
        runCatching { wm.addView(ball, params) }.onFailure { error ->
            android.util.Log.w("OeaFloatingWindow", "ball attach failed", error)
            ballRoot = null
            ballParams = null
            return
        }
        ball.setOnTouchListener(BallTouchListener(ball))
        // Small entrance so the collapse visibly "becomes" the ball.
        ball.alpha = 0f
        ball.scaleX = 0.6f
        ball.scaleY = 0.6f
        ball.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** Removes the ball, optionally with a short shrink animation. */
    private fun removeBall(animate: Boolean) {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        fadingBallRoot?.let { stale ->
            fadingBallRoot = null
            stale.animate().setListener(null).cancel()
            if (stale.parent != null) runCatching { wm?.removeView(stale) }
        }
        val ball = ballRoot ?: return
        val params = ballParams
        ballRoot = null
        ballParams = null
        ball.animate().setListener(null).cancel()
        var detached = false
        val detach = {
            if (!detached) {
                detached = true
                if (fadingBallRoot === ball) fadingBallRoot = null
                if (ball.parent != null) runCatching { wm?.removeView(ball) }
            }
        }
        if (animate && ball.parent != null) {
            if (params != null) {
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                runCatching { wm?.updateViewLayout(ball, params) }
            }
            fadingBallRoot = ball
            ball.animate()
                .alpha(0f)
                .scaleX(0.6f)
                .scaleY(0.6f)
                .setDuration(140L)
                .setInterpolator(DecelerateInterpolator())
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = detach()
                    override fun onAnimationCancel(animation: Animator) = detach()
                })
                .start()
        } else {
            detach()
        }
    }

    private fun updateBall(ball: View, params: WindowManager.LayoutParams) {
        ballParams = params
        runCatching {
            (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.updateViewLayout(ball, params)
        }.onFailure { android.util.Log.w("OeaFloatingWindow", "ball updateViewLayout failed", it) }
    }

    /** Glides the ball to the nearest screen edge and persists the stop. */
    private fun snapBallToEdge(ball: View) {
        val lp = ball.layoutParams as? WindowManager.LayoutParams ?: return
        val metrics = resources.displayMetrics
        val maxX = (metrics.widthPixels - ball.width).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - ball.height).coerceAtLeast(0)
        val dLeft = lp.x
        val dRight = maxX - lp.x
        val dTop = lp.y
        val dBottom = maxY - lp.y
        val nearest = minOf(dLeft, dRight, dTop, dBottom)
        val targetX: Int
        val targetY: Int
        when (nearest) {
            dLeft -> { targetX = 0; targetY = lp.y }
            dRight -> { targetX = maxX; targetY = lp.y }
            dTop -> { targetX = lp.x; targetY = 0 }
            else -> { targetX = lp.x; targetY = maxY }
        }
        val startX = lp.x
        val startY = lp.y
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 160L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animation ->
                val t = animation.animatedValue as Float
                lp.x = (startX + (targetX - startX) * t).toInt()
                lp.y = (startY + (targetY - startY) * t).toInt()
                updateBall(ball, lp)
            }
            addListener(object : android.animation.Animator.AnimatorListener {
                override fun onAnimationStart(animation: android.animation.Animator) = Unit
                override fun onAnimationCancel(animation: android.animation.Animator) = Unit
                override fun onAnimationRepeat(animation: android.animation.Animator) = Unit
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    OeaFloatingWindows.saveBallPosition(this@OeaFloatingWindowService, lp.x, lp.y)
                }
            })
        }.start()
    }

    /**
     * The ball's touch handling: a drag follows the finger (clamped to the
     * screen) and settles at the nearest edge; a clean tap reopens the
     * workspace.
     */
    private inner class BallTouchListener(private val ball: View) : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private val touchSlop = ViewConfiguration.get(this@OeaFloatingWindowService).scaledTouchSlop

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    (ball.layoutParams as? WindowManager.LayoutParams)?.let { lp ->
                        startX = lp.x
                        startY = lp.y
                    }
                    moved = false
                    ball.animate().cancel()
                    haptic()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) moved = true
                    if (moved) {
                        val lp = ball.layoutParams as? WindowManager.LayoutParams ?: return true
                        val metrics = resources.displayMetrics
                        lp.x = (startX + dx).toInt().coerceIn(0, (metrics.widthPixels - ball.width).coerceAtLeast(0))
                        lp.y = (startY + dy).toInt().coerceIn(0, (metrics.heightPixels - ball.height).coerceAtLeast(0))
                        updateBall(ball, lp)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        snapBallToEdge(ball)
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        // A clean tap on the ball reopens the workspace.
                        haptic()
                        expand()
                    }
                    moved = false
                    return true
                }
            }
            return false
        }
    }

    companion object {
        private const val FLING_MIN_VELOCITY = 240f // dp/sec
        private const val FLING_DURATION_MS = 220L

        /** Two taps this far apart count as a double-tap. */
        private const val DOUBLE_TAP_MS = 300L

        /**
         * The bound service, or null while Android has not bound it
         * (feature off in Accessibility, or the process was killed).
         * OEA settings/panels read this instead of binding themselves.
         */
        @Volatile private var instance: OeaFloatingWindowService? = null
        internal fun instance(): OeaFloatingWindowService? = instance
    }
}
