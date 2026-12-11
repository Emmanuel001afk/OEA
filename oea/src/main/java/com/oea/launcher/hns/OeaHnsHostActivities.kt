package com.oea.launcher.hns

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.oea.launcher.R
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.icons.OeaIconController
import com.oea.launcher.multitask.OeaFloatingWindowService
import com.oea.launcher.multitask.projection.OeaLiveWindowManager
import com.oea.launcher.multitask.projection.OeaLiveWindowSession
import com.oea.launcher.ui.OeaInsets
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaTheme

/**
 * Full-screen runner for a single H&S cloned app (opened when the user taps a
 * clone inside H&S or taps a dual-app icon on OEA Home / Drawer).
 *
 * Includes a compact top bar with Back, Reload, Desktop/Companion toggle,
 * Pop-into-Floating-Window, and Split-Screen-with-Another-App.
 */
class OeaHnsHostActivity : Activity() {

    private var controller: OeaHnsRuntime.SessionController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ok = OeaFaultShield.guard("hns:host:create") {
            val palette = OeaTheme.resolve(this)
            OeaInsets.edgeToEdge(window, lightBars = !palette.dark)
            val cloneId = intent.getStringExtra(EXTRA_CLONE_ID)
            val record = OeaHnsStore.byId(this, cloneId)
            if (record == null) {
                finish()
                return@guard
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
                    ) {
                        if (controller?.goBack() != true) finish()
                    }
                }
            }
            setContentView(buildUi(record, palette))
        }
        if (!ok) finish()
    }

    private fun buildUi(record: OeaHnsStore.CloneRecord, palette: OeaPalette): View {
        val kit = OeaKit(this, palette)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(palette.card)
            setPadding(kit.dp(10), kit.dp(8), kit.dp(10), kit.dp(8))
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = OeaInsets.bars(insets)
            bar.setPadding(kit.dp(10) + bars[0], kit.dp(8) + bars[1], kit.dp(10) + bars[2], kit.dp(8))
            v.setPadding(0, 0, 0, bars[3] + OeaInsets.ime(insets))
            insets
        }

        val mounted = OeaHnsRuntime.mount(
            baseContext = this,
            record = record,
            hostActivity = this,
            onInstallRequested = { clone -> OeaHnsCloneInstall.request(this, clone) }
        )
        controller = mounted

        bar.addView(
            kit.circleIconButton(R.drawable.oic_arrow_back, "Back", palette.cardHigh, palette.text) {
                if (!mounted.goBack()) finish()
            },
            LinearLayout.LayoutParams(kit.dp(36), kit.dp(36)).apply { marginEnd = kit.dp(8) }
        )

        val iconView = ImageView(this).apply {
            val icons = OeaIconController.shared(applicationContext)
            val d = icons.peek(record.sourcePackage, record.sourceClass.ifBlank { null })
            if (d != null) setImageDrawable(d) else {
                setImageDrawable(icons.placeholder())
                icons.request(record.sourcePackage, record.sourceClass.ifBlank { null }) { ready ->
                    post { setImageDrawable(ready) }
                }
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        bar.addView(iconView, LinearLayout.LayoutParams(kit.dp(24), kit.dp(24)).apply { marginEnd = kit.dp(8) })

        bar.addView(
            TextView(this).apply {
                text = record.displayLabel
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.text)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )

        // Pop out into OEA Floating Window
        bar.addView(
            kit.circleIconButton(R.drawable.oic_select_window, "Float over other apps", palette.cardHigh, palette.text) {
                val res = OeaHnsFloatManager.openFloating(this, record)
                if (res.needsOverlayPermission) {
                    kit.confirm(
                        "Display over other apps",
                        "Allow OEA to draw over other apps once so ${record.displayLabel} can float anywhere on your phone.",
                        "Allow"
                    ) { OeaHnsFloatManager.openOverlayPermissionSetup(this) }
                } else if (res.success) {
                    finish()
                } else {
                    android.widget.Toast.makeText(this, res.message, android.widget.Toast.LENGTH_LONG).show()
                }
            },
            LinearLayout.LayoutParams(kit.dp(36), kit.dp(36)).apply { marginEnd = kit.dp(6) }
        )

        // More options (install clone, close)
        bar.addView(
            kit.circleIconButton(R.drawable.oic_more_vert, "Clone options", palette.cardHigh, palette.text) {
                kit.sheet(record.displayLabel, "H&S Clone") { panel, dialog ->
                    val g = kit.group(panel)
                    val latest = OeaHnsStore.byId(this, record.id) ?: record
                    if (!latest.installed && !latest.virtual) {
                        kit.row(
                            g,
                            R.drawable.oic_check_circle_fill,
                            "Install ${latest.displayLabel}",
                            "Patches, signs and installs the real clone so OEA can float it"
                        ) {
                            dialog.dismiss()
                            OeaHnsCloneInstall.request(this, latest)
                        }
                    }
                    kit.row(g, R.drawable.oic_close, "Close ${record.displayLabel}", "Exit back to Home") {
                        dialog.dismiss()
                        finish()
                    }
                }
            },
            LinearLayout.LayoutParams(kit.dp(36), kit.dp(36))
        )

        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        root.addView(
            View(this).apply { setBackgroundColor(palette.stroke) },
            LinearLayout.LayoutParams(-1, kit.dp(1).coerceAtLeast(1))
        )
        root.addView(mounted.rootView, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (controller?.goBack() == true) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        controller?.destroy()
        controller = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CLONE_ID = "clone_id"

        fun intent(context: Context, cloneId: String): Intent =
            Intent(context, OeaHnsHostActivity::class.java)
                .putExtra(EXTRA_CLONE_ID, cloneId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun open(context: Context, cloneId: String) {
            runCatching { context.startActivity(intent(context, cloneId)) }
        }
    }
}

/**
 * OEA's own native Split-Screen Host (`OeaHnsSplitActivity`).
 *
 * Works 100% inside OEA on phones where Android's native split-screen is disabled
 * by the OEM or Android Go! Places two H&S / OEA apps top-and-bottom in portrait
 * (or side-by-side in landscape) with a live draggable resize divider, Swap button,
 * per-pane Back/Reload, and Pop-to-Float!
 */
@SuppressLint("ClickableViewAccessibility")
class OeaHnsSplitActivity : Activity() {

    private var topController: OeaHnsRuntime.SessionController? = null
    private var bottomController: OeaHnsRuntime.SessionController? = null
    /**
     * Live windows showing an installed clone inside a pane.
     *
     * A clone is a real app, so the pane hosts it on a display OEA owns rather than
     * mounting its views — OEA cannot mount another app's views, and a pane that
     * pretended otherwise showed the notice instead of the app.
     */
    private val paneSessions = ArrayList<OeaLiveWindowSession?>()
    private var splitRatio: Float = 0.50f
    private var topId: String = ""
    private var bottomId: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ok = OeaFaultShield.guard("hns:split:create") {
            topId = savedInstanceState?.getString(STATE_TOP, null)
                ?: intent.getStringExtra(EXTRA_TOP_CLONE_ID).orEmpty()
            bottomId = savedInstanceState?.getString(STATE_BOTTOM, null)
                ?: intent.getStringExtra(EXTRA_BOTTOM_CLONE_ID).orEmpty()
            splitRatio = savedInstanceState?.getFloat(STATE_RATIO, 0.50f) ?: 0.50f
            renderSplit()
        }
        if (!ok) finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        topId = intent.getStringExtra(EXTRA_TOP_CLONE_ID).orEmpty()
        bottomId = intent.getStringExtra(EXTRA_BOTTOM_CLONE_ID).orEmpty()
        renderSplit()
    }

    private fun renderSplit() {
        topController?.destroy()
        bottomController?.destroy()
        topController = null
        bottomController = null
        // A re-render (a swap, a resize, a new intent) must not leave the previous
        // pane windows running with nothing attached to them.
        paneSessions.forEach { session -> session?.let { OeaLiveWindowManager.stop(it) } }
        paneSessions.clear()

        val topRec = OeaHnsStore.byId(this, topId)
        val botRec = OeaHnsStore.byId(this, bottomId)
        if (topRec == null || botRec == null) {
            finish()
            return
        }

        val palette = OeaTheme.resolve(this)
        OeaInsets.edgeToEdge(window, lightBars = !palette.dark)
        val kit = OeaKit(this, palette)
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        val root = LinearLayout(this).apply {
            orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = OeaInsets.bars(insets)
            v.setPadding(b[0], b[1], b[2], b[3] + OeaInsets.ime(insets))
            insets
        }

        val c1 = OeaHnsRuntime.mount(
            baseContext = this,
            record = topRec,
            hostActivity = this,
            onInstallRequested = { clone -> OeaHnsCloneInstall.request(this, clone) }
        )
        val c2 = OeaHnsRuntime.mount(
            baseContext = this,
            record = botRec,
            hostActivity = this,
            onInstallRequested = { clone -> OeaHnsCloneInstall.request(this, clone) }
        )
        topController = c1
        bottomController = c2

        val paneA = buildPane(kit, palette, topRec, c1, onClosePane = {
            // Closing one pane promotes the other to full-screen!
            val keep = bottomId
            finish()
            OeaHnsHostActivity.open(this, keep)
        })
        val paneB = buildPane(kit, palette, botRec, c2, onClosePane = {
            val keep = topId
            finish()
            OeaHnsHostActivity.open(this, keep)
        })

        // Draggable divider with Swap pill
        val divider = FrameLayout(this).apply {
            setBackgroundColor(palette.cardHigh)
            val handle = LinearLayout(this@OeaHnsSplitActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = kit.dp(10).toFloat()
                    setColor(palette.card)
                    setStroke(kit.dp(1), palette.stroke)
                }
                setPadding(kit.dp(10), kit.dp(2), kit.dp(10), kit.dp(2))
                addView(
                    TextView(this@OeaHnsSplitActivity).apply {
                        text = "⇅ Swap"
                        textSize = 11f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(palette.textSecondary)
                        setOnClickListener {
                            val tmp = topId
                            topId = bottomId
                            bottomId = tmp
                            renderSplit()
                        }
                    }
                )
            }
            addView(handle, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }

        fun applyWeights(ratio: Float) {
            val clamped = ratio.coerceIn(0.20f, 0.80f)
            splitRatio = clamped
            paneA.layoutParams = if (landscape) {
                LinearLayout.LayoutParams(0, -1, clamped)
            } else {
                LinearLayout.LayoutParams(-1, 0, clamped)
            }
            paneB.layoutParams = if (landscape) {
                LinearLayout.LayoutParams(0, -1, 1f - clamped)
            } else {
                LinearLayout.LayoutParams(-1, 0, 1f - clamped)
            }
            root.requestLayout()
        }

        divider.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                val total = (if (landscape) root.width else root.height).coerceAtLeast(1)
                val pos = if (landscape) (ev.rawX - root.paddingLeft) else (ev.rawY - root.paddingTop)
                applyWeights(pos / total.toFloat())
                true
            } else {
                true
            }
        }

        root.addView(paneA)
        root.addView(
            divider,
            if (landscape) LinearLayout.LayoutParams(kit.dp(26), -1) else LinearLayout.LayoutParams(-1, kit.dp(26))
        )
        root.addView(paneB)
        applyWeights(splitRatio)
        setContentView(root)
    }

    private fun buildPane(
        kit: OeaKit,
        palette: OeaPalette,
        record: OeaHnsStore.CloneRecord,
        ctrl: OeaHnsRuntime.SessionController,
        onClosePane: () -> Unit
    ): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
        }
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(palette.card)
            setPadding(kit.dp(8), kit.dp(4), kit.dp(6), kit.dp(4))
        }
        val icon = ImageView(this).apply {
            val icons = OeaIconController.shared(applicationContext)
            val d = icons.peek(record.sourcePackage, record.sourceClass.ifBlank { null })
            if (d != null) setImageDrawable(d) else {
                setImageDrawable(icons.placeholder())
                icons.request(record.sourcePackage, record.sourceClass.ifBlank { null }) { ready ->
                    post { setImageDrawable(ready) }
                }
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        strip.addView(icon, LinearLayout.LayoutParams(kit.dp(18), kit.dp(18)).apply { marginEnd = kit.dp(6) })
        strip.addView(
            TextView(this).apply {
                text = record.displayLabel
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.text)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        strip.addView(
            kit.circleIconButton(R.drawable.oic_arrow_back, "Back in ${record.displayLabel}", palette.cardHigh, palette.text) {
                ctrl.goBack()
            },
            LinearLayout.LayoutParams(kit.dp(28), kit.dp(28)).apply { marginEnd = kit.dp(4) }
        )
        strip.addView(
            kit.circleIconButton(R.drawable.oic_select_window, "Pop ${record.displayLabel} into floating window", palette.cardHigh, palette.text) {
                val out = OeaHnsFloatManager.openFloating(this, record)
                if (out.needsOverlayPermission) {
                    OeaHnsFloatManager.openOverlayPermissionSetup(this)
                } else if (out.success) {
                    onClosePane()
                }
            },
            LinearLayout.LayoutParams(kit.dp(28), kit.dp(28)).apply { marginEnd = kit.dp(4) }
        )
        strip.addView(
            kit.circleIconButton(R.drawable.oic_close, "Close ${record.displayLabel} pane", palette.cardHigh, palette.text) {
                onClosePane()
            },
            LinearLayout.LayoutParams(kit.dp(28), kit.dp(28))
        )

        box.addView(strip, LinearLayout.LayoutParams(-1, kit.dp(34)))

        // An installed clone is a separate app: its views are not OEA's to mount, so
        // the runtime hands back a notice. This pane is where that notice was a dead
        // end — the split screen showed two honest sentences and neither app.
        //
        // OEA's own live-window machinery already knows how to show a foreign app in
        // a rectangle OEA owns, which is exactly what half a split screen is. The
        // pane is filled after layout, when its pixel size is known, and the session
        // renders into it for as long as the split is open.
        if (OeaHnsRuntime.howToShow(record) == OeaHnsRuntime.Hosted.LIVE_WINDOW) {
            val paneHost = FrameLayout(this)
            box.addView(paneHost, LinearLayout.LayoutParams(-1, 0, 1f))
            paneHost.post {
                val service = OeaFloatingWindowService.instance()
                if (service == null) {
                    // No service to host a display. Say the real reason instead of
                    // Leaving a blank rectangle where an app should be.
                    paneHost.addView(
                        OeaHnsRuntime.mount(
                            baseContext = this,
                            record = record,
                            hostActivity = this,
                            onInstallRequested = null
                        ).rootView,
                        FrameLayout.LayoutParams(-1, -1)
                    )
                    return@post
                }
                if (paneHost.width <= 0 || paneHost.height <= 0) return@post
                val session = OeaLiveWindowManager.startInPane(
                    service = service,
                    parent = paneHost,
                    width = paneHost.width,
                    height = paneHost.height,
                    packageName = record.installedPackage,
                    appLabel = record.displayLabel
                )
                paneSessions.add(session)
                if (session == null) {
                    paneHost.addView(
                        TextView(this).apply {
                            text = OeaLiveWindowManager.message
                            textSize = 13f
                            setTextColor(palette.textSecondary)
                            gravity = Gravity.CENTER
                            setPadding(kit.dp(20), kit.dp(20), kit.dp(20), kit.dp(20))
                        },
                        FrameLayout.LayoutParams(-1, -1)
                    )
                }
            }
            return box
        }

        box.addView(ctrl.rootView, LinearLayout.LayoutParams(-1, 0, 1f))
        return box
    }


    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_TOP, topId)
        outState.putString(STATE_BOTTOM, bottomId)
        outState.putFloat(STATE_RATIO, splitRatio)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (bottomController?.goBack() == true) return
        if (topController?.goBack() == true) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        topController?.destroy()
        bottomController?.destroy()
        topController = null
        bottomController = null
        // Closing the split closes the apps it was showing.
        paneSessions.forEach { session -> session?.let { OeaLiveWindowManager.stop(it) } }
        paneSessions.clear()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TOP_CLONE_ID = "top_clone_id"
        const val EXTRA_BOTTOM_CLONE_ID = "bottom_clone_id"
        private const val STATE_TOP = "state_top"
        private const val STATE_BOTTOM = "state_bottom"
        private const val STATE_RATIO = "state_ratio"

        fun open(context: Context, firstCloneId: String, secondCloneId: String) {
            val intent = Intent(context, OeaHnsSplitActivity::class.java)
                .putExtra(EXTRA_TOP_CLONE_ID, firstCloneId)
                .putExtra(EXTRA_BOTTOM_CLONE_ID, secondCloneId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }
    }
}
