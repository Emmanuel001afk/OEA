package com.oea.launcher.gameboost

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.oea.launcher.assistant.OeaAssistant
import com.oea.launcher.privilege.OeaPrivileges
import com.oea.launcher.fault.OeaFaultShield
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

class OeaGameBoostService : Service() {
    private class MemoryMetricsView(context: Context) : TextView(context) {
        var ramFraction = 0f
            set(value) { field = value.coerceIn(0f, 1f); invalidate() }
        var virtualFraction = 0f
            set(value) { field = value.coerceIn(0f, 1f); invalidate() }
        var ramUsedMb = 0.0
            set(value) { field = value; invalidate() }
        var ramTotalMb = 0.0
            set(value) { field = value; invalidate() }
        var virtualUsedMb = 0.0
            set(value) { field = value; invalidate() }
        var virtualTotalMb = 0.0
            set(value) { field = value; invalidate() }
        var lowMemory = false
            set(value) { field = value; invalidate() }

        private val track = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(5).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
            color = 0x55343A48
        }
        private val progress = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(6).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
        }
        private val label = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            color = Color.WHITE
        }
        private val percent = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            color = Color.WHITE
        }
        private val detail = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            color = 0xFFBFC6D8.toInt()
        }
        private val glow = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(10).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
        }
        private val highlight = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
            color = 0xFFEAFBFF.toInt()
        }
        private val orbit = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
        }
        private var ringProgress = 0f
        private var ringAnimator: android.animation.ValueAnimator? = null

        private fun syncRingAnimation() {
            if (isAttachedToWindow && isShown) {
                if (ringAnimator?.isRunning == true) return
                val travel = android.animation.Keyframe.ofFloat(0f, 0f)
                val arrival = android.animation.Keyframe.ofFloat(0.78f, 1f)
                val pauseAtEdge = android.animation.Keyframe.ofFloat(1f, 1f)
                val motion = android.animation.PropertyValuesHolder.ofKeyframe(
                    "ringProgress", travel, arrival, pauseAtEdge
                )
                ringAnimator = android.animation.ValueAnimator.ofPropertyValuesHolder(motion).apply {
                    duration = 2600L
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    interpolator = android.view.animation.LinearInterpolator()
                    addUpdateListener {
                        ringProgress = it.getAnimatedValue("ringProgress") as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                ringAnimator?.cancel()
                ringAnimator = null
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            syncRingAnimation()
        }

        override fun onDetachedFromWindow() {
            ringAnimator?.cancel()
            ringAnimator = null
            super.onDetachedFromWindow()
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            syncRingAnimation()
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            syncRingAnimation()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(dp(220))
            val desiredHeight = dp(86)
            setMeasuredDimension(width, resolveSize(desiredHeight, heightMeasureSpec))
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val available = width - paddingLeft - paddingRight
            val diameter = minOf(dp(68), ((available - dp(14)) / 2).coerceAtLeast(dp(56)))
            val radius = diameter / 2f - dp(4)
            val centerY = dp(34).toFloat()
            val leftCenterX = paddingLeft + available / 4f
            val rightCenterX = paddingLeft + available * 3f / 4f

            drawGauge(
                canvas, leftCenterX, centerY, radius,
                ramFraction, "RAM",
                String.format(Locale.US, "%.0f%%", ramFraction * 100.0),
                String.format(Locale.US, "%.0f / %.0f MB", ramUsedMb, ramTotalMb),
                0xFF4D7CFF.toInt(),
                0xFF31D8FF.toInt(),
                0xFF4DE5B5.toInt()
            )
            drawGauge(
                canvas, rightCenterX, centerY, radius,
                virtualFraction, "VIRTUAL RAM",
                if (virtualTotalMb > 0) String.format(Locale.US, "%.0f%%", virtualFraction * 100.0) else "—",
                if (virtualTotalMb > 0) String.format(Locale.US, "%.0f / %.0f MB", virtualUsedMb, virtualTotalMb) else "not exposed",
                0xFF27D9B7.toInt(),
                0xFF4D7CFF.toInt(),
                0xFF9DFF8A.toInt()
            )
        }

        private fun drawGauge(
            canvas: android.graphics.Canvas,
            cx: Float,
            cy: Float,
            radius: Float,
            fraction: Float,
            name: String,
            percentage: String,
            value: String,
            color: Int,
            secondaryColor: Int,
            tertiaryColor: Int
        ) {
            canvas.drawCircle(cx, cy, radius, track)
            val bounds = android.graphics.RectF(cx - radius, cy - radius, cx + radius, cy + radius)
            orbit.color = (secondaryColor and 0x00FFFFFF) or (0x50 shl 24)
            canvas.drawArc(bounds, 0f, 360f, false, orbit)

            val sweep = fraction.coerceIn(0f, 1f) * 360f
            if (sweep > 0f) {
                val firstSweep = minOf(sweep, 120f)
                val secondSweep = (sweep - 120f).coerceAtLeast(0f).coerceAtMost(120f)
                val thirdSweep = (sweep - 240f).coerceAtLeast(0f)
                glow.color = (color and 0x00FFFFFF) or (0x48 shl 24)
                canvas.drawArc(bounds, -90f, sweep, false, glow)
                progress.color = color
                canvas.drawArc(bounds, -90f, firstSweep, false, progress)
                if (secondSweep > 0f) {
                    progress.color = secondaryColor
                    canvas.drawArc(bounds, -90f + firstSweep, secondSweep, false, progress)
                }
                if (thirdSweep > 0f) {
                    progress.color = tertiaryColor
                    canvas.drawArc(bounds, -90f + firstSweep + secondSweep, thirdSweep, false, progress)
                }

                // A bright comet travels smoothly, eases to the edge, pauses,
                // then restarts cleanly rather than endlessly rolling at one speed.
                val glintSweep = minOf(26f, sweep)
                val glintStart = -90f + ringProgress * 360f
                glow.color = (secondaryColor and 0x00FFFFFF) or (0xA0 shl 24)
                canvas.drawArc(bounds, glintStart, glintSweep, false, glow)
                highlight.color = 0xFFEAFBFF.toInt()
                canvas.drawArc(bounds, glintStart, minOf(12f, glintSweep), false, highlight)
            }

            label.textSize = dp(if (name.length > 6) 7 else 8).toFloat()
            label.color = 0xFFE2F6FF.toInt()
            canvas.drawText(name, cx, cy - dp(3).toFloat(), label)

            percent.textSize = dp(14).toFloat()
            percent.color = Color.WHITE
            canvas.drawText(percentage, cx, cy + dp(15).toFloat(), percent)

            detail.textSize = dp(8).toFloat()
            canvas.drawText(value, cx, cy + radius + dp(12).toFloat(), detail)
        }

        private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    }

    @Volatile private var lastForegroundEventAt = 0L
    @Volatile private var lastForegroundSource = "not-queried"
    @Volatile private var lastForegroundQueryError: String? = null
    /**
     * True when the latest foreground answer came from an ACTIVITY_RESUMED
     * event (or the cache built from one). Only that kind of answer is treated
     * as evidence that an app really moved to the front.
     *
     * UsageStats is bucketed history that Android flushes periodically. Under
     * sustained load its `lastTimeUsed` values lag behind, so a package picked
     * from it is a guess, not a transition. Ending a live session on a guess is
     * what removed the floating control while the user was still in the game.
     */
    @Volatile private var lastForegroundEvidenceFresh = false
    /**
     * Cold-start value from UsageStats. Kept strictly separate from
     * [lastKnownForegroundPackage] so a coarse guess can never displace a real
     * resumed-event cache and then be treated as fresh on the next poll.
     */
    @Volatile private var bootstrapPackage: String? = null

    // Diagnostics stay in Logcat and are written only on state changes, never
    // on a timer: the old per-tick heartbeat cost binder calls every second.
    private fun diagnostic(priority: Int, message: String) {
        android.util.Log.println(priority, "OeaGameBoost", message)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var overlay: View? = null
    private var panelView: View? = null
    private var wakeOverlay: View? = null
    private var lastWakeTapAt: Long = 0L
    @Volatile private var activeGame: String? = null
    @Volatile private var foregroundActivityClass: String? = null
    // UsageEvents reports lifecycle transitions, not continuous foreground state.
    // Keep the last resumed package so a long-running game does not look like
    // "no foreground app" merely because its last resume was over 30 seconds ago.
    @Volatile private var lastKnownForegroundPackage: String? = null
    private var lastLoggedHandleVisibility: Int? = null
    // Continuous spectrum for the "rgb" colour mode (the last Game Boost swatch).
    private var rainbowAnimator: android.animation.ValueAnimator? = null
    private var rainbowHue = 0f
    private var lastPaintedHue = -1f
    private val argb = android.animation.ArgbEvaluator()
    private val networkReaderLazy = lazy { OeaNetworkQualityReader(this) }
    private val networkQualityReader by networkReaderLazy

    /** The app that looked like it replaced the game; confirmed after a short delay. */
    private var leaveCandidate: String? = null
    /** When the running session began (wall clock for Usage events, uptime for the grace period). */
    private var sessionStartedWall = 0L
    private var sessionStartedUptime = 0L
    @Volatile private var screenInteractive = true
    private var screenReceiverRegistered = false
    private var usageAccessCheckedAt = 0L
    private var usageAccessCached = false

    private val confirmLeave = Runnable { confirmLeaving() }
    private var waitingForGame = false
    private val idleWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task -> Thread(task, "oea-game-return").apply { isDaemon = true } }
    private val idleQueryRunning = AtomicBoolean(false)
    private val watchForReturn = object : Runnable {
        override fun run() {
            if (!waitingForGame || !screenInteractive) return
            if (!OeaGameBoostStore.enabled(this@OeaGameBoostService) || !OeaGameBoost.usageAccess(this@OeaGameBoostService)) {
                endSession("detection disabled")
                return
            }
            if (OeaAssistant.isConnected()) { endSession("Assistant handles game detection"); return }
            if (idleQueryRunning.compareAndSet(false, true)) {
                idleWorker.execute {
                    val front = runCatching { OeaGameBoost.lastResumedPackage(this@OeaGameBoostService, 30_000L) }.getOrNull()
                    handler.post {
                        idleQueryRunning.set(false)
                        val pkg = front?.first
                        if (waitingForGame && screenInteractive && pkg != null && pkg != packageName && OeaGameBoostStore.isGame(this@OeaGameBoostService, pkg)) beginSession(pkg)
                    }
                }
            }
            handler.postDelayed(this, 2_000L)
        }
    }


    private class OverlayMetricsSnapshot(
        val usedMb: Double,
        val totalMb: Double,
        val lowMemory: Boolean,
        val includePanel: Boolean,
        val virtualUsedMb: Double,
        val virtualTotalMb: Double,
        val batteryLabel: String,
        val batteryCaption: String,
        val networkQuality: OeaNetworkQuality?
    )

    private val tickRunning = AtomicBoolean(false)

    private fun sampleOverlayMetrics(game: String?, includePanel: Boolean): OverlayMetricsSnapshot {
        val info = ActivityManager.MemoryInfo()
        runCatching { getSystemService(ActivityManager::class.java)?.getMemoryInfo(info) }
        val totalMb = info.totalMem / (1024.0 * 1024.0)
        val availableMb = info.availMem / (1024.0 * 1024.0)
        val usedMb = (totalMb - availableMb).coerceAtLeast(0.0)
        if (!includePanel) {
            return OverlayMetricsSnapshot(usedMb, totalMb, info.lowMemory, false, 0.0, 0.0, "", "", null)
        }
        val virtual = runCatching { virtualRamMb() }.getOrDefault(0.0 to 0.0)
        val reading = com.oea.launcher.power.OeaBatteryState.read(this)
        val net = runCatching { networkQualityReader.read(game) }.getOrNull()
        return OverlayMetricsSnapshot(
            usedMb = usedMb,
            totalMb = totalMb,
            lowMemory = info.lowMemory,
            includePanel = true,
            virtualUsedMb = virtual.first,
            virtualTotalMb = virtual.second,
            batteryLabel = reading.label,
            batteryCaption = com.oea.launcher.power.OeaBatteryMath.hudCaption(reading.status, reading.plugged),
            networkQuality = net
        )
    }

    /**
     * Session monitor. It runs only while a game session is active and the
     * screen is on. Foreground polling and heavy telemetry reads run on
     * [idleWorker] so the main thread stays responsive during gameplay.
     */
    private val tick = object : Runnable {
        override fun run() {
            val self = this
            val game = activeGame
            if (game == null || !screenInteractive) return
            val panelVisible = panelView?.visibility == View.VISIBLE
            if (!tickRunning.compareAndSet(false, true)) {
                handler.postDelayed(this, pollIntervalMs())
                return
            }
            val queued = runCatching {
                idleWorker.execute {
                    val result = runCatching {
                        val (front, fresh) = pollForeground()
                        val cls = foregroundActivityClass
                        val evidenceAt = polledEvidenceAt
                        val metrics = sampleOverlayMetrics(game, panelVisible)
                        QuadPoll(front, fresh, cls, evidenceAt, metrics)
                    }
                    handler.post {
                        tickRunning.set(false)
                        result.onSuccess { poll ->
                            try {
                                if (activeGame == null || !screenInteractive) return@onSuccess
                                evaluateForeground(poll.front, poll.fresh, poll.className, poll.evidenceAt)
                                activeGame?.let {
                                    ensureOverlayForActiveGame()
                                    updateOverlay(poll.metrics)
                                }
                            } catch (error: Throwable) {
                                OeaFaultShield.note("game-boost:monitor", error)
                                diagnostic(android.util.Log.ERROR, "session monitor error=${error.javaClass.name}:${error.message}")
                            }
                        }.onFailure { error ->
                            OeaFaultShield.note("game-boost:monitor", error)
                            diagnostic(android.util.Log.ERROR, "session monitor error=${error.javaClass.name}:${error.message}")
                        }
                        if (activeGame != null && screenInteractive) {
                            handler.removeCallbacks(self)
                            handler.postDelayed(self, pollIntervalMs())
                        }
                    }
                }
            }.isSuccess
            if (!queued) tickRunning.set(false)
        }
    }

    private class QuadPoll(
        val front: String?,
        val fresh: Boolean,
        val className: String?,
        val evidenceAt: Long,
        val metrics: OverlayMetricsSnapshot
    )

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Broadcast entry point: contained like every other OEA callback so
            // a bad intent can never take the launcher process down.
            OeaFaultShield.guard("game-boost:screen") {
                handleScreenIntent(intent)
            }
        }

        private fun handleScreenIntent(intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Nothing to watch while the screen is off; the session (and
                    // its overlay) simply waits for the user to come back.
                    screenInteractive = false
                    handler.removeCallbacks(tick)
                    handler.removeCallbacks(watchForReturn)
                    handler.removeCallbacks(confirmLeave)
                    leaveCandidate = null
                    stopRainbowAnimation()
                    panelView?.let(::stopPanelColorAnimation)
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenInteractive = true
                    handler.removeCallbacks(tick)
                    if (activeGame != null) {
                        restartPaletteAnimation()
                        handler.postDelayed(tick, 800L)
                    } else if (waitingForGame) {
                        handler.postDelayed(watchForReturn, 800L)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // The launcher must survive its own services: everything after the
        // framework's own setup runs inside the fault shield.
        OeaFaultShield.guard("game-boost:create") {
            OeaGameBoost.attach(this)
            screenInteractive = runCatching { getSystemService(android.os.PowerManager::class.java)?.isInteractive }.getOrNull() ?: true
            createChannel()
            var promoted = false
            try {
                val notification = try { sessionNotification(null) } catch (e: Throwable) {
                    android.util.Log.w("OeaGameBoost", "Notification build failed", e)
                    fallbackNotification()
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIFICATION_ID, notification, if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                promoted = true
            } catch (e: Throwable) {
                diagnostic(android.util.Log.WARN, "Game Boost could not enter the foreground: ${e.javaClass.simpleName}:${e.message}")
                try {
                    val fallback = fallbackNotification()
                    if (Build.VERSION.SDK_INT >= 29) {
                        startForeground(NOTIFICATION_ID, fallback, if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
                    } else {
                        startForeground(NOTIFICATION_ID, fallback)
                    }
                    promoted = true
                } catch (e2: Throwable) {
                    android.util.Log.e("OeaGameBoost", "Fallback promotion failed", e2)
                }
            }
            if (!promoted) {
                stopSelf()
                return@guard
            }
            registerScreenReceiver()
            // A fresh service means no game is in front of it yet. An open
            // record here can only be a debt a previous session left behind —
            // killed before it could put the phone back. Settle it now, so the
            // session that is about to start records a true baseline instead of
            // inheriting the silence of a game the user already left.
            OeaGameBoostSessionState.restoreIfOrphaned(this, sessionRunning = false)
            diagnostic(
                android.util.Log.INFO,
                "service ready overlay=${com.oea.launcher.privilege.OeaPrivileges.canOverlay(this)} enabled=${OeaGameBoostStore.enabled(this)}"
)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        OeaFaultShield.value("game-boost:command", START_NOT_STICKY) {
            when (intent?.action) {
                OeaGameBoost.ACTION_START_SESSION -> {
                    val game = intent.getStringExtra(OeaGameBoost.EXTRA_PACKAGE)
                    if (!game.isNullOrBlank() && OeaGameBoostStore.enabled(this)) beginSession(game)
                }
                OeaGameBoost.ACTION_END_SESSION -> endSession("ended from the notification")
                ACTION_REFRESH -> refreshSession()
            }
            // A Usage Access return watcher can remain idle with a visible notification.
            if (activeGame == null && !waitingForGame) {
                // Nothing is playing, so nothing may stay changed for a game.
                OeaGameBoostSessionState.restoreIfOrphaned(this, sessionRunning = false)
                stopForegroundCompat()
                stopSelf()
            }
            START_NOT_STICKY
        }

    override fun onDestroy() {
        OeaFaultShield.guard("game-boost:destroy") {
            diagnostic(android.util.Log.INFO, "service onDestroy activeGame=$activeGame")
            waitingForGame = false
            handler.removeCallbacksAndMessages(null)
            idleWorker.shutdownNow()
            activeGame?.let(::deactivate)
            activeGame = null
            // Last line of defence: this service must never die holding the
            // phone's Do Not Disturb for a game that is no longer running.
            OeaGameBoostSessionState.restoreIfOrphaned(this, sessionRunning = false)
            removeWakeOverlay()
            removeOverlay()
            if (screenReceiverRegistered) runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
            if (networkReaderLazy.isInitialized()) networkQualityReader.close()
            OeaGameBoost.detach(this)
        }
        @Suppress("DEPRECATION")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    internal fun currentGame(): String? = activeGame

    /** Starts (or switches) the session for [game]; called from OeaGameBoost on the main thread. */
    internal fun beginSession(game: String) {
        if (!OeaGameBoostStore.enabled(this)) return
        val previous = activeGame
        waitingForGame = false
        handler.removeCallbacks(watchForReturn)
        cancelLeave()
        if (previous == game) {
            // The same game reported again. The phone's own state drifts while a
            // session runs — Do Not Disturb flipped back on by hand, a panel
            // switch changed from Game Boost — so the panel's choices are put
            // back on the phone before anything is repainted. Re-entering the
            // game you just left must behave exactly like entering a new one.
            applyGameDndPreference()
            ensureOverlayForActiveGame()
            updateOverlay()
            return
        }
        // Opens once per continuous session: switching games must not overwrite
        // the pre-game baseline with a value Game Boost itself set.
        OeaGameBoostSessionState.open(this, game)
        if (previous != null) {
            // Switching straight from one game to another keeps the session
            // record (and so the same baseline) but rebuilds the overlay.
            setKeepScreenOn(false)
            removeWakeOverlay()
            removeOverlay()
        }
        activeGame = game
        lastKnownForegroundPackage = game
        foregroundActivityClass = null
        sessionStartedWall = System.currentTimeMillis()
        sessionStartedUptime = android.os.SystemClock.uptimeMillis()
        diagnostic(android.util.Log.INFO, "session start game=$game previous=$previous")
        activate(game)
        panelView?.let(::closePanel)
        updateOverlay()
        updateSessionNotification()
        handler.removeCallbacks(tick)
        // The first check runs almost immediately so a missing or
        // damaged overlay is repaired within a blink of entering
        // the game; later checks keep the normal interval.
        if (screenInteractive) handler.postDelayed(tick, FIRST_TICK_DELAY_MS)
    }

    /** Ends the session and restores DND; optionally keep a visible return watcher. */
    internal fun endSession(reason: String, watchForReturn: Boolean = false) {
        val ending = activeGame
        diagnostic(android.util.Log.INFO, "session end game=$ending reason=$reason")
        handler.removeCallbacks(tick)
        cancelLeave()
        activeGame = null
        ending?.let(::deactivate)
        removeWakeOverlay()
        removeOverlay()
        val shouldWatch = watchForReturn && ending != null && !OeaGameBoostStore.isOeaGameKey(ending) &&
            OeaGameBoostStore.enabled(this) && !OeaAssistant.isConnected() && OeaGameBoost.usageAccess(this)
        waitingForGame = shouldWatch
        handler.removeCallbacks(this.watchForReturn)
        if (shouldWatch) {
            updateSessionNotification()
            if (screenInteractive) handler.postDelayed(this.watchForReturn, 2_000L)
            return
        }
        stopForegroundCompat()
        stopSelf()
    }

    /** OEA Home is in front: the game was left. */
    internal fun onHomeShown() {
        if (activeGame == null) return
        if (OeaGameBoostStore.prefs(this).getBoolean("capture_active", false)) return
        endSession("OEA Home resumed", watchForReturn = true)
    }

    /** Settings changed in Game Boost: refresh the running overlay (never starts a session). */
    internal fun refreshSession() {
        restartPaletteAnimation()
        activeGame?.let {
            // A switch moved in the panel while a game is running takes effect
            // now, not the next time the game is opened: turning Do Not Disturb
            // off mid-match has to unsilence the phone immediately.
            applyGameDndPreference()
            ensureOverlayForActiveGame()
            updateOverlay()
        }
    }

    /** A foreground report from OEA Assistant (event driven). */
    internal fun onForegroundReported(packageName: String, className: String?, fresh: Boolean) {
        if (activeGame == null) return
        lastKnownForegroundPackage = packageName
        foregroundActivityClass = className
        evaluateForeground(packageName, fresh, className, System.currentTimeMillis())
    }

    private fun pollIntervalMs(): Long = if (OeaAssistant.isConnected()) 5_000L else 2_000L

    /** Wall-clock time of the evidence behind the latest [pollForeground] answer. */
    @Volatile private var polledEvidenceAt = 0L

    /** The package in front and whether that answer is real lifecycle evidence. */
    private fun pollForeground(): Pair<String?, Boolean> {
        OeaAssistant.foregroundPackage()?.let {
            polledEvidenceAt = System.currentTimeMillis()
            return it to true
        }
        if (!isUsageAccessGrantedCached()) return null to false
        val front = foregroundPackage()
        polledEvidenceAt = lastForegroundEventAt
        return front to lastForegroundEvidenceFresh
    }

    /**
     * Decides what a foreground report means for the running session. Short
     * system surfaces, OEA's own capture/consent screens and stale UsageStats
     * guesses never end a session; another app ends it only if it is still in
     * front after a short confirmation delay (an ad or sign-in sheet while a
     * game loads does not remove the control). OEA Home ends it at once.
     */
    private fun evaluateForeground(front: String?, fresh: Boolean, className: String?, evidenceAt: Long) {
        val active = activeGame ?: return
        // Evidence from before this session began (e.g. OEA Home's resume just
        // before the game was tapped, while the game is still starting) says
        // nothing about leaving the game.
        val stale = evidenceAt in 1 until sessionStartedWall
        val inGrace = android.os.SystemClock.uptimeMillis() - sessionStartedUptime < SESSION_GRACE_MS
        when {
            front == null -> return
            front != active && stale -> return
            front == active -> {
                cancelLeave()
                applyGameDndPreference()
            }
            front == packageName -> {
                // OEA Home's own onResume ends sessions authoritatively; a polled
                // or reported Home window is trusted only after the launch grace.
                if (className == com.oea.launcher.OeaLauncherActivity::class.java.name && !inGrace) {
                    onHomeShown()
                    return
                }
                when {
                    // A session for a game running inside OEA: the game's own
                    // screen means "still playing"; the hub (or any other OEA
                    // screen, after the launch grace) means the user left it.
                    // Usage access often names OEA's package without naming an
                    // activity — incomplete evidence, so it never ends a
                    // session on its own. OEA Home ends one authoritatively.
                    OeaGameBoostStore.isOeaGameKey(active) && className == null -> cancelLeave()
                    OeaGameBoostStore.isOeaGameKey(active) && isOeaGameScreen(className) -> {
                        cancelLeave()
                        applyGameDndPreference()
                    }
                    OeaGameBoostStore.isOeaGameKey(active) && isGameInterruption(className) -> cancelLeave()
                    OeaGameBoostStore.isOeaGameKey(active) && !inGrace -> endSession("left the game")
                    // Other OEA screens (capture consent, the Wi-Fi panel) are part of the session.
                }
            }
            OeaGameBoostStore.isGame(this, front) -> beginSession(front)
            OeaGameBoostStore.prefs(this).getBoolean("capture_active", false) -> cancelLeave()
            isTransientForegroundPackage(front) || !fresh -> Unit
            leaveCandidate == front -> Unit
            else -> {
                leaveCandidate = front
                handler.removeCallbacks(confirmLeave)
                handler.postDelayed(confirmLeave, if (isHomePackage(front)) HOME_CONFIRM_MS else OTHER_APP_CONFIRM_MS)
            }
        }
    }

    private fun confirmLeaving() {
        val candidate = leaveCandidate ?: return
        leaveCandidate = null
        val active = activeGame ?: return
        val (front, fresh) = pollForeground()
        when {
            front == null || front == active -> Unit
            polledEvidenceAt in 1 until sessionStartedWall -> Unit
            front == candidate || (fresh && !isTransientForegroundPackage(front) && front != packageName &&
                !OeaGameBoostStore.isGame(this, front)) -> endSession("left for $front", watchForReturn = true)
        }
    }

    private fun cancelLeave() {
        leaveCandidate = null
        handler.removeCallbacks(confirmLeave)
    }

    private fun isUsageAccessGrantedCached(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - usageAccessCheckedAt > 30_000L) {
            usageAccessCached = isUsageAccessGranted()
            usageAccessCheckedAt = now
        }
        return usageAccessCached
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        screenReceiverRegistered = runCatching {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(screenReceiver, filter)
            true
        }.getOrDefault(false)
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        }
    }

    private fun gameLabel(game: String?): String {
        if (game == null) return "your game"
        if (OeaGameBoostStore.isOeaGameKey(game)) {
            return OeaGameBoostStore.oeaGameTitles()[OeaGameBoostStore.oeaGameId(game)] ?: "OEA game"
        }
        return runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(game, 0)).toString() }
            .getOrDefault(game.substringAfterLast('.'))
    }

    /** Clearly distinguishes an active game from the Usage Access return watcher. */
    private fun sessionNotification(game: String?): android.app.Notification {
        val open = android.app.PendingIntent.getActivity(
            this, 0, Intent(this, OeaGameBoostActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
)
        val end = android.app.PendingIntent.getService(
            this, 1, Intent(this, OeaGameBoostService::class.java).setAction(OeaGameBoost.ACTION_END_SESSION),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
)
        val builder = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(this, CHANNEL) else {
            @Suppress("DEPRECATION") android.app.Notification.Builder(this)
        }
        return builder
            .setSmallIcon(com.oea.launcher.R.drawable.ic_oea_launcher_monochrome)
            .setContentTitle("Game Boost")
            .setContentText(if (game == null) { if (waitingForGame) "Waiting for a game · Usage access" else "Starting game session" } else "Session active for ${gameLabel(game)}")
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .addAction(android.app.Notification.Action.Builder(null, if (waitingForGame) "Stop watching" else "End session", end).build())
            .build()
    }

    private fun updateSessionNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, sessionNotification(activeGame))
        }
    }

    private fun activate(packageName: String) {
        diagnostic(android.util.Log.INFO, "activate requested game=$packageName overlayPermission=${OeaPrivileges.canOverlay(this)} handlePreferenceVisible=${OeaGameBoostStore.prefs(this).getBoolean("ram_handle_visible", true)} existingOverlayAttached=${overlay?.parent != null}")
        applyGameDndPreference()
        if (OeaPrivileges.canOverlay(this)) {
            // The RAM control is a persistent part of the in-game overlay.
            // A previous game/session may have removed the WindowManager view
            // while leaving a stale reference behind. Rebuild that detached
            // overlay instead of treating the stale reference as valid.
            val currentOverlay = overlay
            if (currentOverlay != null && currentOverlay.parent == null) {
                overlay = null
            }
            showOverlay(packageName)
            (overlay as? android.widget.LinearLayout)?.getChildAt(0)?.let { handle ->
                val visible = OeaGameBoostStore.prefs(this).getBoolean("ram_handle_visible", true)
                handle.visibility = if (visible) View.VISIBLE else View.GONE
                if (visible) removeWakeOverlay() else ensureWakeOverlay()
            }
            if (OeaGameBoostStore.prefs(this).getBoolean("boost", true)) setKeepScreenOn(true)
        } else {
            diagnostic(android.util.Log.ERROR, "activate cannot create overlay: overlay permission denied game=$packageName")
        }
    }
    private fun deactivate(@Suppress("UNUSED_PARAMETER") packageName: String) {
        diagnostic(android.util.Log.WARN, "deactivate called for=$packageName activeGame=$activeGame overlayAttached=${overlay?.parent != null} panelExists=${panelView != null}")
        // A recording still running when the game closes is stopped here, not
        // left going: it is part of the session, and the file is saved.
        OeaGameBoostSessionState.noteRecording(this, OeaGameBoostStore.prefs(this).getBoolean("recording", false))
        OeaGameBoostSessionState.restore(this)
        // Idempotent: covers a session that ended without ever opening a record.
        OeaGameBoostSessionState.stopRecording(this)
        setKeepScreenOn(false)
        removeWakeOverlay()
        removeOverlay()
    }

    private fun isTransientForegroundPackage(packageName: String): Boolean {
        // OEA Home is a real destination, not a transient transition surface.
        // Returning to OEA (including its All Apps drawer) must end the game
        // session so the in-game floating control is removed.
        // Only short-lived system surfaces below are ignored.
        if (packageName in TRANSIENT_PACKAGES) return true
        // The active keyboard can resume its own settings/emoji activities.
        val ime = runCatching {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                ?.substringBefore('/')
        }.getOrNull()
        return ime != null && packageName == ime
    }

    /**
     * The screens an OEA-hosted game actually plays on: the in-hub player, the
     * shared standalone shell, and the launcher's own game icons (Endless Days,
     * Send Off, Chess). The last group is read from the classes themselves so
     * the detection can never drift away from the entries again.
     */
    private val oeaGameScreens: Set<String> = buildSet {
        add("com.oea.launcher.games.OeaGameActivity")
        add(com.oea.games.OeaStandaloneGameActivity::class.java.name)
        addAll(com.oea.launcher.games.oeaGameEntryScreens)
    }

    /** True when [className] is one of the screens an OEA-hosted game actually plays on. */
    private fun isOeaGameScreen(className: String?): Boolean = className != null && className in oeaGameScreens

    /**
     * OEA surfaces that legally appear over a running OEA-hosted game: the
     * screen-record consent/capture UI. Seeing one must not end the session.
     */
    private fun isGameInterruption(className: String?): Boolean = className != null &&
        className.startsWith("com.oea.launcher.gameboost.OeaGameCapture")

    private var homePackagesCache: Set<String>? = null

    /** Launchers (including OEA): returning to one means the game was left. */
    private fun isHomePackage(packageName: String): Boolean {
        val homes = homePackagesCache ?: runCatching {
            packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
).mapNotNull { it.activityInfo?.packageName }.toSet()
        }.getOrDefault(emptySet()).also { homePackagesCache = it }
        return packageName in homes || packageName == this.packageName
    }

    /**
     * Recover the floating control if Android detached its window or a
     * transient WindowManager failure left a stale View reference behind.
     * This repairs the existing handle; it does not add another container.
     */
    private fun ensureOverlayForActiveGame() {
        val game = activeGame ?: return
        if (!OeaPrivileges.canOverlay(this)) return
        val current = overlay
        val root = current as? android.widget.LinearLayout
        val handle = root?.getChildAt(0) as? android.widget.FrameLayout
        val handleLabel = handle?.getChildAt(0) as? TextView
        // An attached but damaged root is not a healthy overlay. Checking only
        // View.parent can leave Game Boost believing its button still exists.
        val structureHealthy = root != null && handle != null && handleLabel != null
        if (current != null && current.parent != null && structureHealthy) return

        diagnostic(android.util.Log.WARN, "overlay recovery required game=$game rootExists=${current != null} rootAttached=${current?.parent != null} rootVisibility=${current?.visibility} handleVisibility=${handle?.visibility} handleAlpha=${handle?.alpha} structureHealthy=$structureHealthy panelExists=${panelView != null} panelAttached=${panelView?.parent != null} panelVisibility=${panelView?.visibility} overlayPermission=${OeaPrivileges.canOverlay(this)}")
        if (current != null) {
            panelView?.let { panel ->
                panel.animate().cancel()
                detachPanelWindow(panel)
            }
            runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(current) }
                .onFailure { error -> diagnostic(android.util.Log.ERROR, "overlay recovery removeView failed=${error.javaClass.name}:${error.message}") }
            overlay = null
            panelView = null
        }
        showOverlay(game)
    }
    private fun showOverlay(packageName: String) {
        val existing = overlay
        if (existing != null) {
            // Only reuse the overlay while it is actually attached to the
            // WindowManager. A stale View reference must never suppress
            // recreation of the OEA RAM button.
            if (existing.parent != null) return
            overlay = null
        }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                diagnostic(android.util.Log.INFO, "overlay root attached game=$packageName visibility=${view.visibility} isShown=${view.isShown}")
            }
            override fun onViewDetachedFromWindow(view: View) {
                diagnostic(android.util.Log.ERROR, "overlay root DETACHED game=$packageName activeGame=$activeGame visibility=${view.visibility} isShown=${view.isShown} handleVisibility=${((view as? android.widget.LinearLayout)?.getChildAt(0)?.visibility)}")
            }
        })
        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xF51A263A.toInt(), 0xF21A1F2B.toInt(), 0xF5101725.toInt())
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0x9955BFFF.toInt())
            }
            elevation = dp(12).toFloat()
            visibility = View.GONE
        }
        val title = TextView(this).apply {
            setTextColor(0xFFF1F8FF.toInt()); textSize = 13f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            text = "◈  OEA GAME BOOST"
            setShadowLayer(dp(5).toFloat(), 0f, 0f, 0x6657C8FF)
        }
        val gameName = TextView(this).apply {
            setTextColor(0xFF78D9FF.toInt()); textSize = 10f
            text = packageName.substringAfterLast('.')
            setPadding(0, dp(2), 0, dp(5))
        }
        val metrics = MemoryMetricsView(this).apply {
            setPadding(dp(4), 0, dp(4), 0)
            contentDescription = "Live RAM and virtual RAM circular gauges"
        }
        // Approximate Slow / Medium / Fast link health stays inside the panel.
        val device = OeaGameStatusStripView(this)
        val controls = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            alpha = 0.98f
        }
        val rowOne = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
        val rowTwo = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
        val dnd = chip("◉  DND")
        val boost = chip("⚡  BOOST")
        val screenshot = chip("▣  SHOT")
        val record = chip("●  RECORD")
        val cleanup = chip("↻  CLEAN RAM")
        rowOne.addView(dnd, chipParams())
        rowOne.addView(boost, chipParams())
        rowOne.addView(screenshot, chipParams())
        val wifi = chip("⌁  WI-FI")
        rowOne.addView(wifi, chipParams())
        rowTwo.addView(record, chipParams())
        rowTwo.addView(cleanup, chipParams())
        controls.addView(rowOne)
        controls.addView(rowTwo, android.widget.LinearLayout.LayoutParams(-1, dp(36)).apply { topMargin = dp(4) })
        dnd.setOnClickListener { toggleDnd(dnd) }
        screenshot.setOnClickListener { launchCapture(OeaGameCaptureActivity.MODE_SCREENSHOT) }
        record.setOnClickListener { toggleRecording(record) }
        wifi.setOnClickListener { openWifiPanel() }
        cleanup.setOnClickListener { cleanBackgroundMemory(cleanup) }
        boost.setOnClickListener {
            val next = !OeaGameBoostStore.prefs(this).getBoolean("boost", true)
            OeaGameBoostStore.prefs(this).edit().putBoolean("boost", next).apply()
            setKeepScreenOn(next)
            boost.animate().scaleX(0.94f).scaleY(0.94f).setDuration(70L).withEndAction {
                boost.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
            }.start()
            updateBoostButton(boost)
        }
        panel.addView(title); panel.addView(gameName); panel.addView(metrics)
        panel.addView(device, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2); bottomMargin = dp(6) })
        panel.addView(controls)

        val handleSize = handleSizePx()
        val handle = android.widget.FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF0A1020.toInt(), 0xFF2357FF.toInt(), 0xFF0B1735.toInt())
            ).apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setStroke(dp(1), 0xAA4D74FF.toInt())
            }
            elevation = dp(7).toFloat()
            contentDescription = "Open OEA RAM controls"
            isClickable = true
            isFocusable = true
        }
        val handleText = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 9f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            text = "OEA\nRAM"
            includeFontPadding = false
            setShadowLayer(dp(4).toFloat(), 0f, 0f, 0xCC6FB8FF.toInt())
        }
        handle.addView(handleText, android.widget.FrameLayout.LayoutParams(handleSize, handleSize).apply {
            gravity = Gravity.CENTER
        })
        panelView = panel
        root.addView(handle, android.widget.LinearLayout.LayoutParams(handleSize, handleSize).apply {
            gravity = Gravity.END
            topMargin = dp(6)
        })
        // Keep the same floating handle above the panel if their bounds overlap.
        // Network quality is shown only inside the expanded panel so it cannot
        // shift, cover, or intercept taps on the floating control.
        handle.bringToFront()
        // A single click on the floating handle toggles the same panel instance.
        // Closing always funnels through closePanel(), shared with CLOSE PANEL.
        handle.setOnClickListener { togglePanel(panel) }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = if (OeaGameBoostStore.prefs(this@OeaGameBoostService).getBoolean("ram_handle_dragged", false)) {
                Gravity.TOP or Gravity.START
            } else {
                overlayGravity()
            }
            if (gravity == (Gravity.TOP or Gravity.START)) {
                x = OeaGameBoostStore.prefs(this@OeaGameBoostService).getInt("ram_handle_x", dp(8))
                y = OeaGameBoostStore.prefs(this@OeaGameBoostService).getInt("ram_handle_y", dp(8))
            } else {
                x = dp(2)
                y = 0
            }
        }
        attachOverlay(wm, root, params, packageName, handle, panel)
    }

    /**
     * Attaches the in-game overlay window, retrying briefly when
     * Android transiently refuses it (a busy SurfaceFlinger, window
     * throttling, or a permission check racing the grant). This is
     * what makes the floating RAM control appear the moment a game
     * comes to the front, instead of sometimes only after the next
     * monitor tick repairs a missing window.
     */
    private fun attachOverlay(
        wm: WindowManager,
        root: View,
        params: WindowManager.LayoutParams,
        game: String,
        handle: View,
        panel: View,
        attempt: Int = 0
    ) {
        runCatching { wm.addView(root, params) }.onSuccess {
            overlay = root
            diagnostic(android.util.Log.INFO, "overlay added game=$game attempt=$attempt rootAttached=${root.parent != null} handleVisibility=${handle.visibility} handleAlpha=${handle.alpha} paramsType=${params.type} flags=${params.flags}")

            handle.setOnTouchListener(buildHandleDragListener(root, handle))
            handle.alpha = 0f
            handle.translationX = dp(10).toFloat()
            handle.animate().alpha(1f).translationX(0f).setDuration(260L)
                .setInterpolator(android.view.animation.PathInterpolator(0.18f, 0.9f, 0.2f, 1f)).start()
            applyHandlePalette(handle)
            applyPanelPalette(panel)
            startRainbowAnimation()
            updateOverlay()
        }.onFailure { error ->
            if (attempt < OVERLAY_ATTACH_ATTEMPTS) {
                diagnostic(android.util.Log.WARN, "overlay attach refused, retrying game=$game attempt=$attempt error=${error.javaClass.simpleName}:${error.message}")
                handler.postDelayed(
                    { attachOverlay(wm, root, params, game, handle, panel, attempt + 1) },
                    overlayRetryDelayMs(attempt)
                )
            } else {
                diagnostic(android.util.Log.ERROR, "overlay creation failed game=$game error=${error.javaClass.name}:${error.message} stack=${android.util.Log.getStackTraceString(error).take(1800)}")
            }
        }
    }

    /** Drag physics for the floating RAM handle itself. */
    private fun buildHandleDragListener(root: View, handle: View): View.OnTouchListener {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startX = 0
            private var startY = 0
            private var downTime = 0L
            private var dragging = false

            override fun onTouch(v: View, event: android.view.MotionEvent): Boolean {
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downTime = event.eventTime
                        downRawX = event.rawX
                        downRawY = event.rawY
                        val current = root.layoutParams as? WindowManager.LayoutParams ?: return false
                        startX = current.x
                        startY = current.y
                        dragging = false
                        return true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!dragging && (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6))) {
                            dragging = true
                            // Once movement crosses the drag threshold, ACTION_UP must not click.
                            handle.animate().cancel()
                            handle.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90L).start()
                        }
                        if (dragging) {
                            val next = root.layoutParams as? WindowManager.LayoutParams ?: return true
                            val bounds = screenBounds(root)
                            next.gravity = Gravity.TOP or Gravity.START
                            next.x = (startX + dx.toInt()).coerceIn(bounds[0], bounds[2])
                            next.y = (startY + dy.toInt()).coerceIn(bounds[1], bounds[3])
                            runCatching { wm.updateViewLayout(root, next) }.onFailure { error -> diagnostic(android.util.Log.ERROR, "handle drag updateViewLayout failed=${error.javaClass.name}:${error.message} attached=${root.parent != null}") }
                            syncPanelToHandle(root)
                        }
                        return true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (dragging) {
                            snapHandleToEdge(root, handle, wm)
                        } else {
                            // The touch listener owns this gesture, so dispatch exactly one click.
                            handle.performClick()
                        }
                        dragging = false
                        return true
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        // A cancelled gesture is not a tap. Never synthesize
                        // clicks here: that could count a drag/window transition
                        // as the second tap needed to close the panel.
                        if (dragging) {
                            handle.animate().cancel()
                            handle.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                        }
                        dragging = false
                        return true
                    }
                }
                return false
            }
        }
    }

    private fun ensureWakeOverlay() {
        if (wakeOverlay != null || OeaGameBoostStore.prefs(this).getBoolean("ram_handle_visible", true)) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val wake = android.view.View(this).apply {
            alpha = 0.01f
            setOnTouchListener { _, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE) {
                    val now = System.currentTimeMillis()
                    if (now - lastWakeTapAt in 1..380L) {
                        lastWakeTapAt = 0L
                        OeaGameBoostStore.prefs(this@OeaGameBoostService).edit().putBoolean("ram_handle_visible", true).apply()
                        removeWakeOverlay()
                        updateOverlay()
                        val root = overlay
                        val handle = (root as? android.widget.LinearLayout)?.getChildAt(0) as? android.widget.FrameLayout
                        handle?.alpha = 0f
                        handle?.animate()?.alpha(1f)?.scaleX(1f)?.scaleY(1f)?.setDuration(220L)?.start()
                    } else {
                        lastWakeTapAt = now
                    }
                }
                false
            }
        }
        val params = WindowManager.LayoutParams(
            1, 1,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = overlayGravity()
            x = if (gravity and Gravity.RIGHT == Gravity.RIGHT) dp(2) else 0
            y = if (gravity and Gravity.BOTTOM == Gravity.BOTTOM) dp(2) else 0
        }
        runCatching {
            wm.addView(wake, params)
            wakeOverlay = wake
            diagnostic(android.util.Log.INFO, "wake overlay attached visiblePreference=false activeGame=$activeGame")
        }.onFailure { error ->
            diagnostic(android.util.Log.ERROR, "wake overlay attach failed=${error.javaClass.name}:${error.message} overlayAttached=${overlay?.parent != null}")
        }
    }

    private fun removeWakeOverlay() {
        val wake = wakeOverlay ?: return
        runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(wake) }
            .onFailure { error -> diagnostic(android.util.Log.ERROR, "wake overlay removeView failed=${error.javaClass.name}:${error.message} attached=${wake.parent != null}") }
        wakeOverlay = null
        diagnostic(android.util.Log.INFO, "wake overlay removal requested activeGame=$activeGame")
        lastWakeTapAt = 0L
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** Returns left, top, maxLeft and maxTop bounds for the overlay window. */
    private fun screenBounds(root: View): IntArray {
        val metrics = resources.displayMetrics
        val width = root.width.takeIf { it > 0 } ?: handleSizePx()
        val height = root.height.takeIf { it > 0 } ?: handleSizePx()
        return intArrayOf(
            0,
            0,
            (metrics.widthPixels - width).coerceAtLeast(0),
            (metrics.heightPixels - height).coerceAtLeast(0)
        )
    }

    private fun snapHandleToEdge(root: View, handle: View, wm: WindowManager) {
        val params = root.layoutParams as? WindowManager.LayoutParams ?: return
        val bounds = screenBounds(root)
        val currentX = params.x.coerceIn(bounds[0], bounds[2])
        val currentY = params.y.coerceIn(bounds[1], bounds[3])
        val distances = intArrayOf(
            currentX,
            bounds[2] - currentX,
            currentY,
            bounds[3] - currentY
        )
        val nearest = distances.indices.minByOrNull { distances[it] } ?: 3
        when (nearest) {
            0 -> params.x = 0
            1 -> params.x = bounds[2]
            2 -> params.y = 0
            else -> params.y = bounds[3]
        }
        params.x = params.x.coerceIn(bounds[0], bounds[2])
        params.y = params.y.coerceIn(bounds[1], bounds[3])
        params.gravity = Gravity.TOP or Gravity.START
        runCatching { wm.updateViewLayout(root, params) }.onFailure { error -> diagnostic(android.util.Log.ERROR, "handle snap updateViewLayout failed=${error.javaClass.name}:${error.message} attached=${root.parent != null}") }
        syncPanelToHandle(root)
        OeaGameBoostStore.prefs(this).edit()
            .putBoolean("ram_handle_dragged", true)
            .putInt("ram_handle_x", params.x)
            .putInt("ram_handle_y", params.y)
            .apply()
        handle.animate().cancel()
        handle.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
    }

    private fun handleSizePx(): Int = when (OeaGameBoostStore.prefs(this).getString("ram_handle_size", "medium")) {
        "small" -> dp(40)
        "large" -> dp(58)
        else -> dp(48)
    }

    private fun overlayGravity(): Int = when (OeaGameBoostStore.prefs(this).getString("ram_handle_corner", "bottom_right")) {
        "top_left" -> Gravity.TOP or Gravity.START
        "top_right" -> Gravity.TOP or Gravity.END
        "bottom_left" -> Gravity.BOTTOM or Gravity.START
        else -> Gravity.BOTTOM or Gravity.END
    }

    private fun chipParams(): android.widget.LinearLayout.LayoutParams =
        android.widget.LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(4) }

    private fun launchCapture(mode: String) {
        OeaGameBoostStore.prefs(this).edit()
            .putBoolean("capture_active", true)
            .putString("capture_mode", mode)
            .apply()
        // Keep the in-game OEA control alive. Recording must remain stoppable
        // from the same floating control after the Android consent sheet closes.
        overlay?.alpha = 1f
        val intent = Intent(this, OeaGameCaptureActivity::class.java).apply {
            putExtra(OeaGameCaptureActivity.EXTRA_MODE, mode)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching { startActivity(intent) }.onFailure {
            OeaGameBoostStore.prefs(this).edit()
                .putBoolean("capture_active", false)
                .putBoolean("recording", false)
                .apply()
            updateOverlay()
        }
    }

    private fun openWifiPanel() {
        val intent = if (Build.VERSION.SDK_INT >= 29) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }
    }

    private fun toggleRecording(button: TextView) {
        val prefs = OeaGameBoostStore.prefs(this)
        if (prefs.getBoolean("recording", false)) {
            startService(Intent(this, OeaGameCaptureService::class.java).setAction(OeaGameCaptureService.ACTION_STOP))
            prefs.edit().putBoolean("recording", false).apply()
            button.text = "RECORD"
        } else if (
            prefs.getBoolean("capture_active", false) &&
            prefs.getString("capture_mode", "") == OeaGameCaptureActivity.MODE_RECORD
        ) {
            // Consent/startup is already in progress; don't launch a second capture session.
            button.text = "STARTING…"
        } else {
            // Do not claim recording has started before Android consent and MediaRecorder.start succeed.
            launchCapture(OeaGameCaptureActivity.MODE_RECORD)
            button.text = "STARTING…"
        }
    }

    private fun cleanBackgroundMemory(button: TextView) {
        val am = getSystemService(ActivityManager::class.java)
        val active = activeGame
        // Android may expose only a subset of other apps' processes, and a
        // successful API call does not prove that RAM was freed. Report requests,
        // not a false "cleaned" success.
        val targets = runCatching {
            am.runningAppProcesses.orEmpty()
                .filter { it.importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_BACKGROUND }
                // Exclude the whole OEA process before expanding pkgList: a
                // multi-package :pocketN entry must never be killed through a
                // secondary package name.
                .filter { process ->
                    packageName !in process.pkgList.orEmpty() &&
                        process.processName != packageName &&
                        process.processName?.startsWith("$packageName:") != true
                }
                .flatMap { it.pkgList.orEmpty().asList() }
                .filter { it != active }
                .distinct()
                .take(24)
        }.getOrDefault(emptyList())
        var requested = 0
        targets.forEach { pkg ->
            if (runCatching { am.killBackgroundProcesses(pkg) }.isSuccess) requested++
        }
        button.text = if (requested > 0) "REQUESTED $requested" else "NO TARGETS"
        handler.postDelayed({ button.text = "↻  CLEAN RAM" }, 1600L)
        updateOverlay()
    }

    private fun chip(label: String): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(0xFFF2F8FF.toInt())
        textSize = 9.5f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF1B2B40.toInt(), 0xFF172234.toInt())
        ).apply {
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), 0x7750BFFF)
        }
        elevation = dp(2).toFloat()
        isClickable = true
        isFocusable = true
        setPadding(dp(3), 0, dp(3), 0)
        // Responsive press feedback; returning false preserves the normal click action.
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    view.animate().cancel()
                    view.animate().scaleX(0.96f).scaleY(0.96f).alpha(0.88f)
                        .setDuration(80L).start()
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    view.animate().cancel()
                    view.animate().scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(150L)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .start()
                }
            }
            false
        }
    }

    private fun actionAccent(label: String): Int = when {
        label.contains("DND", ignoreCase = true) -> 0xFF39D8FF.toInt()
        label.contains("BOOST", ignoreCase = true) -> 0xFF568BFF.toInt()
        label.contains("SHOT", ignoreCase = true) -> 0xFF66BFFF.toInt()
        label.contains("WI-FI", ignoreCase = true) -> 0xFF35D9C2.toInt()
        label.contains("RECORD", ignoreCase = true) -> 0xFFFFC15A.toInt()
        label.contains("CLEAN RAM", ignoreCase = true) -> 0xFF6BE6A5.toInt()
        else -> 0xFF62C8FF.toInt()
    }

    private fun applyActionChipPalette(chip: TextView, panelBase: Int, panelAccent: Int) {
        val background = chip.background as? android.graphics.drawable.GradientDrawable ?: return
        val accent = actionAccent(chip.text.toString())
        val base = argb.evaluate(0.20f, panelBase, accent) as Int
        val edge = argb.evaluate(0.18f, accent, panelAccent) as Int
        val surface = argb.evaluate(0.12f, base, edge) as Int
        background.setColors(intArrayOf(base, surface))
        background.setStroke(dp(1), edge.withAlpha(190))
    }

    private fun toggleDnd(button: TextView) {
        val nm = getSystemService(NotificationManager::class.java)
        if (!nm.isNotificationPolicyAccessGranted) {
            button.text = "DND ACCESS"
            val detail = if (Build.VERSION.SDK_INT >= 30) Intent("android.settings.NOTIFICATION_POLICY_ACCESS_DETAIL_SETTINGS").apply {
                data = android.net.Uri.parse("package:$packageName")
            } else null
            runCatching {
                startActivity((detail ?: Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            return
        }
        val next = !OeaGameBoostStore.prefs(this).getBoolean("dnd", true)
        OeaGameBoostStore.prefs(this).edit().putBoolean("dnd", next).apply()
        if (activeGame != null) {
            // Inside a game session the change applies at once.
            applyGameDndPreference()
        }
        // Outside a game the preference is only a policy for the
        // next session: it must never touch the system's own DND
        // state, so a Do Not Disturb the user switched on manually
        // stays exactly as they set it.
        updateDndButton(button)
    }

    private fun updateDndButton(button: TextView) {
        val nm = getSystemService(NotificationManager::class.java)
        button.text = when {
            !nm.isNotificationPolicyAccessGranted -> "DND ACCESS"
            OeaGameBoostStore.prefs(this).getBoolean("dnd", true) -> "DND ON"
            else -> "DND OFF"
        }
    }

    private fun updateOverlay(snapshot: OverlayMetricsSnapshot? = null) {
        (overlay as? android.widget.LinearLayout)?.getChildAt(0)?.let { applyHandlePalette(it) }
        val root = overlay as? android.widget.LinearLayout
        if (root == null || root.parent == null) {
            diagnostic(android.util.Log.WARN, "updateOverlay found missing/detached root rootExists=${root != null} rootAttached=${root?.parent != null} activeGame=$activeGame")
            ensureOverlayForActiveGame()
            return
        }
        val panel = panelView as? android.widget.LinearLayout ?: run {
            diagnostic(android.util.Log.ERROR, "updateOverlay missing panel view activeGame=$activeGame rootAttached=${root.parent != null}")
            return
        }
        val gameName = panel.getChildAt(1) as? TextView ?: return
        val metrics = panel.getChildAt(2) as? TextView ?: return
        val device = panel.getChildAt(3) as? OeaGameStatusStripView ?: return
        val panelLayout = panel as? android.widget.LinearLayout
                val controls = panelLayout?.getChildAt(4) as? android.widget.LinearLayout ?: return
        val rowOne = controls.getChildAt(0) as? android.widget.LinearLayout ?: return
        val rowTwo = controls.getChildAt(1) as? android.widget.LinearLayout ?: return
        val dnd = rowOne.getChildAt(0) as? TextView ?: return
        val boost = rowOne.getChildAt(1) as? TextView ?: return

        val panelVisible = panel.visibility == View.VISIBLE
        val data = snapshot ?: sampleOverlayMetrics(activeGame, includePanel = panelVisible)
        val totalMb = data.totalMb
        val usedMb = data.usedMb
        val usedPct = if (totalMb > 0) usedMb / totalMb * 100.0 else 0.0
        if (panelVisible && data.includePanel) {
            (metrics as? MemoryMetricsView)?.apply {
                ramUsedMb = usedMb
                ramTotalMb = totalMb
                virtualUsedMb = data.virtualUsedMb
                virtualTotalMb = data.virtualTotalMb
                lowMemory = data.lowMemory
                ramFraction = (if (totalMb > 0) usedMb / totalMb else 0.0).toFloat()
                virtualFraction = (if (data.virtualTotalMb > 0) data.virtualUsedMb / data.virtualTotalMb else 0.0).toFloat()
            }
            data.networkQuality?.let { net ->
                device.update(
                    net,
                    data.batteryLabel,
                    data.batteryCaption,
                    OeaGameBoostStore.prefs(this).getBoolean(PREF_NETWORK_QUALITY, true),
                    OeaGameBoostStore.prefs(this).getString("network_display_mode", "status") ?: "status"
                )
            }
        }
        gameName.text = activeGame?.substringAfterLast('.') ?: "Game"
        updateDndButton(dnd)
        updateBoostButton(boost)
        // Capture consent/recording must never remove the in-game OEA controls.
        root.alpha = 1f
        val captureActive = OeaGameBoostStore.prefs(this).getBoolean("capture_active", false)
        val captureMode = OeaGameBoostStore.prefs(this).getString("capture_mode", "")
        val recording = OeaGameBoostStore.prefs(this).getBoolean("recording", false)
        (controls.getChildAt(0) as? android.widget.LinearLayout)?.getChildAt(2)?.let { (it as? TextView)?.text = if (captureActive && captureMode == OeaGameCaptureActivity.MODE_SCREENSHOT) "▣  SAVING…" else "▣  SHOT" }
        (controls.getChildAt(1) as? android.widget.LinearLayout)?.getChildAt(0)?.let { (it as? TextView)?.text =
            when {
                recording -> "■  STOP REC"
                captureActive && captureMode == OeaGameCaptureActivity.MODE_RECORD -> "●  STARTING…"
                else -> "●  RECORD"
            }
        }
        setKeepScreenOn(OeaGameBoostStore.prefs(this).getBoolean("boost", true))
        val handle = root.getChildAt(0) as? android.widget.FrameLayout
        val handleVisible = OeaGameBoostStore.prefs(this).getBoolean("ram_handle_visible", true)
        handle?.visibility = if (handleVisible) View.VISIBLE else View.GONE
        val handleVisibilityNow = handle?.visibility
        if (handleVisibilityNow != lastLoggedHandleVisibility) {
            diagnostic(android.util.Log.INFO, "handle visibility changed old=$lastLoggedHandleVisibility new=$handleVisibilityNow preferenceVisible=$handleVisible activeGame=$activeGame overlayAttached=${root.parent != null} overlayIsShown=${root.isShown} handleIsShown=${handle?.isShown}")
            lastLoggedHandleVisibility = handleVisibilityNow
        }
        if (handleVisible) removeWakeOverlay() else ensureWakeOverlay()
        handle?.let { h ->
            val size = handleSizePx()
            val lp = h.layoutParams as? android.widget.LinearLayout.LayoutParams
            if (lp != null && (lp.width != size || lp.height != size)) {
                lp.width = size
                lp.height = size
                h.layoutParams = lp
                h.requestLayout()
            }
            val t = h.getChildAt(0) as? TextView
            if (t != null) {
                t.textSize = if (size <= dp(44)) 8f else 9f
                t.text = String.format(Locale.US, "OEA\nRAM\n%.0f%%", usedPct)
                val childLp = t.layoutParams as? android.widget.FrameLayout.LayoutParams
                if (childLp != null && (childLp.width != size || childLp.height != size)) {
                    childLp.width = size
                    childLp.height = size
                    t.layoutParams = childLp
                }
                if (handleVisible && t.visibility == View.VISIBLE) applyHandlePalette(h)
            }
        }
    }

    private fun updateBoostButton(button: TextView) {
        button.text = if (OeaGameBoostStore.prefs(this).getBoolean("boost", true)) "BOOST ON" else "BOOST OFF"
    }

    // =============================================================== palette

    private fun colorMode(): String =
        OeaGameBoostStore.prefs(this).getString("ram_color_mode", COLOR_MODE_BLUE) ?: COLOR_MODE_BLUE

    private fun isRainbowMode() = colorMode() == COLOR_MODE_RGB

    /**
     * The floating handle and the panel share one palette source so a colour
     * change updates both at once.
     */
    private fun applyHandlePalette(handle: View) {
        val palette = handlePalette()
        val bg = handle.background as? android.graphics.drawable.GradientDrawable ?: return
        bg.setColors(intArrayOf(palette[0], palette[1], palette[0]))
        bg.setStroke(dp(1), palette[1].withAlpha(170))
        val text = (handle as? android.view.ViewGroup)?.getChildAt(0) as? TextView
        text?.setShadowLayer(dp(3).toFloat(), 0f, 0f, palette[1])
        text?.paint?.shader = null
        text?.alpha = 1f
        text?.scaleX = 1f
        text?.scaleY = 1f
        text?.translationY = 0f
    }

    private fun applyPanelPalette(panel: View) {
        val content = panel as? android.widget.LinearLayout ?: return
        val palette = handlePalette()
        val bg = content.background as? android.graphics.drawable.GradientDrawable
        bg?.setColors(intArrayOf(palette[0], palette[0], palette[1].withAlpha(75)))
        bg?.setStroke(dp(1), palette[1].withAlpha(150))
        (content.getChildAt(PANEL_STATUS_INDEX) as? OeaGameStatusStripView)?.setColors(palette[0], palette[1])

        val controls = content.getChildAt(PANEL_CONTROLS_INDEX) as? android.widget.LinearLayout ?: return
        for (rowIndex in 0 until controls.childCount) {
            val row = controls.getChildAt(rowIndex) as? android.view.ViewGroup ?: continue
            for (index in 0 until row.childCount) {
                val chip = row.getChildAt(index) as? TextView ?: continue
                applyActionChipPalette(chip, palette[0], palette[1])
            }
        }
    }

    /**
     * Gentle two-colour breathing for the fixed palettes.
     *
     * The rainbow palette is driven by [startRainbowAnimation] instead, because
     * a REVERSE pulse between two colours cannot express a continuous spectrum.
     */
    private fun startPanelColorAnimation(panel: View) {
        if (isRainbowMode()) return
        val content = panel as? android.widget.LinearLayout ?: return
        val palette = handlePalette()
        val bg = content.background as? android.graphics.drawable.GradientDrawable ?: return
        val controls = content.getChildAt(PANEL_CONTROLS_INDEX) as? android.widget.LinearLayout

        val start = palette[0]
        val accent = palette[1]
        val end = palette[2]

        (content.tag as? android.animation.ValueAnimator)?.cancel()
        val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1500L
            repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.REVERSE
            addUpdateListener { value ->
                val t = value.animatedFraction
                val middle = start
                val highlight = argb.evaluate(t, accent, end) as Int
                bg.setColors(intArrayOf(middle, middle, highlight.withAlpha(70)))
                bg.setStroke(dp(1), highlight.withAlpha(170))
                if (controls != null) {
                    for (rowIndex in 0 until controls.childCount) {
                        val row = controls.getChildAt(rowIndex) as? android.view.ViewGroup ?: continue
                        for (index in 0 until row.childCount) {
                            val chip = row.getChildAt(index) as? TextView ?: continue
                            applyActionChipPalette(chip, middle, highlight)
                        }
                    }
                }
            }
        }
        content.tag = animator
        animator.start()
    }

    private fun stopPanelColorAnimation(panel: View) {
        val content = panel as? android.widget.LinearLayout ?: return
        (content.tag as? android.animation.ValueAnimator)?.cancel()
        content.tag = null
        applyPanelPalette(content)
    }

    /**
     * Continuous spectrum: the accent walks the whole hue circle instead of
     * oscillating between two fixed colours, so the last swatch in Game Boost
     * behaves like a rainbow while a session is running.
     */
    private fun startRainbowAnimation() {
        if (!isRainbowMode()) {
            stopRainbowAnimation()
            return
        }
        if (rainbowAnimator?.isRunning == true) return
        rainbowAnimator = android.animation.ValueAnimator.ofFloat(0f, 360f).apply {
            duration = RAINBOW_PERIOD_MS
            repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.RESTART
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { value ->
                rainbowHue = value.animatedValue as Float
                // Wrap-around (359° → 0°) is a large jump, so it always repaints.
                if (lastPaintedHue < 0f || kotlin.math.abs(rainbowHue - lastPaintedHue) >= RAINBOW_MIN_STEP_DEGREES) {
                    lastPaintedHue = rainbowHue
                    paintPalette()
                }
            }
            start()
        }
    }

    private fun stopRainbowAnimation() {
        rainbowAnimator?.cancel()
        rainbowAnimator = null
    }

    /** Re-applies the palette after a settings change or a colour-mode switch. */
    private fun restartPaletteAnimation() {
        stopRainbowAnimation()
        rainbowHue = 0f
        lastPaintedHue = -1f
        if (isRainbowMode()) {
            if (overlay != null) startRainbowAnimation()
        } else {
            panelView?.let { if (it.visibility == View.VISIBLE) startPanelColorAnimation(it) }
        }
        paintPalette()
    }

    /** Repaints whatever part of the overlay is currently on screen. */
    private fun paintPalette() {
        if (overlay == null) return
        (overlay as? android.widget.LinearLayout)?.getChildAt(0)?.let { handle ->
            if (handle.visibility == View.VISIBLE) applyHandlePalette(handle)
        }
        panelView?.let { panel ->
            if (panel.visibility == View.VISIBLE) applyPanelPalette(panel)
        }
    }

    private fun handlePalette(): IntArray {
        if (isRainbowMode()) return rainbowPalette()
        return when (colorMode()) {
            "green" -> intArrayOf(0xFF0B281B.toInt(), 0xFF27E37A.toInt(), 0xFF9BFFC5.toInt())
            "purple" -> intArrayOf(0xFF170B2C.toInt(), 0xFF9B5CFF.toInt(), 0xFFE1C4FF.toInt())
            "cyan" -> intArrayOf(0xFF071F27.toInt(), 0xFF25D9FF.toInt(), 0xFFB9F5FF.toInt())
            "red" -> intArrayOf(0xFF2B0B10.toInt(), 0xFFFF3D68.toInt(), 0xFFFFB3C2.toInt())
            "amber" -> intArrayOf(0xFF2A1A05.toInt(), 0xFFFFB52E.toInt(), 0xFFFFE0A0.toInt())
            else -> intArrayOf(0xFF0A1020.toInt(), 0xFF2357FF.toInt(), 0xFF78B9FF.toInt())
        }
    }

    /** [base, accent, highlight] for the current point of the hue circle. */
    private fun rainbowPalette(): IntArray {
        val base = Color.HSVToColor(floatArrayOf(rainbowHue, 0.62f, 0.20f))
        val accent = Color.HSVToColor(floatArrayOf(rainbowHue, 0.82f, 1f))
        val highlight = Color.HSVToColor(floatArrayOf((rainbowHue + 45f) % 360f, 0.55f, 1f))
        return intArrayOf(base, accent, highlight)
    }

    private fun Int.withAlpha(alpha: Int): Int =
        (this and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    private fun togglePanel(panel: View) {
        if (panel.visibility == View.VISIBLE) {
            closePanel(panel)
        } else {
            showPanel(panel)
        }
    }

    private fun showPanel(panel: View) {
        if (panel.visibility == View.VISIBLE) return
        panel.animate().cancel()
        panel.visibility = View.VISIBLE
        if (!attachPanelWindow(panel)) {
            panel.visibility = View.GONE
            return
        }
        applyPanelPalette(panel)
        startPanelColorAnimation(panel)
        val game = activeGame
        if (game != null) {
            runCatching {
                idleWorker.execute {
                    val snap = sampleOverlayMetrics(game, includePanel = true)
                    handler.post { if (activeGame != null) updateOverlay(snap) }
                }
            }
        }
        panel.alpha = 0f
        panel.scaleX = 0.96f
        panel.scaleY = 0.96f
        panel.translationX = dp(20).toFloat()
        panel.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationX(0f)
            .setDuration(280L)
            .setInterpolator(android.view.animation.PathInterpolator(0.18f, 0.9f, 0.2f, 1f))
            .withEndAction {
                // Keep one coherent entrance; avoid a second staggered opening effect.
            }.start()
    }

    /**
     * The panel must have its own WindowManager window for Android to report
     * ACTION_OUTSIDE for taps outside the panel bounds while passing those
     * taps through to the app/game underneath. The handle remains in its own
     * small overlay window and is never dismissed by this listener.
     */
    private fun attachPanelWindow(panel: View): Boolean {
        // Reuse the same WindowManager window while hidden. Repeated remove/add
        // cycles can trigger OEM input/foreground transitions unrelated to the game.
        if (panel.parent != null) {
            panel.setOnTouchListener { _, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE) {
                    // Tapping the floating handle also counts as an outside tap
                    // for this separate panel window. Ignore that event so the
                    // handle's ACTION_UP can toggle the panel closed exactly once.
                    if (!isPointInsideFloatingHandle(event.rawX, event.rawY)) {
                        closePanel(panel)
                    }
                    true
                } else {
                    false
                }
            }
            overlay?.let(::syncPanelToHandle)
            return true
        }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val root = overlay as? android.widget.LinearLayout ?: return false
        if (root.layoutParams !is WindowManager.LayoutParams) return false
        val panelParams = WindowManager.LayoutParams(
            dp(286), WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        panel.setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE) {
                // A tap on the handle is a toggle, not a generic outside dismissal.
                // All other outside taps still dismiss the panel.
                if (!isPointInsideFloatingHandle(event.rawX, event.rawY)) {
                    closePanel(panel)
                }
                true
            } else {
                false
            }
        }
        return runCatching {
            wm.addView(panel, panelParams)
            diagnostic(android.util.Log.INFO, "panel window attached panelParent=${panel.parent != null} rootAttached=${root.parent != null} activeGame=$activeGame")
            syncPanelToHandle(root)
            true
        }.getOrElse { error ->
            diagnostic(android.util.Log.ERROR, "panel window attach failed=${error.javaClass.name}:${error.message} stack=${android.util.Log.getStackTraceString(error).take(1800)}")
            panel.setOnTouchListener(null)
            false
        }
    }

    /** A tap on the floating control is never treated as an outside dismissal. */
    private fun isPointInsideFloatingHandle(rawX: Float, rawY: Float): Boolean {
        val handle = (overlay as? android.widget.LinearLayout)?.getChildAt(0) ?: return false
        if (handle.visibility != View.VISIBLE || !handle.isShown || handle.width <= 0 || handle.height <= 0) return false
        val location = IntArray(2)
        handle.getLocationOnScreen(location)
        val x = rawX.toInt()
        val y = rawY.toInt()
        return x >= location[0] && x < location[0] + handle.width &&
            y >= location[1] && y < location[1] + handle.height
    }

    /**
     * Keep the panel anchored to the floating handle while it is open.
     * The panel uses a separate Android window only so Android can deliver
     * outside-window touch events; its coordinates always follow the handle.
     */
    private fun syncPanelToHandle(root: View) {
        val panel = panelView ?: return
        if (panel.visibility != View.VISIBLE || panel.parent == null) return
        val panelParams = panel.layoutParams as? WindowManager.LayoutParams ?: return
        val handle = (root as? android.widget.LinearLayout)?.getChildAt(0) ?: return
        val screen = resources.displayMetrics
        val panelWidth = dp(286).coerceAtMost(screen.widthPixels)
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(panelWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(screen.heightPixels, View.MeasureSpec.AT_MOST)
        )
        val panelHeight = panel.measuredHeight.coerceAtMost(screen.heightPixels)
        val handleLocation = IntArray(2)
        handle.getLocationOnScreen(handleLocation)
        val gap = dp(8)
        val belowY = handleLocation[1] + handle.height + gap
        val aboveY = handleLocation[1] - panelHeight - gap
        val fitsBelow = belowY + panelHeight <= screen.heightPixels
        val fitsAbove = aboveY >= 0
        val targetY = when {
            fitsBelow -> belowY
            fitsAbove -> aboveY
            (screen.heightPixels - (handleLocation[1] + handle.height)) >= handleLocation[1] -> belowY
            else -> aboveY
        }.coerceIn(0, (screen.heightPixels - panelHeight).coerceAtLeast(0))
        val handleCenterX = handleLocation[0] + handle.width / 2
        panelParams.gravity = Gravity.TOP or Gravity.START
        panelParams.x = (handleCenterX - panelWidth / 2).coerceIn(0, (screen.widthPixels - panelWidth).coerceAtLeast(0))
        panelParams.y = targetY
        runCatching {
            (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(panel, panelParams)
        }.onFailure { error ->
            diagnostic(android.util.Log.ERROR, "syncPanelToHandle updateViewLayout failed=${error.javaClass.name}:${error.message} panelAttached=${panel.parent != null} rootAttached=${root.parent != null}")
        }
    }

    private fun detachPanelWindow(panel: View) {
        if (panel.parent == null) return
        diagnostic(android.util.Log.WARN, "detachPanelWindow called panelVisibility=${panel.visibility} activeGame=$activeGame overlayAttached=${overlay?.parent != null}")
        runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(panel) }
            .onFailure { error -> diagnostic(android.util.Log.ERROR, "detachPanelWindow failed=${error.javaClass.name}:${error.message} panelStillAttached=${panel.parent != null}") }
    }

    private fun animateGameBoostPanel(panel: View) {
        val content = panel as? android.widget.LinearLayout ?: return
        val title = content.getChildAt(0) as? TextView
        val game = content.getChildAt(1) as? TextView
        val metrics = content.getChildAt(2) as? TextView
        val battery = content.getChildAt(PANEL_STATUS_INDEX)
        val controls = content.getChildAt(4) as? android.widget.LinearLayout

        listOf(title, game, metrics, battery).forEachIndexed { index, view ->
            view ?: return@forEachIndexed
            view.animate().cancel()
            view.alpha = 0f
            view.translationY = dp(5).toFloat()
            view.animate().alpha(1f).translationY(0f)
                .setStartDelay(index * 45L)
                .setDuration(220L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }

        listOf(metrics, battery).forEach { view ->
            view ?: return@forEach
            view.animate().cancel()
            view.animate().alpha(0.72f).translationX(dp(2).toFloat())
                .setDuration(520L)
                .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
                .withEndAction {
                    view.animate().alpha(1f).translationX(0f)
                        .setDuration(520L)
                        .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
                        .withEndAction {
                            if (panel.visibility == View.VISIBLE) animateGameBoostTelemetry(view)
                        }.start()
                }.start()
        }

        if (controls != null) {
            for (rowIndex in 0 until controls.childCount) {
                val row = controls.getChildAt(rowIndex) as? android.view.ViewGroup ?: continue
                for (index in 0 until row.childCount) {
                    val child = row.getChildAt(index)
                    child.animate().cancel()
                    child.alpha = 0f
                    child.scaleX = 0.88f
                    child.scaleY = 0.88f
                    child.translationY = dp(10).toFloat()
                    child.animate()
                        .alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                        .setStartDelay((rowIndex * 90L) + (index * 55L))
                        .setDuration(260L)
                        .setInterpolator(android.view.animation.OvershootInterpolator(1.1f))
                        .start()
                }
            }
        }
    }

    private fun animateGameBoostTelemetry(view: View) {
        if (view.visibility != View.VISIBLE) return
        view.animate().cancel()
        view.animate().alpha(0.82f).translationX(dp(2).toFloat())
            .setDuration(650L)
            .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
            .withEndAction {
                if (view.visibility == View.VISIBLE) {
                    view.animate().alpha(1f).translationX(0f)
                        .setDuration(650L)
                        .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
                        .withEndAction {
                            if (overlay != null && view.visibility == View.VISIBLE) animateGameBoostTelemetry(view)
                        }.start()
                }
            }.start()
    }

    private fun closePanel(panel: View) {
        diagnostic(android.util.Log.INFO, "closePanel entered visibility=${panel.visibility} panelAttached=${panel.parent != null} activeGame=$activeGame overlayAttached=${overlay?.parent != null} overlayVisibility=${overlay?.visibility}")
        if (panel.visibility != View.VISIBLE && panel.parent == null) {
            diagnostic(android.util.Log.INFO, "closePanel no-op already hidden and detached activeGame=$activeGame overlayAttached=${overlay?.parent != null}")
            return
        }
        // Panel-dismiss must not be able to abort halfway through and leave an
        // unrecorded failure. Isolate optional animation/palette cleanup, then
        // always force the panel hidden while leaving the handle window untouched.
        runCatching { stopPanelColorAnimation(panel) }.onFailure { error ->
            diagnostic(android.util.Log.ERROR, "closePanel palette cleanup failed=${error.javaClass.name}:${error.message}")
        }
        runCatching { panel.animate().cancel() }.onFailure { error ->
            diagnostic(android.util.Log.ERROR, "closePanel animation cancel failed=${error.javaClass.name}:${error.message}")
        }
        runCatching { panel.clearAnimation() }.onFailure { error ->
            diagnostic(android.util.Log.ERROR, "closePanel clearAnimation failed=${error.javaClass.name}:${error.message}")
        }
        runCatching { panel.alpha = 0f; panel.visibility = View.GONE }
            .onFailure { error -> diagnostic(android.util.Log.ERROR, "closePanel hide failed=${error.javaClass.name}:${error.message}") }
        runCatching { panel.alpha = 1f; panel.scaleX = 1f; panel.scaleY = 1f; panel.translationX = 0f }
            .onFailure { error -> diagnostic(android.util.Log.ERROR, "closePanel reset animation properties failed=${error.javaClass.name}:${error.message}") }
        diagnostic(android.util.Log.INFO, "closePanel completed activeGame=$activeGame overlayAttached=${overlay?.parent != null} overlayVisibility=${overlay?.visibility} panelAttached=${panel.parent != null} panelVisibility=${panel.visibility} handleVisibility=${((overlay as? android.widget.LinearLayout)?.getChildAt(0)?.visibility)} handleAlpha=${((overlay as? android.widget.LinearLayout)?.getChildAt(0)?.alpha)}")
        // Deliberately do not call ensureOverlayForActiveGame() here.
        // That recovery function is allowed to remove and rebuild the entire
        // overlay root. A panel-dismiss action must never invoke root recovery:
        // the polling loop independently repairs a genuinely detached handle.
    }

    private fun setKeepScreenOn(enabled: Boolean) {
        val root = overlay as? android.widget.LinearLayout ?: return
        val params = root.layoutParams as? WindowManager.LayoutParams ?: return
        val nextFlags = if (enabled) {
            params.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        } else {
            params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
        }
        if (nextFlags != params.flags) {
            params.flags = nextFlags
            runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(root, params) }
                .onFailure { error -> diagnostic(android.util.Log.ERROR, "setKeepScreenOn updateViewLayout failed=${error.javaClass.name}:${error.message} enabled=$enabled attached=${root.parent != null}") }
        }
    }

    /** Returns used and total swap/zRAM-backed virtual memory in MB.
     * Uses the live swap capacity and, when exposed, the zRAM block capacity
     * so the displayed virtual-memory percentage is based on real capacity.
     */
    private fun virtualRamMb(): Pair<Double, Double> {
        var swapTotalKb = 0.0
        var swapFreeKb = 0.0
        runCatching {
            java.io.File("/proc/meminfo").forEachLine { line ->
                when {
                    line.startsWith("SwapTotal:") -> swapTotalKb = line.filter { it.isDigit() }.toDoubleOrNull() ?: 0.0
                    line.startsWith("SwapFree:") -> swapFreeKb = line.filter { it.isDigit() }.toDoubleOrNull() ?: 0.0
                }
            }
        }
        var zramCapacityKb = 0.0
        runCatching {
            java.io.File("/sys/block/zram0/disksize").takeIf { it.exists() }?.readText()
                ?.trim()?.toDoubleOrNull()?.let { zramCapacityKb = it / 1024.0 }
        }
        val totalKb = maxOf(swapTotalKb, zramCapacityKb)
        val usedKb = (totalKb - swapFreeKb).coerceAtLeast(0.0)
        return Pair(usedKb / 1024.0, totalKb / 1024.0)
    }

    /**
     * Puts the panel's choices on the phone, and records what it changed so the
     * session can give it back. See [OeaGameBoostSessionState] for why the
     * record has to outlive this process.
     */
    private fun applyGameDndPreference() = OeaGameBoostSessionState.applyWhileGaming(this)

    private fun removeOverlay() {
        stopRainbowAnimation()
        diagnostic(android.util.Log.WARN, "removeOverlay entered activeGame=$activeGame overlayExists=${overlay != null} overlayAttached=${overlay?.parent != null} handleVisibility=${((overlay as? android.widget.LinearLayout)?.getChildAt(0)?.visibility)} panelExists=${panelView != null} panelAttached=${panelView?.parent != null}")
        panelView?.let { panel ->
            runCatching { panel.animate().cancel() }.onFailure { error -> diagnostic(android.util.Log.ERROR, "removeOverlay panel animation cancel failed=${error.javaClass.name}:${error.message}") }
            detachPanelWindow(panel)
        }
        overlay?.let { root ->
            runCatching { root.animate().cancel() }.onFailure { error -> diagnostic(android.util.Log.ERROR, "removeOverlay root animation cancel failed=${error.javaClass.name}:${error.message}") }
            runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(root) }
                .onFailure { error -> diagnostic(android.util.Log.ERROR, "removeOverlay removeView failed=${error.javaClass.name}:${error.message} rootAttached=${root.parent != null}") }
        }
        overlay = null
        panelView = null
        diagnostic(android.util.Log.WARN, "removeOverlay completed activeGame=$activeGame overlayExists=${overlay != null} panelExists=${panelView != null}")
    }
    /**
     * Best-effort foreground package.
     *
     * Two rules keep an active game session alive under load:
     *  1. Only a resumed lifecycle event (or the cache built from one) is fresh
     *     evidence. See [lastForegroundEvidenceFresh].
     *  2. The UsageStats bootstrap may supply a *value* on cold start but never
     *     overwrites the event cache, so a stale or late-flushed guess can not
     *     become the package the next poll trusts.
     */
    private fun foregroundPackage(): String? {
        val usm = getSystemService(UsageStatsManager::class.java)
        if (usm == null) {
            lastForegroundSource = "usage-manager-unavailable"
            lastForegroundEvidenceFresh = false
            return lastKnownForegroundPackage
        }
        val end = System.currentTimeMillis()
        val start = end - FOREGROUND_WINDOW_MS

        return runCatching {
            val events = usm.queryEvents(start, end)
            val event = android.app.usage.UsageEvents.Event()
            var latestPackage: String? = null
            var latestTime = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val resumed = if (Build.VERSION.SDK_INT >= 29) {
                    event.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED
                } else {
                    event.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND
                }
                if (resumed && event.timeStamp >= latestTime) {
                    latestTime = event.timeStamp
                    latestPackage = event.packageName
                    foregroundActivityClass = event.className
                }
            }
            if (latestPackage != null) {
                lastKnownForegroundPackage = latestPackage
                lastForegroundEventAt = latestTime
                lastForegroundSource = "usage-events-resumed"
                lastForegroundQueryError = null
                lastForegroundEvidenceFresh = true
                return latestPackage
            }

            // No lifecycle event in this rolling window is normal when a game
            // remains open for minutes. It is not evidence that the user left.
            // A real transition to Home/another app produces a new resumed event
            // and replaces this cache before the next foreground decision.
            lastKnownForegroundPackage?.let { cached ->
                lastForegroundSource = "cached-last-resumed"
                lastForegroundEvidenceFresh = true
                return cached
            }

            // Cold start (e.g. Android restarted this service under memory
            // pressure mid-game): the last resumed event further back is real
            // lifecycle evidence, unlike UsageStats' bucketed lastTimeUsed.
            lastResumedSince(end - COLD_START_LOOKBACK_MS, end)?.let { (pkg, at) ->
                lastKnownForegroundPackage = pkg
                lastForegroundEventAt = at
                lastForegroundSource = "usage-events-lookback"
                lastForegroundEvidenceFresh = true
                return pkg
            }

            // Still nothing: UsageStats supplies a starting value without ever
            // becoming the trusted cache.
            val fallbackStat = runCatching {
                usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end)
            }.getOrNull().orEmpty().maxByOrNull { it.lastTimeUsed }
            val fallback = fallbackStat?.packageName
            if (fallback != null) {
                bootstrapPackage = fallback
                lastForegroundEventAt = fallbackStat?.lastTimeUsed ?: 0L
                lastForegroundSource = "usage-stats-bootstrap"
                lastForegroundEvidenceFresh = false
            } else {
                lastForegroundSource = "no-foreground-evidence"
                lastForegroundEvidenceFresh = false
            }
            fallback
        }.getOrElse { error ->
            lastForegroundQueryError = "${error.javaClass.simpleName}:${error.message}"
            val fallbackStat = runCatching {
                usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end)
            }.getOrNull().orEmpty().maxByOrNull { it.lastTimeUsed }
            val fallback = fallbackStat?.packageName ?: bootstrapPackage
            lastKnownForegroundPackage?.let { cached ->
                lastForegroundSource = "cached-after-query-error"
                lastForegroundEvidenceFresh = true
                diagnostic(android.util.Log.WARN, "foregroundPackage query failed=${error.javaClass.name}:${error.message} using cached=$cached")
                return@getOrElse cached
            }
            if (fallback != null) {
                bootstrapPackage = fallback
                lastForegroundEventAt = fallbackStat?.lastTimeUsed ?: 0L
                lastForegroundSource = "usage-stats-after-query-error"
                lastForegroundEvidenceFresh = false
            } else {
                lastForegroundSource = "no-foreground-evidence"
                lastForegroundEvidenceFresh = false
            }
            diagnostic(android.util.Log.ERROR, "foregroundPackage query failed=${error.javaClass.name}:${error.message} fallback=$fallback")
            fallback
        }
    }
    /** Latest resumed activity between [start] and [end], as (package, time). */
    private fun lastResumedSince(start: Long, end: Long): Pair<String, Long>? = runCatching {
        val usm = getSystemService(UsageStatsManager::class.java) ?: return null
        val events = usm.queryEvents(start, end)
        val event = android.app.usage.UsageEvents.Event()
        var latest: Pair<String, Long>? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val resumed = if (Build.VERSION.SDK_INT >= 29) {
                event.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED
            } else {
                event.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND
            }
            if (resumed && (latest == null || event.timeStamp >= latest.second)) {
                latest = event.packageName to event.timeStamp
            }
        }
        latest
    }.getOrNull()

    private fun fallbackNotification(): android.app.Notification {
        createChannel()
        val builder = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(this, CHANNEL) else {
            @Suppress("DEPRECATION") android.app.Notification.Builder(this)
        }
        return builder.setSmallIcon(com.oea.launcher.R.drawable.ic_oea_launcher_monochrome).setContentTitle("Game Boost").setContentText("Session starting").setOngoing(true).build()
    }

    private fun isUsageAccessGranted() = runCatching {
        val appOps = getSystemService(AppOpsManager::class.java)
        appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName) == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)
    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "OEA Game Boost", NotificationManager.IMPORTANCE_LOW))
    }
    companion object {
        const val ACTION_REFRESH = "com.oea.launcher.gameboost.REFRESH"
        private const val CHANNEL = "oea_game_boost"
        private const val NOTIFICATION_ID = 4107

        const val COLOR_MODE_BLUE = "blue"
        /** The rainbow swatch. The stored key stays "rgb" for existing installs. */
        const val COLOR_MODE_RGB = "rgb"

        /** Panel children: title, game name, RAM gauges, status strip, controls. */
        private const val PANEL_STATUS_INDEX = 3
        private const val PANEL_CONTROLS_INDEX = 4
        /** Compatibility key retained for existing Game Boost settings. */
        const val PREF_NETWORK_QUALITY = "net_badge_visible"
        /** One full trip around the hue circle. Slow enough to stay readable in-game. */
        private const val RAINBOW_PERIOD_MS = 6_000L
        /** Repaint only when the hue moved this far, so high-refresh screens do not repaint needlessly. */
        private const val RAINBOW_MIN_STEP_DEGREES = 1.5f
        private const val FOREGROUND_WINDOW_MS = 30_000L
        /** After a service restart, how far back to look for the app that was in front. */
        private const val COLD_START_LOOKBACK_MS = 6 * 60 * 60 * 1000L
        /** Another launcher in front: confirm quickly before ending the session. */
        private const val HOME_CONFIRM_MS = 700L
        /** Right after a launch the launcher can still look "in front" while the game starts. */
        private const val SESSION_GRACE_MS = 4_000L
        /** Another app must stay in front a little longer (interruptions while a game loads). */
        private const val OTHER_APP_CONFIRM_MS = 3_500L
        /** Overlay attach attempts before the monitor tick takes over the repair. */
        private const val OVERLAY_ATTACH_ATTEMPTS = 3
        /** First session check: near-instant overlay repair on entering a game. */
        private const val FIRST_TICK_DELAY_MS = 400L

        /** Delay before the [attempt] overlay attach retry; backs off gently. */
        private fun overlayRetryDelayMs(attempt: Int): Long = when (attempt) {
            0 -> 250L
            1 -> 500L
            else -> 900L
        }

        /**
         * Short-lived surfaces that appear over a game without the user leaving
         * it: system UI and dialogs, permission and installer sheets, keyboards,
         * Google Play sign-in/purchase sheets and OEM game toolbars. Home
         * launchers are deliberately absent: returning Home ends the session.
         */
        private val TRANSIENT_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.google.android.inputmethod.latin",
            "com.google.android.apps.inputmethod",
            "com.android.inputmethod.latin",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.google.android.play.games",
            "com.google.android.apps.games",
            "com.android.vending",
            "com.samsung.android.game.gametools",
            "com.samsung.android.game.gamehome",
            "com.samsung.android.game.gos"
)
    }
}
object OeaGameBoostStore {
    private const val PREFS = "oea_game_boost"

