package com.oea.launcher.hns

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.oea.launcher.R
import com.oea.launcher.icons.OeaIconController
import com.oea.launcher.multitask.OeaFloatingWindowService
import com.oea.launcher.multitask.projection.OeaLiveWindowManager
import kotlin.math.abs

/**
 * OEA's native Floating App Window Manager for **H&S** Clones & OEA Workspace.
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
        val clone: OeaHnsStore.CloneRecord,
        internal val windowView: FrameLayout,
        internal val windowParams: WindowManager.LayoutParams,
        internal val bubbleView: FrameLayout,
        internal val bubbleParams: WindowManager.LayoutParams,
        internal val controller: OeaHnsRuntime.SessionController,
        internal var wm: WindowManager
    ) {
        var minimised: Boolean = false
            internal set
        var focusedForTyping: Boolean = false
            internal set
    }

    private val sessions = mutableListOf<FloatingSession>()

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
     * True while the "OEA Floating Window" accessibility service is bound — the
     * gate for live app windows and real-app splits, the paths that reach into
     * an app OEA does not own and therefore cannot draw with the overlay alone.
     *
     * This is NOT the service named "OEA Assistant" (lock, freezer, Android
     * split toggle): two separate switches, and naming this one "OEA Assistant"
     * at the gate sent users to enable the wrong service and stay blocked.
     */
    fun floatServiceBound(): Boolean = OeaFloatingWindowService.instance() != null

    /**
     * Whether an in-process floating window can attach at all: the overlay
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

    /**
     * Opens [record] immediately in an OEA floating window above whatever is on screen.
     * If that clone is already floating, restores and brings it to front.
     */
    fun openFloating(context: Context, requested: OeaHnsStore.CloneRecord): FloatOutcome {
        // Float-from-any-record targeting: with the pocket switch on, a float
        // of the original or of any clone opens THE pocket instance — the
        // account lives there. No swap (switch off, no pocket yet, or the
        // record is the pocket) leaves `record` exactly as requested.
        val record = OeaHnsStore.floatTarget(context, requested)
        // An installed clone is a real app in its own process. OEA cannot mount its
        // views, so it is shown on a private display instead — the same way any other
        // real app is floated. The in-process window below is only for clones that
        // are not installed yet, where the only honest content is the install button.
        if (record.installed && !record.ownApp) {
            // Nothing was ever mounted for this clone, so a host brought up by an
            // earlier attempt must not be left holding a task behind the window.
            OeaHnsFloatHostActivity.release()
            val service = OeaFloatingWindowService.instance()
                ?: return FloatOutcome(
                    false,
                    "Turn on OEA Floating Window so OEA can show ${record.displayLabel} in a window. " +
                        "It is off right now — OEA needs it to reach into an app it does not own."
                )
            val message = OeaLiveWindowManager.start(service, record.installedPackage, record.displayLabel)
            return FloatOutcome(OeaLiveWindowManager.find(record.installedPackage, null) != null, message)
        }

        synchronized(sessions) {
            val existing = sessions.firstOrNull { it.clone.id == record.id }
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

        // OEA's own apps are Views and need an Activity to be built in. Without one
        // the only thing that could be drawn is a stand-in, and a stand-in is not the
        // app — so bring a host up first and mount into it when it is ready.
        if (record.sourcePackage == context.applicationContext.packageName &&
            !OeaHnsFloatHostActivity.alive()
        ) {
            // Bring a host Activity up, then mount into it. If Android refuses to
            // start one, say so — a floating window that reports success and draws
            // nothing is worse than a clear failure.
            var refused: String? = null
            OeaHnsFloatHostActivity.obtain(
                context,
                then = { host -> openFloatingIn(host, record) },
                onUnavailable = {
                    refused = "${record.displayLabel} could not be opened in a floating window. " +
                        "Android would not let OEA start the window host."
                }
            )
            // The callback runs synchronously when the launch is refused outright.
            refused?.let { return FloatOutcome(false, it) }
            return FloatOutcome(true, "Opening ${record.displayLabel} in a floating window.")
        }
        return openFloatingIn(context, record)
    }

    private fun openFloatingIn(context: Context, record: OeaHnsStore.CloneRecord): FloatOutcome {
        synchronized(sessions) {
            val existing = sessions.firstOrNull { it.clone.id == record.id }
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

        val hostPair = resolveOverlayHost(context)
            ?: return FloatOutcome(
                success = false,
                message = "Allow \"Display over other apps\" for OEA once so floating windows can stay above apps.",
                needsOverlayPermission = true
            )

        val (overlayCtx, windowType) = hostPair
        val wm = overlayCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return FloatOutcome(false, "WindowManager is unavailable on this device.")

        // Keep process alive with lightweight foreground service while floating over other apps
        OeaHnsKeepAliveService.sync(overlayCtx.applicationContext, starting = true)

        val metrics = overlayCtx.resources.displayMetrics
        val density = metrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        val slotIndex = synchronized(sessions) { sessions.size }
        val initW = (metrics.widthPixels * 0.78f).toInt().coerceIn(dp(240), metrics.widthPixels - dp(12))
        val initH = (metrics.heightPixels * 0.56f).toInt().coerceIn(dp(260), metrics.heightPixels - dp(48))
        val cascade = dp(18) * slotIndex
        val initX = ((metrics.widthPixels - initW) / 2 + cascade).coerceIn(0, (metrics.widthPixels - initW).coerceAtLeast(0))
        val initY = ((metrics.heightPixels - initH) / 4 + cascade).coerceIn(dp(24), (metrics.heightPixels - initH).coerceAtLeast(0))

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
            record = record,
            hostActivity = OeaHnsFloatHostActivity.companionActivity(),
            onInstallRequested = { clone -> OeaHnsCloneInstall.request(overlayCtx, clone) }
        )

        val windowRoot = object : FrameLayout(overlayCtx) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                val s = sessionRef
                if (s != null) {
                    if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                        setWindowKeyboardFocus(s, false)
                        return false
                    }
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN && !s.focusedForTyping) {
                        setWindowKeyboardFocus(s, true)
                    }
                }
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xF5121A2B.toInt(), 0xF20B101C.toInt())
            ).apply {
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), 0x775BA8FF)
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
            setPadding(dp(10), dp(6), dp(6), dp(6))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF1A253D.toInt(), 0xDD131C30.toInt())
            )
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
        titleBar.addView(appIconView, LinearLayout.LayoutParams(dp(22), dp(22)))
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
                controller.goBack()
            },
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(4) }
        )
        // There is no reload button. A clone is a real app, not a page: reloading
        // is a browser concept, and the button used to sit next to a URL bar.

        // Expand full-screen in H&S Host
        titleBar.addView(
            smallHeaderBtn(R.drawable.oic_open_in_full, "Expand full screen") {
                val s = sessionRef ?: return@smallHeaderBtn
                closeSession(overlayCtx.applicationContext, s)
                OeaHnsHostActivity.open(overlayCtx.applicationContext, record.id)
            },
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(4) }
        )

        // Minimise to bubble
        titleBar.addView(
            smallHeaderBtn(R.drawable.oic_expand_more, "Minimise to bubble") {
                sessionRef?.let { minimiseSession(it) }
            },
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(4) }
        )

        // Close window
        titleBar.addView(
            smallHeaderBtn(R.drawable.oic_close, "Close floating window") {
                sessionRef?.let { closeSession(overlayCtx.applicationContext, it) }
            },
            LinearLayout.LayoutParams(dp(28), dp(28))
        )

        stack.addView(titleBar, LinearLayout.LayoutParams(-1, dp(40)))
        stack.addView(controller.rootView, LinearLayout.LayoutParams(-1, 0, 1f))
        windowRoot.addView(stack, FrameLayout.LayoutParams(-1, -1))

        // Corner resize grip
        val resizeHandle = FrameLayout(overlayCtx).apply {
            val grip = View(overlayCtx).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(4).toFloat()
                    setColor(0x997AB8FF.toInt())
                }
            }
            addView(grip, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(5)
                bottomMargin = dp(5)
            })
            contentDescription = "Drag to resize window"
        }
        windowRoot.addView(resizeHandle, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.BOTTOM or Gravity.END))

        val winParams = WindowManager.LayoutParams(
            initW,
            initH,
            windowType,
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

        // Minimised floating bubble
        val bubbleSize = dp(52)
        val bubbleRoot = FrameLayout(overlayCtx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xEE162238.toInt())
                setStroke(dp(2), 0xFF5BA8FF.toInt())
            }
            elevation = dp(10).toFloat()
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
            addView(bubbleIcon, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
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
            clone = record,
            windowView = windowRoot,
            windowParams = winParams,
            bubbleView = bubbleRoot,
            bubbleParams = bubbleParams,
            controller = controller,
            wm = wm
        ).also { it.focusedForTyping = true }
        sessionRef = created

        installDragTouch(overlayCtx, titleBar, created)
        installResizeTouch(overlayCtx, resizeHandle, created)
        installBubbleTouch(overlayCtx, bubbleRoot, created)

        return try {
            wm.addView(windowRoot, winParams)
            wm.addView(bubbleRoot, bubbleParams)
            synchronized(sessions) { sessions += created }
            OeaHnsKeepAliveService.sync(overlayCtx.applicationContext)
            FloatOutcome(true, "Opened ${record.displayLabel} in OEA floating window.")
        } catch (t: Throwable) {
            controller.destroy()
            OeaHnsKeepAliveService.sync(overlayCtx.applicationContext)
            FloatOutcome(false, "Could not attach floating window: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun setWindowKeyboardFocus(session: FloatingSession, focusable: Boolean) {
        if (session.focusedForTyping == focusable) return
        session.focusedForTyping = focusable
        val p = session.windowParams
        p.flags = if (focusable) {
            p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        runCatching { session.wm.updateViewLayout(session.windowView, p) }
    }

    fun minimiseSession(session: FloatingSession) {
        if (session.minimised) return
        session.minimised = true
        setWindowKeyboardFocus(session, false)
        session.windowView.visibility = View.GONE
        session.bubbleView.visibility = View.VISIBLE
    }

    fun restoreSession(session: FloatingSession) {
        if (!session.minimised) return
        session.minimised = false
        session.bubbleView.visibility = View.GONE
        session.windowView.visibility = View.VISIBLE
        setWindowKeyboardFocus(session, true)
    }

    fun closeSession(context: Context, session: FloatingSession) {
        val removed = synchronized(sessions) { sessions.remove(session) }
        if (!removed) return
        runCatching { session.wm.removeView(session.windowView) }
        runCatching { session.wm.removeView(session.bubbleView) }
        runCatching { session.controller.destroy() }
        OeaHnsKeepAliveService.sync(context.applicationContext)
        // The host exists only for the windows; with the last one gone it would
        // otherwise sit in its own task for as long as OEA runs.
        if (synchronized(sessions) { sessions.isEmpty() }) OeaHnsFloatHostActivity.release()
    }

    fun closeAll(context: Context) {
        val snapshot = synchronized(sessions) {
            val copy = sessions.toList()
            sessions.clear()
            copy
        }
        snapshot.forEach { s ->
            runCatching { s.wm.removeView(s.windowView) }
            runCatching { s.wm.removeView(s.bubbleView) }
            runCatching { s.controller.destroy() }
        }
        OeaHnsKeepAliveService.sync(context.applicationContext)
        OeaHnsFloatHostActivity.release()
    }

    private fun installDragTouch(ctx: Context, handle: View, session: FloatingSession) {
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var origX = 0
        var origY = 0
        var dragging = false
        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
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
                    dragging = false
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
                    downX = ev.rawX
                    downY = ev.rawY
                    origW = session.windowParams.width
                    origH = session.windowParams.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val m = ctx.resources.displayMetrics
                    val minW = dp(ctx, 220)
                    val minH = dp(ctx, 240)
                    val maxW = (m.widthPixels - session.windowParams.x).coerceAtLeast(minW)
                    val maxH = (m.heightPixels - session.windowParams.y).coerceAtLeast(minH)
                    session.windowParams.width = (origW + (ev.rawX - downX)).toInt().coerceIn(minW, maxW)
                    session.windowParams.height = (origH + (ev.rawY - downY)).toInt().coerceIn(minH, maxH)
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
        var origX = 0
        var origY = 0
        var moved = false
        bubble.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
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
                        session.bubbleParams.x = (origX + dx).toInt().coerceIn(0, (m.widthPixels - session.bubbleParams.width).coerceAtLeast(0))
                        session.bubbleParams.y = (origY + dy).toInt().coerceIn(0, (m.heightPixels - session.bubbleParams.height).coerceAtLeast(0))
                        runCatching { session.wm.updateViewLayout(session.bubbleView, session.bubbleParams) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        restoreSession(session)
                    } else {
                        val m = ctx.resources.displayMetrics
                        val snapRight = session.bubbleParams.x + session.bubbleParams.width / 2 >= m.widthPixels / 2
                        session.bubbleParams.x = if (snapRight) (m.widthPixels - session.bubbleParams.width - dp(ctx, 6)).coerceAtLeast(0) else dp(ctx, 6)
                        runCatching { session.wm.updateViewLayout(session.bubbleView, session.bubbleParams) }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
