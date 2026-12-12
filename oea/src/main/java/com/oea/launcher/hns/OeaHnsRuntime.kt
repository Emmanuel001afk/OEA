package com.oea.launcher.hns

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.oea.launcher.R
import com.oea.launcher.miniapps.OeaMiniApps
import com.oea.launcher.multitask.OeaMultitaskTarget
import com.oea.launcher.pocket.PocketMounted
import com.oea.launcher.pocket.PocketSession
import com.oea.launcher.pocket.PocketStore
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType

/**
 * Mounts Pocket apps and OEA's own mini-app Views for Float, Split and Pocket's
 * full-screen host. Real installed clones never enter this runtime: Android
 * launches them directly in their own process.
 */
object OeaHnsRuntime {
    interface SessionController {
        val rootView: View
        val title: String
        fun goBack(): Boolean
        fun onHostPause() {}
        fun onHostStop() {}
        fun onHostStart() {}
        fun onHostResume() {}
        fun onConfigurationChanged(newConfig: Configuration) {}
        fun destroy()
    }

    private interface InnerMount {
        val view: View
        fun goBack(): Boolean = false
        fun onHostPause() {}
        fun onHostStop() {}
        fun onHostStart() {}
        fun onHostResume() {}
        fun onConfigurationChanged(newConfig: Configuration) {}
        fun destroy() {}
    }

    fun mount(
        baseContext: Context,
        target: OeaMultitaskTarget,
        hostActivity: Activity? = null,
        hostActivityProvider: (() -> Activity?)? = null,
        onRequestClose: () -> Unit = {},
        onRequestBackground: () -> Unit = onRequestClose
    ): SessionController {
        val appCtx = baseContext.applicationContext
        val themedCtx = ContextThemeWrapper(baseContext, R.style.OeaTheme)
        val palette = OeaTheme.resolve(appCtx)
        val container = FrameLayout(themedCtx).apply {
            setBackgroundColor(palette.background)
            clipChildren = true
        }
        val mounted = when (target.kind) {
            OeaMultitaskTarget.Kind.OEA_VIEW -> mountOea(themedCtx, palette, target, hostActivity)
            OeaMultitaskTarget.Kind.POCKET -> {
                val record = PocketStore.byId(appCtx, target.id.removePrefix("pocket:"))
                if (record == null) {
                    simpleNotice(themedCtx, palette, "This Pocket entry no longer exists.")
                } else {
                    PocketStore.touchOpened(appCtx, record.id)
                    mountPocketAsync(
                        themedCtx, appCtx, record, palette, hostActivity, hostActivityProvider,
                        onRequestClose, onRequestBackground
                    )
                }
            }
        }
        container.addView(mounted.view, FrameLayout.LayoutParams(-1, -1))
        return object : SessionController {
            override val rootView: View get() = container
            override val title: String get() = target.displayLabel
            override fun goBack(): Boolean = mounted.goBack()
            override fun onHostPause() = mounted.onHostPause()
            override fun onHostStop() = mounted.onHostStop()
            override fun onHostStart() = mounted.onHostStart()
            override fun onHostResume() = mounted.onHostResume()
            override fun onConfigurationChanged(newConfig: Configuration) = mounted.onConfigurationChanged(newConfig)
            override fun destroy() {
                mounted.destroy()
                container.removeAllViews()
            }
        }
    }

    private fun mountOea(
        context: Context,
        palette: OeaPalette,
        target: OeaMultitaskTarget,
        hostActivity: Activity?
    ): InnerMount {
        val mini = OeaMiniApps.all.firstOrNull { it.activity.name == target.sourceClass }
        val host = hostActivity ?: OeaHnsFloatHostActivity.companionActivity()
        if (mini == null || host == null) {
            return simpleNotice(context, palette, "${target.displayLabel} needs its OEA window host before it can open here.")
        }
        val view = OeaMiniApps.build(host, mini.id, OeaKit(host, palette))
        return object : InnerMount { override val view: View = view }
    }

    private fun simpleNotice(context: Context, palette: OeaPalette, message: String): InnerMount {
        val kit = OeaKit(context, palette)
        val view = kit.text(message, 14f, palette.textSecondary).apply {
            gravity = Gravity.CENTER
            val pad = kit.dp(22)
            setPadding(pad, pad, pad, pad)
        }
        return object : InnerMount { override val view: View = view }
    }

