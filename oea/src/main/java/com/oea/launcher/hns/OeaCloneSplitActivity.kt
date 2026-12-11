package com.oea.launcher.hns

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.multitask.OeaFloatingWindowService
import com.oea.launcher.multitask.projection.OeaLiveWindowManager
import com.oea.launcher.multitask.projection.OeaLiveWindowSession
import com.oea.launcher.ui.OeaAppKit
import com.oea.launcher.ui.OeaTheme

/**
 * Two real apps, side by side, in one screen.
 *
 * OEA's own apps do not need this when both halves are OEA's: their Views are OEA's,
 * so [OeaHnsSplitActivity] mounts two of them directly and they behave exactly as they
 * do full screen. Every other pairing — two general apps, or one of each — comes here,
 * because there is no way to put another app's View inside OEA's window.
 *
 * What Android does offer is a display OEA owns. Each half of this screen is a private
 * virtual display; the app is launched onto it and its frames are drawn here. Touch is
 * translated from pane coordinates to display coordinates and injected through the
 * accessibility service — the same path the floating live windows use.
 *
 * The two panes start one after the other, not together, because the launch trampoline
 * is global: two launches at once would race for it and one pane would come up empty.
 * The second starts as soon as the first is no longer starting, successful or not, so a
 * broken first half never blocks the second.
 *
 * An app with no installed clone is not drawn as a browser, a placeholder, or half a
 * screen of nothing. Its pane says what is missing, and the split offers to clone it.
 */
class OeaCloneSplitActivity : Activity() {

    /** One half of a split: what to launch, and where. */
    data class Target(
        val packageName: String,
        val label: String,
        /** Known for OEA's own apps; null lets Android resolve the entry point. */
        val className: String? = null
    )

    private var top: OeaLiveWindowSession? = null
    private var bottom: OeaLiveWindowSession? = null
    private var ratio = 0.5f
    private var topTarget: Target? = null
    private var bottomTarget: Target? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OeaFaultShield.guard("hns:clone-split:create") {
            ratio = savedInstanceState?.getFloat(STATE_RATIO, 0.5f) ?: 0.5f
            topTarget = savedInstanceState?.getString(STATE_TOP)?.let(::readTarget)
                ?: intent.getStringExtra(EXTRA_FIRST)?.let(::readTarget)
            bottomTarget = savedInstanceState?.getString(STATE_BOTTOM)?.let(::readTarget)
                ?: intent.getStringExtra(EXTRA_SECOND)?.let(::readTarget)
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
        val first = topTarget
        val second = bottomTarget

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
        }
        root.addView(
            kit.appBar("Split Screen", "Two apps, one screen", onBack = { finish() }).root,
            LinearLayout.LayoutParams(-1, -2)
        )

        val problem = when {
            first == null || second == null -> "Those apps are no longer available to split."
            OeaFloatingWindowService.instance() == null ->
                "Turn on OEA Floating Window so OEA can reach into an app it does not own."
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

        val topPane = FrameLayout(this).apply { setBackgroundColor(0xFF050A14.toInt()) }
        val bottomPane = FrameLayout(this).apply { setBackgroundColor(0xFF050A14.toInt()) }
        val divider = View(this).apply { setBackgroundColor(palette.cardHigh) }
        root.addView(topPane, LinearLayout.LayoutParams(-1, 0, 1f - ratio))
        root.addView(divider, LinearLayout.LayoutParams(-1, kit.dp(4)))
        root.addView(bottomPane, LinearLayout.LayoutParams(-1, 0, ratio))
        setContentView(root)

        // The panes need real sizes before a display can be shaped to them.
        topPane.post {
            val service = OeaFloatingWindowService.instance() ?: return@post
            if (topPane.height <= 0 || bottomPane.height <= 0) return@post
            val a = first!!
            val b = second!!

            top = OeaLiveWindowManager.startInPane(
                service, topPane, topPane.width, topPane.height,
                a.packageName, a.label, a.className
            )
            if (top == null) {
                kit.note(topPane, paneMessage(a, OeaLiveWindowManager.message))
            }
            // The second half waits for the first launch to finish, then starts
            // whether or not the first one succeeded.
            OeaLiveWindowManager.whenIdle {
                topPane.post {
                    if (isDestroyed) return@post
                    bottom = OeaLiveWindowManager.startInPane(
                        service, bottomPane, bottomPane.width, bottomPane.height,
                        b.packageName, b.label, b.className
                    )
                    if (bottom == null) {
                        kit.note(bottomPane, paneMessage(b, OeaLiveWindowManager.message))
                    }
                }
            }
        }

        wireDivider(divider, topPane, bottomPane)
    }

    /** What a pane says when its app could not be started, in a sentence. */
    private fun paneMessage(target: Target, reason: String): String =
        "${target.label} could not start here. " +
            (reason.ifBlank { "OEA could not put it on a display it owns." })

    private fun wireDivider(divider: View, topPane: FrameLayout, bottomPane: FrameLayout) {
        var downY = 0f
        var downRatio = ratio
        divider.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    downRatio = ratio
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val usable = (topPane.height + bottomPane.height).toFloat()
                    if (usable > 0) {
                        ratio = (downRatio + (event.rawY - downY) / usable).coerceIn(0.2f, 0.8f)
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
        topTarget?.let { outState.putString(STATE_TOP, it.write()) }
        bottomTarget?.let { outState.putString(STATE_BOTTOM, it.write()) }
        super.onSaveInstanceState(outState)
    }

    companion object {
        const val EXTRA_FIRST = "com.oea.launcher.hns.SPLIT_FIRST"
        const val EXTRA_SECOND = "com.oea.launcher.hns.SPLIT_SECOND"
        private const val STATE_RATIO = "split_ratio"
        private const val STATE_TOP = "split_top"
        private const val STATE_BOTTOM = "split_bottom"

        fun open(context: android.content.Context, first: Target, second: Target) {
            val intent = android.content.Intent(context, OeaCloneSplitActivity::class.java)
                .putExtra(EXTRA_FIRST, first.write())
                .putExtra(EXTRA_SECOND, second.write())
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
                .onFailure { OeaFaultShield.note("hns.clone-split.open", it) }
        }
    }
}

/** A [OeaCloneSplitActivity.Target] packed for an intent or a saved instance state. */
private fun OeaCloneSplitActivity.Target.write(): String =
    listOf(packageName, label, className.orEmpty()).joinToString("\u001F")

private fun readTarget(raw: String?): OeaCloneSplitActivity.Target? {
    if (raw.isNullOrBlank()) return null
    val parts = raw.split("\u001F")
    if (parts.isEmpty() || parts[0].isBlank()) return null
    return OeaCloneSplitActivity.Target(
        packageName = parts[0],
        label = parts.getOrElse(1) { parts[0] },
        className = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
    )
}