    /**
     * Game Boost keys for the games that run inside OEA itself (the hub games
     * and anything registered with the OEA Engine). They are not packages, so
     * Android's own game-category scan can never see them; they use the key
     * `oeagame/<game id>` everywhere a package name would appear.
     */
    const val OEA_PREFIX = "oeagame/"

    fun isOeaGameKey(key: String) = key.startsWith(OEA_PREFIX)

    fun oeaGameId(key: String) = key.removePrefix(OEA_PREFIX)

    /** id -> title of the games the engine currently provides (stable fallback while the engine is still warming). */
    fun oeaGameTitles(): Map<String, String> = runCatching {
        val all = com.oea.engine.OeaEngine.registry.all()
        if (all.isEmpty()) mapOf("runner" to "Endless Days", "arena" to "Send Off", "chess" to "Chess") else all.associate { it.id to it.title }
    }.getOrDefault(mapOf("runner" to "Endless Days", "arena" to "Send Off", "chess" to "Chess"))

    /** Game entries shaped like installed apps, so every picker/list in Game Boost can show them uniformly. */
    fun oeaGameEntries(): List<com.oea.launcher.model.OeaAppInfo> = oeaGameTitles().map { (id, title) ->
        com.oea.launcher.model.OeaAppInfo(
            packageName = OEA_PREFIX + id,
            className = "",
            label = title,
            category = android.content.pm.ApplicationInfo.CATEGORY_GAME
)
    }

    fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean("enabled", false)
    fun setEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean("enabled", enabled).apply()
    fun games(context: Context) = prefs(context).getStringSet("games", emptySet()).orEmpty()
    fun setGames(context: Context, games: Set<String>) = prefs(context).edit().putStringSet("games", games).apply()
    fun mode(context: Context) = prefs(context).getString("game_selection_mode", "automatic") ?: "automatic"
    fun setMode(context: Context, mode: String) {
        prefs(context).edit().putString("game_selection_mode", if (mode == "manual_automatic") mode else "automatic").apply()
    }
    fun dismissedGames(context: Context) = prefs(context).getStringSet("dismissed_games", emptySet()).orEmpty()
    /**
     * True when [packageName] should get a Game Boost session.
     *
     * OEA's own games (oeagame/<id>) are recognised by the engine registry
     * alone — they never need to be "added" to Game Boost and never sit in the
     * persisted selection.  They have their own identity as games and Game Boost
     * simply assists them.  The same is true for any installed app that Android
     * already declares as CATEGORY_GAME: it is a game by identity, not because
     * it was dragged into Game Boost's list.  Only in "Auto + manual" may the
     * user add a non-game app; those manual picks are the only entries that
     * live in the persisted [games] set.
     */
    fun isGame(context: Context, packageName: String): Boolean {
        if (isOeaGameKey(packageName)) {
            if (!oeaGameTitles().containsKey(oeaGameId(packageName))) return false
            if (packageName in dismissedGames(context)) return false
            return true
        }
        if (packageName in dismissedGames(context)) return false
        if (isCategoryGame(context, packageName)) return true
        // Non-game app that the user explicitly added in manual+auto.
        return mode(context) == "manual_automatic" && packageName in games(context)
    }

