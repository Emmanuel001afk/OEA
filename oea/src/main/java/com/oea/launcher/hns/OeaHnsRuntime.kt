package com.oea.launcher.hns

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import com.oea.launcher.R
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.miniapps.OeaMiniApps
import com.oea.launcher.multitask.OeaInstalledAppWindowLauncher
import com.oea.launcher.multitask.OeaMultitaskMode
import com.oea.launcher.multitask.OeaMultitaskTarget
import com.oea.launcher.pocket.CrashReport
import com.oea.launcher.pocket.PocketBackCompletion
import com.oea.launcher.pocket.PocketBackOutcome
import com.oea.launcher.pocket.PocketGuestCompatibility
import com.oea.launcher.pocket.PocketGuestCompatibilityRegistry
import com.oea.launcher.pocket.PocketGuestFailureGuidance
import com.oea.launcher.pocket.PocketMounted
import com.oea.launcher.pocket.PocketSession
import com.oea.launcher.pocket.PocketStore
import com.oea.launcher.pocket.supportsIsolatedPocketSurface
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType

/**
 * Mounts Pocket apps and OEA's own mini-app Views for Float, Split and Pocket's
 * full-screen host. Real installed clones never enter this runtime: Android
 * launches them directly in their own process.
 *
 * Android 13+ phone apps render in a disposable per-Pocket UI process through
 * SurfaceControlViewHost. API 26–32 keep the legacy local renderer solely as a
 * compatibility fallback; it is never described as process-isolated.
 */
object OeaHnsRuntime {
    interface SessionController {
        val rootView: View
        val title: String
        fun goBack(): Boolean
        /** Isolated implementations answer asynchronously; never block Home waiting for a guest. */
        fun requestBack(callback: (Boolean) -> Unit) { callback(goBack()) }
        fun requestBackOutcome(callback: (PocketBackOutcome) -> Unit) {
            requestBack { handled ->
                callback(if (handled) PocketBackOutcome.HANDLED else PocketBackOutcome.UNHANDLED)
            }
        }
        /** Asynchronous for isolated guests; local Views may answer immediately. */
        fun queryTextInput(callback: (Boolean) -> Unit) {
            callback(localTextInputActive(rootView))
        }
        fun releaseTextInput() { rootView.clearFocus() }
        val reportsGuestTouches: Boolean get() = false
        fun setContentTouchListener(listener: ((Int) -> Unit)?) {}
        fun setOverlayInputMode(enabled: Boolean) {}
        fun onOverlayWindowFocus() {}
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
        fun requestBack(callback: (Boolean) -> Unit) { callback(goBack()) }
        fun requestBackOutcome(callback: (PocketBackOutcome) -> Unit) {
            requestBack { handled ->
                callback(if (handled) PocketBackOutcome.HANDLED else PocketBackOutcome.UNHANDLED)
            }
        }
        fun queryTextInput(callback: (Boolean) -> Unit) {
            callback(localTextInputActive(view))
        }
        fun releaseTextInput() { view.clearFocus() }
        val reportsGuestTouches: Boolean get() = false
        fun setContentTouchListener(listener: ((Int) -> Unit)?) {}
        fun setOverlayInputMode(enabled: Boolean) {}
        fun onOverlayWindowFocus() {}
        fun onHostPause() {}
        fun onHostStop() {}
        fun onHostStart() {}
        fun onHostResume() {}
        fun onConfigurationChanged(newConfig: Configuration) {}
        fun destroy() {}
    }

    private fun localTextInputActive(root: View): Boolean {
        val focused = root.findFocus() ?: return false
        if (!focused.hasFocus() || !focused.isEnabled) return false
        val imm = focused.context.getSystemService(InputMethodManager::class.java)
        if (runCatching { imm?.isActive(focused) == true }.getOrDefault(false)) return true
        if (focused.onCheckIsTextEditor() && focused.hasWindowFocus()) {
            // Same missed-start recovery as the isolated guest: an editor that
            // gained focus before its window was focused is never promoted to
            // IMM's served view. restartInput + showSoftInput start the
            // connection now that window focus exists; both no-op in IMM until
            // the view is served, and probes are cadence-bounded by Home.
            runCatching {
                imm?.restartInput(focused)
                imm?.showSoftInput(focused, 0)
            }
            if (runCatching { imm?.isActive(focused) == true }.getOrDefault(false)) return true
        }
        return focused is EditText && focused.onCheckIsTextEditor()
    }

    private val main = Handler(Looper.getMainLooper())
    private const val BACK_TIMEOUT_MS = 1_000L

