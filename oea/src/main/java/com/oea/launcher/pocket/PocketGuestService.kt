package com.oea.launcher.pocket

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.system.exitProcess

/**
 * One manifest slot = one Pocket record = one disposable Android UI process.
 *
 * Guest Application, provider, Activity and View callbacks run on THIS
 * process's main Looper. Only a SurfacePackage and small commands cross Binder;
 * Home never touches a guest View and never waits for this Looper. Native
 * crashes, uncaught main faults and stuck Looper queues therefore end this PID,
 * not the launcher session.
 */
@RequiresApi(33)
abstract class PocketGuestService : Service() {
    private val tag = "PocketGuest"
    private val main = Handler(Looper.getMainLooper())
    private val sessions = ConcurrentHashMap<String, GuestSession>()
    private val ownerLock = Any()
    private val exitExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "pocket-process-retirement").apply { isDaemon = true }
    }

    @Volatile private var ownerRecordId: String? = null
    private val retirement = PocketGuestRetirement()
    @Volatile private var exitScheduled: ScheduledFuture<*>? = null
    @Volatile private var webViewPrepared = false

    private inner class GuestSession(
        val id: String,
        val record: PocketStore.PocketRecord,
        val callback: IPocketGuestCallback,
        val displayId: Int,
        initialWidth: Int,
        initialHeight: Int,
        initialHostConfig: Configuration
    ) {
        @Volatile var width = initialWidth
        @Volatile var height = initialHeight
        @Volatile var densityDpi = initialHostConfig.densityDpi.takeIf { it > 0 }
            ?: resources.displayMetrics.densityDpi
        @Volatile var hostConfig = Configuration(initialHostConfig)
        @Volatile var configurationDirty = true
        @Volatile var hostState = POCKET_HOST_RESUMED
        @Volatile var touchReporting = false

        // Main-thread owned Android UI objects.
        var surfaceHost: SurfaceControlViewHost? = null
        var hostToken: IBinder? = null
        var controlPackage: SurfaceControlViewHost.SurfacePackage? = null
        var windowContextOwner: Context? = null
        var openHandle: PocketSession.OpenHandle? = null
        var mounted: PocketMounted? = null
        var viewAttached = false
        var closed = false
        var lastWidthDp = -1
        var lastHeightDp = -1
        var lastOrientation = Configuration.ORIENTATION_UNDEFINED

        val nextNavigation = AtomicInteger(1)
        val external = ConcurrentHashMap<Int, (Int, Intent?, Throwable?) -> Unit>()
    }

    private val endpoint = object : IPocketGuestService.Stub() {
        override fun open(
            sessionId: String?,
            recordId: String?,
            sourcePackage: String?,
            sourceClass: String?,
            label: String?,
            customLabel: String?,
            createdAt: Long,
            lastOpenedAt: Long,
            hostToken: IBinder?,
            displayId: Int,
            width: Int,
            height: Int,
            configuration: Configuration?,
            callback: IPocketGuestCallback?
        ) {
            if (Binder.getCallingUid() != Process.myUid()) throw SecurityException("Pocket guest is same-UID only")
            if (sessionId.isNullOrBlank() || sessionId.length > 96 || recordId.isNullOrBlank() ||
                sourcePackage.isNullOrBlank() || callback == null || hostToken == null ||
                !PocketGuestSizePolicy.valid(width, height)
            ) {
                callback?.onFailed(encodeFailure(recordId.orEmpty(), Stage.BRIDGE, IllegalArgumentException("Invalid Pocket surface open request")))
                return
            }
            sessions[sessionId]?.let {
                callback.onAccepted(Process.myPid())
                return
            }
            synchronized(ownerLock) {
                val owner = ownerRecordId
                if (owner != null && owner != recordId) {
                    callback.onFailed(
                        encodeFailure(
                            recordId, Stage.BRIDGE,
                            IllegalStateException("Guest process is leased to another Pocket record")
                        )
                    )
                    return
                }
                ownerRecordId = recordId
            }
            noteClient()
            val record = PocketStore.PocketRecord(
                id = recordId,
                sourcePackage = sourcePackage,
                sourceClass = sourceClass.orEmpty().take(400),
                label = label.orEmpty().ifBlank { sourcePackage }.take(240),
                customLabel = customLabel.orEmpty().take(240),
                createdAt = createdAt,
                lastOpenedAt = lastOpenedAt
            )
            val session = GuestSession(
                id = sessionId,
                record = record,
                callback = callback,
                displayId = displayId,
                initialWidth = width,
                initialHeight = height,
                initialHostConfig = Configuration(configuration ?: resources.configuration)
            )
            sessions[sessionId] = session
            try {
                // Sent from the Binder thread before any guest code can block main;
                // Home can therefore always kill a startup hang by exact PID.
                callback.onAccepted(Process.myPid())
            } catch (error: Throwable) {
                sessions.remove(sessionId)
                throw error
            }
            // Publish the PID and milestone before the first optional native
            // framework touch so even a WebView-init SIGSEGV has exact evidence.
            reportStartupStage(session, Stage.WEBVIEW)
            prepareWebViewStorage(recordId)
            main.post { startSession(session, hostToken) }
        }

        override fun relayout(sessionId: String?, width: Int, height: Int, configuration: Configuration?) {
            val session = sessionId?.let(sessions::get) ?: return
            if (!PocketGuestSizePolicy.valid(width, height)) return
            session.width = width
            session.height = height
            if (configuration != null) {
                val next = Configuration(configuration)
                if (session.hostConfig.diff(next) != 0) session.configurationDirty = true
                session.hostConfig = next
                if (configuration.densityDpi > 0) session.densityDpi = configuration.densityDpi
            }
            main.post { relayoutSession(session) }
        }

        override fun rebindSurface(sessionId: String?, hostToken: IBinder?) {
            val session = sessionId?.let(sessions::get) ?: return
            main.post {
                if (session.closed) return@post
                try {
                    check(hostToken != null && hostToken == session.hostToken) {
                        "Pocket host window token changed while its SurfaceView was detached"
                    }
                    val surface = session.surfaceHost
                        ?: throw IllegalStateException("Pocket has no retained SurfaceControlViewHost to rebind")
                    sendSurfacePackage(session)
                    val root = surface.view
                        ?: throw IllegalStateException("Pocket SurfaceControlViewHost has no guest View")
                    val observer = root.viewTreeObserver
                    check(observer.isAlive) { "Pocket guest ViewTreeObserver is no longer alive" }
                    observer.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            if (root.viewTreeObserver.isAlive) {
                                root.viewTreeObserver.removeOnPreDrawListener(this)
                            }
                            if (!session.closed) {
                                runCatching {
                                    session.callback.onFirstFrame("guest pre-draw after SurfaceView rebind")
                                }
                            }
                            return true
                        }
                    })
                    root.invalidate()
                } catch (error: Throwable) {
                    reportFailure(session, Stage.MOUNT, error)
                }
            }
        }

        override fun setHostState(sessionId: String?, hostState: Int) {
            val session = sessionId?.let(sessions::get) ?: return
            session.hostState = hostState
            main.post { applyHostState(session, hostState) }
        }

        override fun requestBack(sessionId: String?, requestId: Long) {
            val session = sessionId?.let(sessions::get) ?: return
            main.post {
                if (session.closed) return@post
                val handled = session.mounted?.goBack() == true
                runCatching { session.callback.onBackResult(requestId, handled) }
            }
        }

        override fun queryTextInput(sessionId: String?, requestId: Long) {
            val session = sessionId?.let(sessions::get) ?: return
            main.post {
                if (session.closed) return@post
                val active = runCatching { hasActiveTextInput(session) }.getOrDefault(false)
                runCatching { session.callback.onTextInputResult(requestId, active) }
            }
        }

        override fun releaseTextInput(sessionId: String?) {
            val session = sessionId?.let(sessions::get) ?: return
            main.post {
                if (session.closed) return@post
                // Clearing the focused editor makes WebView/Compose close their input
                // connection as well; Home independently makes the overlay non-focusable.
                session.surfaceHost?.view?.clearFocus()
            }
        }

        override fun heartbeat(sessionId: String?, nonce: Long) {
            val session = sessionId?.let(sessions::get) ?: return
            // This Runnable itself is the liveness probe of the guest Looper.
            main.post {
                if (!session.closed) runCatching { session.callback.onHeartbeat(nonce) }
            }
        }

        override fun deliverExternalResult(sessionId: String?, navigationId: Int, resultCode: Int, data: Intent?) {
            sessions[sessionId]?.external?.remove(navigationId)?.invoke(resultCode, data, null)
        }

        override fun deliverExternalFailure(sessionId: String?, navigationId: Int, message: String?) {
            sessions[sessionId]?.external?.remove(navigationId)?.invoke(
                0, null, SecurityException(message.orEmpty().ifBlank { "Android refused the external intent" })
            )
        }

        override fun setTouchReporting(sessionId: String?, enabled: Boolean) {
            val session = sessionId?.let(sessions::get) ?: return
            session.touchReporting = enabled
        }

        override fun close(sessionId: String?) {
            val session = sessionId?.let(sessions::get) ?: return
            main.post { closeSession(session) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        PocketGuestFatalReporter.install { thread, error ->
            val snapshot = sessions.values.toList()
            snapshot.forEach { session ->
                val report = CrashReport.of(session.record.id, Stage.THREAD, error, thread.name)
                runCatching {
                    session.callback.onFailed(
                        PocketGuestFailureCodec.encode(
                            PocketGuestFailure(report, PocketGuestFailureCodec.currentProcessName(), Process.myPid())
                        )
                    )
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        noteClient()
        return endpoint
    }

    override fun onRebind(intent: Intent?) {
        noteClient()
        super.onRebind(intent)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        retirement.onClientDisconnected()
        // Service callbacks already run on this process's main thread. Closing
        // a later snapshot from a posted lambda could erase a NEW session that
        // a Binder open() added after this unbind.
        sessions.values.toList().forEach(::closeSession)
        scheduleRetirement()
        return true
    }

    override fun onDestroy() {
        sessions.values.toList().forEach(::closeSession)
        exitScheduled?.cancel(false)
        exitExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startSession(session: GuestSession, hostToken: IBinder) {
        if (session.closed) return
        session.hostToken = hostToken
        reportStartupStage(session, Stage.WINDOW_CONTEXT)
        try {
            val displayManager = getSystemService(DisplayManager::class.java)
            val display = displayManager?.getDisplay(session.displayId)
                ?: displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
                ?: throw IllegalStateException("Display ${session.displayId} is unavailable")
            val sized = sizedConfiguration(session)
            val displayContext = createDisplayContext(display)
            var windowOwner: Context? = null
            val viewContext = try {
                val owner = displayContext.createWindowContext(
                    display, WindowManager.LayoutParams.TYPE_APPLICATION, null
                )
                windowOwner = owner
                // AOSP logs and returns normally when DisplayArea attachment
                // fails. Verify STATUS_ATTACHED (1) instead of mistaking a live
                // Java object for a live WindowManager configuration binding.
                check(windowContextAttached(owner)) {
                    "Android returned a WindowContext without an attached DisplayArea"
                }
                // Keep the WindowContext strongly reachable: its token owns the
                // configuration callback used by SurfaceControlViewHost.
                owner.createConfigurationContext(sized).also { derived ->
                    check(pocketConfigurationApplied(sized, derived.resources.configuration)) {
                        "Sized WindowContext did not apply the Pocket dimensions/density"
                    }
                }
            } catch (error: Throwable) {
                windowOwner?.let(::releaseWindowContext)
                windowOwner = null
                Log.w(tag, "OEM refused WindowContext; forwarding surface configuration explicitly", error)
                displayContext.createConfigurationContext(sized)
            }
            session.windowContextOwner = windowOwner
            reportStartupStage(session, Stage.SURFACE_HOST)
            val surface = SurfaceControlViewHost(viewContext, display, hostToken)
            session.surfaceHost = surface
            session.controlPackage = surface.surfacePackage
                ?: throw IllegalStateException("Android returned no SurfacePackage for the Pocket surface")
            session.openHandle = PocketSession.openAsync(
                baseContext = viewContext,
                appCtx = applicationContext,
                record = session.record,
                hostActivity = null,
                hostActivityProvider = null,
                onAppClosed = { runCatching { session.callback.onRequestClose() } },
                onAppBackground = { runCatching { session.callback.onRequestBackground() } },
                initialConfiguration = sized,
                externalTransport = PocketExternalTransport { intent, options, requestCode, completion ->
                    val navigationId = session.nextNavigation.getAndIncrement()
                    session.external[navigationId] = completion
                    try {
                        session.callback.onExternalIntent(navigationId, intent, options, requestCode >= 0)
                    } catch (error: Throwable) {
                        session.external.remove(navigationId)
                        completion(0, null, error)
                    }
                },
                onViewCreated = { guestView ->
                    if (session.closed) return@openAsync
                    reportStartupStage(session, Stage.VIEW_ATTACH)
                    val view = touchObservingRoot(session, guestView)
                    surface.setView(view, session.width, session.height)
                    session.viewAttached = true
                    reportStartupStage(session, Stage.SURFACE_TRANSFER)
                    sendSurfacePackage(session)
                },
                onFirstFrame = { detail ->
                    if (!session.closed) runCatching { session.callback.onFirstFrame(detail) }
                },
                onStageChanged = { stage -> reportStartupStage(session, stage) }
            ) { outcome ->
                if (session.closed) {
                    (outcome as? PocketSession.Outcome.Ready)?.mounted?.destroy()
                    return@openAsync
                }
                when (outcome) {
                    is PocketSession.Outcome.Ready -> {
                        session.mounted = outcome.mounted
                        relayoutSession(session)
                        applyHostState(session, session.hostState)
                    }
                    is PocketSession.Outcome.Failed -> reportFailure(session, outcome.report)
                }
            }
        } catch (error: Throwable) {
            reportFailure(session, Stage.MOUNT, error)
        }
    }

    private fun sendSurfacePackage(session: GuestSession) {
        val retained = session.controlPackage
            ?: throw IllegalStateException("Pocket has no retained SurfacePackage")
        // API 31+ independent lifetime; the bridge is gated to API 33+ for the
        // matching configuration/detach API. SurfaceView owns Home's copy.
        val outbound = SurfaceControlViewHost.SurfacePackage(retained)
        try {
            session.callback.onReady(outbound)
        } finally {
            outbound.release()
        }
    }

    /**
     * SCVH owns an embedded input channel, so content touches need not pass
     * through Home's overlay ViewGroup. Observe them inside the guest ViewRoot
     * and send only gesture boundaries/slop crossing, never a MOVE stream.
     */
    private fun touchObservingRoot(session: GuestSession, view: View): View {
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop
        val root = object : FrameLayout(view.context) {
            private var tracking = false
            private var moved = false
            private var downX = 0f
            private var downY = 0f

            private fun report(action: Int) {
                if (!session.closed && session.touchReporting) {
                    runCatching { session.callback.onGuestTouch(action) }
                }
            }

            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        tracking = true
                        moved = false
                        downX = event.x
                        downY = event.y
                        report(MotionEvent.ACTION_DOWN)
                    }
                    MotionEvent.ACTION_MOVE -> if (tracking && !moved &&
                        (abs(event.x - downX) > slop || abs(event.y - downY) > slop)
                    ) {
                        moved = true
                        report(MotionEvent.ACTION_MOVE)
                    }
                }
                val handled = super.dispatchTouchEvent(event)
                when (event.actionMasked) {
                    MotionEvent.ACTION_UP -> if (tracking) {
                        tracking = false
                        // HTML editors activate on click/UP; notify Home after
                        // the guest has processed that click, before its probe.
                        if (!moved) report(MotionEvent.ACTION_UP)
                    }
                    MotionEvent.ACTION_CANCEL -> if (tracking) {
                        tracking = false
                        report(MotionEvent.ACTION_CANCEL)
                    }
                }
                return handled
            }
        }
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        return root
    }

    private fun hasActiveTextInput(session: GuestSession): Boolean {
        val focused = session.surfaceHost?.view?.findFocus() ?: return false
        if (!focused.hasFocus() || !focused.isEnabled) return false
        val imm = focused.context.getSystemService(InputMethodManager::class.java)
        // API 33 IMM redispatches view-specific calls through a WindowContext's
        // fallback IMM. This is the decisive check for WebView and Compose: both
        // can be text-capable views when no HTML/editor field is actually active.
        if (imm?.isActive(focused) == true) return true
        if (focused.onCheckIsTextEditor() && focused.hasWindowFocus()) {
            // The editor gained local focus before this embedded window was
            // granted window focus, so IMM never promoted it to served view
            // (InputMethodManager.onViewFocusChangedInternal ignores unfocused
            // windows) and the IME connection was never started. Once window
            // focus lands, restartInput re-runs checkFocus and creates the
            // connection; showSoftInput then asks IMMS to actually show it.
            // Bounded by Home's probe/revalidation cadence, and a no-op in
            // IMM until the view is served, so it cannot spin on its own.
            runCatching {
                imm?.restartInput(focused)
                imm?.showSoftInput(focused, 0)
            }
            if (imm?.isActive(focused) == true) return true
        }
        // Some OEM IMEs publish their served connection a frame after a native
        // EditText gains focus. Keep that ordinary case working during the short
        // bounded probe, without treating every focused WebView as a text editor.
        return focused is EditText && focused.onCheckIsTextEditor()
    }

    private fun applyHostState(session: GuestSession, hostState: Int) {
        if (session.closed) return
        when (hostState) {
            POCKET_HOST_STARTED -> session.mounted?.onHostStart()
            POCKET_HOST_RESUMED -> session.mounted?.onHostResume()
            POCKET_HOST_PAUSED -> session.mounted?.onHostPause()
            POCKET_HOST_STOPPED -> session.mounted?.onHostStop()
        }
    }

    private fun relayoutSession(session: GuestSession) {
        if (session.closed) return
        val sized = sizedConfiguration(session)
        val qualifiersChanged = PocketGuestSizePolicy.configurationChanged(
            session.lastWidthDp, session.lastHeightDp, session.lastOrientation,
            sized.screenWidthDp, sized.screenHeightDp, sized.orientation
        )
        val hostChanged = session.configurationDirty
        val surface = session.surfaceHost ?: return
        if (session.viewAttached) surface.relayout(session.width, session.height)
        // During startup the latest values remain pending until Ready installs
        // `mounted`; no resize/configuration event is lost behind loading UI.
        val active = session.mounted ?: return
        session.configurationDirty = false
        session.lastWidthDp = sized.screenWidthDp
        session.lastHeightDp = sized.screenHeightDp
        session.lastOrientation = sized.orientation
        if (qualifiersChanged || hostChanged) {
            try {
                session.controlPackage?.notifyConfigurationChanged(Configuration(sized))
            } catch (error: Throwable) {
                reportFailure(session, Stage.MOUNT, error)
                return
            }
            active.onConfigurationChanged(Configuration(sized))
        }
    }

    private fun sizedConfiguration(session: GuestSession): Configuration =
        pocketGuestConfiguration(session.hostConfig, session.width, session.height, session.densityDpi)

    private fun windowContextAttached(owner: Context): Boolean {
        val controllerField = PocketFrameworkAccess.declaredField(owner.javaClass, "mController")
            .apply { isAccessible = true }
        val controller = controllerField.get(owner)
            ?: throw IllegalStateException("WindowContext has no attachment controller")
        val status = PocketFrameworkAccess.declaredField(controller.javaClass, "mAttachedToDisplayArea")
            .apply { isAccessible = true }
            .getInt(controller)
        return status == 1 // WindowContextController.AttachStatus.STATUS_ATTACHED
    }

    private fun releaseWindowContext(owner: Context) {
        runCatching {
            val release = PocketFrameworkAccess.declaredMethods(owner.javaClass)
                .first { it.name == "release" && it.parameterTypes.isEmpty() }
            release.isAccessible = true
            release.invoke(owner)
        }.onFailure { Log.w(tag, "Could not release Pocket WindowContext", it) }
    }

    private fun closeSession(session: GuestSession) {
        if (session.closed) return
        session.closed = true
        sessions.remove(session.id, session)
        session.external.values.forEach { completion ->
            runCatching { completion(0, null, null) }
        }
        session.external.clear()
        runCatching { session.openHandle?.cancel() }
        session.openHandle = null
        runCatching { session.mounted?.destroy() }
        session.mounted = null
        runCatching { session.controlPackage?.release() }
        session.controlPackage = null
        runCatching { session.surfaceHost?.release() }
        session.surfaceHost = null
        session.windowContextOwner?.let(::releaseWindowContext)
        session.windowContextOwner = null
        if (!retirement.hasClient()) scheduleRetirement()
    }

    private fun reportStartupStage(session: GuestSession, stage: Stage) {
        if (!session.closed) runCatching { session.callback.onStartupStage(stage.name) }
    }

    private fun reportFailure(session: GuestSession, stage: Stage, error: Throwable) =
        reportFailure(session, CrashReport.of(session.record.id, stage, unwrap(error)))

    private fun reportFailure(session: GuestSession, report: CrashReport) {
        if (session.closed) return
        // Preserve the evidence with this incident across Binder and Home restarts.
        // It describes lookup only, not load or RegisterNatives success.
        val enriched = if (report.errorClass.contains("UnsatisfiedLinkError") ||
            report.message.contains("UnsatisfiedLinkError")) {
            report.copy(frames = report.frames.take(22) + PocketNativeLookupEvidence.lines(session.record.id))
        } else report
        val failure = PocketGuestFailure(enriched, PocketGuestFailureCodec.currentProcessName(), Process.myPid())
        PocketCrashBarrier.publish(
            report,
            PocketRemoteException(failure),
            originProcess = failure.processName,
            originPid = failure.pid
        )
        runCatching {
            session.callback.onFailed(PocketGuestFailureCodec.encode(failure))
        }
        closeSession(session)
    }

    private fun encodeFailure(recordId: String, stage: Stage, error: Throwable): Bundle =
        PocketGuestFailureCodec.encode(
            PocketGuestFailure(
                CrashReport.of(recordId, stage, error),
                PocketGuestFailureCodec.currentProcessName(), Process.myPid()
            )
        )

    @Synchronized
    private fun prepareWebViewStorage(recordId: String) {
        if (webViewPrepared) return
        webViewPrepared = true
        runCatching {
            val type = Class.forName("android.webkit.WebView")
            type.getMethod("setDataDirectorySuffix", String::class.java)
                .invoke(null, pocketWebViewSuffix(recordId))
        }.onFailure { Log.w(tag, "WebView Pocket data suffix was not available", it) }
    }

    private fun noteClient() {
        // Invalidate a timer BEFORE cancelling it: an already-running task must
        // lose the generation check even if Future.cancel(false) is too late.
        retirement.onClientConnected()
        cancelRetirement()
    }

    @Synchronized
    private fun cancelRetirement() {
        exitScheduled?.cancel(false)
        exitScheduled = null
    }

    @Synchronized
    private fun scheduleRetirement() {
        if (exitScheduled?.isDone == false) return
        val token = retirement.retirementToken() ?: return
        exitScheduled = exitExecutor.schedule({
            retirement.retireIfCurrent(token) {
                // The retirement monitor covers the check AND the signal, so a
                // concurrent onBind/open cannot reactivate a doomed process.
                Process.killProcess(Process.myPid())
                exitProcess(0)
            }
        }, 1_200L, TimeUnit.MILLISECONDS)
    }
}

/** Uncaught faults flush a detailed report on Binder, then retain worker semantics and die alone. */
internal object PocketGuestFatalReporter {
    @Volatile private var installed = false

    @Synchronized
    fun install(report: (Thread, Throwable) -> Unit) {
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { report(thread, error) }
            if (previous != null) previous.uncaughtException(thread, error)
            else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }
}
