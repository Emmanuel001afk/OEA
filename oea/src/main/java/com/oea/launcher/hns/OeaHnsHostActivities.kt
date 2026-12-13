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
import com.oea.launcher.multitask.OeaMultitaskTarget
import com.oea.launcher.pocket.PocketStore
import com.oea.launcher.split.OeaSplitLauncher
import com.oea.launcher.pocket.PocketResultRouter
import com.oea.launcher.pocket.supportsIsolatedPocketSurface
import com.oea.launcher.ui.OeaInsets
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaTheme

/** Full-screen Pocket / native OEA multitasking host. Real clones never use it. */
class OeaHnsHostActivity : Activity() {
    private var controller: OeaHnsRuntime.SessionController? = null
    private var targetId: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ok = OeaFaultShield.guard("hns:pocket-host:create") {
            targetId = savedInstanceState?.getString(STATE_TARGET)
                ?: intent.getStringExtra(EXTRA_TARGET_ID).orEmpty()
            val target = OeaMultitaskTarget.resolve(this, targetId)
            if (target == null) { finish(); return@guard }
            val palette = OeaTheme.resolve(this)
            OeaInsets.edgeToEdge(window, lightBars = !palette.dark)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
                    ) { handleBack() }
                }
            }
            setContentView(buildUi(target, palette))
        }
        if (!ok) finish()
    }

    private fun buildUi(target: OeaMultitaskTarget, palette: OeaPalette): View {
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
            target = target,
            hostActivity = this,
            onRequestClose = { if (!isFinishing) finish() },
            onRequestBackground = { moveTaskToBack(true) }
        )
        controller = mounted
        bar.addView(
            kit.circleIconButton(R.drawable.oic_arrow_back, "Back", palette.cardHigh, palette.text) {
                OeaHnsRuntime.navigateBack(mounted, onUnhandled = { if (!isFinishing) finish() })
            }, LinearLayout.LayoutParams(kit.dp(36), kit.dp(36)).apply { marginEnd = kit.dp(8) }
        )
        val iconView = ImageView(this).apply {
            val icons = OeaIconController.shared(applicationContext)
            val cls = target.sourceClass.ifBlank { null }
            val cached = icons.peek(target.sourcePackage, cls)
            if (cached != null) setImageDrawable(cached) else {
                setImageDrawable(icons.placeholder())
                icons.request(target.sourcePackage, cls) { ready -> post { setImageDrawable(ready) } }
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        bar.addView(iconView, LinearLayout.LayoutParams(kit.dp(24), kit.dp(24)).apply { marginEnd = kit.dp(8) })
        bar.addView(
            TextView(this).apply {
                text = target.displayLabel
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.text)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f)
        )
        bar.addView(
            kit.circleIconButton(R.drawable.oic_select_window, "Float over other apps", palette.cardHigh, palette.text) {
                val result = OeaHnsFloatManager.openFloating(this, target)
                if (result.needsOverlayPermission) {
                    kit.confirm("Display over other apps", "Allow OEA to draw this Pocket window above other apps.", "Allow") {
                        OeaHnsFloatManager.openOverlayPermissionSetup(this)
                    }
                } else if (result.success) finish()
                else android.widget.Toast.makeText(this, result.message, android.widget.Toast.LENGTH_LONG).show()
            }, LinearLayout.LayoutParams(kit.dp(36), kit.dp(36)).apply { marginEnd = kit.dp(6) }
        )
        if (target.pocket) {
            bar.addView(
                kit.circleIconButton(R.drawable.oic_more_vert, "Pocket options", palette.cardHigh, palette.text) {
                    val pocketId = target.id.removePrefix("pocket:")
                    val engineLabel = if (supportsIsolatedPocketSurface()) {
                        "Pocket · isolated UI process"
                    } else {
                        "Pocket · Android 8–12L compatibility renderer"
                    }
                    kit.sheet(target.displayLabel, engineLabel) { panel, dialog ->
                        val group = kit.group(panel)
                        kit.row(group, R.drawable.oic_refresh, "Reset Pocket data & sign out", "Closes this session and clears only this Pocket account") {
                            dialog.dismiss()
                            kit.confirm("Reset ${target.displayLabel}?", "This Pocket's account and isolated files will be erased. The original app and real clones are untouched.", "Reset Pocket", destructive = true) {
                                val app = applicationContext
                                PocketStore.resetData(this@OeaHnsHostActivity, pocketId) { _, message ->
                                    android.widget.Toast.makeText(app, message, android.widget.Toast.LENGTH_LONG).show()
                                }
                                finish()
                            }
                        }
                        kit.row(group, R.drawable.oic_close, "Close ${target.displayLabel}", "Keep its Pocket data for next time") {
                            dialog.dismiss(); finish()
                        }
                    }
                }, LinearLayout.LayoutParams(kit.dp(36), kit.dp(36))
            )
        }
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        root.addView(View(this).apply { setBackgroundColor(palette.stroke) }, LinearLayout.LayoutParams(-1, kit.dp(1).coerceAtLeast(1)))
        root.addView(mounted.rootView, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_TARGET, targetId)
        super.onSaveInstanceState(outState)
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
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
    }
    private fun handleBack() {
        OeaHnsRuntime.navigateBack(controller, onUnhandled = { if (!isFinishing) finish() })
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
    }
    override fun onStart() { super.onStart(); controller?.onHostStart() }
    override fun onResume() { super.onResume(); controller?.onHostResume() }
    override fun onPause() { controller?.onHostPause(); super.onPause() }
    override fun onStop() { controller?.onHostStop(); super.onStop() }
    override fun onDestroy() { controller?.destroy(); controller = null; super.onDestroy() }

    companion object {
        const val EXTRA_TARGET_ID = "pocket_target_id"
        private const val STATE_TARGET = "state_pocket_target"
        fun intent(context: Context, targetId: String): Intent =
            Intent(context, OeaHnsHostActivity::class.java)
                .putExtra(EXTRA_TARGET_ID, targetId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        fun open(context: Context, targetId: String) {
            runCatching { context.startActivity(intent(context, targetId)) }
        }
    }
}

