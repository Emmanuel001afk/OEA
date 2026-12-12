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
import com.oea.launcher.pocket.PocketResultRouter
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
            onInstallRequested = { clone -> OeaHnsCloneInstall.request(this, clone) },
            onRequestClose = { if (!isFinishing) finish() },
            onRequestBackground = { moveTaskToBack(true) }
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
                kit.sheet(record.displayLabel, if (record.virtual) "Pocket app" else "H&S Clone") { panel, dialog ->
                    val g = kit.group(panel)
                    val latest = OeaHnsStore.byId(this, record.id) ?: record
                    if (!latest.installed && !latest.virtual) {
                        kit.row(
                            g,
                            R.drawable.oic_check_circle_fill,
                            "Install ${latest.displayLabel}",
                            "Patches, signs and installs a separate real clone that Android can launch"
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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        controller?.onConfigurationChanged(newConfig)
        controller?.rootView?.requestLayout()
        controller?.rootView?.requestApplyInsets()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (PocketResultRouter.dispatch(this, requestCode, resultCode, data)) return
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (controller?.goBack() == true) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onStart() {
        super.onStart()
        controller?.onHostStart()
    }

    override fun onResume() {
        super.onResume()
        controller?.onHostResume()
    }

    override fun onPause() {
        controller?.onHostPause()
        super.onPause()
    }

    override fun onStop() {
        controller?.onHostStop()
        super.onStop()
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
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
                    ) {
                        if (bottomController?.goBack() != true && topController?.goBack() != true) finish()
                    }
                }
            }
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

    private fun renderSplit(reuseControllers: Boolean = false) {
        if (!reuseControllers || topController == null || bottomController == null) {
            topController?.destroy()
            bottomController?.destroy()
            topController = null
            bottomController = null
        }
        // Direct intents are normalised here as well as in OeaSplitLauncher:
        // no caller can sneak an installed clone back onto a VirtualDisplay.
        val topRec = OeaHnsStore.byId(this, topId)?.let { OeaHnsStore.floatTarget(this, it) }
        val botRec = OeaHnsStore.byId(this, bottomId)?.let { OeaHnsStore.floatTarget(this, it) }
        if (topRec == null || botRec == null) {
            topController?.destroy()
            bottomController?.destroy()
            topController = null
            bottomController = null
            finish()
            return
        }
        if (topRec.virtual && botRec.virtual && topRec.sourcePackage == botRec.sourcePackage) {
            topController?.destroy()
            bottomController?.destroy()
            topController = null
            bottomController = null
            android.widget.Toast.makeText(
                this,
                "${topRec.displayLabel} has one Pocket instance. Choose a different app for the other pane.",
                android.widget.Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }
        topId = topRec.id
        bottomId = botRec.id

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

        fun closeTopPane() {
            if (isFinishing || isDestroyed) return
            val keep = bottomId
            finish()
            OeaHnsHostActivity.open(this, keep)
        }
        fun closeBottomPane() {
            if (isFinishing || isDestroyed) return
            val keep = topId
            finish()
            OeaHnsHostActivity.open(this, keep)
        }
        val c1 = topController ?: OeaHnsRuntime.mount(
            baseContext = this,
            record = topRec,
            hostActivity = this,
            onInstallRequested = { clone -> OeaHnsCloneInstall.request(this, clone) },
            onRequestClose = ::closeTopPane,
            onRequestBackground = { moveTaskToBack(true) }
        )
        val c2 = bottomController ?: OeaHnsRuntime.mount(
            baseContext = this,
            record = botRec,
            hostActivity = this,
            onInstallRequested = { clone -> OeaHnsCloneInstall.request(this, clone) },
            onRequestClose = ::closeBottomPane,
            onRequestBackground = { moveTaskToBack(true) }
        )
        topController = c1
        bottomController = c2

        val paneA = buildPane(kit, palette, topRec, c1, onClosePane = ::closeTopPane)
        val paneB = buildPane(kit, palette, botRec, c2, onClosePane = ::closeBottomPane)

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
                            // Re-attach the live controllers in opposite slots;
                            // remounting would reset both apps to their launchers.
                            val previousTop = topController
                            topController = bottomController
                            bottomController = previousTop
                            renderSplit(reuseControllers = true)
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
                val location = IntArray(2).also(root::getLocationOnScreen)
                val total = (if (landscape) root.width else root.height).coerceAtLeast(1)
                val pos = if (landscape) ev.rawX - location[0] else ev.rawY - location[1]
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

        // Swap and configuration relayout reuse the live controller. Detach its
        // root from the previous pane before giving it to the new hierarchy.
        (ctrl.rootView.parent as? android.view.ViewGroup)?.removeView(ctrl.rootView)
        box.addView(ctrl.rootView, LinearLayout.LayoutParams(-1, 0, 1f))
        return box
    }


    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // This Activity declares the size/orientation configChanges in the
        // manifest. Keep both Pocket stacks alive and relay the change so
        // AndroidX/Fragment UIs update without returning to their first screen.
        topController?.onConfigurationChanged(newConfig)
        bottomController?.onConfigurationChanged(newConfig)
        renderSplit(reuseControllers = true)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (PocketResultRouter.dispatch(this, requestCode, resultCode, data)) return
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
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

    override fun onStart() {
        super.onStart()
        topController?.onHostStart()
        bottomController?.onHostStart()
    }

    override fun onResume() {
        super.onResume()
        topController?.onHostResume()
        bottomController?.onHostResume()
    }

    override fun onPause() {
        topController?.onHostPause()
        bottomController?.onHostPause()
        super.onPause()
    }

    override fun onStop() {
        topController?.onHostStop()
        bottomController?.onHostStop()
        super.onStop()
    }

    override fun onDestroy() {
        topController?.destroy()
        bottomController?.destroy()
        topController = null
        bottomController = null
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
