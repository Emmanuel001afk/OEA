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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

        /** Marks a job that has already been retried once, so it is retried once. */
        private const val RETRY_MARK = "Tried again"

        private const val CHANNEL = "vip-subtitles"
        private const val NOTIFICATION_ID = 0x0EA5
        private const val JOB_TIMEOUT_MS = 50L * 60_000L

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
    private val workerLock = Any()
    private var worker: Thread? = null
    @Volatile private var caption: OeaAutoCaption? = null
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
        // If Android kills the process for memory, the queue comes back by itself
        // and carries on from the last checkpoint instead of losing the film. That
        // is the difference between "it writes subtitles in the background" and
        // "it writes subtitles until the phone needs the memory".
        return START_STICKY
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
        synchronized(workerLock) {
            val current = worker
            if (current != null && current.isAlive) return
            val thread = Thread({ work() }, "OeaCaptionQueue")
            thread.isDaemon = true
            worker = thread
            thread.start()
        }
    }

    private fun work() {
        try {
            while (true) {
                try {
                    acquireWake()
                    while (!stopping.get()) {
                        val job = OeaCaptionQueue.next(this) ?: break
                        transcribe(job)
                    }
                } finally {
                    releaseWake()
                    caption = null
                }
                val shouldContinue = synchronized(workerLock) {
                    val left = if (stopping.get()) 0 else OeaCaptionQueue.waiting(this)
                    if (left > 0 && !stopping.get()) {
                        true
                    } else {
                        if (worker === Thread.currentThread()) worker = null
                        false
                    }
                }
                if (!shouldContinue) break
            }
        } finally {
            synchronized(workerLock) {
                if (worker === Thread.currentThread()) worker = null
            }
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun transcribe(job: OeaCaptionQueue.Job) {
        OeaCaptionQueue.update(
            this,
            job.key,
            state = OeaCaptionQueue.State.RUNNING,
            done = 0,
            total = 0,
            cues = 0,
            note = ""
        )
        val existing = OeaCaptionQueue.readVerified(this, job.key, job.language)
        if (existing != null) {
            // A source transcript may already exist after a translation/export
            // failure. Retry only the missing output; do not decode and transcribe
            // the whole film a second time.
            OeaCaptionQueue.clearPartial(this, job.key, job.language)
            finishWritten(job, existing, "Existing source transcript")
            return
        }
        // The recognizer refuses every session without the permission — even
        // though VIP hands it the clip's own audio, Android's speech service
        // still treats the caller as a microphone client. The player-side
        // sheet can ask for it; a background queue cannot. Without this check
        // the job listened to the whole film in silence (twice, with the
        // automatic retry) and reported a language problem that was never
        // the problem. Fail at once, in words that say what to do.
        if (!OeaSpeechSupport.granted(this)) {
            OeaCaptionQueue.update(
                this,
                job.key,
                state = OeaCaptionQueue.State.FAILED,
                note = "Microphone permission is off. Android requires it for the recognizer even though VIP hands it the film's own sound — allow it once from the film's Subtitles sheet, then retry."
            )
            notify(headline(), "${OeaCaptionQueue.titleOf(job)} — microphone permission is off", 0, true)
            return
        }
        notify(headline(), "${OeaCaptionQueue.titleOf(job)} — listening to the sound", 0, true)
        val run = OeaAutoCaption(this, Uri.parse(job.uri), job.language)
        caption = run
        val latch = CountDownLatch(1)
        var outcome: OeaAutoCaption.Outcome? = null
        // Whatever an earlier attempt kept. The run picks up at the end of it, so a
        // film that was stopped at 80% is twenty minutes of work away, not three
        // hours — and if this is the first attempt there is nothing here at all.
        val kept = OeaCaptionQueue.partialCues(this, job.key, job.language)
        var keptCount = kept.size
        OeaCaptionQueue.update(this, job.key, cues = keptCount)
        var done = 0
        var total = 0
        run.start(
            fromMs = OeaCaptionQueue.resumeFrom(kept),
            onProgress = { progress ->
                done = progress.index
                total = progress.total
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
            onCheckpoint = { cues ->
                // Written to disk as it goes: a flat battery, a killed process or a
                // stop button now costs the last minute, not the whole film. Only
                // publish a line count after the SRT has been read back successfully.
                val checkpoint = kept + cues
                if (OeaCaptionQueue.savePartial(this, job.key, job.language, checkpoint)) {
                    keptCount = checkpoint.size
                    OeaCaptionQueue.update(this, job.key, cues = keptCount)
                }
            },
            onDone = { result ->
                outcome = result
                latch.countDown()
            }
        )
        val finished = try {
            latch.await(JOB_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            runCatching { run.stop() }
        }
        caption = null
        if (stopping.get()) {
            OeaCaptionQueue.requeue(this, job.key, OeaCaptionQueue.stoppedNote(keptCount, done, total))
            return
        }
        if (!finished) {
            failOrRetry(job, "Timed out waiting for transcription", keptCount)
            return
        }
        when (val result = outcome) {
            is OeaAutoCaption.Outcome.Done -> {
                // The cues from before a stop, then the cues from this run. A
                // region that straddles the resume point is measured again and
                // would repeat the last line, so anything starting before the kept
                // cues end is dropped. The kept ones were written before the
                // reading-speed pass — that pass is applied here, once, over the
                // whole track, so a resumed film is paced like a film written in
                // one go.
                // The run may have switched its listening language after
                // its samples heard nothing in the planned one. The cues are
                // in the language that heard them, so the row, the saved file
                // and the translation's source all follow that language — a
                // transcript filed under the wrong tag is translated from the
                // wrong source and badged wrong in the player.
                val heardLanguage = result.language.takeIf { it.isNotBlank() } ?: job.language
                val effectiveJob = if (heardLanguage != job.language) {
                    OeaCaptionQueue.update(this, job.key, language = heardLanguage)
                    job.copy(language = heardLanguage)
                } else {
                    job
                }
                val resumeAt = OeaCaptionQueue.resumeFrom(kept)
                val fresh = if (kept.isEmpty()) result.cues else result.cues.filter { it.startMs >= resumeAt }
                val all = OeaCaptions.pace(kept + fresh)
                // Saved, then read back: only the cues that parse from the actual
                // file are allowed to be called finished or translated.
                val written = OeaCaptionQueue.storeVerified(
                    this,
                    job.key,
                    effectiveJob.language,
                    all,
                    OeaCaptionQueue.titleOf(job)
                )
                if (written == null) {
                    OeaCaptionQueue.update(
                        this,
                        job.key,
                        state = OeaCaptionQueue.State.FAILED,
                        note = "The cues could not be saved, or the file does not read back as subtitles"
                    )
                } else {
                    val read = if (result.onDevice) {
                        "Read on this phone"
                    } else {
                        "Read with the phone's online recognizer"
                    }
                    OeaCaptionQueue.clearPartial(this, job.key, effectiveJob.language)
                    finishWritten(effectiveJob, written, read)
                }
            }
            is OeaAutoCaption.Outcome.Failed -> failOrRetry(job, result.reason, keptCount)
            OeaAutoCaption.Outcome.Cancelled ->
                OeaCaptionQueue.requeue(this, job.key, OeaCaptionQueue.stoppedNote(keptCount, done, total))
            null ->
                OeaCaptionQueue.update(
                    this,
                    job.key,
                    state = OeaCaptionQueue.State.FAILED,
                    note = "The run ended without an answer"
                )
        }
    }

    /** A translation is only complete once both VIP's file and the public copy read back. */
    private data class TranslationResult(
        val written: OeaCaptionQueue.Written?,
        val copy: OeaCaptionQueue.Copy?,
        val quality: OeaTranslate.Quality = OeaTranslate.Quality(0, 0, 0),
        val failure: String? = null
    )

    /**
     * Completes the output contract from the source SRT already read back from disk.
     *
     * A requested translation is independent of recognition: if it fails, the
     * source SRT remains usable and the job is marked partial with the reason. A
     * public-copy failure is reported too; VIP can still play its private file, but
     * it is not claimed to be easy to find in Downloads.
     */
    private fun finishWritten(job: OeaCaptionQueue.Job, source: OeaCaptionQueue.Written, provenance: String) {
        val title = OeaCaptionQueue.titleOf(job)
        val sourceCopy = OeaCaptionQueue.publishCopy(this, title, job.language, source.lines, written = true)
        val targetTag = OeaCaptionQueue.targetTag(job, OeaVipStore.captionTargetTag(this))
        var translationSummary: String? = null
        var incomplete = sourceCopy?.isPublic != true

        if (!targetTag.isNullOrBlank()) {
            val target = OeaSubtitleLanguages.resolve(targetTag)
            if (target == null) {
                translationSummary = "Requested subtitle language '$targetTag' is not recognised"
                incomplete = true
            } else {
                val sourceCode = OeaTranslate.code(job.language)
                val targetCode = OeaTranslate.code(target.tag)
                if (sourceCode != null && sourceCode == targetCode) {
                    translationSummary = "Output is already in ${target.english}; no translation was needed"
                } else {
                    val prior = OeaCaptionQueue.readVerified(this, job.key, target.tag, translated = true)
                    val priorQuality = prior?.let { OeaTranslate.quality(source.lines, it.lines) }
                    val translated = if (prior != null && priorQuality?.complete == true) {
                        val copy = OeaCaptionQueue.publishCopy(this, title, target.tag, prior.lines)
                        TranslationResult(
                            written = prior,
                            copy = copy,
                            quality = priorQuality,
                            failure = if (copy == null || !copy.isPublic) {
                                "Translated subtitles are in VIP, but their Downloads copy could not be verified"
                            } else null
                        )
                    } else {
                        // An older or interrupted translation file can parse as SRT
                        // and still have unchanged/missing lines. Retry translation
                        // from the verified source cues instead of calling it done.
                        translate(job, source.lines, target)
                    }
                    if (translated.written == null) {
                        translationSummary = translated.failure ?: "Translation into ${target.english} did not produce a usable file"
                        incomplete = true
                    } else {
                        val copy = translated.copy
                        translationSummary = buildString {
                            append("Translated into ${target.english}")
                            if (copy?.isPublic == true) {
                                append(" • saved as ${copy.name} in ${copy.described}")
                            } else if (copy != null) {
                                append(" • app-specific copy at ${copy.described}; not in public Downloads")
                                incomplete = true
                            } else {
                                append(" • VIP file saved, but its public Downloads copy could not be verified")
                                incomplete = true
                            }
                            if (translated.quality.unchangedLines > 0) {
                                append(" • ${translated.quality.unchangedLines} lines stayed in the source language")
                                incomplete = true
                            }
                            if (translated.quality.missingLines > 0) {
                                append(" • ${translated.quality.missingLines} source lines are missing from the translation")
                                incomplete = true
                            }
                            if (translated.quality.extraLines > 0) {
                                append(" • translation has ${translated.quality.extraLines} unexpected extra lines")
                                incomplete = true
                            }
                        }
                        if (!translated.quality.complete) incomplete = true
                    }
                }
            }
        }

        val sourceLocation = when {
            sourceCopy?.isPublic == true -> "saved as ${sourceCopy.name} in ${sourceCopy.described}"
            sourceCopy != null -> "source saved; app-specific copy at ${sourceCopy.described}, not in public Downloads"
            else -> "source saved inside VIP; no verified public copy could be created"
        }
        val span = "${clock(source.firstMs)}–${clock(source.lastMs)}"
        val note = listOfNotNull(
            provenance,
            "${source.cues} source lines, $span",
            sourceLocation,
            translationSummary
        ).joinToString(" • ")
        if (stopping.get()) {
            // Stopped from the shade mid-translation: the source SRT is already
            // saved and verified, so the job goes back to waiting. The retry
            // finds that source (and any finished translation) on disk and only
            // ever redoes the missing output.
            OeaCaptionQueue.requeue(
                this, job.key,
                OeaCaptionQueue.stoppedNote(source.cues, source.cues, source.cues)
            )
            return
        }
        val state = if (incomplete) OeaCaptionQueue.State.PARTIAL else OeaCaptionQueue.State.DONE
        OeaCaptionQueue.update(
            this,
            job.key,
            state = state,
            cues = source.cues,
            total = source.cues,
            done = source.cues,
            note = note
        )
        notify(headline(), "${title} — ${if (state == OeaCaptionQueue.State.DONE) "subtitles saved" else "source subtitles saved; check the output"}", 100, false)
    }

    /** One transient failure gets one automatic retry; after that the row is useful failure, not a loop. */
    private fun failOrRetry(job: OeaCaptionQueue.Job, reason: String, kept: Int) {
        val tried = job.note.startsWith(RETRY_MARK)
        val keptNote = if (kept > 0) " ($kept lines kept; retry resumes from there)" else ""
        if (OeaCaptionGuard.isTransient(reason) && !tried) {
            OeaCaptionQueue.requeue(this, job.key, "$RETRY_MARK — $reason$keptNote")
        } else {
            val retryNote = if (tried) "Failed after one automatic retry: " else ""
            val keptFinal = if (kept > 0) " ($kept lines kept; use Write now to resume)" else ""
            OeaCaptionQueue.update(
                this,
                job.key,
                state = OeaCaptionQueue.State.FAILED,
                note = "$retryNote$reason$keptFinal"
            )
        }
    }

    /**
     * Translates the read-back source cues, then verifies the translated SRT before
     * it is published. A failed download/model/write is returned as a reason; it
     * cannot be mistaken for a successful translated job.
     */
    private fun translate(
        job: OeaCaptionQueue.Job,
        cues: List<OeaSubtitles.Cue>,
        target: OeaSubtitleLanguages.Language
    ): TranslationResult {
        if (!OeaTranslate.canTranslate(job.language, target.tag)) {
            return TranslationResult(null, null, failure = "No on-device translation model supports ${job.language} to ${target.tag}")
        }
        val spoken = OeaSubtitleLanguages.resolve(job.language)
            ?: return TranslationResult(null, null, failure = "The source subtitle language is not recognised by the translator")
        notify(headline(), "${OeaCaptionQueue.titleOf(job)} — translating into ${target.english}", 99, true)
        val written = OeaSubtitles.Track(OeaCaptionQueue.titleOf(job), cues, spoken)
        val translated = OeaTranslate.translate(
            written, target,
            onProgress = { done, total ->
                val percent = if (total > 0) 90 + (done * 9 / total) else 99
                notify(
                    headline(),
                    "${OeaCaptionQueue.titleOf(job)} — translating into ${target.english} ($done of $total cues)",
                    percent.coerceIn(0, 100),
                    false
                )
            },
            cancelled = { stopping.get() }
        ) ?: return TranslationResult(
            null, null,
            failure = if (stopping.get()) "Translation stopped before it finished"
            else "Translation into ${target.english} failed or its model could not be downloaded"
        )
        val saved = OeaCaptionQueue.storeVerified(
            this,
            job.key,
            target.tag,
            translated.cues,
            OeaCaptionQueue.titleOf(job),
            translated = true
        ) ?: return TranslationResult(null, null, failure = "Translation was returned, but the translated SRT could not be saved and read back")
        val quality = OeaTranslate.quality(cues, saved.lines)
        val copy = OeaCaptionQueue.publishCopy(this, OeaCaptionQueue.titleOf(job), target.tag, saved.lines)
        return TranslationResult(
            written = saved,
            copy = copy,
            quality = quality,
            failure = if (copy == null || !copy.isPublic) {
                "The translated SRT is in VIP, but its public Downloads copy could not be verified"
            } else null
        )
    }

    /** `1:02:03` for a cue time, for a row that has one line to say it in. */
    private fun clock(ms: Long): String {
        val at = ms.coerceAtLeast(0L)
        val hours = at / 3_600_000L
        val minutes = (at / 60_000L) % 60L
        val seconds = (at / 1_000L) % 60L
        return if (hours > 0L) {
            String.format(java.util.Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.ROOT, "%d:%02d", minutes, seconds)
        }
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
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setProgress(100, percent, indeterminate)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop).build())
        // Tapping the shade row opens OEA at the queue, so "how far along is it"
        // does not need the user to remember where the queue was.
        val open = runCatching {
            packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
                PendingIntent.getActivity(
                    this,
                    2,
                    launch,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
        }.getOrNull()
        if (open != null) builder.setContentIntent(open)
        return builder.build()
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