/**
 * OEA's own native Split-Screen Host (`OeaHnsSplitActivity`).
 *
 * Places two Pocket / native OEA apps top-and-bottom in portrait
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
                ?: intent.getStringExtra(EXTRA_TOP_TARGET_ID).orEmpty()
            bottomId = savedInstanceState?.getString(STATE_BOTTOM, null)
                ?: intent.getStringExtra(EXTRA_BOTTOM_TARGET_ID).orEmpty()
            splitRatio = savedInstanceState?.getFloat(STATE_RATIO, 0.50f) ?: 0.50f
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
                    ) {
                        handleBack()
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
        topId = intent.getStringExtra(EXTRA_TOP_TARGET_ID).orEmpty()
        bottomId = intent.getStringExtra(EXTRA_BOTTOM_TARGET_ID).orEmpty()
        renderSplit()
    }

    private fun renderSplit(reuseControllers: Boolean = false) {
        if (!reuseControllers || topController == null || bottomController == null) {
            topController?.destroy()
            bottomController?.destroy()
            topController = null
            bottomController = null
        }
        val topRec = OeaMultitaskTarget.resolve(this, topId)
        val botRec = OeaMultitaskTarget.resolve(this, bottomId)
        if (topRec == null || botRec == null) {
            topController?.destroy()
            bottomController?.destroy()
            topController = null
            bottomController = null
            finish()
            return
        }
        if (topRec.id == botRec.id || OeaSplitLauncher.isDuplicatePlatform(topRec, botRec, packageName)) {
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
            target = topRec,
            hostActivity = this,
            onRequestClose = ::closeTopPane,
            onRequestBackground = { moveTaskToBack(true) }
        )
        val c2 = bottomController ?: OeaHnsRuntime.mount(
            baseContext = this,
            target = botRec,
            hostActivity = this,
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
        record: OeaMultitaskTarget,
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
                OeaHnsRuntime.navigateBack(ctrl, onUnhandled = {}, onTimeout = {})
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

    private fun handleBack() {
        val close = { if (!isFinishing) finish() }
        OeaHnsRuntime.navigateBack(
            bottomController,
            onUnhandled = {
                OeaHnsRuntime.navigateBack(topController, onUnhandled = close, onTimeout = close)
            },
            onTimeout = close
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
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
        const val EXTRA_TOP_TARGET_ID = "top_clone_id"
        const val EXTRA_BOTTOM_TARGET_ID = "bottom_clone_id"
        private const val STATE_TOP = "state_top"
        private const val STATE_BOTTOM = "state_bottom"
        private const val STATE_RATIO = "state_ratio"

        fun open(context: Context, firstTargetId: String, secondTargetId: String) {
            val intent = Intent(context, OeaHnsSplitActivity::class.java)
                .putExtra(EXTRA_TOP_TARGET_ID, firstTargetId)
                .putExtra(EXTRA_BOTTOM_TARGET_ID, secondTargetId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }
    }
}
