package com.oea.launcher.hns

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import com.oea.launcher.R
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.multitask.OeaMultitaskMode
import com.oea.launcher.pocket.CrashReport
import com.oea.launcher.pocket.IPocketGuestCallback
import com.oea.launcher.pocket.IPocketGuestService
import com.oea.launcher.pocket.POCKET_HOST_PAUSED
import com.oea.launcher.pocket.POCKET_HOST_RESUMED
import com.oea.launcher.pocket.POCKET_HOST_STARTED
import com.oea.launcher.pocket.POCKET_HOST_STOPPED
import com.oea.launcher.pocket.PocketBackCompletion
import com.oea.launcher.pocket.PocketBackOutcome
import com.oea.launcher.pocket.PocketBackRequests
import com.oea.launcher.pocket.PocketGuestCompatibilityRegistry
import com.oea.launcher.pocket.PocketGuestDeathWitness
import com.oea.launcher.pocket.PocketCrashBarrier
import com.oea.launcher.pocket.PocketGuestFailure
import com.oea.launcher.pocket.PocketGuestExitDiagnostics
import com.oea.launcher.pocket.PocketGuestExitEvidence
import com.oea.launcher.pocket.PocketGuestFailureCodec
import com.oea.launcher.pocket.PocketGuestHeartbeat
import com.oea.launcher.pocket.PocketHeartbeatDecision
import com.oea.launcher.pocket.PocketGuestProcessRegistry
import com.oea.launcher.pocket.PocketGuestSizePolicy
import com.oea.launcher.pocket.PocketGuestSlotAllocator
import com.oea.launcher.pocket.PocketGuestSlots
import com.oea.launcher.pocket.PocketMountDiagnostics
import com.oea.launcher.pocket.PocketRemoteException
import com.oea.launcher.pocket.PocketResultRouter
import com.oea.launcher.pocket.PocketStore
import com.oea.launcher.pocket.Stage
import com.oea.launcher.pocket.mayForwardExternalIntent
import com.oea.launcher.pocket.resolvePocketIntent
import com.oea.launcher.pocket.pocketGuestExitDetail
import com.oea.launcher.pocket.pocketGuestExitMessage
import com.oea.launcher.pocket.pocketGuestProcessOrigin
import com.oea.launcher.pocket.pocketGuestStartupOrdinal
import com.oea.launcher.pocket.pocketGuestStartupPhase
import com.oea.launcher.pocket.pocketTerminalMountDiagnostics
import com.oea.launcher.pocket.shouldForceKillPocketProcess
import com.oea.launcher.pocket.shouldRetirePocketSlot
import com.oea.launcher.ui.OeaPalette
import java.io.File
import java.util.UUID

/**
 * Home-owned half of the Android 13+ Pocket surface bridge.
 *
 * The SurfaceView, loading/failure UI, deadlines, Back timeout and process
 * lease all live on Home's Looper. Every call into IPocketGuestService is
 * one-way; even a completely wedged guest can always be closed or replaced.
 */
