package com.oea.launcher.miniapps

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Works through [OeaCaptionQueue] whether or not anyone is watching.
 *
 * This is the answer to "transcribe it before I watch, not while I watch". The
 * player can only transcribe while its own screen is open and the run is tied to
 * a live activity; a film takes minutes, so the work belongs in a foreground
 * service that keeps going when the player is closed, the phone is locked, or
 * the user has walked off to do something else. It survives leaving VIP, shows
 * its progress in the shade, and stops from there.
 *
 * Two details make it trustworthy rather than merely convenient:
 *  * The queue is the source of truth, on disk. If Android kills the process,
 *    the job that was running goes back to "waiting" — never to "done" — and
 *    the rest of the queue resumes when the service next starts.
 *  * A transcript is only written after a run finished with cues in hand, and
 *    it is keyed by clip and language, so playing that film later loads it
 *    instead of transcribing it a second time.
 */
class OeaCaptionService : Service() {

    companion object {
        const val ACTION_START = "com.oea.launcher.action.CAPTION_START"
        const val ACTION_STOP = "com.oea.launcher.action.CAPTION_STOP"

        private const val CHANNEL = "vip-subtitles"
        private const val NOTIFICATION_ID = 0x0EA5

        /** Adds nothing to the queue; starts the queue running. Safe to call repeatedly. */
        fun start(context: Context) {
            val intent = Intent(context, OeaCaptionService::class.java).setAction(ACTION_START)
            runCatching { context.applicationContext.startForegroundService(intent) }
        }

        /** Asks the service to stop after the region it is on. */
        fun stop(context: Context) {
            val intent = Intent(context, OeaCaptionService::class.java).setAction(ACTION_STOP)
            runCatching { context.applicationContext.startForegroundService(intent) }
        }
    }

    private val stopping = AtomicBoolean(false)
    private var worker: Thread? = null
    private var caption: OeaAutoCaption? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastWrite = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Anything left marked "running" has no thread behind it any more: the
        // process was killed. Put it back in line so it is not silently lost.
        runCatching { OeaCaptionQueue.recover(this) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground(headline(), detail())
        if (intent?.action == ACTION_STOP) {
            stopping.set(true)
            runCatching { caption?.stop() }
            OeaCaptionQueue.running(this)?.let { job ->
                OeaCaptionQueue.requeue(this, job.key, "Stopped before it finished")
            }
            stopSelf()
            return START_NOT_STICKY
        }
        stopping.set(false)
        drain()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopping.set(true)
        runCatching { caption?.stop() }
        releaseWake()
        super.onDestroy()
    }

    // ------------------------------------------------------------------- the loop

    /**
     * One thread for the whole queue: the recognizer is a single shared engine
     * on the phone, so transcribing two films at once would only make both
     * slower and both wrong. Films are done in the order they were queued.
     */
    private fun drain() {
        if (worker?.isAlive == true) return
        val thread = Thread({ work() }, "OeaCaptionQueue")
        thread.isDaemon = true
        worker = thread
        thread.start()
    }