    /** Prepares dex/resources off the main thread, then constructs Android UI on it. */
    private fun mountPocketAsync(
        themedCtx: Context,
        appCtx: Context,
        record: PocketStore.PocketRecord,
        palette: OeaPalette,
        hostActivity: Activity?,
        hostActivityProvider: (() -> Activity?)?,
        onRequestClose: () -> Unit,
        onRequestBackground: () -> Unit
    ): InnerMount {
        val kit = OeaKit(themedCtx, palette)
        val container = FrameLayout(themedCtx).apply {
            setBackgroundColor(palette.background)
            clipChildren = true
        }
        var mounted: PocketMounted? = null
        var openHandle: PocketSession.OpenHandle? = null
        var closed = false
        var generation = 0
        var hostStarted = true
        var hostResumed = true

        fun applyHostState(target: PocketMounted) {
            if (!hostStarted) target.onHostStop() else if (!hostResumed) target.onHostPause()
        }

        fun showLoading() {
            container.removeAllViews()
            val loading = LinearLayout(themedCtx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                val pad = kit.dp(20)
                setPadding(pad, pad, pad, pad)
            }
            loading.addView(
                android.widget.ProgressBar(themedCtx).apply { isIndeterminate = true },
                LinearLayout.LayoutParams(kit.dp(36), kit.dp(36)).apply { bottomMargin = kit.dp(12) }
            )
            loading.addView(
                kit.text("Opening ${record.displayLabel}…", 13f, palette.textSecondary).apply { gravity = Gravity.CENTER }
            )
            container.addView(loading, FrameLayout.LayoutParams(-1, -1))
        }

        fun startOpen() {
            if (closed) return
            openHandle?.cancel()
            mounted?.destroy()
            mounted = null
            val myGeneration = ++generation
            showLoading()
            openHandle = PocketSession.openAsync(
                baseContext = themedCtx,
                appCtx = appCtx,
                record = record,
                hostActivity = hostActivity,
                hostActivityProvider = hostActivityProvider,
                onAppClosed = onRequestClose,
                onAppBackground = onRequestBackground
            ) { outcome ->
                if (closed || myGeneration != generation) {
                    (outcome as? PocketSession.Outcome.Ready)?.mounted?.destroy()
                    return@openAsync
                }
                when (outcome) {
                    is PocketSession.Outcome.Ready -> {
                        mounted = outcome.mounted
                        applyHostState(outcome.mounted)
                        container.removeAllViews()
                        container.addView(outcome.mounted.view, FrameLayout.LayoutParams(-1, -1))
                    }
                    is PocketSession.Outcome.Failed -> {
                        mounted?.destroy()
                        mounted = null
                        container.removeAllViews()
                        container.addView(
                            pocketFailure(themedCtx, appCtx, record, palette, outcome.report) {
                                if (!closed && myGeneration == generation) startOpen()
                            }.view,
                            FrameLayout.LayoutParams(-1, -1)
                        )
                    }
                }
            }
        }

        startOpen()
        return object : InnerMount {
            override val view: View get() = container
            override fun goBack(): Boolean = mounted?.goBack() ?: false
            override fun onHostPause() { hostResumed = false; mounted?.onHostPause() }
            override fun onHostStop() { hostStarted = false; hostResumed = false; mounted?.onHostStop() }
            override fun onHostStart() { hostStarted = true; mounted?.onHostStart() }
            override fun onHostResume() { hostResumed = true; hostStarted = true; mounted?.onHostResume() }
            override fun onConfigurationChanged(newConfig: Configuration) = mounted?.onConfigurationChanged(newConfig) ?: Unit
            override fun destroy() {
                closed = true
                generation++
                openHandle?.cancel()
                openHandle = null
                mounted?.destroy()
                mounted = null
            }
        }
    }

    private fun pocketFailure(
        themedCtx: Context,
        appCtx: Context,
        record: PocketStore.PocketRecord,
        palette: OeaPalette,
        report: com.oea.launcher.pocket.CrashReport,
        onRetry: () -> Unit
    ): InnerMount {
        val kit = OeaKit(themedCtx, palette)
        val box = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val pad = kit.dp(20)
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(palette.background)
        }
        box.addView(kit.text("${record.displayLabel} could not open in Pocket", 17f, palette.text, OeaType.medium))
        val stage = report.stage.name.lowercase().replace('_', ' ')
        val reason = report.message.lineSequence().firstOrNull()?.trim().orEmpty().take(180)
            .ifBlank { report.errorClass.substringAfterLast('.') }
        box.addView(
            kit.text(
                "Pocket stopped at $stage: $reason\n\nOEA is still running and your Pocket data was kept.",
                12.5f, palette.textSecondary
            ).apply { setPadding(0, kit.dp(10), 0, kit.dp(16)) }
        )
        box.addView(
            kit.primaryButton("Try again", R.drawable.oic_refresh, onRetry),
            LinearLayout.LayoutParams(-1, kit.dp(44)).apply { bottomMargin = kit.dp(8) }
        )
        box.addView(
            kit.tonalButton("View diagnostic in Stability") {
                com.oea.launcher.OeaSystemToolsActivity.openSection(appCtx, "stability")
            },
            LinearLayout.LayoutParams(-1, kit.dp(42))
        )
        return object : InnerMount { override val view: View = box }
    }
}