@RequiresApi(33)
internal class PocketIsolatedMount(
    private val themedCtx: Context,
    private val appCtx: Context,
    private val record: PocketStore.PocketRecord,
    private val palette: OeaPalette,
    private val hostActivity: Activity?,
    private val hostActivityProvider: (() -> Activity?)?,
    private val onRequestClose: () -> Unit,
    private val onRequestBackground: () -> Unit,
    private val mode: OeaMultitaskMode = OeaMultitaskMode.FULLSCREEN
) {
    private val main = Handler(Looper.getMainLooper())
    private val container = FrameLayout(themedCtx).apply {
        setBackgroundColor(palette.background)
        clipChildren = true
    }
    private val statePanel = FrameLayout(themedCtx)
    private var closed = false
    private var generation = 0
    private var startRequested = false
    private var attempt: Attempt? = null
    private var pendingProcessExit: PendingProcessExit? = null
    private var hostStarted = true
    private var hostResumed = true
    private var latestConfiguration = Configuration(themedCtx.resources.configuration)
    private var relayoutQueued = false
    private var nextBackId = 1L
    private var nextTextInputId = 1L
    private var lastDiagnostics = "host surface waiting for attachment"
    private var overlayInputMode = false
    private var embeddedFocusRequested = false
    private var touchReportingRequested = false
    private var contentTouchListener: ((Int) -> Unit)? = null

    private inner class BackRequest(
        val callback: (PocketBackOutcome) -> Unit,
        var timeout: Runnable? = null
    )

    private inner class TextInputRequest(
        val callback: (Boolean) -> Unit,
        var timeout: Runnable? = null
    )

    private inner class Attempt(
        val id: Int,
        val sessionId: String,
        val lease: PocketGuestSlotAllocator.Lease,
        val hostToken: IBinder
    ) {
        val startedAtMs = System.currentTimeMillis()
        val startedElapsedMs = SystemClock.elapsedRealtime()
        var firstFrameLatencyMs: Long? = null
        var startupPhaseTiming: String? = null
        @Volatile var acceptedAtElapsedMs = 0L
        @Volatile var surfaceAttachedAtElapsedMs = 0L
        @Volatile var remotePid = 0
        @Volatile var reportedFailure: PocketGuestFailure? = null
        val startupOrdinal = java.util.concurrent.atomic.AtomicInteger(-1)
        @Volatile var terminal = false
        var binding = false
        var released = false
        var packageReady = false
        var frameReady = false
        var surfaceDetached = false
        var pendingFirstFrame: String? = null
        var service: IPocketGuestService? = null
        var serviceBinder: IBinder? = null
        var registryHandle: PocketGuestProcessRegistry.Handle? = null
        var startupTimeout: Runnable? = null
        var frameTimeout: Runnable? = null
        val heartbeat = PocketGuestHeartbeat()
        val backs = PocketBackRequests<BackRequest>()
        val textInputs = PocketBackRequests<TextInputRequest>()

        /** One-shot evidence that the embedded input channel delivered a touch. */
        var guestTouchNoted = false

        /** One-shot evidence that OEA pushed window focus into the guest. */
        var embeddedFocusNoted = false

        /** Fires only when a connected binder never reported a guest PID. */
        val livenessCheck = Runnable {
            if (!active(this@Attempt) || remotePid > 0) return@Runnable
            fail(
                this@Attempt,
                localFailure(
                    Stage.PROCESS,
                    "Android returned the Pocket process without running it (the previous window in " +
                        "this slot ended, or Android stopped it to reclaim memory). Try again starts a " +
                        "fresh process.",
                    null
                )
            )
        }

        val death = IBinder.DeathRecipient {
            main.post { processEnded(this@Attempt, "Binder connection to the guest process ended") }
        }
        val callback = GuestCallback(this)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (!active(this@Attempt) || binder == null) return
                val remote = IPocketGuestService.Stub.asInterface(binder)
                service = remote
                serviceBinder = binder
                try {
                    binder.linkToDeath(death, 0)
                    remote.open(
                        sessionId,
                        record.id,
                        record.sourcePackage,
                        record.sourceClass,
                        record.label,
                        record.customLabel,
                        record.createdAt,
                        record.lastOpenedAt,
                        surfaceView.hostToken,
                        surfaceView.display?.displayId ?: android.view.Display.DEFAULT_DISPLAY,
                        surfaceView.width,
                        surfaceView.height,
                        Configuration(latestConfiguration),
                        callback
                    )
                    sendHostState(this@Attempt)
                    sendRelayout(this@Attempt)
                    remote.setTouchReporting(sessionId, touchReportingRequested)
                    main.removeCallbacks(livenessCheck)
                    main.postDelayed(livenessCheck, LIVENESS_CHECK_MS)
                } catch (error: Throwable) {
                    fail(
                        this@Attempt,
                        localFailure(Stage.BRIDGE, "Could not start the isolated Pocket surface", error)
                    )
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                processEnded(this@Attempt, "Android disconnected the guest UI service")
            }

            override fun onBindingDied(name: ComponentName?) {
                processEnded(this@Attempt, "Android reported that the guest UI binding died")
            }

            override fun onNullBinding(name: ComponentName?) {
                fail(
                    this@Attempt,
                    localFailure(Stage.BRIDGE, "The guest UI service returned an empty Binder", null)
                )
            }
        }
    }

    private inner class PendingProcessExit(
        val owner: Attempt,
        val baseFailure: PocketGuestFailure,
        val phase: String,
        val completion: PocketBackCompletion = PocketBackCompletion()
    ) {
        var cancelLookup: (() -> Unit)? = null
        var timeout: Runnable? = null
    }

    private inner class GuestCallback(private val owner: Attempt) : IPocketGuestCallback.Stub() {
        override fun onAccepted(pid: Int) {
            // Runs on Home's Binder thread before guest Application code starts.
            // Recorded first: the liveness check reads it.
            PocketGuestProcessRegistry.noteGuestPid(owner.sessionId, pid)
            if (owner.acceptedAtElapsedMs == 0L) owner.acceptedAtElapsedMs = SystemClock.elapsedRealtime()
            if (pid > 0) owner.remotePid = pid
        }

        override fun onReady(surfacePackage: SurfaceControlViewHost.SurfacePackage?) {
            if (surfacePackage == null) {
                main.post {
                    fail(owner, localFailure(Stage.MOUNT, "Guest returned an empty SurfacePackage", null))
                }
                return
            }
            main.post {
                if (!active(owner) || owner.surfaceDetached) {
                    surfacePackage.release()
                    return@post
                }
                owner.frameTimeout?.let(main::removeCallbacks)
                var transferred = false
                try {
                    // SurfaceView takes ownership ONLY after this call succeeds.
                    surfaceView.setChildSurfacePackage(surfacePackage)
                    transferred = true
                    owner.packageReady = true
                    // Start the host surface now, not after guest pre-draw. The
                    // translucent layer can render over the loading panel.
                    surfaceView.visibility = View.VISIBLE
                    syncEmbeddedFocus(regrant = true)
                    owner.startupTimeout?.let(main::removeCallbacks)
                    val attachedAt = SystemClock.elapsedRealtime().also {
                        owner.surfaceAttachedAtElapsedMs = it
                    }
                    val bindMs = elapsedBetween(owner.startedElapsedMs, owner.acceptedAtElapsedMs)
                    val guestMs = elapsedBetween(owner.acceptedAtElapsedMs, attachedAt)
                    lastDiagnostics = "SurfacePackage attached (bindMs=$bindMs guestToSurfaceMs=$guestMs); " +
                        "waiting for first guest frame"
                    PocketMountDiagnostics.note(record.id, record.displayLabel, "isolated-surface-attached", lastDiagnostics)
                    val timeout = Runnable {
                        fail(
                            owner,
                            localFailure(
                                Stage.MOUNT,
                                if (!surfaceView.holder.surface.isValid)
                                    "${record.displayLabel}: Android did not create a valid host surface within 8 seconds."
                                else "${record.displayLabel}: host surface ready but no guest frame within 8 seconds.",
                                null
                            )
                        )
                    }
                    owner.frameTimeout = timeout
                    val earlyFrame = owner.pendingFirstFrame
                    owner.pendingFirstFrame = null
                    main.postDelayed(timeout, FRAME_TIMEOUT_MS)
                    if (earlyFrame != null) showFirstFrame(owner, earlyFrame)
                } catch (error: Throwable) {
                    if (!transferred) runCatching { surfacePackage.release() }
                    fail(owner, localFailure(Stage.MOUNT, "Home could not attach the guest SurfacePackage", error))
                }
            }
        }

        override fun onFirstFrame(diagnostics: String?) {
            main.post {
                if (!active(owner) || owner.surfaceDetached || owner.frameReady) return@post
                if (!owner.packageReady) {
                    owner.pendingFirstFrame = diagnostics.orEmpty()
                    return@post
                }
                showFirstFrame(owner, diagnostics)
            }
        }

        override fun onBackResult(requestId: Long, handled: Boolean) {
            main.post {
                if (!active(owner)) return@post
                val entry = owner.backs.take(requestId) ?: return@post
                entry.value.timeout?.let(main::removeCallbacks)
                if (entry.completion.complete()) {
                    entry.value.callback(
                        if (handled) PocketBackOutcome.HANDLED else PocketBackOutcome.UNHANDLED
                    )
                }
            }
        }

        override fun onGuestTouch(actionMasked: Int) {
            main.post {
                if (!active(owner)) return@post
                if (!owner.guestTouchNoted) {
                    owner.guestTouchNoted = true
                    PocketMountDiagnostics.note(
                        record.id, record.displayLabel, "isolated-guest-touch",
                        "Guest view tree received input (first action=$actionMasked): " +
                            "the embedded input channel is live end to end."
                    )
                }
                contentTouchListener?.invoke(actionMasked)
            }
        }

        override fun onTextInputResult(requestId: Long, editorActive: Boolean) {
            main.post {
                if (!active(owner)) return@post
                val entry = owner.textInputs.take(requestId) ?: return@post
                entry.value.timeout?.let(main::removeCallbacks)
                if (entry.completion.complete()) entry.value.callback(editorActive)
            }
        }

        override fun onHeartbeat(nonce: Long) {
            main.post {
                // Every callback belongs to one Attempt; a late pong cannot revive a retry.
                if (active(owner)) owner.heartbeat.onPong()
            }
        }

        override fun onExternalIntent(navigationId: Int, intent: Intent?, options: Bundle?, forResult: Boolean) {
            main.post {
                if (!active(owner)) return@post
                if (intent == null) {
                    externalFailure(owner, navigationId, "Guest sent an empty Intent")
                } else {
                    launchExternal(owner, navigationId, intent, options, forResult)
                }
            }
        }

        override fun onRequestClose() {
            main.post { if (active(owner)) onRequestClose() }
        }

        override fun onRequestBackground() {
            main.post { if (active(owner)) onRequestBackground() }
        }

        override fun onFailed(failure: Bundle?) {
            val decoded = runCatching { PocketGuestFailureCodec.decode(failure, record.id) }
                .getOrElse { error -> localFailure(Stage.BRIDGE, "Guest failure report was unreadable", error) }
                .sanitised(record.id)
            // The guest's fatal handler delegates to Android immediately after
            // this synchronous Binder call. Retain the report BEFORE posting to
            // main so a death callback can never erase a pending JVM root cause.
            owner.reportedFailure = decoded
            main.post {
                val pending = pendingProcessExit
                if (pending?.owner === owner) completeProcessExit(pending, null)
                else fail(owner, owner.reportedFailure ?: decoded)
            }
        }

        override fun onStartupStage(stage: String?) {
            // Binder thread only: lock-free bounded CAS, never disk/UI/IPC.
            // Distinct Binder threads may dispatch one-way calls out of order.
            val incoming = pocketGuestStartupOrdinal(stage)
            if (incoming < 0) return
            while (true) {
                val current = owner.startupOrdinal.get()
                if (incoming <= current || owner.startupOrdinal.compareAndSet(current, incoming)) return
            }
        }
    }

    private val surfaceView = object : SurfaceView(themedCtx) {
        override fun onAttachedToWindow() {
            if (attempt?.surfaceDetached == true) {
                // Set this before SurfaceView.super computes requested visibility,
                // so reattach cannot expose an empty host layer for one frame.
                visibility = View.INVISIBLE
                statePanel.visibility = View.VISIBLE
            }
            super.onAttachedToWindow()
            post { reconcileSurfaceAttachment() }
        }

        override fun onDetachedFromWindow() {
            attempt?.let { owner ->
                if (active(owner)) {
                    // SurfaceView.super releases its child SurfacePackage here.
                    // Keep the guest stack/SCVH alive and request a fresh package
                    // when Split Swap/orientation attaches this View again.
                    owner.surfaceDetached = true
                    owner.packageReady = false
                    owner.frameReady = false
                    owner.pendingFirstFrame = null
                    owner.frameTimeout?.let(main::removeCallbacks)
                    stopHeartbeat(owner)
                }
            }
            super.onDetachedFromWindow()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) post { reconcileSurfaceAttachment() }
        }
    }.apply {
        // AOSP's setChildSurfacePackage contract: embedded input is delivered
        // only while this SurfaceView is above its host window surface.
        setZOrderOnTop(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        isFocusable = true
        isFocusableInTouchMode = true
        visibility = View.INVISIBLE
        contentDescription = "${record.displayLabel} isolated Pocket app"
    }

    private val heartbeatTick = object : Runnable {
        override fun run() {
            val current = attempt
            if (closed || current == null || !active(current) || !current.frameReady || !hostStarted || !hostResumed) return
            val now = SystemClock.elapsedRealtime()
            when (current.heartbeat.onTick(now)) {
                PocketHeartbeatDecision.EXPIRED -> {
                    fail(
                        current,
                        localFailure(
                            Stage.WATCHDOG,
                            "${record.displayLabel} stopped answering its UI thread for 20 seconds. Home is still responsive.",
                            null
                        )
                    )
                    return
                }
                PocketHeartbeatDecision.SEND_PING ->
                    runCatching { current.service?.heartbeat(current.sessionId, now) }
                PocketHeartbeatDecision.WAIT -> Unit
            }
            main.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    val view: View get() = container

    init {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val owner = attempt ?: return
                if (!active(owner) || owner.surfaceDetached || !owner.packageReady) return
                owner.pendingFirstFrame?.let { showFirstFrame(owner, it) }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (width > 0 && height > 0) surfaceView.post { reconcileSurfaceAttachment() }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        })
        container.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        container.addView(statePanel, FrameLayout.LayoutParams(-1, -1))
        showLoading()
    }

    private fun maybeStart() {
        if (closed || startRequested || !surfaceView.isAttachedToWindow) return
        if (!PocketGuestSizePolicy.valid(surfaceView.width, surfaceView.height)) return
        val token = surfaceView.hostToken
        if (token == null) {
            // ViewRootImpl installs its input token during the first traversal.
            surfaceView.postDelayed({ if (!startRequested) maybeStart() }, 32L)
            return
        }
        startAttempt()
    }

    private fun reconcileSurfaceAttachment() {
        if (closed || !surfaceView.isAttachedToWindow) return
        val owner = attempt
        if (!startRequested || owner == null) {
            maybeStart()
            return
        }
        if (!PocketGuestSizePolicy.valid(surfaceView.width, surfaceView.height)) return
        if (!owner.surfaceDetached) {
            queueRelayout()
            return
        }
        val token = surfaceView.hostToken ?: return
        if (!active(owner)) return
        if (token != owner.hostToken) {
            fail(
                owner,
                localFailure(
                    Stage.MOUNT,
                    "Android attached this Pocket to a different window token; the old embedded input surface cannot be reused.",
                    null
                )
            )
            return
        }
        owner.surfaceDetached = false
        owner.packageReady = false
        owner.frameReady = false
        owner.pendingFirstFrame = null
        surfaceView.visibility = View.INVISIBLE
        statePanel.visibility = View.VISIBLE
        showLoading()
        armFrameTimeout(owner, "${record.displayLabel} did not redraw within 8 seconds after its window was moved.")
        sendRelayout(owner)
        try {
            owner.service?.rebindSurface(owner.sessionId, token)
        } catch (error: Throwable) {
            fail(owner, localFailure(Stage.MOUNT, "Could not reattach the retained Pocket surface", error))
        }
    }

    private fun armFrameTimeout(owner: Attempt, message: String) {
        owner.frameTimeout?.let(main::removeCallbacks)
        val timeout = Runnable {
            fail(owner, localFailure(Stage.MOUNT, message, null))
        }
        owner.frameTimeout = timeout
        main.postDelayed(timeout, FRAME_TIMEOUT_MS)
    }

    private fun startAttempt() {
        if (closed || !surfaceView.isAttachedToWindow) return
        val token = surfaceView.hostToken
        if (token == null || !PocketGuestSizePolicy.valid(surfaceView.width, surfaceView.height)) {
            startRequested = false
            maybeStart()
            return
        }
        startRequested = true
        surfaceView.visibility = View.INVISIBLE
        statePanel.visibility = View.VISIBLE
        showLoading()
        val now = SystemClock.elapsedRealtime()
        val sessionId = "pgs-${UUID.randomUUID()}"
        val lease = PocketGuestProcessRegistry.acquire(sessionId, record.id, now)
        if (lease == null) {
            startRequested = false
            val failure = localFailure(
                Stage.BRIDGE,
                "All ${PocketGuestSlots.COUNT} isolated Pocket processes are busy or cooling down. Close a Pocket or try again shortly.",
                null
            )
            PocketCrashBarrier.publish(failure.report, PocketRemoteException(failure))
            showFailure(failure)
            return
        }
        val current = Attempt(++generation, sessionId, lease, token)
        attempt = current
        val handle = PocketGuestProcessRegistry.Handle(sessionId, record.id) { closeForReset(current) }
        current.registryHandle = handle
        PocketGuestProcessRegistry.register(record.id, handle)
        val timeout = Runnable {
            fail(
                current,
                localFailure(
                    Stage.WATCHDOG,
                    "${record.displayLabel} did not create its isolated UI within 40 seconds.",
                    null
                )
            )
        }
        current.startupTimeout = timeout
        main.postDelayed(timeout, START_TIMEOUT_MS)
        val serviceIntent = Intent().setComponent(
            ComponentName(appCtx.packageName, PocketGuestSlots.componentClass(lease.slot))
        )
        val bound = runCatching {
            appCtx.bindService(serviceIntent, current.connection, Context.BIND_AUTO_CREATE)
        }.getOrElse { false }
        if (!bound) {
            fail(current, localFailure(Stage.BRIDGE, "Android refused to bind the isolated Pocket process", null))
            return
        }
        current.binding = true
        lastDiagnostics = "binding ${PocketGuestSlots.processName(appCtx.packageName, lease.slot)}"
        PocketMountDiagnostics.note(record.id, record.displayLabel, "isolated-binding", lastDiagnostics)
    }

    private fun retry() {
        if (closed) return
        generation++
        pendingProcessExit?.let { completeProcessExit(it, null) }
        attempt?.let { release(it, sendClose = false, killImmediately = true, forceEvenIfShared = true) }
        attempt = null
        startRequested = false
        showLoading()
        maybeStart()
    }

    /**
     * A guest that ended before its first frame never proved it can run here.
     * Two of those in a row for one record is the pattern this panel stops
     * calling "try again" (see PocketGuestCompatibility).
     */
    private fun noteStartupDeath(owner: Attempt) {
        if (owner.frameReady) return
        PocketGuestCompatibilityRegistry.recordStartupDeath(
            record.id, stage = processPhase(owner)
        )
    }

    private fun processPhase(owner: Attempt): String = when {
        owner.frameReady -> "after-first-frame"
        owner.packageReady -> "surface-attached-awaiting-first-frame"
        owner.service != null -> "guest-${pocketGuestStartupPhase(owner.startupOrdinal.get())}"
        else -> "guest-bind-startup"
    }

    private fun processEnded(owner: Attempt, reason: String) {
        if (!active(owner)) return
        noteStartupDeath(owner)
        owner.reportedFailure?.let { reported ->
            fail(owner, reported)
            return
        }
        val process = PocketGuestSlots.processName(appCtx.packageName, owner.lease.slot)
        val phase = processPhase(owner)
        val initialOrigin = pocketGuestProcessOrigin(null)
        // This is Home's lifecycle observation, not a guest exception/stack.
        val baseReport = CrashReport(
            recordId = record.id,
            stage = Stage.PROCESS,
            component = initialOrigin.component,
            errorClass = "PocketGuestProcessExit",
            message = "Home observed $reason during $phase before a guest fault report. Android has " +
                "not supplied a matching ApplicationExitInfo record; native crash, OEM/LMK kill and " +
                "explicit process exit remain possible. Home stayed alive.",
            frames = initialOrigin.frames,
            threadName = initialOrigin.threadName
        )
        val base = PocketGuestFailure(baseReport, process, owner.remotePid).sanitised(record.id)
        if (owner.remotePid <= 0) {
            fail(owner, base)
            return
        }

        // Stop and unbind the dead attempt now, but keep startRequested=true
        // until the terminal report is shown so relayout cannot auto-relaunch.
        owner.terminal = true
        stopHeartbeat(owner)
        owner.startupTimeout?.let(main::removeCallbacks)
        owner.frameTimeout?.let(main::removeCallbacks)
        completeBacks(owner, PocketBackOutcome.RECOVERED)
        release(owner, sendClose = false, killImmediately = true, forceEvenIfShared = true)
        surfaceView.visibility = View.INVISIBLE
        statePanel.visibility = View.VISIBLE
        showLoading("${record.displayLabel}'s guest process ended. Reading Android's exit reason…")

        val pending = PendingProcessExit(owner, base, phase)
        pendingProcessExit = pending
        lastDiagnostics = "guest disconnected pid=${owner.remotePid} phase=$phase; querying ApplicationExitInfo"
        PocketMountDiagnostics.note(record.id, record.displayLabel, "isolated-process-exit", lastDiagnostics)
        pending.cancelLookup = PocketGuestExitDiagnostics.lookup(
            appCtx, owner.remotePid, process, System.currentTimeMillis(), owner.startedAtMs
        ) { evidence -> completeProcessExit(pending, evidence) }
        pending.timeout = Runnable { completeProcessExit(pending, null) }
        main.postDelayed(pending.timeout!!, PROCESS_EXIT_TIMEOUT_MS)
    }

    private fun completeProcessExit(pending: PendingProcessExit, evidence: PocketGuestExitEvidence?) {
        if (!pending.completion.complete()) return
        pending.timeout?.let(main::removeCallbacks)
        pending.cancelLookup?.invoke()
        if (pendingProcessExit === pending) pendingProcessExit = null
        val owner = pending.owner
        val reported = owner.reportedFailure
        val failure = when {
            reported != null -> reported
            evidence != null -> {
                val origin = pocketGuestProcessOrigin(evidence)
                pending.baseFailure.copy(
                    report = pending.baseFailure.report.copy(
                        component = origin.component,
                        message = pocketGuestExitMessage(evidence, pending.phase),
                        threadName = origin.threadName,
                        frames = origin.frames
                    )
                ).sanitised(record.id)
            }
            else -> pending.baseFailure
        }
        val ownsUi = !closed && attempt === owner && generation == owner.id
        val located = publishFailure(owner, failure, updateDiagnostics = ownsUi, exitEvidence = evidence)
        if (ownsUi) {
            attempt = null
            startRequested = false
            showFailure(located)
        }
    }

    private fun publishFailure(
        owner: Attempt,
        failure: PocketGuestFailure,
        updateDiagnostics: Boolean = true,
        exitEvidence: PocketGuestExitEvidence? = null
    ): PocketGuestFailure {
        val safe = failure.sanitised(record.id)
        val guestProcess = safe.processName.ifBlank {
            PocketGuestSlots.processName(appCtx.packageName, owner.lease.slot)
        }
        val located = safe.copy(
            report = safe.report.copy(component = "$guestProcess(${safe.pid}) · ${safe.report.component}")
        )
        PocketCrashBarrier.publish(
            located.report,
            PocketRemoteException(located),
            originProcess = guestProcess,
            originPid = located.pid
        )
        if (updateDiagnostics) {
            val fault = "fault=${located.report.stage}:${located.report.errorClass}: ${located.report.message}"
            lastDiagnostics = if (exitEvidence != null) {
                pocketTerminalMountDiagnostics(lastDiagnostics, pocketGuestExitDetail(exitEvidence), fault)
            } else {
                (lastDiagnostics + " " + fault).takeLast(6_000)
            }
            PocketMountDiagnostics.note(
                record.id, record.displayLabel, "isolated-failed:${located.report.stage}", lastDiagnostics
            )
        }
        return located
    }

    private fun fail(owner: Attempt, failure: PocketGuestFailure) {
        if (!active(owner)) return
        noteStartupDeath(owner)
        owner.terminal = true
        stopHeartbeat(owner)
        owner.startupTimeout?.let(main::removeCallbacks)
        owner.frameTimeout?.let(main::removeCallbacks)
        main.removeCallbacks(owner.livenessCheck)
        completeBacks(owner, PocketBackOutcome.RECOVERED)
        val located = publishFailure(owner, failure)
        release(owner, sendClose = false, killImmediately = true, forceEvenIfShared = true)
        attempt = null
        startRequested = false
        showFailure(located)
    }

    private fun localFailure(stage: Stage, message: String, cause: Throwable?): PocketGuestFailure {
        val error = cause?.let { IllegalStateException(message, it) } ?: IllegalStateException(message)
        return PocketGuestFailure(CrashReport.of(record.id, stage, error), "", 0).sanitised(record.id)
    }

    private fun showLoading(status: String? = null) {
        statePanel.removeAllViews()
        statePanel.addView(
            buildPocketLoading(themedCtx, palette, record.displayLabel, onRequestClose, status),
            FrameLayout.LayoutParams(-1, -1)
        )
    }

    private fun showFailure(failure: PocketGuestFailure) {
        surfaceView.visibility = View.INVISIBLE
        statePanel.visibility = View.VISIBLE
        statePanel.removeAllViews()
        statePanel.addView(
            buildPocketFailure(
                themedCtx = themedCtx,
                appCtx = appCtx,
                record = record,
                palette = palette,
                report = failure.report,
                onRetry = ::retry,
                onClose = onRequestClose,
                mode = mode
            ),
            FrameLayout.LayoutParams(-1, -1)
        )
    }

    fun setOverlayInputMode(enabled: Boolean) {
        overlayInputMode = enabled
        if (enabled && !embeddedFocusRequested) {
            surfaceView.clearFocus()
            container.clearFocus()
        }
    }

    fun setContentTouchListener(listener: ((Int) -> Unit)?) {
        contentTouchListener = listener
        touchReportingRequested = listener != null
        val current = attempt
        if (current != null && active(current)) {
            runCatching { current.service?.setTouchReporting(current.sessionId, touchReportingRequested) }
        }
    }

    /** SurfaceView.onFocusChanged is what calls grantEmbeddedWindowFocus for SCVH. */
    fun setEmbeddedInputFocus(focused: Boolean) {
        embeddedFocusRequested = focused
        if (focused) {
            // Force a fresh grant cycle: AOSP SurfaceView only calls
            // grantEmbeddedWindowFocus on a focus *change*, so a SurfaceView that
            // gained local focus while Home's overlay was still NOT_FOCUSABLE has
            // already spent its one grant on a window WMS could not focus.
            // Clear + request re-fires onFocusChanged now that the host window
            // is focusable, instead of waiting for a window-focus callback that
            // may never come again.
            syncEmbeddedFocus(regrant = true)
        } else {
            surfaceView.clearFocus()
            container.clearFocus()
        }
    }

    private fun syncEmbeddedFocus(regrant: Boolean) {
        val owner = attempt
        if (!embeddedFocusRequested || closed || owner == null || !owner.packageReady ||
            owner.surfaceDetached || !surfaceView.isAttachedToWindow
        ) return
        if (regrant) surfaceView.clearFocus()
        if (!surfaceView.hasFocus()) surfaceView.requestFocus()
        if (!surfaceView.hasFocus()) {
            // requestFocus can be deferred until the window-focus traversal
            // lands; retry once after it instead of silently dropping the grant.
            surfaceView.postDelayed(
                {
                    if (embeddedFocusRequested && !closed && !surfaceView.hasFocus()) {
                        surfaceView.requestFocus()
                    }
                },
                EMBEDDED_FOCUS_RETRY_MS
            )
        }
        if (surfaceView.hasFocus() && !owner.embeddedFocusNoted) {
            owner.embeddedFocusNoted = true
            PocketMountDiagnostics.note(
                record.id, record.displayLabel, "isolated-embedded-focus",
                "SurfaceView holds focus: grantEmbeddedWindowFocus can now deliver keys " +
                    "and the IME connection into the guest."
            )
        }
    }

    fun queryTextInput(callback: (Boolean) -> Unit) {
        val current = attempt
        val remote = current?.service
        if (current == null || remote == null || !current.frameReady || current.terminal) {
            callback(false)
            return
        }
        val id = nextTextInputId++
        val request = TextInputRequest(callback)
        current.textInputs.start(id, request)
        request.timeout = Runnable {
            val expired = if (active(current)) current.textInputs.take(id) else null
            if (expired != null && expired.completion.complete()) {
                // Input probing is not Back: a busy guest loses overlay focus but
                // keeps its session and recovery-free UI alive.
                runCatching { expired.value.callback(false) }
            }
        }
        main.postDelayed(request.timeout!!, TEXT_INPUT_REPLY_TIMEOUT_MS)
        try {
            remote.queryTextInput(current.sessionId, id)
        } catch (_: Throwable) {
            val failed = current.textInputs.take(id)
            failed?.value?.timeout?.let(main::removeCallbacks)
            if (failed != null && failed.completion.complete()) {
                runCatching { failed.value.callback(false) }
            }
        }
    }

    fun releaseTextInput() {
        embeddedFocusRequested = false
        val current = attempt
        if (current == null) {
            surfaceView.clearFocus()
            container.clearFocus()
            return
        }
        completeTextInputs(current)
        if (!current.terminal) {
            runCatching { current.service?.releaseTextInput(current.sessionId) }
        }
        // container.clearFocus() alone does not unfocus the descendant
        // SurfaceView, so its last grantEmbeddedWindowFocus(true) would linger.
        surfaceView.clearFocus()
        container.clearFocus()
    }

    fun requestBack(callback: (Boolean) -> Unit) {
        requestBackOutcome { outcome -> callback(outcome != PocketBackOutcome.UNHANDLED) }
    }

    fun requestBackOutcome(callback: (PocketBackOutcome) -> Unit) {
        val current = attempt
        val remote = current?.service
        if (current == null || remote == null || !current.frameReady || current.terminal) {
            callback(PocketBackOutcome.UNHANDLED)
            return
        }
        val id = nextBackId++
        val request = BackRequest(callback)
        current.backs.start(id, request)
        request.timeout = Runnable {
            // Expiry removes the ID before failing the attempt, so a wedged
            // guest's eventual reply cannot complete a second winner or leak.
            // Recovery is terminal for Back but NOT root navigation: keep the
            // failure UI (and a healthy Split peer) alive for Retry/diagnostics.
            val expired = if (active(current)) current.backs.take(id) else null
            if (expired != null && expired.completion.complete()) {
                fail(
                    current,
                    localFailure(
                        Stage.WATCHDOG,
                        "${record.displayLabel} did not answer Back within 1 second. The guest was stopped; Home remained responsive.",
                        null
                    )
                )
                runCatching { expired.value.callback(PocketBackOutcome.RECOVERED) }
            }
        }
        main.postDelayed(request.timeout!!, BACK_REPLY_TIMEOUT_MS)
        try {
            remote.requestBack(current.sessionId, id)
        } catch (error: Throwable) {
            val failedRequest = current.backs.take(id)
            failedRequest?.value?.timeout?.let(main::removeCallbacks)
            val ownsCallback = failedRequest != null && failedRequest.completion.complete()
            fail(current, localFailure(Stage.NAVIGATE, "Could not deliver Back to the guest", error))
            if (ownsCallback && failedRequest != null) {
                runCatching { failedRequest.value.callback(PocketBackOutcome.RECOVERED) }
            }
        }
    }

    fun onHostStart() {
        hostStarted = true
        attempt?.let {
            sendHostState(it, POCKET_HOST_STARTED)
            syncHeartbeat(it)
        }
    }

    fun onHostResume() {
        hostStarted = true
        hostResumed = true
        attempt?.let {
            sendHostState(it, POCKET_HOST_RESUMED)
            syncHeartbeat(it)
        }
    }

    fun onHostPause() {
        hostResumed = false
        releaseTextInput()
        attempt?.let {
            stopHeartbeat(it)
            sendHostState(it, POCKET_HOST_PAUSED)
        }
    }

    fun onHostStop() {
        hostStarted = false
        hostResumed = false
        attempt?.let {
            stopHeartbeat(it)
            sendHostState(it, POCKET_HOST_STOPPED)
        }
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        latestConfiguration = Configuration(newConfig)
        queueRelayout()
    }

    fun destroy() {
        if (closed) return
        closed = true
        embeddedFocusRequested = false
        contentTouchListener = null
        // Preserve one fault record, but a cancelled lookup cannot touch UI or
        // diagnostics belonging to a later mount of the same record.
        pendingProcessExit?.let { completeProcessExit(it, null) }
        generation++
        main.removeCallbacks(heartbeatTick)
        attempt?.let { release(it, sendClose = true, killImmediately = false, forceEvenIfShared = false) }
        attempt = null
        PocketResultRouter.cancelOwner(this)
        container.removeAllViews()
    }

    private fun closeForReset(owner: Attempt): PocketGuestDeathWitness? {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Pocket data reset must close its UI hosts on Home's main thread"
        }
        // Resolve an earlier death once for history, with ownership already
        // revoked so its fallback cannot show UI or overwrite diagnostics for
        // a subsequent mount. The reset kill itself is not reported as a crash.
        generation++
        pendingProcessExit?.let { completeProcessExit(it, null) }
        val pid = owner.remotePid
        val binder = owner.serviceBinder
        val witness = if (pid > 0 && binder != null) {
            PocketGuestDeathWitness(
                pid,
                PocketGuestSlots.processName(appCtx.packageName, owner.lease.slot),
                binder
            )
        } else null
        if (!owner.released) {
            release(owner, sendClose = true, killImmediately = true, forceEvenIfShared = true)
            if (attempt === owner) attempt = null
            if (!closed) {
                closed = true
                container.removeAllViews()
                onRequestClose()
            }
        }
        return witness
    }

    private fun sendHostState(owner: Attempt, explicit: Int? = null) {
        val state = explicit ?: when {
            !hostStarted -> POCKET_HOST_STOPPED
            !hostResumed -> POCKET_HOST_STARTED
            else -> POCKET_HOST_RESUMED
        }
        runCatching { owner.service?.setHostState(owner.sessionId, state) }
    }

    private fun queueRelayout() {
        if (closed || relayoutQueued) return
        relayoutQueued = true
        main.postDelayed({
            relayoutQueued = false
            attempt?.let(::sendRelayout)
        }, 32L)
    }

    private fun sendRelayout(owner: Attempt) {
        if (!active(owner) || !PocketGuestSizePolicy.valid(surfaceView.width, surfaceView.height)) return
        runCatching {
            owner.service?.relayout(
                owner.sessionId, surfaceView.width, surfaceView.height, Configuration(latestConfiguration)
            )
        }
    }

    private fun syncHeartbeat(owner: Attempt) {
        main.removeCallbacks(heartbeatTick)
        owner.heartbeat.reset()
        if (active(owner) && owner.frameReady && hostStarted && hostResumed) {
            main.postDelayed(heartbeatTick, HEARTBEAT_INTERVAL_MS)
        }
    }

    private fun stopHeartbeat(owner: Attempt) {
        main.removeCallbacks(heartbeatTick)
        owner.heartbeat.reset()
    }

    private fun elapsedBetween(startMs: Long, endMs: Long): Long =
        if (startMs > 0L && endMs >= startMs) endMs - startMs else -1L

    private fun showFirstFrame(owner: Attempt, diagnostics: String?) {
        if (!active(owner) || owner.frameReady) return
        // A guest pre-draw is not proof that Android has created the host layer.
        if (!surfaceView.holder.surface.isValid) {
            owner.pendingFirstFrame = diagnostics.orEmpty()
            return
        }
        owner.pendingFirstFrame = null
        owner.frameReady = true
        PocketGuestCompatibilityRegistry.recordFrameDrawn(record.id)
        owner.frameTimeout?.let(main::removeCallbacks)
        val frameAt = SystemClock.elapsedRealtime()
        val bindToFrameMs = owner.firstFrameLatencyMs ?: run {
            elapsedBetween(owner.startedElapsedMs, frameAt).coerceAtLeast(0L)
                .also { owner.firstFrameLatencyMs = it }
        }
        val phaseTiming = owner.startupPhaseTiming ?: run {
            val totalMs = bindToFrameMs
            val bindMs = elapsedBetween(owner.startedElapsedMs, owner.acceptedAtElapsedMs)
            val guestMs = elapsedBetween(owner.acceptedAtElapsedMs, owner.surfaceAttachedAtElapsedMs)
            val surfaceMs = elapsedBetween(owner.surfaceAttachedAtElapsedMs, frameAt)
            "startupMs=$totalMs bindMs=$bindMs guestToSurfaceMs=$guestMs surfaceToPreDrawMs=$surfaceMs"
                .also { owner.startupPhaseTiming = it }
        }
        // Android guest pre-draw is neither WebView first contentful paint nor
        // AEM catalog completion. Cache all initial-attempt timings across rebinds.
        val detail = diagnostics.orEmpty().take(1_150).ifBlank { "guest first frame drawn" }
        lastDiagnostics = "$detail $phaseTiming guestBindToFirstPreDrawMs=$bindToFrameMs".take(1_500)
        PocketMountDiagnostics.note(record.id, record.displayLabel, "isolated-first-frame", lastDiagnostics)
        statePanel.visibility = View.GONE
        if (shouldGrantEmbeddedWindowFocus(overlayInputMode, hostResumed, embeddedFocusRequested)) {
            // PR #284 opened floats NOT_FOCUSABLE to prevent a phone-wide key
            // freeze. Requesting SCVH focus here would bypass that guarantee via
            // grantEmbeddedWindowFocus before any text editor was tapped.
            if (overlayInputMode) syncEmbeddedFocus(regrant = false) else surfaceView.requestFocus()
        }
        syncHeartbeat(owner)
    }

    private fun launchExternal(
        owner: Attempt,
        navigationId: Int,
        incoming: Intent,
        options: Bundle?,
        forResult: Boolean
    ) {
        try {
            if (!mayForwardExternalIntent(
                record.sourcePackage,
                incoming,
                resolvePocketIntent(appCtx.packageManager, incoming)
            )) {
                externalFailure(owner, navigationId, "Containment refused a self-package Intent at the Home boundary")
                return
            }
            val host = (hostActivityProvider?.invoke() ?: hostActivity)
                ?.takeIf { !it.isFinishing && !it.isDestroyed }
            if (forResult) {
                fun launchWithHost(resultHost: Activity) {
                    if (!active(owner)) {
                        OeaHnsFloatHostActivity.releaseIfUnused()
                        return
                    }
                    val liveHost = resultHost.takeIf { !it.isFinishing && !it.isDestroyed }
                    if (liveHost == null) {
                        externalFailure(owner, navigationId, "OEA's Activity host is unavailable for this app result")
                        return
                    }
                    val launched = PocketResultRouter.launch(this, liveHost, incoming, options) { resultCode, data ->
                        if (active(owner)) {
                            runCatching {
                                owner.service?.deliverExternalResult(owner.sessionId, navigationId, resultCode, data)
                            }
                        }
                    }
                    if (!launched) externalFailure(owner, navigationId, "Android could not launch the requested app result")
                }
                if (host != null) {
                    launchWithHost(host)
                } else {
                    // API 33+ isolated Pocket needs no transparent Activity just
                    // to draw. Create the result host only when the guest actually
                    // asks Android to launch an Activity for a result.
                    OeaHnsFloatHostActivity.obtain(
                        appCtx,
                        then = ::launchWithHost,
                        onUnavailable = {
                            externalFailure(
                                owner,
                                navigationId,
                                "Android could not start OEA's Activity host for this app result"
                            )
                        }
                    )
                }
                return
            }
            val launchContext: Context = host ?: appCtx
            val outgoing = Intent(incoming).apply {
                if (launchContext !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launchContext is Activity) launchContext.startActivity(outgoing, options)
            else launchContext.startActivity(outgoing)
        } catch (error: Throwable) {
            // BadParcelableException, ActivityNotFoundException and SecurityException
            // all stay on the guest's navigation path, never Home's uncaught handler.
            externalFailure(owner, navigationId, "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
        }
    }

    private fun externalFailure(owner: Attempt, navigationId: Int, message: String) {
        if (!active(owner)) return
        runCatching {
            owner.service?.deliverExternalFailure(owner.sessionId, navigationId, message.take(1_200))
        }
    }

    private fun completeBacks(owner: Attempt, outcome: PocketBackOutcome = PocketBackOutcome.UNHANDLED) {
        owner.backs.drain().forEach { entry ->
            entry.value.timeout?.let(main::removeCallbacks)
            if (entry.completion.complete()) runCatching { entry.value.callback(outcome) }
        }
    }

    private fun completeTextInputs(owner: Attempt) {
        owner.textInputs.drain().forEach { entry ->
            entry.value.timeout?.let(main::removeCallbacks)
            if (entry.completion.complete()) runCatching { entry.value.callback(false) }
        }
    }

    private fun release(
        owner: Attempt,
        sendClose: Boolean,
        killImmediately: Boolean,
        forceEvenIfShared: Boolean
    ) {
        if (owner.released) return
        owner.released = true
        owner.terminal = true
        stopHeartbeat(owner)
        owner.startupTimeout?.let(main::removeCallbacks)
        owner.frameTimeout?.let(main::removeCallbacks)
        main.removeCallbacks(owner.livenessCheck)
        completeBacks(owner)
        completeTextInputs(owner)
        if (sendClose) runCatching { owner.service?.close(owner.sessionId) }
        PocketResultRouter.cancelOwner(this)
        owner.registryHandle?.let { handle ->
            PocketGuestProcessRegistry.release(record.id, handle, SystemClock.elapsedRealtime())
        }
        owner.registryHandle = null
        val remote = owner.service
        val binder = owner.serviceBinder
        if (binder != null) runCatching { binder.unlinkToDeath(owner.death, 0) }
        owner.service = null
        owner.serviceBinder = null
        if (owner.binding) {
            owner.binding = false
            runCatching { appCtx.unbindService(owner.connection) }
        }
        val stillLeased = PocketGuestProcessRegistry.isSlotLeased(owner.lease.slot)
        if (forceEvenIfShared && stillLeased) {
            PocketGuestProcessRegistry.quarantineSlot(owner.lease.slot, SystemClock.elapsedRealtime())
        }
        if (!shouldRetirePocketSlot(forceEvenIfShared, stillLeased) || remote == null) return
        if (killImmediately) {
            forceKill(owner.lease.slot, owner.remotePid, binder)
        } else {
            main.postDelayed({
                forceKill(owner.lease.slot, owner.remotePid, binder)
            }, GRACEFUL_CLOSE_MS)
        }
    }

    private fun forceKill(slot: Int, pid: Int, binder: IBinder?) {
        val alive = binder?.isBinderAlive == true
        val expected = PocketGuestSlots.processName(appCtx.packageName, slot)
        val cmdline = runCatching {
            File("/proc/$pid/cmdline").inputStream().use { input ->
                val bytes = ByteArray(256)
                val count = input.read(bytes)
                if (count <= 0) "" else String(bytes, 0, count, Charsets.UTF_8)
            }
        }.getOrNull()
        if (shouldForceKillPocketProcess(pid, alive, expected, cmdline)) {
            runCatching { Process.killProcess(pid) }
                .onFailure { OeaFaultShield.note("pocket:guest-retire", it) }
        }
    }

    private fun active(owner: Attempt): Boolean =
        !closed && !owner.terminal && !owner.released && attempt === owner && generation == owner.id

    private companion object {
        const val START_TIMEOUT_MS = 40_000L
        const val FRAME_TIMEOUT_MS = 8_000L
        const val HEARTBEAT_INTERVAL_MS = 4_000L
        const val BACK_REPLY_TIMEOUT_MS = 1_000L
        const val TEXT_INPUT_REPLY_TIMEOUT_MS = 240L
        const val EMBEDDED_FOCUS_RETRY_MS = 150L
        const val PROCESS_EXIT_TIMEOUT_MS = 1_300L
        const val GRACEFUL_CLOSE_MS = 650L
        /** How long a connected guest binder has to report its PID before it is dead. */
        const val LIVENESS_CHECK_MS = 1_500L
    }
}