    private fun work() {
        try {
            acquireWake()
            while (!stopping.get()) {
                val job = OeaCaptionQueue.next(this) ?: break
                transcribe(job)
            }
        } finally {
            releaseWake()
            caption = null
            val left = OeaCaptionQueue.waiting(this)
            if (left > 0 && !stopping.get()) {
                // Only reachable if the queue grew while the run was finishing.
                drain()
            } else {
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun transcribe(job: OeaCaptionQueue.Job) {
        OeaCaptionQueue.update(this, job.key, state = OeaCaptionQueue.State.RUNNING, done = 0, total = 0, note = "")
        notify(headline(), "${OeaCaptionQueue.titleOf(job)} — listening to the sound", 0, true)
        val run = OeaAutoCaption(this, Uri.parse(job.uri), job.language)
        caption = run
        val latch = CountDownLatch(1)
        var outcome: OeaAutoCaption.Outcome? = null
        run.start(
            onProgress = { progress ->
                if (!stopping.get() && System.currentTimeMillis() - lastWrite > 700) {
                    lastWrite = System.currentTimeMillis()
                    OeaCaptionQueue.update(this, job.key, done = progress.index, total = progress.total)
                }
                notify(
                    headline(),
                    "${OeaCaptionQueue.titleOf(job)} — ${progress.line}",
                    (progress.fraction * 100).toInt().coerceIn(0, 100),
                    false
                )
            },
            onDone = { result ->
                outcome = result
                latch.countDown()
            }
        )
        latch.await()
        caption = null
        if (stopping.get()) {
            OeaCaptionQueue.requeue(this, job.key, "Stopped before it finished")
            return
        }
        when (val result = outcome) {
            is OeaAutoCaption.Outcome.Done -> {
                val file = OeaCaptionQueue.store(this, job.key, job.language, result.cues, OeaCaptionQueue.titleOf(job))
                if (file == null) {
                    OeaCaptionQueue.update(
                        this,
                        job.key,
                        state = OeaCaptionQueue.State.FAILED,
                        note = "The cues could not be saved"
                    )
                } else {
                    val read = if (result.onDevice) {
                        "Read on this phone"
                    } else {
                        "Read with the phone's online recognizer"
                    }
                    val target = OeaVipStore.captionTarget(this)
                    val translated = if (target != null && OeaTranslate.canTranslate(job.language, target.tag)) {
                        translate(job, result, target)
                    } else {
                        null
                    }
                    OeaCaptionQueue.update(
                        this,
                        job.key,
                        state = OeaCaptionQueue.State.DONE,
                        cues = result.cues.size,
                        total = result.cues.size,
                        done = result.cues.size,
                        note = if (translated != null) "$read, translated into ${target?.english}" else read
                    )
                }
            }
            is OeaAutoCaption.Outcome.Failed ->
                OeaCaptionQueue.update(this, job.key, state = OeaCaptionQueue.State.FAILED, note = result.reason)
            OeaAutoCaption.Outcome.Cancelled ->
                OeaCaptionQueue.requeue(this, job.key, "Stopped before it finished")
            null ->
                OeaCaptionQueue.update(
                    this,
                    job.key,
                    state = OeaCaptionQueue.State.FAILED,
                    note = "The run ended without an answer"
                )
        }
    }

    /**
     * Puts a finished transcript into the language the viewer reads, on the phone,
     * keeping the cues' measured timings — and keeps the result, so the next time
     * this film opens there is nothing left to do.
     */
    private fun translate(
        job: OeaCaptionQueue.Job,
        result: OeaAutoCaption.Outcome.Done,
        target: OeaSubtitleLanguages.Language
    ): File? {
        notify(headline(), "${OeaCaptionQueue.titleOf(job)} — translating into ${target.english}", 99, true)
        val spoken = OeaSubtitleLanguages.resolve(job.language) ?: return null
        val written = OeaSubtitles.Track(OeaCaptionQueue.titleOf(job), result.cues, spoken)
        val translated = OeaTranslate.translate(written, target) ?: return null
        return OeaCaptionQueue.store(
            this,
            job.key,
            target.tag,
            translated.cues,
            OeaCaptionQueue.titleOf(job),
            translated = true
        )
    }

    // ------------------------------------------------------------------- the shade

    private fun headline(): String {
        val left = OeaCaptionQueue.waiting(this)
        return when {
            left <= 0 -> "Writing subtitles"
            left == 1 -> "Writing subtitles — 1 film left"
            else -> "Writing subtitles — $left films left"
        }
    }

    private fun detail(): String =
        OeaCaptionQueue.running(this)?.let { OeaCaptionQueue.titleOf(it) } ?: "Starting"

    private fun ensureForeground(title: String, text: String) {
        runCatching { startForeground(NOTIFICATION_ID, build(title, text, 0, true)) }
    }

    private fun notify(title: String, text: String, percent: Int, indeterminate: Boolean) {
        runCatching {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, build(title, text, percent, indeterminate))
        }
    }

    private fun build(title: String, text: String, percent: Int, indeterminate: Boolean): Notification {
        ensureChannel()
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, OeaCaptionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setProgress(100, percent, indeterminate)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop).build())
            .build()
    }

    private fun ensureChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL) != null) return
        val channel = NotificationChannel(
            CHANNEL,
            "Subtitle writing",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Progress while OEA writes subtitles from a film's sound"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun stopForegroundCompat() {
        runCatching { stopForeground(true) }
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
        }
    }

    // ------------------------------------------------------------------- the CPU

    private fun acquireWake() {
        if (wakeLock != null) return
        runCatching {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OEA:subtitle-writing").apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWake() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }
}