    private val categoryCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** Android's declared game category for one package (cached until packages change). */
    fun isCategoryGame(context: Context, packageName: String): Boolean = categoryCache.getOrPut(packageName) {
        if (packageName == context.packageName) return@getOrPut false
        runCatching {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                info.category == android.content.pm.ApplicationInfo.CATEGORY_GAME
            } else {
                context.packageManager.getApplicationLabel(info).toString().lowercase().let { it.contains("game") || it.contains("arcade") }
            }
        }.getOrDefault(false)
    }

    @Volatile private var detectedCache: Set<String>? = null
    @Volatile private var detectedAt = 0L

    /**
     * Uses Android's declared application category where available, with a
     * conservative legacy fallback. Cached briefly: scanning every installed
     * app is expensive and the result rarely changes during a game.
     */
    fun detectedGames(context: Context): Set<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        detectedCache?.let { if (now - detectedAt < DETECTED_CACHE_MS) return it }
        return scanGames(context).also {
            detectedCache = it
            detectedAt = now
        }
    }

    private const val DETECTED_CACHE_MS = 60_000L

    /** Forces the next lookup to rescan installed apps (e.g. when Game Boost is opened or apps change). */
    fun invalidateDetectedGames() {
        detectedCache = null
        categoryCache.clear()
    }

    private fun scanGames(context: Context): Set<String> {
        val pm = context.packageManager
        return pm.getInstalledApplications(0).asSequence()
            .filter { it.packageName != context.packageName }
            .filter {
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    it.category == android.content.pm.ApplicationInfo.CATEGORY_GAME
                } else {
                    pm.getApplicationLabel(it).toString().lowercase().let { label ->
                        label.contains("game") || label.contains("arcade")
                    }
                }
            }
            .map { it.packageName }
            .toSet()
    }

    fun syncDetectedGames(context: Context): Set<String> {
        // Automatic games are recognised by identity (Android category or engine
        // registry) and must not be forced into the persisted manual selection.
        // This sync now only prunes dismissed entries from any legacy persisted
        // set and returns the live detected set for the UI.
        val detected = detectedGames(context)
        val dismissed = dismissedGames(context)
        val legacy = games(context)
        val pruned = legacy.filterNot { it in dismissed && isCategoryGame(context, it) }.toSet()
        if (pruned.size != legacy.size) setGames(context, pruned)
        return detected.filterNot(dismissed::contains).toSet()
    }

    fun removeGame(context: Context, packageName: String) {
        setGames(context, games(context).toMutableSet().apply { remove(packageName) })
        prefs(context).edit().putStringSet("dismissed_games", dismissedGames(context).toMutableSet().apply { add(packageName) }).apply()
    }

    fun restoreGame(context: Context, packageName: String) {
        prefs(context).edit().putStringSet("dismissed_games", dismissedGames(context).toMutableSet().apply { remove(packageName) }).apply()
    }

    /**
     * How many games Game Boost currently recognises by identity: Android's
     * own declared games, OEA's own games, and (in Auto + manual) any extra
     * apps the user explicitly added. Used for the one-line summary in
     * Settings so it always agrees with what "Your games" shows.
     */
    fun activeGameCount(context: Context): Int {
        val dismissed = dismissedGames(context)
        val oea = oeaGameTitles().keys.map { OEA_PREFIX + it }.filterNot { it in dismissed }
        val detected = detectedGames(context).filterNot { it in dismissed }
        val manual = if (mode(context) == "manual_automatic") games(context).filterNot { it in dismissed } else emptyList()
        return (oea + detected + manual).distinct().size
    }
}
