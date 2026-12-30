package com.oea.launcher.hns

import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.oea.launcher.R
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.icons.OeaIconController
import com.oea.launcher.multitask.OeaFloatingWindowService
import com.oea.launcher.multitask.OeaMultitaskMode
import com.oea.launcher.multitask.OeaMultitaskTarget
import com.oea.launcher.pocket.PocketMountDiagnostics
import com.oea.launcher.pocket.supportsIsolatedPocketSurface
import kotlin.math.abs

/**
 * OEA's Floating Window Manager for Pocket apps and native OEA mini-app Views.
 *
 * Why this works on devices where Android Freeform, Split Screen and VirtualDisplay
 * (`launchDisplayId`) are all disabled by the OEM:
 *  - No `ActivityTaskManager`, no `launchDisplayId`, no Accessibility node clicks!
 *  - Draws real Android [View] containers directly inside OEA's own overlay window
 *    using **Display over other apps** (`TYPE_APPLICATION_OVERLAY`) — or
 *    `TYPE_ACCESSIBILITY_OVERLAY` if `OeaFloatingWindowService` happens to be bound.
 *  - Automatically toggles `FLAG_NOT_FOCUSABLE` when the user interacts with the
 *    window vs. taps outside (`FLAG_WATCH_OUTSIDE_TOUCH`), so the real Android soft
 *    keyboard (IME) opens natively inside the floating window while typing, and yields
 *    keyboard focus back to the underlying phone app the instant the user taps outside!
 *  - Supports up to [MAX_WINDOWS] concurrent floating windows, draggable, corner-resizable,
 *    and minimisable into floating edge bubbles.
 */
@SuppressLint("ClickableViewAccessibility")
object OeaHnsFloatManager {

    const val MAX_WINDOWS = 3

    class FloatingSession internal constructor(
        val target: OeaMultitaskTarget,
        internal val windowView: FrameLayout,
        internal val windowParams: WindowManager.LayoutParams,
        internal val bubbleView: FrameLayout,
        internal val bubbleParams: WindowManager.LayoutParams,
        internal val controller: OeaHnsRuntime.SessionController,
        internal var wm: WindowManager,
        internal var unregisterBack: (() -> Unit)? = null
    ) {
        var minimised: Boolean = false
            internal set
        /** True for PROBING as well as TYPING: both temporarily clear NOT_FOCUSABLE. */
        var focusedForTyping: Boolean = false
            internal set
        var expanding: Boolean = false
            internal set
        internal val focusLease = OeaFloatFocusLease()
        internal var focusProbe: Runnable? = null
        internal var focusDeadline: Runnable? = null
        internal var focusStartedAt = 0L
        internal var contentGesture = false
        internal var contentDownX = 0f
        internal var contentDownY = 0f

        /** One-shot evidence of the first completed text-focus probe. */
        internal var textProbeNoted = false
        internal var releasingFocus = false
    }

