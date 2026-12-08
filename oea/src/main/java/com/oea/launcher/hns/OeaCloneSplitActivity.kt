package com.oea.launcher.hns

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.oea.launcher.R
import com.oea.launcher.multitask.OeaFloatingWindowService
import com.oea.launcher.multitask.projection.OeaLiveWindowManager
import com.oea.launcher.multitask.projection.OeaLiveWindowSession
import com.oea.launcher.ui.OeaAppKit
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.fault.OeaFaultShield

/**
 * Two real apps, side by side, in one screen.
 *
 * OEA's own apps do not need this: their Views are OEA's, so [OeaHnsSplitActivity]
 * can mount two of them directly and they behave exactly as they do full screen.
 *
 * Everything else is a separate process, and there is no way to put another app's
 * View inside OEA's window. What Android does offer is a display OEA owns: each half
 * of this screen is a private virtual display, the clone is launched onto it, and
 * the frames are drawn here. Touch is translated from pane coordinates to display
 * coordinates and injected through the accessibility service — the same path the
 * floating live windows already use, which is why it is trusted here.
 *
 * If either clone is not installed, this says so instead of drawing a browser, a
 * placeholder, or half a screen of nothing.
 */
class OeaCloneSplitActivity : Activity() {

    private var top: OeaLiveWindowSession? = null
    private var bottom: OeaLiveWindowSession? = null
    private var ratio = 0.5f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OeaFaultShield.guard("hns:clone-split:create") {
            ratio = savedInstanceState?.getFloat(STATE_RATIO, 0.5f) ?: 0.5f
            build()
        }
    }

    override fun onDestroy() {
        top?.let { OeaLiveWindowManager.stop(it) }
        bottom?.let { OeaLiveWindowManager.stop(it) }
        top = null
        bottom = null
        super.onDestroy()
    }

    private fun build() {
        val palette = OeaTheme.resolve(this)
        val kit = OeaAppKit(this, palette)
        val service = OeaFloatingWindowService.instance()
        val first = OeaHnsStore.byId(this, intent.getStringExtra(EXTRA_FIRST).orEmpty())
        val second = OeaHnsStore.byId(this, intent.getStringExtra(EXTRA_SECOND).orEmpty())

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
        }

        val bar = kit.appBar("Split Screen", "Two clones, one screen", onBack = { finish() })
        root.addView(bar.root, LinearLayout.LayoutParams(-1, -2))

        val problem = when {
            service == null -> "Turn on OEA Assistant so OEA can reach into an app it does not own."
            first == null || second == null -> "Those clones no longer exist in H&S."
            !first.installed || !second.installed ->
                "Both apps have to be installed clones first. Float each one once so OEA can clone it."
            else -> null
        }
        if (problem != null) {
            root.addView(
                kit.text(problem, 15f, palette.textSecondary).apply {
                    setPadding(kit.dp(20), kit.dp(24), kit.dp(20), kit.dp(24))
                },
                LinearLayout.LayoutParams(-1, -2)
            )
            setContentView(root)
            return
        }

        val stage = FrameLayout(this).apply { setBackgroundColor(palette.background) }
        root.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))

        val divider = View(this).apply {
            setBackgroundColor(palette.cardHigh)
        }
        val dividerParams = LinearLayout.LayoutParams(-1, kit.dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // Panes are stacked top/bottom; the divider's position is the ratio.
        val topPane = FrameLayout(this).apply {
            setBackgroundColor(0xFF050A14.toInt())
            clipChildren = true
        }
        val bottomPane = FrameLayout(this).apply {
            setBackgroundColor(0xFF050A14.toInt())
            clipChildren = true
        }
        root.addView(topPane, LinearLayout.LayoutParams(-1, 0, 1f - ratio))
        root.addView(divider, dividerParams)
        root.addView(bottomPane, LinearLayout.LayoutParams(-1, 0, ratio))

        setContentView(root)

        // The panes need real sizes before a display can be shaped to them.
        topPane.post {
            val h = topPane.height
            if (h <= 0) return@post
            val s = service ?: return@post
            top = OeaLiveWindowManager.startInPane(
                s, topPane, topPane.width, h, first!!.installedPackage, first.displayLabel
            )
            bottom = OeaLiveWindowManager.startInPane(
                s, bottomPane, bottomPane.width, bottomPane.height, second!!.installedPackage, second.displayLabel
            )
            if (top == null || bottom == null) {
                kitToast(kit, OeaLiveWindowManager.message.ifBlank { "The split could not start." })
            }
        }

        var downY = 0f
        var downRatio = ratio
        divider.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    downRatio = ratio
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val stageHeight = stage.height.toFloat()
                    if (stageHeight > 0) {
                        ratio = (downRatio + (event.rawY - downY) / stageHeight).coerceIn(0.2f, 0.8f)
                        (topPane.layoutParams as LinearLayout.LayoutParams).weight = 1f - ratio
                        (bottomPane.layoutParams as LinearLayout.LayoutParams).weight = ratio
                        topPane.requestLayout()
                        bottomPane.requestLayout()
                    }
                    true
                }
                else -> true
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putFloat(STATE_RATIO, ratio)
        super.onSaveInstanceState(outState)
    }

    private fun kitToast(kit: OeaAppKit, message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
    }

    companion object {
        const val EXTRA_FIRST = "com.oea.launcher.hns.SPLIT_FIRST"
        const val EXTRA_SECOND = "com.oea.launcher.hns.SPLIT_SECOND"
        private const val STATE_RATIO = "split_ratio"

        fun open(context: android.content.Context, firstCloneId: String, secondCloneId: String) {
            val intent = android.content.Intent(context, OeaCloneSplitActivity::class.java)
                .putExtra(EXTRA_FIRST, firstCloneId)
                .putExtra(EXTRA_SECOND, secondCloneId)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }
    }
}
