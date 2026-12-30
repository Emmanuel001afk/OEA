package com.oea.launcher.miniapps

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Writes subtitles for a clip that has none, from the sound of the clip.
 *
 * The division of labour is deliberate. [OeaSpeechRegions] decides *when*
 * somebody speaks, by measuring the audio; [OeaCaptionEngine] asks the phone's
 * own recognizer *what* was said, one measured stretch at a time; [OeaCaptions]
 * makes the answer presentable. Nothing about the timing depends on the
 * recognizer — which is what makes generated cues line up with the picture
 * instead of drifting behind it.
 *
 * It takes a `Context`, not an `Activity`, so the same code runs inside the
 * player (where progress is on screen) and inside [OeaCaptionService] (where a
 * whole queue of films is transcribed with the player closed).
 *
 * Two honest limits are built into the shape of this class rather than hidden
 * in a comment. Handing a recognizer audio instead of a microphone needs
 * Android 13 (`EXTRA_AUDIO_SOURCE`), so on anything older this refuses and says
 * why. And the words are only as good as the recognizer installed on the phone:
 * with an offline language pack that is a decent transcript, with an online one
 * it is a better transcript and the audio leaves the device — which the sheet
 * says out loud before it starts.
 */
class OeaAutoCaption(
    private val context: Context,
    private val clip: Uri,
    private val languageTag: String
) {

    /** How far along the run is, for a sheet that must not look frozen. */
    data class Progress(
        val index: Int,
        val total: Int,
        val heard: Int,
        val line: String,
        val fraction: Float
    )

    /** What came of it. */
    sealed class Outcome {
        class Done(
            val cues: List<OeaSubtitles.Cue>,
            val onDevice: Boolean,
            val heard: Int,
            /** The language the words were actually heard in; blank only on paths that never switched. */
            val language: String = ""
        ) : Outcome()
        class Failed(val reason: String) : Outcome()
        object Cancelled : Outcome()
    }

    private val main = Handler(Looper.getMainLooper())
    private val stopped = AtomicBoolean(false)
    private val audio = AtomicReference<File?>(null)

    /** How much working audio the last decode wanted, for an honest "no room" message. */
    @Volatile
    private var neededBytes = 0L

    /** Which errors the recognizer reported, so a refusal can be named. */
    private val refusals = ConcurrentLinkedQueue<Int>()

    /**
     * The language this run is actually listening in. It starts as the planned
     * language, and [transcribe] may switch it once — before the first region
     * is transcribed for keeps — when measured samples say the planned
     * language hears nothing and the phone's own language hears words. That
     * is the untagged foreign film planned in the phone's language by default.
     * Callers file the result under this tag, not the plan's.
     */
    @Volatile
    private var effectiveLanguage: String = languageTag
    private var worker: Thread? = null

    /**
     * The recognizer for the whole run.
     *
     * Creating and destroying a `SpeechRecognizer` per measured region cost
     * several hundred milliseconds each, and a feature-length film has
     * thousands of regions — most of the old run's wall clock was spent making
     * engines rather than listening. One engine is kept alive and handed one
     * measured stretch at a time instead. It is dropped and made again whenever
     * a session ends abnormally, because a recognizer that was cancelled
     * mid-utterance is not fit for the next one.
     */
    @Volatile
    private var engine: OeaCaptionEngine? = null
    private var progressSink: ((Progress) -> Unit)? = null
    private var doneSink: ((Outcome) -> Unit)? = null

    /**
     * Where the cues written so far are handed every [CHECKPOINT_EVERY] regions.
     *
     * This is what makes stopping safe. A three-hour film used to be all or
     * nothing: stop at 80% and the next attempt started at the beginning. Now the
     * cues up to the last checkpoint are kept, the queue says how many, and the
     * next run carries on from the end of them.
     */
    private var checkpointSink: ((List<OeaSubtitles.Cue>) -> Unit)? = null

    /** True while a run is live, so the player can offer "Stop" instead of "Start". */
    val running: Boolean get() = worker?.isAlive == true && !stopped.get()

    /**
     * Starts the run on its own thread.
     *
     * [fromMs] and [toMs] bound what is transcribed, so "from here, for twenty
     * minutes" is a request this can answer instead of an all-or-nothing film.
     */
    fun start(
        fromMs: Long = 0L,
        toMs: Long = Long.MAX_VALUE,
        onProgress: (Progress) -> Unit,
        onDone: (Outcome) -> Unit,
        onCheckpoint: (List<OeaSubtitles.Cue>) -> Unit = {}
    ) {
        if (running) return
        stopped.set(false)
        progressSink = onProgress
        doneSink = onDone
        checkpointSink = onCheckpoint
        val thread = Thread({ run(fromMs, toMs) }, "OeaVipCaption")
        thread.isDaemon = true
        worker = thread
        thread.start()
    }

    /**
     * Stops the run and throws away its audio.
     *
     * Safe to call from any thread and any number of times: the worker checks
     * the flag between regions, and the live session is cancelled with it.
     */
    fun stop() {
        stopped.set(true)
        runCatching { engine?.cancel() }
    }

    // -------------------------------------------------------------------- worker

    private fun run(fromMs: Long, toMs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            finish(Outcome.Failed("Writing subtitles from the sound needs Android 13 or newer."))
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            finish(Outcome.Failed("This phone has no speech recognizer installed."))
            return
        }
        // The decoded soundtrack is working data, not cache. It used to live in
        // cacheDir, which both Android and OEA's own "Clear OEA cache" may empty at
        // any moment — and 16 kHz mono PCM is 32 KB a second, a third of a gigabyte
        // for three hours. A queued film failed with `open failed: ENOENT` because of
        // exactly that. It now lives in the app's files directory, is swept of
        // leftovers at the start of a run, and is deleted when the run ends.
        sweepLeftovers()
        val temp = File(workFolder(), "vip-caption-${System.nanoTime()}.pcm")
        audio.set(temp)
        try {
            val spanStart = fromMs.coerceAtLeast(0L)
            report(Progress(0, 0, 0, "Listening to the sound", 0.02f))
            val detector = OeaSpeechRegions.Detector(OeaAudio.CAPTION_RATE)
            // Only the part of the soundtrack this run was asked for is decoded.
            // A twenty-minute slice of a three-hour film used to be three hours of
            // decoding for twenty minutes of work, and a resumed run is a slice.
            val bytes = decode(spanStart, toMs) { pcm -> detector.push(pcm) }
            if (stopped.get()) {
                finish(Outcome.Cancelled)
                return
            }
            if (bytes == SEEK_FAILED) {
                finish(Outcome.Failed("The audio decoder could not seek to that point in the clip."))
                return
            }
            if (bytes == READ_FAILED) {
                finish(Outcome.Failed("The film's audio could not be decoded completely. Nothing was marked as a finished transcript."))
                return
            }
            if (bytes == DECODE_TIMEOUT) {
                finish(Outcome.Failed("Reading the soundtrack timed out before the requested part was complete. Try again; partial audio was not reported as finished."))
                return
            }
            if (bytes == NO_ROOM) {
                val needed = (neededBytes / (1024L * 1024L)).coerceAtLeast(1L)
                val free = (freeBytes() / (1024L * 1024L)).coerceAtLeast(0L)
                finish(
                    Outcome.Failed(
                        "Not enough free space for the working audio: this run needs about $needed MB and the " +
                            "phone has $free MB. Free some space and start it again."
                    )
                )
                return
            }
            if (bytes <= 0L) {
                finish(Outcome.Failed("This clip has no sound to read."))
                return
            }
            // Belt and braces: if something did remove the decoded audio anyway, say
            // so, instead of opening a file that is not there and reporting ENOENT.
            if (!temp.isFile || temp.length() < 2L) {
                finish(
                    Outcome.Failed(
                        "The decoded audio was removed before it could be read — the phone reclaims storage " +
                            "under pressure. Free some space and run it again; anything already written is kept."
                    )
                )
                return
            }
            // The audio this run actually holds, in clip time: the span it decoded.
            val clipMs = spanStart + bytes * 1000L / OeaAudio.CAPTION_BYTES_PER_SECOND
            val ceiling = minOf(toMs, clipMs)
            // Regions are measured from the start of the decoded span and are
            // moved onto the clip's own clock here, once, so everything below —
            // cues, the player, a resumed run — speaks in clip milliseconds.
            val regions = detector.finish()
                .map { OeaSpeechRegions.Region(it.startMs + spanStart, it.endMs + spanStart) }
                .filter { it.overlaps(spanStart, ceiling) }
                .take(MAX_REGIONS)
            if (regions.isEmpty()) {
                finish(Outcome.Failed("No speech was found in that part of the clip."))
                return
            }
            var onDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            var told = transcribe(regions, temp, spanStart, onDevice, ceiling)
            var heard = told.count { !it.isNullOrBlank() }
            if (stopped.get()) {
                finish(Outcome.Cancelled)
                return
            }
            // The offline engine found nothing at all. In practice that is a
            // missing language pack — a Hindi film on a phone that only has the
            // English pack — and it is the one failure worth a second pass,
            // because the phone's online recognizer covers far more languages.
            // It costs another pass over the film, it sends the audio off the
            // phone, and the result says so: [Outcome.Done.onDevice] is false and
            // the sheet prints the provenance.
            var fellBack = false
            if (heard == 0 && onDevice && !refusals.contains(ERROR_NO_PERMISSION)) {
                fellBack = true
                onDevice = false
                report(
                    Progress(
                        0,
                        regions.size,
                        0,
                        "The offline recognizer heard nothing — asking the online one",
                        0.01f
                    )
                )
                told = transcribe(regions, temp, spanStart, false, ceiling)
                heard = told.count { !it.isNullOrBlank() }
                if (stopped.get()) {
                    finish(Outcome.Cancelled)
                    return
                }
            }
            val cues = OeaCaptions.cues(regions, told, clipMs, ceiling)
            if (cues.isEmpty()) {
                finish(
                    Outcome.Failed(
                        when {
                            refusals.contains(ERROR_NO_PERMISSION) ->
                                "The recognizer refused to run: it wants the microphone permission even though VIP hands it the clip's own audio. Grant it in OEA's app permissions and try again."
                            (!onDevice || fellBack) && refusals.any { it in NETWORK_ERRORS } ->
                                "The online speech recognizer could not reach its service (network/server error). No complete subtitle SRT was saved. Check the phone's connection, then choose Write now to retry."
                            fellBack ->
                                "VIP decoded the film audio and found ${regions.size} speech-like sections, but neither the offline nor online recognizer returned no text for ${spokenLanguageName()}. No complete subtitle SRT was saved. Confirm Film audio / recognition language matches the dialogue—not the subtitle output language. For Japanese audio with English captions, choose Japanese as Film audio; choose English as Subtitle output in the queue or translate after a direct source transcription."
                            onDevice ->
                                "VIP decoded the film audio and found ${regions.size} speech-like sections, but the offline recognizer returned no text for ${spokenLanguageName()}. No complete subtitle SRT was saved. Confirm Film audio / recognition language matches the dialogue and install that language's speech pack if it is missing."
                            else ->
                                "VIP decoded the film audio and found ${regions.size} speech-like sections, but the online recognizer returned no text for ${spokenLanguageName()}. No complete subtitle SRT was saved. Confirm Film audio / recognition language matches the dialogue and that the phone is online."
                        }
                    )
                )
                return
            }
            finish(Outcome.Done(cues, onDevice, heard, effectiveLanguage))
        } catch (error: Throwable) {
            // A path and an errno are not an explanation; see friendlyFailure.
            finish(Outcome.Failed(OeaCaptionGuard.friendlyFailure(error)))
        } finally {
            runCatching { engine?.close() }
            engine = null
            runCatching { temp.delete() }
            audio.set(null)
        }
    }

    /** Where the decoded audio for a run is kept while it is being read. */
    private fun workFolder(): File = File(context.filesDir, WORK_FOLDER).apply { mkdirs() }

    /**
     * Deletes working audio left behind by a run that was killed.
     *
     * A crashed process cannot clean up after itself, and a third of a gigabyte per
     * film is not something to leak. Anything older than a day was nobody's.
     */
    private fun sweepLeftovers() {
        val folder = workFolder()
        val cutoff = System.currentTimeMillis() - LEFTOVER_MS
        runCatching {
            folder.listFiles()?.forEach { file ->
                if (file.isFile && file.lastModified() < cutoff) file.delete()
            }
        }
    }

    /** Free space on the volume the working audio lives on. */
    private fun freeBytes(): Long = runCatching {
        StatFs(workFolder().absolutePath).availableBytes
    }.getOrDefault(Long.MAX_VALUE)

    /**
     * Asks the recognizer what was said in each measured region, in order.
     *
     * One engine is reused for the whole film (see [engine]); sessions run one
     * after another because the recognizer is a single shared service on the
     * phone. A region that comes back empty is asked once more — a recognizer
     * that drops one utterance in the middle of a film is a cue that silently
     * disappears, so it is worth a second attempt, but not worth retrying every
     * quiet stretch of a soundtrack: only [MAX_RETRIES] regions per run get one.
     */
    private fun transcribe(
        regions: List<OeaSpeechRegions.Region>,
        audioFile: File,
        spanStart: Long,
        onDevice: Boolean,
        ceilingMs: Long
    ): List<String?> {
        val out = ArrayList<String?>(regions.size)
        var retries = 0
        val run = OeaCaptionEngine(context, languageTag, onDevice)
        engine = run
        try {
            RandomAccessFile(audioFile, "r").use { reader ->
                // One place that turns a region into the bytes the recognizer
                // hears. The probe below and the loop itself share it, so the
                // probe can never test different audio than the run transcribes.
                fun pcmOf(region: OeaSpeechRegions.Region): ByteArray? {
                    // The file starts where the span started, so a region's own
                    // clip time is moved back onto the file's clock.
                    val offset = (region.startMs - spanStart).coerceAtLeast(0L)
                    val from = offset * OeaAudio.CAPTION_BYTES_PER_SECOND / 1000L
                    val to = (region.endMs - spanStart) * OeaAudio.CAPTION_BYTES_PER_SECOND / 1000L
                    val available = (reader.length() - from).coerceAtLeast(0L)
                    val length = minOf(to - from, available, MAX_BYTES_PER_REGION).toInt()
                    if (length < 2) return null
                    val pcm = ByteArray(length)
                    val read = runCatching {
                        reader.seek(from)
                        reader.readFully(pcm)
                        true
                    }.getOrDefault(false)
                    return if (read) pcm else null
                }
                // Wrong-language insurance, bought before the long pass commits
                // to a language. The plan trusts the container's audio tags,
                // and a file with no usable tag is planned in the phone's own
                // language — a Japanese film on an English phone then gets a
                // whole film of English listening and not one word back, twice
                // (the offline pass, then the online one). Three measured
                // stretches are asked in the planned language first; only when
                // all three come back empty is the phone's language tried on
                // the same audio, and the run switches only when it
                // demonstrably hears words. A planned language that hears
                // anything at all is never second-guessed.
                val device = OeaSubtitleLanguages.deviceDefault()?.tag.orEmpty()
                if (
                    !stopped.get() && languageTag.isNotBlank() && regions.size >= 3 &&
                    device.isNotEmpty() &&
                    OeaSubtitleLanguages.resolve(device) != OeaSubtitleLanguages.resolve(languageTag)
                ) {
                    val samples = listOf(
                        regions[regions.size / 10],
                        regions[regions.size / 2],
                        regions[regions.lastIndex * 9 / 10]
                    ).distinct()
                    fun hears(tag: String): Boolean {
                        run.retag(tag)
                        return samples.any { sample ->
                            if (stopped.get()) {
                                false
                            } else {
                                val samplePcm = pcmOf(sample)
                                samplePcm != null &&
                                    !listen(run, samplePcm, sample.lengthMs + SESSION_EXTRA_MS).isNullOrBlank()
                            }
                        }
                    }
                    if (!hears(languageTag) && !stopped.get()) {
                        if (hears(device)) {
                            effectiveLanguage = device
                            report(
                                Progress(
                                    0,
                                    regions.size,
                                    0,
                                    "The planned language heard nothing here — listening in " +
                                        (OeaSubtitleLanguages.resolve(device)?.english ?: device),
                                    0.01f
                                )
                            )
                        } else {
                            run.retag(languageTag)
                        }
                    }
                }
                var heardCount = 0
                var bailed = false
                regions.forEachIndexed { index, region ->
                    if (stopped.get() || bailed) {
                        out.add(null)
                        return@forEachIndexed
                    }
                    // A phone that has been at this for an hour throttles, and a
                    // throttled recognizer starts dropping sessions. The run parks
                    // itself until the phone cools instead of filling the film
                    // with holes; nothing here is lost, the region is still ahead.
                    waitForCooling(index, regions.size)
                    if (stopped.get()) return@forEachIndexed
                    val pcm = pcmOf(region)
                    if (pcm == null) {
                        out.add(null)
                        return@forEachIndexed
                    }
                    var heard = listen(run, pcm, region.lengthMs + SESSION_EXTRA_MS)
                    if (heard.isNullOrBlank() && !stopped.get() && region.lengthMs >= MIN_RETRY_MS && retries < MAX_RETRIES) {
                        retries++
                        // A fresh engine for the second attempt: the first one has
                        // just reported a failure, and a recognizer that failed is
                        // not the one to ask again.
                        run.forget()
                        heard = listen(run, pcm, region.lengthMs + SESSION_EXTRA_MS + RETRY_EXTRA_MS)
                    }
                    out.add(heard)
                    if (!heard.isNullOrBlank()) heardCount++
                    // Half the film asked and not one word heard: the rest of
                    // this pass — and the online pass after it — would only
                    // repeat the same silence at full length. Stop early and
                    // let the failure name it in minutes, not after two whole
                    // passes. Regions are measured speech, so a dialogue film
                    // cannot reach halfway empty; a genuinely wordless
                    // soundtrack still fails, just sooner.
                    if (heardCount == 0 && (index + 1) * 2 >= regions.size && index + 1 >= 60) {
                        bailed = true
                        report(
                            Progress(
                                index + 1,
                                regions.size,
                                0,
                                "No words heard in half the film — stopping early instead of listening to all of it",
                                (index + 1).toFloat() / regions.size
                            )
                        )
                    }
                    report(
                        Progress(
                            index + 1,
                            regions.size,
                            out.count { !it.isNullOrBlank() },
                            heard?.take(80) ?: "…",
                            (index + 1).toFloat() / regions.size
                        )
                    )
                    // Every so often the cues so far are handed over, so that a
                    // stop, a crash or a flat battery costs the last minute of work
                    // rather than the whole film.
                    if ((index + 1) % CHECKPOINT_EVERY == 0) {
                        checkpoint(regions, out, ceilingMs)
                    }
                }
            }
        } finally {
            run.close()
        }
        return out
    }

    /**
     * Hands the cues written so far to whoever asked for them.
     *
     * They are built by the same code the finished track is built by, only
     * without the reading-speed pass — so a resumed run continues from measured
     * times, and pacing is applied once at the end instead of twice.
     */
    private fun checkpoint(regions: List<OeaSpeechRegions.Region>, told: List<String?>, ceilingMs: Long) {
        val sink = checkpointSink ?: return
        if (told.isEmpty()) return
        val cues = OeaCaptions.cues(regions, told, ceilingMs, ceilingMs, pacing = false)
        if (cues.isEmpty()) return
        runCatching { sink(cues) }
    }

    /**
     * Waits while the phone is too hot, up to [MAX_HEAT_PAUSE_MS].
     *
     * The cap matters: a phone in a hot car may never cool, and a queue that
     * waits for ever is a queue that never finishes. Past it the run continues and
     * says so, which is worse than a cool phone and better than a stall.
     */
    private fun waitForCooling(index: Int, total: Int) {
        if (!tooHot()) return
        val since = System.currentTimeMillis()
        var announced = false
        // vitals: background-thread — OeaAutoCaption.start() runs this on "OeaVipCaption".
        // Runs on the caption worker started in start(): waiting here is the
        // point — the phone is too hot to keep decoding, and the UI is told why.
        while (!stopped.get() && tooHot() && System.currentTimeMillis() - since < MAX_HEAT_PAUSE_MS) {
            if (!announced) {
                announced = true
                report(
                    Progress(
                        index,
                        total,
                        0,
                        "Paused — the phone is hot; it carries on when it cools",
                        if (total > 0) index.toFloat() / total else 0f
                    )
                )
            }
            runCatching { Thread.sleep(HEAT_POLL_MS) }
        }
    }

    /** True when Android says this phone is throttling. */
    private fun tooHot(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val status = runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
        }.getOrDefault(0)
        return OeaCaptionGuard.shouldPauseForHeat(status)
    }

    /** Runs one session and blocks the worker until it answers or gives up. */
    private fun listen(run: OeaCaptionEngine, pcm: ByteArray, budgetMs: Long): String? {
        val latch = CountDownLatch(1)
        val heard = AtomicReference<String?>(null)
        main.post {
            if (stopped.get()) {
                latch.countDown()
                return@post
            }
            val started = run.start(pcm, budgetMs) { text, error ->
                heard.set(text)
                if (error != 0) refusals.add(error)
                latch.countDown()
            }
            if (!started) latch.countDown()
        }
        val waited = runCatching { latch.await(budgetMs + SESSION_EXTRA_MS * 2, TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        if (!waited) run.cancel()
        return heard.get()
    }

    // ------------------------------------------------------------------- decoding

    /**
     * Decodes the clip's first audio track to 16 kHz mono 16-bit PCM, writing it
     * to the run's temporary file and handing each chunk to [sink].
     *
     * Returns the number of bytes written, which is the length of the audio the
     * rest of the run measures against — not the length of the container, which
     * can be a few frames longer than its sound.
     */
    private fun decode(fromMs: Long, toMs: Long, sink: (ShortArray) -> Unit): Long {
        val target = audio.get() ?: return 0L
        var written = 0L
        // The part of the clip this run wants, in container microseconds. `from`
        // is a seek target (a sync frame at or before it); samples before it are
        // dropped so the first written sample is the first sample after it.
        val fromUs = fromMs.coerceAtLeast(0L) * 1000L
        val wantedBytes = if (toMs == Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            (toMs - fromMs).coerceAtLeast(0L) * OeaAudio.CAPTION_BYTES_PER_SECOND / 1000L
        }
        var expectedBytes = 0L
        var lastReport = 0L
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, clip, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            var firstAudio: Pair<Int, MediaFormat>? = null
            val trackLanguages = ArrayList<String?>()
            val trackIndices = ArrayList<Int>()
            for (index in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(index)
                val mime = runCatching { candidate.getString(MediaFormat.KEY_MIME) }.getOrNull()
                if (mime != null && mime.startsWith("audio/")) {
                    if (firstAudio == null) firstAudio = index to candidate
                    trackIndices += index
                    trackLanguages += runCatching { candidate.getString(MediaFormat.KEY_LANGUAGE) }.getOrNull()
                }
            }
            val preferred = OeaCaptionLanguage.preferredAudioTrackIndex(trackLanguages, languageTag)
            val selected = preferred?.let { trackIndices.getOrNull(it)?.let { index -> index to extractor.getTrackFormat(index) } }
                ?: firstAudio
            trackIndex = selected?.first ?: -1
            format = selected?.second
            val chosen = format ?: return 0L
            if (trackIndex < 0) return 0L
            extractor.selectTrack(trackIndex)
            // Start at the requested point instead of decoding an hour of film
            // that the caller did not ask about. A seek that fails is reported,
            // because starting at zero and calling it "from here" would put every
            // cue in the wrong place — worse than refusing.
            if (fromUs > 0L) {
                val seeked = runCatching {
                    extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    true
                }.getOrDefault(false)
                if (!seeked) return SEEK_FAILED
            }
            expectedBytes = runCatching {
                val durationUs = chosen.getLong(MediaFormat.KEY_DURATION)
                // Microseconds, so a clip's length in microseconds cannot overflow
                // before it is compared with the part asked for.
                val wantedUs = if (toMs == Long.MAX_VALUE) durationUs else toMs.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L
                (minOf(durationUs, wantedUs) - fromUs).coerceAtLeast(0L) *
                    OeaAudio.CAPTION_BYTES_PER_SECOND / 1_000_000L
            }.getOrDefault(0L)
            // A run that fills the disk is worse than one that refuses: the phone
            // needs its space back, and a half-written film is a film to redo.
            neededBytes = expectedBytes
            if (expectedBytes > 0L && freeBytes() < expectedBytes + FREE_HEADROOM) return NO_ROOM
            val mime = chosen.getString(MediaFormat.KEY_MIME) ?: return 0L
            // A local val for the decoder: a captured `var` cannot be smart cast,
            // and every call below would need a null check that cannot fail.
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(chosen, null, null, 0)
            decoder.start()

            var resampler = OeaAudio.Resampler(rateOf(chosen), OeaAudio.CAPTION_RATE)
            var channels = channelsOf(chosen)
            var floating = isFloating(chosen)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val deadline = System.currentTimeMillis() + MAX_DECODE_MS
            target.outputStream().use { file ->
                while (!outputDone && !stopped.get() && System.currentTimeMillis() < deadline) {
                    if (!inputDone) {
                        val inputIndex = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
                        if (inputIndex >= 0) {
                            val buffer = decoder.getInputBuffer(inputIndex)
                            val size = if (buffer == null) -1 else extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(
                                    inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    when (val outputIndex = decoder.dequeueOutputBuffer(info, INPUT_TIMEOUT_US)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val out = decoder.outputFormat
                            resampler = OeaAudio.Resampler(rateOf(out), OeaAudio.CAPTION_RATE)
                            channels = channelsOf(out)
                            floating = isFloating(out)
                        }
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        else -> if (outputIndex >= 0) {
                            // Everything decoded before the requested start is
                            // thrown away: the seek lands on a sync frame at or
                            // before it, and a cue that begins 40 ms early is a
                            // cue that drifts.
                            val beforeStart = info.presentationTimeUs in 0 until fromUs
                            val buffer = if (beforeStart) null else decoder.getOutputBuffer(outputIndex)
                            if (buffer != null && info.size > 0) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val pcm = if (floating) floatsOf(buffer, info.size) else shortsOf(buffer, info.size)
                                val mono = OeaAudio.mono(pcm, channels)
                                val caption = resampler.push(mono)
                                if (caption.isNotEmpty()) {
                                    sink(caption)
                                    val bytes = OeaAudio.bytes(caption)
                                    file.write(bytes)
                                    written += bytes.size
                                    // A bounded run stops as soon as it has the
                                    // audio it was asked for, instead of decoding
                                    // the rest of the film and throwing it away.
                                    if (written >= wantedBytes) outputDone = true
                                }
                            }
                            decoder.releaseOutputBuffer(outputIndex, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                            // "Listening to the sound" used to be a still screen
                            // for minutes on a feature; now it is a number.
                            val now = System.currentTimeMillis()
                            if (expectedBytes > 0L && now - lastReport > 1_500L) {
                                lastReport = now
                                val percent = (written * 100 / expectedBytes).toInt().coerceIn(0, 100)
                                report(
                                    Progress(
                                        0,
                                        0,
                                        0,
                                        "Listening to the sound — $percent%",
                                        0.02f + 0.05f * percent / 100f
                                    )
                                )
                            }
                        }
                    }
                }
            }
            if (!outputDone && !stopped.get()) return DECODE_TIMEOUT
            return written
        } catch (error: Throwable) {
            return READ_FAILED
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun rateOf(format: MediaFormat): Int =
        runCatching { format.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(OeaAudio.CAPTION_RATE)
            .coerceAtLeast(8_000)

    private fun channelsOf(format: MediaFormat): Int =
        runCatching { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(1).coerceAtLeast(1)

    private fun isFloating(format: MediaFormat): Boolean = runCatching {
        format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
    }.getOrDefault(false)

    private fun shortsOf(buffer: java.nio.ByteBuffer, size: Int): ShortArray {
        val out = ShortArray(size / 2)
        runCatching {
            buffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(out)
        }
        return out
    }

    private fun floatsOf(buffer: java.nio.ByteBuffer, size: Int): ShortArray {
        val floats = FloatArray(size / 4)
        runCatching { buffer.order(ByteOrder.nativeOrder()).asFloatBuffer().get(floats) }
        return ShortArray(floats.size) { (floats[it] * 32_767f).toInt().coerceIn(-32_768, 32_767).toShort() }
    }

    // ------------------------------------------------------------------- plumbing

    private fun report(progress: Progress) {
        val sink = progressSink ?: return
        main.post { runCatching { sink(progress) } }
    }

    private fun spokenLanguageName(): String =
        OeaSubtitleLanguages.resolve(languageTag)?.english ?: languageTag.ifBlank { "the selected language" }

    private fun finish(outcome: Outcome) {
        val sink = doneSink ?: return
        main.post {
            runCatching { sink(outcome) }
        }
    }

    companion object {
        /** A cue per region, and a region is at most eight seconds of speech. */
        private const val MAX_REGIONS = 6_000

        /** Nothing in a measured region can be longer than this, but be safe. */
        private const val MAX_BYTES_PER_REGION = OeaAudio.CAPTION_BYTES_PER_SECOND.toLong() * 30

        /** How long a session may take beyond the length of the audio it was given. */
        private const val SESSION_EXTRA_MS = 12_000L

        /** A film longer than this is not a transcription job, it is a night. */
        private const val MAX_DECODE_MS = 45 * 60 * 1000L

        private const val INPUT_TIMEOUT_US = 10_000L

        /** SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS. */
        private const val ERROR_NO_PERMISSION = 9

        /** SpeechRecognizer errors that can clear without changing the film or language. */
        private val NETWORK_ERRORS = setOf(
            1, // ERROR_NETWORK_TIMEOUT
            2, // ERROR_NETWORK
            4, // ERROR_SERVER
            11 // ERROR_SERVER_DISCONNECTED
        )

        /** Below this a region is a syllable, not an utterance worth re-asking. */
        private const val MIN_RETRY_MS = 320L

        /** How many empty regions per run may be asked a second time. */
        private const val MAX_RETRIES = 60

        /** The extra patience a second attempt gets. */
        private const val RETRY_EXTRA_MS = 6_000L

        /**
         * How many regions between checkpoints. Every one of them costs a pass
         * over the cues written so far, so this is a compromise: often enough that
         * a stop loses a minute of work, rare enough not to slow the film down.
         */
        private const val CHECKPOINT_EVERY = 40

        /** How often a parked run asks the phone whether it has cooled. */
        private const val HEAT_POLL_MS = 5_000L

        /** The longest a run will wait for a cool phone before carrying on anyway. */
        private const val MAX_HEAT_PAUSE_MS = 20 * 60 * 1000L

        /** Where a run's decoded audio waits: files, not cache, because cache is emptied. */
        private const val WORK_FOLDER = "caption-work"

        /** Working audio older than this was left by a run that died. */
        private const val LEFTOVER_MS = 24 * 60 * 60 * 1000L

        /** Room kept free beyond the working audio, so the phone is not filled to the brim. */
        private const val FREE_HEADROOM = 150L * 1024L * 1024L

        /** `decode`'s answer when seeking to the requested clip time failed. */
        private const val SEEK_FAILED = -1L

        /** `decode`'s answer when reading or decoding failed after partial output. */
        private const val READ_FAILED = -3L

        /** `decode`'s answer when it did not reach the requested end in time. */
        private const val DECODE_TIMEOUT = -4L

        /** `decode`'s answer when the volume has no room for the working audio. */
        private const val NO_ROOM = -2L

        /**
         * Why subtitles cannot be written on this phone, or null when they can.
         *
         * Asked *before* a film is queued, so that "Android 13 or newer" arrives
         * when the button is tapped rather than twenty minutes later.
         */
        fun blocker(context: Context): String? {
            val recognizer = runCatching {
                SpeechRecognizer.isRecognitionAvailable(context)
            }.getOrDefault(false)
            return OeaCaptionGuard.blocker(Build.VERSION.SDK_INT, recognizer)
        }

        /** True when the phone is throttling and the run should wait. */
        fun shouldPauseForHeat(status: Int): Boolean = OeaCaptionGuard.shouldPauseForHeat(status)
    }
}

/**
 * The recognizer for one run, kept alive across every region of the film, plus
 * whichever session is running on it.
 *
 * Everything here happens on the main thread, because the speech API is
 * main-thread only; the caller sits on a latch in its worker thread until a
 * session reports back.
 */
private class OeaCaptionEngine(
    private val context: Context,
    private var languageTag: String,
    private val onDevice: Boolean
) {

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var live: Session? = null

    /** Starts a session over [pcm]. False when no session could be started at all. */
    fun start(pcm: ByteArray, budgetMs: Long, completed: (String?, Int) -> Unit): Boolean {
        val engine = own() ?: return false
        val session = Session(engine, pcm, budgetMs) { text, error, clean ->
            live = null
            if (!clean) forget()
            completed(text, error)
        }
        live = session
        if (!session.begin()) {
            live = null
            forget()
            return false
        }
        return true
    }

    /** Cancels the live session, which reports back so the caller can unblock. */
    fun cancel() {
        val running = live ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            running.cancel()
        } else {
            main.post { running.cancel() }
        }
    }

    /** Throws the recognizer away; the next [start] makes a fresh one. */
    fun forget() {
        live = null
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    fun close() = forget()

    /**
     * Points the next session at another language and throws the current
     * recognizer away. The intent is built per session, so retagging alone
     * would do; the fresh recognizer is belt and braces against an engine
     * that cached the language it was created with.
     */
    fun retag(tag: String) {
        languageTag = tag
        forget()
    }

    private fun own(): SpeechRecognizer? {
        recognizer?.let { return it }
        val created = runCatching {
            if (onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        }.getOrNull() ?: return null
        recognizer = created
        return created
    }

    /**
     * One stretch of audio on the engine.
     *
     * The audio is written into a pipe rather than a file: closing the write end
     * is the recognizer's signal that the utterance is over, which is the only
     * "end of input" this API offers.
     */
    private inner class Session(
        private val engine: SpeechRecognizer,
        private val pcm: ByteArray,
        private val budgetMs: Long,
        private val completed: (String?, Int, Boolean) -> Unit
    ) : RecognitionListener {

        private val closed = AtomicBoolean(false)
        private var read: ParcelFileDescriptor? = null
        private var timeout: Runnable? = null

        fun begin(): Boolean {
            val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return false
            val input = pipe[0]
            read = input
            engine.setRecognitionListener(this)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                // These were tried and taken out again. Asking the service to end a
                // session after 300 ms of silence looked like free speed, and on a
                // real phone it turned films into "the recognizer heard nothing it
                // could transcribe": the session ended at the start of the pipe,
                // before the audio had arrived. A run that finishes is worth more
                // than a run that is a little quicker, so the service's own
                // endpointer is left alone.
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
                if (languageTag.isNotBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                // Android 13: this is what tells a recognizer to read our audio
                // instead of opening the microphone.
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, input)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, OeaAudio.CAPTION_RATE)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            }
            if (runCatching { engine.startListening(intent) }.isFailure) {
                finish(null, 0, true)
                return false
            }
            val feeder = Thread({
                runCatching {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { stream ->
                        stream.write(pcm)
                        stream.flush()
                    }
                }
            }, "OeaVipCaptionAudio")
            feeder.isDaemon = true
            feeder.start()
            val guard = Runnable { finish(null, 0, false) }
            timeout = guard
            main.postDelayed(guard, budgetMs)
            return true
        }

        /** Called from the worker when the run is stopped, or when a session is late. */
        fun cancel() = finish(null, 0, false)

        /**
         * Answers once. [clean] says the recognizer finished on its own terms, so
         * the engine can be reused; anything else — a timeout, a cancel, a busy
         * or client error — means it should be replaced before the next region.
         */
        private fun finish(text: String?, error: Int, clean: Boolean) {
            if (!closed.compareAndSet(false, true)) return
            timeout?.let { main.removeCallbacks(it) }
            timeout = null
            runCatching { read?.close() }
            read = null
            if (!clean) runCatching { engine.cancel() }
            completed(text, error, clean)
        }

        private fun best(results: Bundle?): String? =
            results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

        override fun onResults(results: Bundle?) = finish(best(results), 0, true)

        override fun onPartialResults(partialResults: Bundle?) = Unit

        override fun onError(error: Int) =
            finish(null, error, clean = error != ERROR_CLIENT && error != ERROR_BUSY)

        override fun onReadyForSpeech(params: Bundle?) = Unit

        override fun onBeginningOfSpeech() = Unit

        override fun onRmsChanged(rmsdB: Float) = Unit

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() = Unit

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private companion object {
        /** SpeechRecognizer.ERROR_CLIENT — the session was abandoned, so the engine is suspect. */
        const val ERROR_CLIENT = 5

        /** SpeechRecognizer.ERROR_RECOGNIZER_BUSY — it never took the audio. */
        const val ERROR_BUSY = 8
    }
}