    private val sessions = mutableListOf<FloatingSession>()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /*
     * API 33+ isolated Pocket floats do not need a transparent Activity host.
     * Without an application-level callback, rotating such a float has no
     * Activity on which to deliver onConfigurationChanged: the overlay can be
     * left off-screen and its guest surface can keep stale dimensions. Keep the
     * callback registered only while at least one float owns a session.
     */
    private val configurationCallback = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            OeaHnsFloatManager.onConfigurationChanged(newConfig)
        }

        override fun onLowMemory() = Unit
    }
    private var configurationCallbackRegistered = false

    private fun registerConfigurationCallback(context: Context) {
        if (configurationCallbackRegistered) return
        runCatching {
            context.applicationContext.registerComponentCallbacks(configurationCallback)
        }.onSuccess {
            configurationCallbackRegistered = true
        }.onFailure {
            // Host/Service callbacks remain a fallback on OEMs that refuse the
            // application callback registration.
            OeaFaultShield.note("hns.float-config-register", it)
        }
    }

    private fun unregisterConfigurationCallbackIfIdle(context: Context) {
        if (!configurationCallbackRegistered || synchronized(sessions) { sessions.isNotEmpty() }) return
        val unregistered = runCatching {
            context.applicationContext.unregisterComponentCallbacks(configurationCallback)
        }.onFailure {
            OeaFaultShield.note("hns.float-config-unregister", it)
        }.isSuccess
        if (unregistered) configurationCallbackRegistered = false
    }

    private const val CONTENT_FOCUS_TIMEOUT_MS = 900L
    private const val POST_TAP_PROBE_MS = 80L
    private const val FOCUS_RETRY_DELAY_MS = 110L
    private const val MAX_TEXT_PROBES = 3
    private const val FOCUS_REVALIDATE_MS = 1_200L
    private const val REVALIDATION_TIMEOUT_MS = 360L

    fun activeSessions(): List<FloatingSession> = synchronized(sessions) { sessions.toList() }

    fun count(): Int = synchronized(sessions) { sessions.size }

    /**
     * True when Android's own "Display over other apps" control is really ON for
     * OEA. Reads the system setting itself, because every surface that *names*
     * that control has to answer about the control — not about whether some
     * other gate happens to make floating work anyway.
     */
    fun overlayGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 26 && Settings.canDrawOverlays(context.applicationContext)

    /**
     * True while the "OEA Floating Window" accessibility service is bound.
     * It is one of the two overlay hosts for embedded Float (the other is
     * Android's "Display over other apps" grant). Full-screen and Split hosts
     * are ordinary OEA Activities and do not require either overlay gate.
     *
     * This is NOT the service named "OEA Assistant" (lock, freezer, Android
     * split toggle): two separate switches, and naming this one "OEA Assistant"
     * at the gate sent users to enable the wrong service and stay blocked.
     */
    fun floatServiceBound(): Boolean = OeaFloatingWindowService.instance() != null

    /**
     * Whether an embedded floating window can attach at all: the overlay
     * control, or the assistant's accessibility overlay while it is bound.
     *
     * This is a capability check, NOT a statement about the "Display over other
     * apps" control. A screen that shows those words must read [overlayGranted]:
     * through this function it could claim "Granted / Ready" while the system
     * toggle was off, whenever only the assistant happened to be on.
     */
    fun canDrawFloating(context: Context): Boolean =
        floatServiceBound() || overlayGranted(context)

    fun openOverlayPermissionSetup(context: Context) {
        val app = context.applicationContext
        val perApp = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${app.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { app.startActivity(perApp) }.isSuccess) return
        runCatching {
            app.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun resolveOverlayHost(context: Context): Pair<Context, Int>? {
        val a11y = OeaFloatingWindowService.instance()
        if (a11y != null) {
            return a11y to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        }
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 26 && Settings.canDrawOverlays(app)) {
            return app to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        return null
    }

    data class FloatOutcome(
        val success: Boolean,
        val message: String,
        val needsOverlayPermission: Boolean = false
    )

    private fun overlayPermissionOutcome(record: OeaMultitaskTarget) = FloatOutcome(
        success = false,
        message = "Allow \"Display over other apps\" for OEA once so floating windows can stay above apps.",
        needsOverlayPermission = true
    )

    private fun hostUnavailableOutcome(record: OeaMultitaskTarget) = FloatOutcome(
        false,
        "${record.displayLabel} could not be opened in a floating window. " +
            "Android would not let OEA start the window host."
    )

    private fun openFloatingSafely(context: Context, record: OeaMultitaskTarget): FloatOutcome {
        val outcome = runCatching { openFloatingIn(context, record) }.getOrElse { error ->
            OeaFaultShield.note("hns.float-open", error)
            FloatOutcome(
                false,
                "Could not open ${record.displayLabel} in a floating window: " +
                    (error.message ?: error.javaClass.simpleName)
            )
        }
        if (!outcome.success) {
            OeaHnsKeepAliveService.sync(context.applicationContext)
            OeaHnsFloatHostActivity.releaseIfUnused()
        }
        return outcome
    }

    private fun toastAsync(context: Context, message: String) {
        val show = {
            android.widget.Toast.makeText(context.applicationContext, message, android.widget.Toast.LENGTH_LONG).show()
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) show() else main.post { show() }
    }

    private fun requiresActivityHost(record: OeaMultitaskTarget): Boolean =
        OeaHnsFloatWindowPolicy.requiresActivityHost(record.pocket, supportsIsolatedPocketSurface())

    /**
     * Hand-off variant for an existing full-screen/Split host. Its single callback
     * fires only after the overlay is attached (or has genuinely failed), so the
     * source session is never destroyed on a provisional "Opening" result.
     */
    fun openFloatingForHandoff(
        context: Context,
        record: OeaMultitaskTarget,
        onOutcome: (FloatOutcome) -> Unit
    ) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            main.post { openFloatingForHandoff(context, record, onOutcome) }
            return
        }
        val deliver = { outcome: FloatOutcome ->
            runCatching { onOutcome(outcome) }.onFailure { OeaFaultShield.note("hns.float-handoff", it) }
        }
        if (!canDrawFloating(context)) {
            deliver(overlayPermissionOutcome(record))
            return
        }
        if (!requiresActivityHost(record) || OeaHnsFloatHostActivity.alive()) {
            deliver(openFloatingSafely(context, record))
            return
        }
        OeaHnsFloatHostActivity.obtain(
            context,
            then = { host -> deliver(openFloatingSafely(host, record)) },
            onUnavailable = { deliver(hostUnavailableOutcome(record)) }
        )
    }

    /**
     * Opens [record] immediately in an OEA floating window above whatever is on screen.
     * If that clone is already floating, restores and brings it to front.
     */
    fun openFloating(context: Context, record: OeaMultitaskTarget): FloatOutcome {
        synchronized(sessions) {
            val existing = sessions.firstOrNull { it.target.id == record.id }
            if (existing != null) {
                if (existing.minimised) restoreSession(existing)
                return FloatOutcome(true, "${record.displayLabel} is open in OEA floating window.")
            }
            if (sessions.size >= MAX_WINDOWS) {
                return FloatOutcome(
                    false,
                    "All $MAX_WINDOWS OEA floating window slots are open. Close one first."
                )
            }
        }

        if (!canDrawFloating(context)) return overlayPermissionOutcome(record)

        // OEA's own apps are real Views and the API 26–32 Pocket compatibility
        // renderer needs an Activity result door, so those paths obtain the
        // transparent host first. API 33+ isolated Pocket mounts in its guest
        // process without that Activity; creating it here adds a transparent
        // top Activity/task transition that can disturb the screen underneath.
        // Its result host is opened lazily when a guest asks Android to launch an
        // Activity for a result.
        if (requiresActivityHost(record) && !OeaHnsFloatHostActivity.alive()) {
            var calling = true
            var immediate: FloatOutcome? = null
            OeaHnsFloatHostActivity.obtain(
                context,
                then = { host ->
                    val outcome = openFloatingSafely(host, record)
                    if (calling) immediate = outcome
                    else if (!outcome.success) toastAsync(context, outcome.message)
                },
                onUnavailable = {
                    val outcome = hostUnavailableOutcome(record)
                    if (calling) immediate = outcome else toastAsync(context, outcome.message)
                }
            )
            calling = false
            immediate?.let { return it }
            return FloatOutcome(true, "Opening ${record.displayLabel} in a floating window.")
        }
        return openFloatingSafely(context, record)
    }

    private fun openFloatingIn(context: Context, record: OeaMultitaskTarget): FloatOutcome {
        synchronized(sessions) {
            val existing = sessions.firstOrNull { it.target.id == record.id }
            if (existing != null) {
                if (existing.minimised) restoreSession(existing)
                return FloatOutcome(true, "${record.displayLabel} is open in OEA floating window.")
            }
            if (sessions.size >= MAX_WINDOWS) {
                return FloatOutcome(
                    false,
                    "All $MAX_WINDOWS OEA floating window slots are open. Close one first."
                )
            }
        }

        val hostPair = resolveOverlayHost(context) ?: return overlayPermissionOutcome(record)

        val (overlayCtx, windowType) = hostPair
        val wm = overlayCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return FloatOutcome(false, "WindowManager is unavailable on this device.")

        // Keep process alive with lightweight foreground service while floating over other apps
        OeaHnsKeepAliveService.sync(overlayCtx.applicationContext, starting = true)

        val metrics = overlayCtx.resources.displayMetrics
        val density = metrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        val slotIndex = synchronized(sessions) { sessions.size }
        val defaultSize = OeaHnsFloatWindowPolicy.defaultSize(record.pocket)
        val maxInitW = (metrics.widthPixels - dp(12)).coerceAtLeast(1)
        val maxInitH = (metrics.heightPixels - dp(48)).coerceAtLeast(1)
        val initW = (metrics.widthPixels * defaultSize.widthFraction).toInt()
            .coerceIn(dp(260).coerceAtMost(maxInitW), maxInitW)
        val initH = (metrics.heightPixels * defaultSize.heightFraction).toInt()
            .coerceIn(dp(320).coerceAtMost(maxInitH), maxInitH)
        val cascade = dp(18) * slotIndex
        val requestedX = (metrics.widthPixels - initW) / 2 + cascade
        val requestedY = (metrics.heightPixels - initH) / 4 + cascade
        val initialPosition = OeaHnsFloatWindowPolicy.clampPosition(
            requestedX, requestedY, initW, initH,
            metrics.widthPixels, metrics.heightPixels, topInset = dp(24)
        )
        val initX = initialPosition.x
        val initY = initialPosition.y

        var sessionRef: FloatingSession? = null

        val titleLabelView = TextView(overlayCtx).apply {
            text = record.displayLabel
            setTextColor(0xFFF3F7FF.toInt())
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(7), 0, dp(6), 0)
        }

        val controller = OeaHnsRuntime.mount(
            baseContext = overlayCtx,
            target = record,
            hostActivity = OeaHnsFloatHostActivity.companionActivity(),
            hostActivityProvider = OeaHnsFloatHostActivity::companionActivity,
            onRequestClose = {
                sessionRef?.let { closeSession(overlayCtx.applicationContext, it) }
            },
            onRequestBackground = { sessionRef?.let(::minimiseSession) },
            mode = OeaMultitaskMode.FLOAT
        )
        controller.setOverlayInputMode(true)
        controller.setContentTouchListener { action ->
            sessionRef?.let { session ->
                if (isActive(session) && !session.minimised) {
                    when (action) {
                        MotionEvent.ACTION_DOWN -> beginContentFocusGesture(session, 0f, 0f)
                        MotionEvent.ACTION_MOVE -> releaseTextFocus(session)
                        MotionEvent.ACTION_UP -> finishContentFocusGesture(session)
                        MotionEvent.ACTION_CANCEL -> releaseTextFocus(session)
                    }
                }
            }
        }

        val windowRoot = object : FrameLayout(overlayCtx) {
            private var backDown = false

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
                return when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        backDown = true
                        true
                    }
                    KeyEvent.ACTION_UP -> {
                        val deliver = backDown
                        backDown = false
                        if (deliver) sessionRef?.let(::navigateSessionBack)
                        true
                    }
                    else -> true
                }
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                // WATCH_OUTSIDE_TOUCH is an optimisation, not the sole cleanup
                // path: some OEMs deliver task/window focus loss without an
                // ACTION_OUTSIDE that Home can observe.
                val s = sessionRef
                if (!hasWindowFocus) s?.let(::releaseTextFocus)
                else if (s?.focusLease?.state?.borrowsFocus == true) s.controller.onOverlayWindowFocus()
            }

            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                val s = sessionRef
                if (s != null) {
                    if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                        releaseTextFocus(s)
                        return false
                    }
                    if (s.controller.reportsGuestTouches) {
                        // Embedded SCVH touches arrive through onGuestTouch;
                        // only Home-owned title/footer touches are handled here.
                        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                            val content = android.graphics.Rect()
                            s.controller.rootView.getHitRect(content)
                            if (!content.contains(ev.x.toInt(), ev.y.toInt())) releaseTextFocus(s)
                        }
                        return super.dispatchTouchEvent(ev)
                    }
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            val content = android.graphics.Rect()
                            s.controller.rootView.getHitRect(content)
                            if (content.contains(ev.x.toInt(), ev.y.toInt())) {
                                beginContentFocusGesture(s, ev.x, ev.y)
                            } else {
                                // Drag, resize and title controls never borrow focus.
                                releaseTextFocus(s)
                            }
                        }
                        MotionEvent.ACTION_MOVE -> if (s.contentGesture) {
                            val slop = ViewConfiguration.get(s.windowView.context).scaledTouchSlop
                            if (abs(ev.x - s.contentDownX) > slop ||
                                abs(ev.y - s.contentDownY) > slop
                            ) {
                                // A WebView/page scroll is not a text-entry lease.
                                releaseTextFocus(s)
                            }
                        }
                        MotionEvent.ACTION_UP -> finishContentFocusGesture(s)
                        MotionEvent.ACTION_CANCEL -> releaseTextFocus(s)
                    }
                }
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFA111827.toInt(), 0xFC090D16.toInt())
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0x42FFFFFF)
            }
            clipChildren = true
            clipToOutline = true
            elevation = dp(12).toFloat()
        }

        val stack = LinearLayout(overlayCtx).apply {
            orientation = LinearLayout.VERTICAL
        }

        // ---- Title bar (drag + controls)
        val titleBar = LinearLayout(overlayCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(6), dp(4))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xF81B2436.toInt(), 0xF2121826.toInt())
            )
            contentDescription = "${record.displayLabel} window. Drag to move; double-tap to shrink to a bubble."
        }

        val appIconView = ImageView(overlayCtx).apply {
            val icons = OeaIconController.shared(overlayCtx.applicationContext)
            val cached = icons.peek(record.sourcePackage, record.sourceClass.ifBlank { null })
            if (cached != null) {
                setImageDrawable(cached)
            } else {
                setImageDrawable(icons.placeholder())
                icons.request(record.sourcePackage, record.sourceClass.ifBlank { null }) { d ->
                    post { setImageDrawable(d) }
                }
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        titleBar.addView(appIconView, LinearLayout.LayoutParams(dp(20), dp(20)))
        titleBar.addView(titleLabelView, LinearLayout.LayoutParams(0, -2, 1f))

        fun smallHeaderBtn(iconRes: Int, desc: String, onClick: () -> Unit): ImageView =
            ImageView(overlayCtx).apply {
                setImageResource(iconRes)
                setColorFilter(0xFFEAF2FF.toInt())
                contentDescription = desc
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val p = dp(6)
                setPadding(p, p, p, p)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x24FFFFFF)
                }
                setOnClickListener { onClick() }
            }

        // Back inside hosted app
        titleBar.addView(
            smallHeaderBtn(R.drawable.oic_arrow_back, "Back") {
                sessionRef?.let(::navigateSessionBack)
            },
            LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(4) }
        )
        // There is no reload button. A clone is a real app, not a page: reloading
        // is a browser concept, and the button used to sit next to a URL bar.

        // Expand full-screen in H&S Host
        titleBar.addView(
            smallHeaderBtn(R.drawable.oic_open_in_full, "Expand full screen") {
                val s = sessionRef ?: return@smallHeaderBtn
                if (s.expanding) return@smallHeaderBtn
                s.expanding = true
                OeaHnsHostActivity.openForHandoff(overlayCtx.applicationContext, record.id) { opened, error ->
                    if (!isActive(s)) return@openForHandoff
                    s.expanding = false
                    if (opened) {
                        closeSession(overlayCtx.applicationContext, s)
                    } else {
                        toastAsync(
                            overlayCtx,
                            (error ?: "Android could not open ${record.displayLabel} full screen.") +
                                " Its floating window is still open."
                        )
                    }
                }
            },
            LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(4) }
        )

        // Minimise to bubble
        titleBar.addView(
            smallHeaderBtn(R.drawable.oic_expand_more, "Minimise to bubble") {
                sessionRef?.let { minimiseSession(it) }
            },
            LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(4) }
        )

        // Close window
        titleBar.addView(
            smallHeaderBtn(R.drawable.oic_close, "Close floating window") {
                sessionRef?.let { closeSession(overlayCtx.applicationContext, it) }
            },
            LinearLayout.LayoutParams(dp(30), dp(30))
        )

        // Home-owned footer grip. It sits OUTSIDE the Z-on-top guest surface,
        // so an embedded input surface can never cover OEA's resize control.
        val resizeHandle = object : View(overlayCtx) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x99D8E6FF.toInt()
                strokeWidth = dp(1).coerceAtLeast(1).toFloat()
                strokeCap = android.graphics.Paint.Cap.ROUND
            }

            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                for (i in 0..2) {
                    val inset = dp(4 + i * 4).toFloat()
                    val edge = dp(3).toFloat()
                    canvas.drawLine(
                        width - inset, height - edge,
                        width - edge, height - inset, paint
                    )
                }
            }
        }.apply { contentDescription = "Drag to resize ${record.displayLabel} window" }
        val footer = FrameLayout(overlayCtx).apply {
            setBackgroundColor(0xF2090D16.toInt())
            addView(resizeHandle, FrameLayout.LayoutParams(dp(44), -1, Gravity.END))
        }

        stack.addView(titleBar, LinearLayout.LayoutParams(-1, dp(38)))
        stack.addView(controller.rootView, LinearLayout.LayoutParams(-1, 0, 1f))
        stack.addView(footer, LinearLayout.LayoutParams(-1, dp(20)))
        windowRoot.addView(stack, FrameLayout.LayoutParams(-1, -1))

        // Opens NOT focusable on purpose.
        //
        // A focusable TYPE_APPLICATION_OVERLAY window wins focus from whatever is
        // beneath it, and an overlay never registers itself with the input system
        // as the focused app the way an Activity does — so the phone underneath
        // stops receiving keys, the screen looks switched off, and Back, Home and
        // the keyboard all appear to do nothing until the window is closed. Only
        // a content tap may provisionally borrow focus; a bounded guest editor
        // probe keeps it solely while a real text input is active. Title/footer
        // touches, scrolling, bubble restore and outside/task-focus loss all
        // return focus to the phone.
        val winParams = WindowManager.LayoutParams(
            initW,
            initH,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        // Minimised floating app bubble: live session stays intact underneath.
        val bubbleSize = dp(54)
        val bubbleRoot = FrameLayout(overlayCtx).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xF5223047.toInt(), 0xF5101626.toInt())
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(1), 0x887AB8FF.toInt())
            }
            elevation = dp(10).toFloat()
            contentDescription = "${record.displayLabel} Pocket bubble. Tap to restore; drag to move."
            val bubbleIcon = ImageView(overlayCtx).apply {
                val icons = OeaIconController.shared(overlayCtx.applicationContext)
                val cached = icons.peek(record.sourcePackage, record.sourceClass.ifBlank { null })
                if (cached != null) setImageDrawable(cached)
                else {
                    setImageDrawable(icons.placeholder())
                    icons.request(record.sourcePackage, record.sourceClass.ifBlank { null }) { d ->
                        post { setImageDrawable(d) }
                    }
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            addView(bubbleIcon, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
            addView(
                View(overlayCtx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (record.pocket) 0xFF6BE3B5.toInt() else 0xFF7AB8FF.toInt())
                        setStroke(dp(2), 0xFF101726.toInt())
                    }
                },
                FrameLayout.LayoutParams(dp(11), dp(11), Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = dp(3)
                    bottomMargin = dp(3)
                }
            )
            visibility = View.GONE
        }
        val bubbleParams = WindowManager.LayoutParams(
            bubbleSize,
            bubbleSize,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (metrics.widthPixels - bubbleSize - dp(8)).coerceAtLeast(0)
            y = (metrics.heightPixels / 3 + slotIndex * dp(60)).coerceIn(dp(32), (metrics.heightPixels - bubbleSize).coerceAtLeast(0))
        }

        val created = FloatingSession(
            target = record,
            windowView = windowRoot,
            windowParams = winParams,
            bubbleView = bubbleRoot,
            bubbleParams = bubbleParams,
            controller = controller,
            wm = wm
        ).also { it.focusedForTyping = false }
        sessionRef = created

        installDragTouch(overlayCtx, titleBar, created)
        installResizeTouch(overlayCtx, resizeHandle, created)
        installBubbleTouch(overlayCtx, bubbleRoot, created)

        var windowAttached = false
        var bubbleAttached = false
        return try {
            wm.addView(windowRoot, winParams)
            windowAttached = true
            wm.addView(bubbleRoot, bubbleParams)
            bubbleAttached = true
            if (Build.VERSION.SDK_INT >= 33) installOverlayBack(created)
            synchronized(sessions) { sessions += created }
            registerConfigurationCallback(overlayCtx)
            windowRoot.pivotX = initW / 2f
            windowRoot.pivotY = dp(24).toFloat()
            windowRoot.alpha = 0f
            windowRoot.scaleX = 0.965f
            windowRoot.scaleY = 0.965f
            windowRoot.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180L).start()
            OeaHnsKeepAliveService.sync(overlayCtx.applicationContext)
            FloatOutcome(
                true,
                if (record.pocket) "Opened ${record.displayLabel} in its Pocket window."
                else "Opened ${record.displayLabel} in OEA floating window."
            )
        } catch (t: Throwable) {
            releaseOverlayBack(created)
            synchronized(sessions) { sessions.remove(created) }
            if (windowAttached || windowRoot.parent != null) {
                runCatching { wm.removeViewImmediate(windowRoot) }
            }
            if (bubbleAttached || bubbleRoot.parent != null) {
                runCatching { wm.removeViewImmediate(bubbleRoot) }
            }
            controller.destroy()
            unregisterConfigurationCallbackIfIdle(overlayCtx)
            OeaHnsKeepAliveService.sync(overlayCtx.applicationContext)
            FloatOutcome(false, "Could not attach floating window: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** Keeps overlays reachable after rotation and relays the change into Pocket. */
    fun onConfigurationChanged(newConfig: Configuration) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            main.post { onConfigurationChanged(Configuration(newConfig)) }
            return
        }
        activeSessions().forEach { session ->
            releaseTextFocus(session)
            session.controller.onConfigurationChanged(newConfig)
            val ctx = session.windowView.context
            val metrics = ctx.resources.displayMetrics
            val wp = session.windowParams
            val maxW = (metrics.widthPixels - dp(ctx, 12)).coerceAtLeast(1)
            val maxH = (metrics.heightPixels - dp(ctx, 48)).coerceAtLeast(1)
            wp.width = wp.width.coerceIn(dp(ctx, 220).coerceAtMost(maxW), maxW)
            wp.height = wp.height.coerceIn(dp(ctx, 240).coerceAtMost(maxH), maxH)
            wp.x = wp.x.coerceIn(0, (metrics.widthPixels - wp.width).coerceAtLeast(0))
            wp.y = wp.y.coerceIn(
                dp(ctx, 24).coerceAtMost((metrics.heightPixels - wp.height).coerceAtLeast(0)),
                (metrics.heightPixels - wp.height).coerceAtLeast(0)
            )
            if (session.windowView.parent != null) {
                runCatching { session.wm.updateViewLayout(session.windowView, wp) }
            }

            val bp = session.bubbleParams
            val minBubbleY = dp(ctx, 24)
            val maxBubbleY = (metrics.heightPixels - bp.height - dp(ctx, 24))
                .coerceAtLeast(minBubbleY)
            bp.x = bp.x.coerceIn(0, (metrics.widthPixels - bp.width).coerceAtLeast(0))
            bp.y = bp.y.coerceIn(minBubbleY, maxBubbleY)
            if (session.bubbleView.parent != null) {
                runCatching { session.wm.updateViewLayout(session.bubbleView, bp) }
            }
        }
    }

    private fun isActive(session: FloatingSession): Boolean = synchronized(sessions) { sessions.contains(session) }

    /** Float root Back preserves the session as a bubble; Close remains explicit. */
    private fun navigateSessionBack(session: FloatingSession) {
        if (!isActive(session)) return
        releaseTextFocus(session)
        val atRoot = { if (isActive(session)) minimiseSession(session) }
        OeaHnsRuntime.navigateBack(session.controller, onUnhandled = atRoot, onTimeout = atRoot)
    }

    @androidx.annotation.RequiresApi(33)
    private fun installOverlayBack(session: FloatingSession) {
        runCatching {
            val dispatcher = session.windowView.findOnBackInvokedDispatcher() ?: return@runCatching
            val callback = android.window.OnBackInvokedCallback { navigateSessionBack(session) }
            dispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback
            )
            session.unregisterBack = {
                runCatching { dispatcher.unregisterOnBackInvokedCallback(callback) }
            }
        }.onFailure { OeaFaultShield.note("hns.float-back", it) }
    }

    private fun releaseOverlayBack(session: FloatingSession) {
        session.unregisterBack?.invoke()
        session.unregisterBack = null
    }

    private fun beginContentFocusGesture(session: FloatingSession, x: Float, y: Float) {
        if (!isActive(session) || session.minimised) return
        cancelFocusCallbacks(session)
        session.contentGesture = true
        session.contentDownX = x
        session.contentDownY = y
        session.focusStartedAt = android.os.SystemClock.uptimeMillis()
        val token = session.focusLease.onContentTouch()
        setWindowKeyboardFocus(session, true)
        val deadline = Runnable {
            if (session.focusLease.expire(token) != null) releaseTextFocus(session)
        }
        session.focusDeadline = deadline
        main.postDelayed(deadline, CONTENT_FOCUS_TIMEOUT_MS)
    }

    private fun finishContentFocusGesture(session: FloatingSession) {
        if (!session.contentGesture) return
        session.contentGesture = false
        val token = session.focusLease.generation
        if (session.focusLease.isCurrent(token)) {
            scheduleTextProbe(session, token, attempt = 1, revalidating = false, delayMs = POST_TAP_PROBE_MS)
        }
    }

    private fun scheduleTextProbe(
        session: FloatingSession,
        token: Long,
        attempt: Int,
        revalidating: Boolean,
        delayMs: Long
    ) {
        session.focusProbe?.let(main::removeCallbacks)
        val probe = Runnable {
            session.focusProbe = null
            if (!isActive(session) || session.minimised || !session.focusLease.isCurrent(token)) {
                return@Runnable
            }
            if (revalidating) {
                val deadline = Runnable {
                    if (session.focusLease.expire(token) != null) releaseTextFocus(session)
                }
                session.focusDeadline = deadline
                main.postDelayed(deadline, REVALIDATION_TIMEOUT_MS)
            }
            val deliver: (Boolean) -> Unit = { editorActive ->
                val onMain = {
                    onTextProbeResult(session, token, attempt, revalidating, editorActive)
                }
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) onMain()
                else main.post(onMain)
            }
            try {
                session.controller.queryTextInput(deliver)
            } catch (error: Throwable) {
                OeaFaultShield.note("hns.float-input-probe", error)
                deliver(false)
            }
        }
        session.focusProbe = probe
        if (delayMs <= 0L) main.post(probe) else main.postDelayed(probe, delayMs)
    }

    private fun onTextProbeResult(
        session: FloatingSession,
        token: Long,
        attempt: Int,
        revalidating: Boolean,
        editorActive: Boolean
    ) {
        if (!isActive(session) || session.minimised || !session.focusLease.isCurrent(token)) return
        val elapsed = android.os.SystemClock.uptimeMillis() - session.focusStartedAt
        if (!editorActive && !revalidating && attempt < MAX_TEXT_PROBES &&
            elapsed + FOCUS_RETRY_DELAY_MS < CONTENT_FOCUS_TIMEOUT_MS
        ) {
            // Window focus and a WebView input connection can land a frame or
            // two after ACTION_UP. Retry inside the original absolute deadline.
            scheduleTextProbe(
                session, token, attempt + 1, revalidating = false, delayMs = FOCUS_RETRY_DELAY_MS
            )
            return
        }
        when (session.focusLease.complete(token, editorActive)) {
            OeaFloatFocusLease.State.TYPING -> {
                if (!session.textProbeNoted) {
                    session.textProbeNoted = true
                    PocketMountDiagnostics.note(
                        session.target.id.removePrefix("pocket:"), session.target.displayLabel,
                        "isolated-text-probe",
                        "Text-focus lease granted: editorActive=$editorActive attempt=$attempt — " +
                            "focus is borrowed, keyboard connection is the next hop."
                    )
                }
                session.focusDeadline?.let(main::removeCallbacks)
                session.focusDeadline = null
                // Do not rely on windowRoot.onWindowFocusChanged having fired
                // (or firing again): if Home's window was already focused, no
                // new callback arrives, and the guest's embedded window may
                // never have been granted focus. Re-assert it now that an
                // editor is confirmed active; the mount re-grants in place.
                runCatching { session.controller.onOverlayWindowFocus() }
                scheduleFocusRevalidation(session)
            }
            OeaFloatFocusLease.State.PHONE -> {
                if (!session.textProbeNoted) {
                    session.textProbeNoted = true
                    PocketMountDiagnostics.note(
                        session.target.id.removePrefix("pocket:"), session.target.displayLabel,
                        "isolated-text-probe",
                        "Text-focus lease fell back to PHONE: editorActive=$editorActive attempt=$attempt — " +
                            "the guest answered with no active editor (or never answered)."
                    )
                }
                releaseTextFocus(session)
            }
            else -> Unit
        }
    }

    private fun scheduleFocusRevalidation(session: FloatingSession) {
        session.focusProbe?.let(main::removeCallbacks)
        val probe = Runnable {
            session.focusProbe = null
            if (!isActive(session) || session.minimised) return@Runnable
            val token = session.focusLease.beginRevalidation() ?: return@Runnable
            scheduleTextProbe(session, token, attempt = 1, revalidating = true, delayMs = 0L)
        }
        session.focusProbe = probe
        main.postDelayed(probe, FOCUS_REVALIDATE_MS)
    }

    private fun cancelFocusCallbacks(session: FloatingSession) {
        session.focusProbe?.let(main::removeCallbacks)
        session.focusDeadline?.let(main::removeCallbacks)
        session.focusProbe = null
        session.focusDeadline = null
    }

    private fun releaseTextFocus(session: FloatingSession) {
        if (session.releasingFocus) return
        session.releasingFocus = true
        try {
            session.contentGesture = false
            cancelFocusCallbacks(session)
            val leased = session.focusLease.release()
            val borrowed = leased || session.focusedForTyping
            if (!borrowed) return
            setWindowKeyboardFocus(session, false)
            runCatching { session.controller.releaseTextInput() }
            session.windowView.windowToken?.let { token ->
                val imm = session.windowView.context.getSystemService(
                    android.view.inputmethod.InputMethodManager::class.java
                )
                runCatching { imm?.hideSoftInputFromWindow(token, 0) }
            }
        } finally {
            session.releasingFocus = false
        }
    }

    /** Called by the transparent companion when its task is no longer in front. */
    fun onHostTaskFocusLost() {
        activeSessions().forEach(::releaseTextFocus)
    }

    private fun setWindowKeyboardFocus(session: FloatingSession, focusable: Boolean) {
        if (session.focusedForTyping == focusable) return
        if (focusable) {
            activeSessions().filter { it !== session }.forEach(::releaseTextFocus)
        }
        val p = session.windowParams
        val previousFlags = p.flags
        p.flags = OeaHnsFloatWindowPolicy.keyboardFocusFlags(p.flags, focusable)
        val wasFocused = session.focusedForTyping
        session.focusedForTyping = focusable
        try {
            session.wm.updateViewLayout(session.windowView, p)
        } catch (error: Throwable) {
            p.flags = previousFlags
            session.focusedForTyping = wasFocused
            OeaFaultShield.note("hns.float-focus", error)
        }
    }

    fun minimiseSession(session: FloatingSession) {
        if (session.minimised) return
        session.minimised = true
        releaseTextFocus(session)
        session.bubbleParams.x =
            (session.windowParams.x + session.windowParams.width - session.bubbleParams.width)
                .coerceAtLeast(0)
        session.bubbleParams.y = session.windowParams.y
        runCatching { session.wm.updateViewLayout(session.bubbleView, session.bubbleParams) }
        session.bubbleView.scaleX = 0.72f
        session.bubbleView.scaleY = 0.72f
        session.bubbleView.alpha = 0f
        session.windowView.visibility = View.GONE
        session.controller.onHostStop()
        session.bubbleView.visibility = View.VISIBLE
        session.bubbleView.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160L).start()
    }

    fun restoreSession(session: FloatingSession) {
        if (!session.minimised) return
        session.minimised = false
        session.bubbleView.animate().cancel()
        session.bubbleView.visibility = View.GONE
        session.windowView.visibility = View.VISIBLE
        session.controller.onHostStart()
        session.controller.onHostResume()
        // Restoring a bubble reveals UI; it is not a request to type.
        releaseTextFocus(session)
    }

    fun closeSession(context: Context, session: FloatingSession) {
        val removed = synchronized(sessions) { sessions.remove(session) }
        if (!removed) return
        releaseTextFocus(session)
        releaseOverlayBack(session)
        runCatching { session.wm.removeView(session.windowView) }
        runCatching { session.wm.removeView(session.bubbleView) }
        runCatching { session.controller.destroy() }
        OeaHnsKeepAliveService.sync(context.applicationContext)
        // The host exists only for the windows; with the last one gone it would
        // otherwise sit in its own task for as long as OEA runs.
        unregisterConfigurationCallbackIfIdle(context)
        if (synchronized(sessions) { sessions.isEmpty() } && !OeaHnsFloatHostActivity.hasPending()) {
            OeaHnsFloatHostActivity.release()
        }
    }

    fun closeAll(context: Context) {
        val snapshot = synchronized(sessions) {
            val copy = sessions.toList()
            sessions.clear()
            copy
        }
        snapshot.forEach { s ->
            releaseTextFocus(s)
            releaseOverlayBack(s)
            runCatching { s.wm.removeView(s.windowView) }
            runCatching { s.wm.removeView(s.bubbleView) }
            runCatching { s.controller.destroy() }
        }
        unregisterConfigurationCallbackIfIdle(context)
        OeaHnsKeepAliveService.sync(context.applicationContext)
        OeaHnsFloatHostActivity.release()
    }

    /**
     * Closes every float hosted on the "OEA Floating Window" accessibility
     * service's overlay window. The service is one of the two hosts for
     * embedded floats; Android unbinds it when the switch is turned off or the
     * system stops it, and windows of TYPE_ACCESSIBILITY_OVERLAY exist on that
     * service's authority. Sessions kept in the list after an unbind are
     * invisible zombies: their close button is gone with the window, yet they
     * still hold a slot of [MAX_WINDOWS], keep the foreground keep-alive
     * running and keep their guests mounted — "All 3 slots are open. Close one
     * first" with nothing on screen to close. Floats hosted by "Display over
     * other apps" (TYPE_APPLICATION_OVERLAY) do not depend on the service and
     * are kept.
     */
    fun closeAccessibilityHosted(context: Context) {
        val hosted = synchronized(sessions) {
            sessions.filter {
                it.windowParams.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            }
        }
        hosted.forEach { closeSession(context, it) }
    }

    private fun installDragTouch(ctx: Context, handle: View, session: FloatingSession) {
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var origX = 0
        var origY = 0
        var dragging = false
        var lastTapAt = 0L
        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    releaseTextFocus(session)
                    downX = ev.rawX
                    downY = ev.rawY
                    origX = session.windowParams.x
                    origY = session.windowParams.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        val m = ctx.resources.displayMetrics
                        val maxX = (m.widthPixels - session.windowParams.width).coerceAtLeast(0)
                        val maxY = (m.heightPixels - dp(ctx, 48)).coerceAtLeast(0)
                        session.windowParams.x = (origX + dx).toInt().coerceIn(0, maxX)
                        session.windowParams.y = (origY + dy).toInt().coerceIn(0, maxY)
                        runCatching { session.wm.updateViewLayout(session.windowView, session.windowParams) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = dragging
                    dragging = false
                    if (ev.actionMasked == MotionEvent.ACTION_UP && !wasDragging) {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastTapAt <= 320L) {
                            lastTapAt = 0L
                            minimiseSession(session)
                        } else {
                            lastTapAt = now
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun installResizeTouch(ctx: Context, grip: View, session: FloatingSession) {
        var downX = 0f
        var downY = 0f
        var origW = 0
        var origH = 0
        grip.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    releaseTextFocus(session)
                    downX = ev.rawX
                    downY = ev.rawY
                    origW = session.windowParams.width
                    origH = session.windowParams.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val m = ctx.resources.displayMetrics
                    val size = OeaHnsFloatWindowPolicy.clampSize(
                        requestedWidth = (origW + (ev.rawX - downX)).toInt(),
                        requestedHeight = (origH + (ev.rawY - downY)).toInt(),
                        x = session.windowParams.x,
                        y = session.windowParams.y,
                        screenWidth = m.widthPixels,
                        screenHeight = m.heightPixels,
                        minWidth = dp(ctx, 220),
                        minHeight = dp(ctx, 240)
                    )
                    val position = OeaHnsFloatWindowPolicy.clampPosition(
                        session.windowParams.x, session.windowParams.y,
                        size.width, size.height, m.widthPixels, m.heightPixels
                    )
                    session.windowParams.width = size.width
                    session.windowParams.height = size.height
                    session.windowParams.x = position.x
                    session.windowParams.y = position.y
                    runCatching { session.wm.updateViewLayout(session.windowView, session.windowParams) }
                    true
                }
                else -> true
            }
        }
    }

    private fun installBubbleTouch(ctx: Context, bubble: View, session: FloatingSession) {
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var downAt = 0L
        var origX = 0
        var origY = 0
        var moved = false
        var edgeSnap: android.animation.ValueAnimator? = null
        bubble.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    edgeSnap?.cancel()
                    downX = ev.rawX
                    downY = ev.rawY
                    downAt = android.os.SystemClock.uptimeMillis()
                    origX = session.bubbleParams.x
                    origY = session.bubbleParams.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) moved = true
                    if (moved) {
                        val m = ctx.resources.displayMetrics
                        session.bubbleParams.x = (origX + dx).toInt()
                            .coerceIn(0, (m.widthPixels - session.bubbleParams.width).coerceAtLeast(0))
                        session.bubbleParams.y = (origY + dy).toInt()
                            .coerceIn(dp(ctx, 24), (m.heightPixels - session.bubbleParams.height - dp(ctx, 24)).coerceAtLeast(dp(ctx, 24)))
                        runCatching { session.wm.updateViewLayout(session.bubbleView, session.bubbleParams) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val elapsed = android.os.SystemClock.uptimeMillis() - downAt
                    if (ev.actionMasked == MotionEvent.ACTION_UP && !moved && elapsed < 700L) {
                        restoreSession(session)
                    } else {
                        val m = ctx.resources.displayMetrics
                        val snapRight = session.bubbleParams.x + session.bubbleParams.width / 2 >= m.widthPixels / 2
                        val target = if (snapRight) {
                            (m.widthPixels - session.bubbleParams.width - dp(ctx, 6)).coerceAtLeast(0)
                        } else dp(ctx, 6)
                        edgeSnap = android.animation.ValueAnimator.ofInt(session.bubbleParams.x, target).apply {
                            duration = 180L
                            interpolator = android.view.animation.DecelerateInterpolator()
                            addUpdateListener { animator ->
                                session.bubbleParams.x = animator.animatedValue as Int
                                runCatching { session.wm.updateViewLayout(session.bubbleView, session.bubbleParams) }
                            }
                            start()
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