    /**
     * Back is allowed one outcome. If a remote guest does not answer in time,
     * Home takes [onTimeout] rather than waiting on its UI thread.
     */
    fun navigateBack(
        controller: SessionController?,
        onUnhandled: () -> Unit,
        onTimeout: () -> Unit = onUnhandled
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { navigateBack(controller, onUnhandled, onTimeout) }
            return
        }
        if (controller == null) {
            onUnhandled()
            return
        }
        val completion = PocketBackCompletion()
        var deadline: Runnable? = null
        try {
            controller.requestBackOutcome { outcome ->
                val deliver = {
                    if (completion.complete()) {
                        deadline?.let(main::removeCallbacks)
                        if (outcome == PocketBackOutcome.UNHANDLED) onUnhandled()
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) deliver() else main.post(deliver)
            }
        } catch (error: Throwable) {
            if (completion.complete()) {
                OeaFaultShield.note("pocket:back", error)
                onTimeout()
            }
        }
        if (!completion.isComplete()) {
            // Queue the generic fallback AFTER requestBackOutcome(). The isolated
            // mount's equal 1 s watchdog is therefore first: it publishes the
            // recovery pane and answers RECOVERED instead of closing the host.
            val fallback = Runnable {
                if (completion.complete()) onTimeout()
            }
            deadline = fallback
            main.postDelayed(fallback, BACK_TIMEOUT_MS)
        }
    }

    fun mount(
        baseContext: Context,
        target: OeaMultitaskTarget,
        hostActivity: Activity? = null,
        hostActivityProvider: (() -> Activity?)? = null,
        onRequestClose: () -> Unit = {},
        onRequestBackground: () -> Unit = onRequestClose,
        mode: OeaMultitaskMode = OeaMultitaskMode.FULLSCREEN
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
                    ?.also { PocketStore.reconcileLauncherAsync(appCtx, it) }
                if (record == null) {
                    simpleNotice(themedCtx, palette, "This Pocket entry no longer exists.")
                } else if (PocketStore.isMutationPending(record.id)) {
                    simpleNotice(
                        themedCtx, palette,
                        "${record.displayLabel} is closing and clearing its data. Wait for confirmation before reopening it."
                    )
                } else {
                    PocketStore.touchOpened(appCtx, record.id)
                    if (supportsIsolatedPocketSurface()) {
                        mountPocketIsolated(
                            themedCtx, appCtx, record, palette, hostActivity, hostActivityProvider,
                            onRequestClose, onRequestBackground, mode
                        )
                    } else {
                        mountPocketAsync(
                            themedCtx, appCtx, record, palette, hostActivity, hostActivityProvider,
                            onRequestClose, onRequestBackground, mode
                        )
                    }
                }
            }
        }
        container.addView(mounted.view, FrameLayout.LayoutParams(-1, -1))
        return object : SessionController {
            override val rootView: View get() = container
            override val title: String get() = target.displayLabel
            override fun goBack(): Boolean = mounted.goBack()
            override fun requestBack(callback: (Boolean) -> Unit) = mounted.requestBack(callback)
            override fun requestBackOutcome(callback: (PocketBackOutcome) -> Unit) =
                mounted.requestBackOutcome(callback)
            override fun queryTextInput(callback: (Boolean) -> Unit) = mounted.queryTextInput(callback)
            override fun releaseTextInput() = mounted.releaseTextInput()
            override val reportsGuestTouches: Boolean get() = mounted.reportsGuestTouches
            override fun setContentTouchListener(listener: ((Int) -> Unit)?) =
                mounted.setContentTouchListener(listener)
            override fun setOverlayInputMode(enabled: Boolean) = mounted.setOverlayInputMode(enabled)
            override fun onOverlayWindowFocus() = mounted.onOverlayWindowFocus()
            override fun onHostPause() = mounted.onHostPause()
            override fun onHostStop() = mounted.onHostStop()
            override fun onHostStart() = mounted.onHostStart()
            override fun onHostResume() = mounted.onHostResume()
            override fun onConfigurationChanged(newConfig: Configuration) = mounted.onConfigurationChanged(newConfig)
            override fun destroy() {
                mounted.setContentTouchListener(null)
                mounted.destroy()
                container.removeAllViews()
            }
        }
    }

    @androidx.annotation.RequiresApi(33)
    private fun mountPocketIsolated(
        themedCtx: Context,
        appCtx: Context,
        record: PocketStore.PocketRecord,
        palette: OeaPalette,
        hostActivity: Activity?,
        hostActivityProvider: (() -> Activity?)?,
        onRequestClose: () -> Unit,
        onRequestBackground: () -> Unit,
        mode: OeaMultitaskMode
    ): InnerMount {
        val guest = PocketIsolatedMount(
            themedCtx, appCtx, record, palette, hostActivity, hostActivityProvider,
            onRequestClose, onRequestBackground, mode
        )
        return object : InnerMount {
            override val view: View get() = guest.view
            override fun goBack(): Boolean {
                // Legacy synchronous callers cannot wait on Binder. Route them
                // through the same one-way request and treat it as dispatched.
                guest.requestBack { if (!it) onRequestClose() }
                return true
            }
            override fun requestBack(callback: (Boolean) -> Unit) = guest.requestBack(callback)
            override fun requestBackOutcome(callback: (PocketBackOutcome) -> Unit) =
                guest.requestBackOutcome(callback)
            override fun queryTextInput(callback: (Boolean) -> Unit) = guest.queryTextInput(callback)
            override fun releaseTextInput() = guest.releaseTextInput()
            override val reportsGuestTouches: Boolean get() = true
            override fun setContentTouchListener(listener: ((Int) -> Unit)?) =
                guest.setContentTouchListener(listener)
            override fun setOverlayInputMode(enabled: Boolean) = guest.setOverlayInputMode(enabled)
            override fun onOverlayWindowFocus() = guest.setEmbeddedInputFocus(true)
            override fun onHostPause() = guest.onHostPause()
            override fun onHostStop() = guest.onHostStop()
            override fun onHostStart() = guest.onHostStart()
            override fun onHostResume() = guest.onHostResume()
            override fun onConfigurationChanged(newConfig: Configuration) = guest.onConfigurationChanged(newConfig)
            override fun destroy() = guest.destroy()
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

    /** API 26–32 compatibility renderer: dex off main, Android UI on Home's main. */
    private fun mountPocketAsync(
        themedCtx: Context,
        appCtx: Context,
        record: PocketStore.PocketRecord,
        palette: OeaPalette,
        hostActivity: Activity?,
        hostActivityProvider: (() -> Activity?)?,
        onRequestClose: () -> Unit,
        onRequestBackground: () -> Unit,
        mode: OeaMultitaskMode
    ): InnerMount {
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

        fun startOpen() {
            if (closed) return
            openHandle?.cancel()
            mounted?.destroy()
            mounted = null
            val myGeneration = ++generation
            container.removeAllViews()
            container.addView(
                buildPocketLoading(themedCtx, palette, record.displayLabel, onRequestClose),
                FrameLayout.LayoutParams(-1, -1)
            )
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
                            buildPocketFailure(
                                themedCtx, appCtx, record, palette, outcome.report,
                                onRetry = { if (!closed && myGeneration == generation) startOpen() },
                                onClose = onRequestClose,
                                isolated = false,
                                mode = mode
                            ),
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
}

/** Home-owned loading UI remains interactive even if the guest never answers. */
internal fun buildPocketLoading(
    context: Context,
    palette: OeaPalette,
    label: String,
    onCancel: () -> Unit,
    status: String? = null
): View {
    val kit = OeaKit(context, palette)
    return LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        val pad = kit.dp(20)
        setPadding(pad, pad, pad, pad)
        addView(
            android.widget.ProgressBar(context).apply { isIndeterminate = true },
            LinearLayout.LayoutParams(kit.dp(36), kit.dp(36)).apply { bottomMargin = kit.dp(12) }
        )
        addView(
            kit.text(status ?: "Opening $label…", 13f, palette.textSecondary).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = kit.dp(14) }
        )
        addView(
            kit.tonalButton("Cancel", R.drawable.oic_close, onCancel),
            LinearLayout.LayoutParams(kit.dp(132), kit.dp(40))
        )
    }
}

/** Scrollable diagnostics/actions with Retry and Close pinned above the bottom edge. */
internal fun buildPocketFailure(
    themedCtx: Context,
    appCtx: Context,
    record: PocketStore.PocketRecord,
    palette: OeaPalette,
    report: CrashReport,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    isolated: Boolean = true,
    mode: OeaMultitaskMode = OeaMultitaskMode.FULLSCREEN
): View {
    val kit = OeaKit(themedCtx, palette)
    val root = LinearLayout(themedCtx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(palette.background)
        val pad = kit.dp(16)
        setPadding(pad, pad, pad, kit.dp(10))
    }
    val content = LinearLayout(themedCtx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
    }
    content.addView(
        kit.text("${record.displayLabel} stopped in Pocket", 17f, palette.text, OeaType.medium).apply {
            gravity = Gravity.CENTER
        },
        LinearLayout.LayoutParams(-1, -2)
    )
    val stage = report.stage.name.lowercase().replace('_', ' ')
    val rawReason = report.message.lineSequence().firstOrNull()?.trim().orEmpty().take(220)
        .ifBlank { report.errorClass.substringAfterLast('.') }
    // A vendor app that throws inside its own window creation is not a Pocket
    // startup fault, and the raw NPE invites retrying something that cannot
    // change. Name the fact and keep the frame count in Stability.
    val appInternal = PocketGuestFailureGuidance.isAppInternalCrash(
        record.sourcePackage,
        report.errorClass,
        report.message,
        report.frames.map { it.substringBefore('(') }
    )
    val identityBoundary = PocketGuestFailureGuidance.isIdentityBoundaryFailure(
        report.errorClass, report.message, record.sourcePackage
    )
    val reason = when {
        appInternal -> PocketGuestFailureGuidance.sentence(record.displayLabel, record.sourcePackage)
        identityBoundary -> PocketGuestFailureGuidance.identityBoundarySentence(
            record.displayLabel, record.sourcePackage, report.errorClass, report.message
        ).orEmpty()
        else -> rawReason
    }
    val assurance = if (isolated) {
        "The isolated guest window was stopped without closing OEA Home. Your Pocket data was kept."
    } else {
        "OEA contained the failure and your Pocket data was kept."
    }
    content.addView(
        kit.text("Stage: $stage\n$reason\n\n$assurance", 12.5f, palette.textSecondary).apply {
            setPadding(0, kit.dp(10), 0, kit.dp(14))
        },
        LinearLayout.LayoutParams(-1, -2)
    )
    // Once this record has died at startup twice without ever drawing a frame,
    // "Try again" is the button that cannot work. Say so, and put the action
    // that does work first.
    val compatibility = PocketGuestCompatibilityRegistry.of(record.id)
    val verdict = PocketGuestCompatibility.verdictLine(compatibility, record.displayLabel)
    if (verdict != null) {
        content.addView(
            kit.text(verdict, 12.5f, palette.text, OeaType.medium).apply {
                setPadding(0, 0, 0, kit.dp(14))
            },
            LinearLayout.LayoutParams(-1, -2)
        )
    }
    val retryIsPrimary = !identityBoundary && PocketGuestCompatibility.retryIsPrimary(compatibility)
    // Explicit user choice, never an automatic stand-in for Pocket. The real
    // installed package keeps its own Android UID and process identity.
    val openInstalled = {
        val result = OeaInstalledAppWindowLauncher.open(
            appCtx, record.sourcePackage, record.displayLabel, mode
        )
        Toast.makeText(appCtx, result.message, Toast.LENGTH_LONG).show()
    }
    if (mode != OeaMultitaskMode.FULLSCREEN) {
        content.addView(
            kit.text(
                "The installed-app action requests ${mode.name.lowercase()} placement. " +
                    "Android may ignore window bounds and show the app full screen.",
                11.5f, palette.textSecondary
            ),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(8) }
        )
    }
    content.addView(
        // The one action that works once Pocket is known not to run this app, so
        // it leads.
        if (retryIsPrimary) kit.tonalButton("Open installed app", R.drawable.oic_open_in_new, openInstalled)
        else kit.primaryButton("Open installed app", R.drawable.oic_open_in_new, openInstalled),
        LinearLayout.LayoutParams(-1, kit.dp(42)).apply { bottomMargin = kit.dp(8) }
    )
    content.addView(
        kit.tonalButton("View diagnostic in Stability") {
            com.oea.launcher.OeaSystemToolsActivity.openSection(appCtx, "stability")
        },
        LinearLayout.LayoutParams(-1, kit.dp(42))
    )
    root.addView(
        ScrollView(themedCtx).apply {
            isFillViewport = true
            addView(content, FrameLayout.LayoutParams(-1, -2))
        },
        LinearLayout.LayoutParams(-1, 0, 1f)
    )
    val actions = LinearLayout(themedCtx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(0, kit.dp(10), 0, 0)
    }
    actions.addView(
        if (retryIsPrimary) kit.primaryButton("Try again", R.drawable.oic_refresh, onRetry)
        // Kept, not removed: the user may have updated the app or freed memory
        // since the last attempt, and neither is visible from here.
        else kit.tonalButton("Try again anyway", R.drawable.oic_refresh, onRetry),
        LinearLayout.LayoutParams(0, kit.dp(44), 1f).apply { marginEnd = kit.dp(8) }
    )
    actions.addView(
        kit.tonalButton("Close", R.drawable.oic_close, onClose),
        LinearLayout.LayoutParams(0, kit.dp(44), 1f)
    )
    root.addView(actions, LinearLayout.LayoutParams(-1, -2))
    return root
}
