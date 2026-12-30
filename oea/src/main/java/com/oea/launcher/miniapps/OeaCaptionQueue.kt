package com.oea.launcher.miniapps

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * The list of clips waiting to have subtitles written from their sound.
 *
 * Writing a transcript takes minutes, and nobody wants to sit in the player
 * waiting for it, so the work is a queue: the player and the video library both
 * add clips to it, [OeaCaptionService] works through it in the background, and
 * a finished film's cues are kept on disk so the next playback loads them
 * instantly instead of transcribing again.
 *
 * The queue itself is plain text in SharedPreferences rather than a database:
 * a handful of rows, one write per region, and a screen that has to render
 * whatever is there even if the app was killed mid-film. Rows are encoded with
 * the field separator the rest of VIP's stores use, one job per line.
 *
 * Everything that can be decided without a Context — the encoding, what plays
 * next, what a row says — is a plain function so it can be unit tested on the
 * JVM, where this project's tests run.
 */
object OeaCaptionQueue {

    /** Where a clip is in its life. */
    enum class State(val code: String) {
        QUEUED("q"),
        RUNNING("r"),
        DONE("d"),
        /** Source SRT exists, but a requested translation or public copy did not finish. */
        PARTIAL("p"),
        FAILED("f");

        companion object {
            fun of(code: String): State = entries.firstOrNull { it.code == code } ?: QUEUED
        }
    }

    /**
     * One clip's job.
     *
     * [path] is where the clip lives, which the service hands to the recognizer
     * report and the notification; a MediaStore row arrives as a content URI
     * with no folder, so it may be blank. [language] is fixed when the clip is
     * queued: changing the picker afterwards must not re-label a film that was
     * already transcribed in another language.
     */
    data class Job(
        val uri: String,
        val title: String,
        val path: String?,
        val language: String,
        val state: State,
        /** Speech-like audio sections processed in the current pass, not subtitle cues. */
        val done: Int,
        val total: Int,
        /** Verified source subtitle cues on disk (checkpointed while running). */
        val cues: Int,
        val note: String,
        /** null inherits the global default; blank explicitly requests source-language only. */
        val targetLanguage: String? = null
    ) {
        val fraction: Float get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)

        /** Where the transcript is kept once it is written. */
        val key: String get() = OeaCaptionQueue.key(uri, path)
    }

    /** Source and output defaults captured once when a direct, batch, or library enqueue begins. */
    data class PlanDefaults(
        val spokenLanguageTag: String?,
        val phoneLanguageTag: String?,
        /** Never null for new jobs: blank explicitly stores "source language only". */
        val targetLanguageTag: String
    )

    data class PlannedEnqueue(val plan: OeaCaptionLanguage.Plan, val added: Boolean) {
        val needsLanguageChoice: Boolean get() = plan.tag.isBlank()
    }

    /** A stable preference snapshot so a long batch cannot mix settings mid-queue. */
    fun planDefaults(context: Context): PlanDefaults = PlanDefaults(
        spokenLanguageTag = OeaVipStore.captionLanguageTag(context)
            .takeUnless { it == OeaVipStore.LANGUAGE_AUTO },
        phoneLanguageTag = OeaSubtitleLanguages.deviceDefault()?.tag,
        targetLanguageTag = OeaVipStore.captionTargetTag(context).trim()
    )

    /**
     * Plans and queues one film using the same metadata/default/override rules at
     * every entry point. Unknown languages are not sent to the recognizer using
     * its unrelated default; the caller is told to ask for a choice instead.
     */
    fun enqueuePlanned(
        context: Context,
        uri: Uri,
        title: String,
        path: String?,
        defaults: PlanDefaults = planDefaults(context)
    ): PlannedEnqueue {
        val plan = OeaCaptionAudio.plan(
            context = context,
            uri = uri,
            path = path,
            globalDefaultTag = defaults.spokenLanguageTag,
            phoneTag = defaults.phoneLanguageTag,
            filmOverrideTag = OeaVipStore.captionAudioOverride(context, uri, path)
        )
        val added = plan.tag.isNotBlank() && enqueue(
            context = context,
            uri = uri.toString(),
            title = title,
            path = path,
            language = plan.tag,
            targetLanguage = defaults.targetLanguageTag
        )
        return PlannedEnqueue(plan, added)
    }

    /** The end of a file name holding a transcript that is not finished yet. */
    const val PARTIAL_SUFFIX = ".part.srt"

    private const val PREFS = "oea_vip_caption_queue"
    private const val KEY = "jobs"
    private const val ROW = "\n"
    private const val FIELD = "\u001F"

    // ------------------------------------------------------------------ reading

    fun jobs(context: Context): List<Job> = decode(prefs(context).getString(KEY, "").orEmpty())

    /** A clip's job, found by the key every caller can compute the same way. */
    fun job(context: Context, key: String): Job? = jobs(context).firstOrNull { it.key == key }

    fun queued(context: Context, key: String): Boolean =
        jobs(context).any { it.key == key && (it.state == State.QUEUED || it.state == State.RUNNING) }

    /** The job that should run next: the oldest one still waiting. */
    fun next(context: Context): Job? = nextOf(jobs(context))

    fun nextOf(jobs: List<Job>): Job? = jobs.firstOrNull { it.state == State.QUEUED }

    fun waiting(context: Context): Int = jobs(context).count { it.state == State.QUEUED }

    fun running(context: Context): Job? = jobs(context).firstOrNull { it.state == State.RUNNING }

    // ------------------------------------------------------------------ writing

    /**
     * Adds a clip to the queue. Returns false when it is already there and
     * unfinished, so tapping twice does not transcribe a film twice.
     */
    fun enqueue(
        context: Context,
        uri: String,
        title: String,
        path: String?,
        language: String,
        targetLanguage: String? = null
    ): Boolean {
        if (uri.isBlank()) return false
        val rows = jobs(context).toMutableList()
        val wanted = key(uri, path)
        val existing = rows.indexOfFirst { it.key == wanted }
        if (existing >= 0) {
            val row = rows[existing]
            if (row.state == State.QUEUED || row.state == State.RUNNING) return false
            rows[existing] = row.copy(
                state = State.QUEUED,
                done = 0,
                total = 0,
                cues = 0,
                note = "",
                language = language,
                title = title,
                targetLanguage = targetLanguage
            )
        } else {
            rows.add(Job(uri, title, path, language, State.QUEUED, 0, 0, 0, "", targetLanguage))
        }
        save(context, rows)
        return true
    }

    /** Takes a clip out of the queue. A running job is stopped by the service. */
    fun remove(context: Context, key: String) {
        save(context, jobs(context).filterNot { it.key == key })
    }

    fun clearFinished(context: Context) {
        save(context, jobs(context).filter { it.state == State.QUEUED || it.state == State.RUNNING })
    }

    @Synchronized
    fun update(
        context: Context,
        key: String,
        state: State? = null,
        done: Int? = null,
        total: Int? = null,
        cues: Int? = null,
        note: String? = null,
        language: String? = null
    ) {
        val rows = jobs(context).toMutableList()
        val at = rows.indexOfFirst { it.key == key }
        if (at < 0) return
        val row = rows[at]
        rows[at] = row.copy(
            state = state ?: row.state,
            done = done ?: row.done,
            total = total ?: row.total,
            cues = cues ?: row.cues,
            note = note ?: row.note,
            language = language?.takeIf { it.isNotBlank() } ?: row.language
        )
        save(context, rows)
    }

    /** Puts a running job back in line, for a run that was stopped or killed. */
    fun requeue(context: Context, key: String, note: String = "Stopped before it finished") {
        update(context, key, state = State.QUEUED, done = 0, total = 0, note = note)
    }

    /**
     * Promotes a job to the first waiting position, without jumping ahead of the
     * film already running. Finished rows keep their history; only waiting order
     * changes. Returns false if the key is not in the queue or is currently running.
     */
    fun prioritize(context: Context, key: String): Boolean {
        val ordered = prioritized(jobs(context), key) ?: return false
        save(context, ordered)
        return true
    }

    /** Pure ordering rule for one job being moved to the first waiting position. */
    fun prioritized(jobs: List<Job>, key: String): List<Job>? {
        val rows = jobs.toMutableList()
        val at = rows.indexOfFirst { it.key == key }
        if (at < 0 || rows[at].state == State.RUNNING) return null
        val promoted = rows.removeAt(at).copy(state = State.QUEUED, done = 0, total = 0, note = "")
        val runningAt = rows.indexOfFirst { it.state == State.RUNNING }
        val waitingAt = rows.indexOfFirst { it.state == State.QUEUED }
        val insertAt = when {
            runningAt >= 0 -> runningAt + 1
            waitingAt >= 0 -> waitingAt
            else -> rows.size
        }.coerceIn(0, rows.size)
        rows.add(insertAt, promoted)
        return rows
    }

    /** Changes the target subtitle language for one film, then schedules it. */
    fun setTargetLanguage(context: Context, key: String, targetLanguage: String?): Boolean {
        val rows = jobs(context).toMutableList()
        val at = rows.indexOfFirst { it.key == key }
        if (at < 0 || rows[at].state == State.RUNNING) return false
        val row = rows[at]
        rows[at] = row.copy(
            targetLanguage = targetLanguage,
            state = State.QUEUED,
            done = 0,
            total = 0,
            note = ""
        )
        save(context, rows)
        return true
    }

    /** Resolve a job's target: null inherits the global preference, blank means off. */
    fun targetTag(job: Job, globalTargetTag: String?): String? = when {
        job.targetLanguage == null -> globalTargetTag?.takeIf { it.isNotBlank() }
        job.targetLanguage.isBlank() -> null
        else -> job.targetLanguage
    }

    /**
     * On startup, anything left "running" was interrupted by the app being
     * killed: there is no thread behind it, so it goes back in the queue.
     */
    fun recover(context: Context) {
        val rows = jobs(context)
        if (rows.none { it.state == State.RUNNING }) return
        save(
            context,
            rows.map {
                if (it.state == State.RUNNING) {
                    it.copy(state = State.QUEUED, done = 0, total = 0, note = "Interrupted, back in the queue")
                } else {
                    it
                }
            }
        )
    }

    private fun save(context: Context, rows: List<Job>) {
        prefs(context).edit().putString(KEY, encode(rows)).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // --------------------------------------------------------------- the transcript

    /** The folder every generated transcript lives in, inside OEA's own storage. */
    fun folder(context: Context): File = File(context.applicationContext.filesDir, "captions").apply { mkdirs() }

    /**
     * A short, stable folder-safe key for a clip.
     *
     * The file path is used when there is one, because the same film reaches VIP
     * under different URIs depending on who is asking: the library queues a
     * MediaStore row, the player opens it again as a file (or the other way
     * round), and a transcript that cannot be found again is a film transcribed
     * twice. The URI is the fallback for a clip with no path of its own.
     */
    fun key(uri: String, path: String?): String {
        val identity = path?.takeIf { it.isNotBlank() }?.let { "file:$it" } ?: "uri:$uri"
        return "c${identity.hashCode().toUInt().toString(16)}-${identity.length}"
    }

    /**
     * The file name a transcript for a clip has.
     *
     * `written` is `<key>.<language>.srt`, a transcript of the film's own
     * dialogue; `translated` is `<key>.<language>.tr.srt`, the same cues put into
     * another language on the phone. They are different claims about the words,
     * so they are different files — and the player names them differently.
     */
    fun name(key: String, language: String, translated: Boolean = false): String =
        "$key.${safe(language)}${if (translated) ".tr" else ""}.srt"

    /** Where the transcript for a clip in a language is kept. */
    fun transcript(context: Context, key: String, language: String, translated: Boolean = false): File =
        File(folder(context), name(key, language, translated))

    fun hasTranscript(context: Context, key: String, language: String, translated: Boolean = false): Boolean =
        transcript(context, key, language, translated).let { it.isFile && it.length() > 0 }

    /**
     * The keys a clip may have been filed under.
     *
     * A film reaches VIP as a file path, as a `content:` URI, or as a `file:` URI,
     * and the transcript is filed under whichever the queue happened to know. The
     * player opening the film two minutes later may know a different one — this is
     * why a finished transcript could be written to 100% and then show nothing in
     * the picture. Every shape a clip can arrive in is a candidate key; the lookup
     * tries them all.
     */
    fun keyCandidates(uri: String, path: String?): List<String> {
        val keys = ArrayList<String>(3)
        val known = path?.takeIf { it.isNotBlank() }
        if (known != null) keys += key(uri, known)
        // A `file:` URI carries its own path. Parse it as a URI rather than
        // stripping the scheme: `file:///storage/...` must become `/storage/...`,
        // not `///storage/...`. A `content:` URI has no local path to derive.
        if (uri.startsWith("file:", ignoreCase = true)) {
            val derived = runCatching { java.net.URI(uri).path }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            if (derived != null) keys += key(uri, derived)
        }
        keys += key(uri, null)
        return keys.distinct()
    }

    /**
     * Every key this film might be filed under, including the ones its own job rows
     * remember — a job carries both the URI it was queued with and the file path it
     * had, so it is the bridge between the two identities.
     */
    private fun keysFor(context: Context, uri: String, path: String?): List<String> {
        val related = jobs(context)
            .filter { job ->
                job.uri == uri ||
                    (!path.isNullOrBlank() && job.path == path) ||
                    (!job.path.isNullOrBlank() && job.path == path)
            }
            .map { it.key }
        return (keyCandidates(uri, path) + related).distinct()
    }

    /** Every transcript already written for a clip, in any language. */
    fun transcripts(context: Context, key: String): List<File> {
        val prefix = "$key."
        val files = folder(context).listFiles() ?: return emptyList()
        return files
            .filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".srt") }
            // An unfinished transcript is kept here too, and it is not a track: it
            // is the first part of one, and showing it as if it were the whole film
            // would be a lie told with a subtitle.
            .filterNot { it.name.endsWith(PARTIAL_SUFFIX) }
            .sortedBy { it.name }
    }

    /**
     * The transcript for a clip as a subtitle track, so the player can show it
     * beside any subtitle file that came with the film. The language is taken
     * from the file name, which is how the run that wrote it named it.
     */
    fun tracks(context: Context, key: String): List<OeaSubtitles.Track> {
        val generated = mutableListOf<OeaSubtitles.Track>()
        // Read once, not per file: the title is what names the track in the sheet.
        val title = jobs(context).firstOrNull { it.key == key }?.let { titleOf(it) } ?: "This clip"
        transcripts(context, key).forEach { file ->
            val rest = file.name.removePrefix("$key.").removeSuffix(".srt")
            val translated = rest.endsWith(".tr")
            val tag = rest.removeSuffix(".tr")
            val language = OeaSubtitleLanguages.resolve(tag)
            val text = runCatching { file.readText() }.getOrNull().orEmpty()
            if (text.isBlank()) return@forEach
            OeaSubtitles.parse("generated.$tag.srt", text, language)?.let { track ->
                generated.add(
                    track.copy(
                        origin = Uri.fromFile(file).toString(),
                        // The name is the track's identity in the sheet and in what the
                        // player remembers, so it has to carry the language.
                        name = OeaSubtitles.trackName(base = title, language = language, translated = translated)
                    )
                )
            }
        }
        return generated
    }

    /**
     * A clip's transcripts, whichever identity the caller happens to hold.
     *
     * The player asks with what it has (a URI, sometimes a path, sometimes neither);
     * the queue wrote with what it had. This is the lookup that makes the two meet,
     * including through the job rows that remember both.
     */
    fun tracksFor(context: Context, uri: String, path: String?): List<OeaSubtitles.Track> =
        keysFor(context, uri, path)
            .flatMap { key -> tracks(context, key) }
            .distinctBy { it.origin ?: it.name }

    /**
     * A cheap token that changes when a clip's transcripts change, so a player that
     * is already open can notice a run finishing behind it.
     *
     * It counts the files as well as their timestamps. A timestamp only moves the
     * first time a name is written, so a run that finished, was repaired and
     * finished again looked unchanged; and a player that had looked before the
     * first file existed kept showing nothing after one appeared.
     */
    fun stamp(context: Context, uri: String, path: String?): Long {
        val own = stampOf(
            keysFor(context, uri, path).flatMap { key -> transcripts(context, key) }.map { it.lastModified() }
        )
        val placed = publicStamp(context, clipNameOf(uri, path))
        if (placed == 0L) return own
        return if (own == 0L) placed else own * 31L + (placed % 997L)
    }

    /** The clip's file name, from whichever identity this caller happens to hold. */
    private fun clipNameOf(uri: String, path: String?): String {
        val fromPath = path?.substringAfterLast('/')?.substringAfterLast('\\')
        if (!fromPath.isNullOrBlank()) return fromPath
        val segment = runCatching { Uri.parse(uri).lastPathSegment }.getOrNull().orEmpty()
        return segment.substringAfterLast('/').substringAfterLast(':').ifBlank { uri.substringAfterLast('/') }
    }

    /** The token itself, so it can be pinned without a filesystem. */
    fun stampOf(modifiedTimes: List<Long>): Long {
        if (modifiedTimes.isEmpty()) return 0L
        // Two files is a different state from one, even written in the same second.
        return modifiedTimes.max() * 1000L + modifiedTimes.size.coerceAtMost(999)
    }

    /**
     * What a written file actually contains, read back from the disk.
     *
     * The queue used to say "1,187 subtitles written" because it had 1,187 cues in
     * memory. That is a claim about an artefact nobody had checked. This reads the
     * file back and reports what is really in it, which is also the number the
     * player will draw.
     */
    class Written(
        val file: File,
        val cues: Int,
        val firstMs: Long,
        val lastMs: Long,
        /** The cues parsed back from the file, used for translation-only retries. */
        val lines: List<OeaSubtitles.Cue>
    )

    /** Saves a transcript, then reads it back to see what was saved. */
    fun storeVerified(
        context: Context,
        key: String,
        language: String,
        cues: List<OeaSubtitles.Cue>,
        trackName: String,
        translated: Boolean = false
    ): Written? {
        if (store(context, key, language, cues, trackName, translated) == null) return null
        val written = readVerified(context, key, language, translated) ?: return null
        return written.takeIf { it.cues == cues.size }
    }

    /** Reads and parses an existing transcript; null means it is not usable. */
    fun readVerified(
        context: Context,
        key: String,
        language: String,
        translated: Boolean = false
    ): Written? {
        val file = transcript(context, key, language, translated)
        if (!file.isFile || file.length() == 0L) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val back = OeaSubtitles.parse(file.name, text, OeaSubtitleLanguages.resolve(language)) ?: return null
        if (back.isEmpty) return null
        val lines = back.cues
        return Written(file, lines.size, lines.first().startMs, lines.last().endMs, lines)
    }

    /** Writes a finished transcript and returns the file, or null if it could not be saved. */
    fun store(
        context: Context,
        key: String,
        language: String,
        cues: List<OeaSubtitles.Cue>,
        trackName: String,
        translated: Boolean = false
    ): File? {
        if (cues.isEmpty()) return null
        val file = transcript(context, key, language, translated)
        val text = OeaSubtitles.toSrt(
            OeaSubtitles.Track(trackName, cues, OeaSubtitleLanguages.resolve(language))
        )
        val parsed = OeaSubtitles.parse(file.name, text, OeaSubtitleLanguages.resolve(language)) ?: return null
        if (parsed.isEmpty || parsed.cues.size != cues.size) return null
        val parent = file.parentFile ?: return null
        val temp = File(parent, ".${file.name}.${System.nanoTime()}.tmp")
        return try {
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return null
            FileOutputStream(temp).use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            // Rename within the same directory so a process death cannot leave a
            // truncated but still-parseable SRT looking like a finished source.
            android.system.Os.rename(temp.absolutePath, file.absolutePath)
            file
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { temp.delete() }
        }
    }

    /**
     * Puts a finished transcript where the user can actually find it again.
     *
     * The transcripts live in OEA's own files directory, which no file manager
     * shows and nothing else can open. That made a finished run a file the user
     * could not reach: the queue said "written", and there was nowhere to look.
     * This writes a second copy into the phone's Downloads folder under a name the
     * player will also look for, as `Movie (2024).fr.srt` beside `Movie (2024).mp4`
     * — which is what a subtitle file is meant to be.
     *
     * Never throws and never reports failure for the transcript itself: the copy is
     * a convenience, and one already safe in the queue folder must not be called
     * broken because Downloads refused.
     */
    fun publishCopy(
        context: Context,
        clipTitle: String,
        language: String,
        cues: List<OeaSubtitles.Cue>,
        written: Boolean = false
    ): Copy? {
        if (cues.isEmpty()) return null
        val title = OeaSubtitles.safeFileName(clipTitle.ifBlank { "subtitles" })
        val name = publicName(clipTitle, language, written)
        val text = OeaSubtitles.toSrt(
            OeaSubtitles.Track(title, cues, OeaSubtitleLanguages.resolve(language))
        )
        val parsed = OeaSubtitles.parse(name, text, OeaSubtitleLanguages.resolve(language))
        if (parsed == null || parsed.isEmpty || parsed.cues.size != cues.size) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        val byteCount = bytes.size.toLong()
        // Three doors, in order of how findable the result is. Android 10 and later
        // will not let an app create a file in public Downloads with a plain path
        // any more; MediaStore is the way it is done there, and it needs no
        // permission. Below that the folder is an ordinary path (OEA declares the
        // storage permission up to API 28 for exactly this).
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val collected = runCatching {
                writeToDownloads(context, name, text, bytes, language, cues.size)
            }.getOrDefault(false)
            if (collected) return Copy(name, "Downloads/$PUBLIC_FOLDER", byteCount, isPublic = true)
        }
        val direct = runCatching {
            val file = File(publicFolder(), name)
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
            file.takeIf { it.isFile && it.length() == byteCount && verifiedSrt(it, language, cues.size) }
        }.getOrNull()
        if (direct != null) return Copy(name, "Downloads/$PUBLIC_FOLDER", direct.length(), isPublic = true)
        // Last resort is app-specific external storage. It is a real saved file,
        // but it is not a public Downloads item; the caller must not report it as
        // one or mark the public-copy part of the job complete.
        val external = runCatching {
            val dir = File(context.applicationContext.getExternalFilesDir(null) ?: return null, "subtitles")
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return null
            val file = File(dir, name)
            file.writeBytes(bytes)
            file.takeIf { it.isFile && it.length() == byteCount && verifiedSrt(it, language, cues.size) }
        }.getOrNull() ?: return null
        return Copy(name, external.parentFile?.absolutePath ?: "", external.length(), isPublic = false)
    }

    /** A copy of a transcript stored outside VIP's private files directory. */
    data class Copy(
        val name: String,
        val where: String,
        val bytes: Long = 0L,
        /** False for the app-specific external fallback, which is not public Downloads. */
        val isPublic: Boolean = true
    ) {
        /** "Downloads/VIP subtitles" or the app-specific path actually written. */
        val described: String get() = where.ifBlank { "Downloads" }
    }

    /**
     * One file in the phone's Downloads collection, written through MediaStore.
     *
     * A file of that name already there is overwritten rather than added beside
     * itself: the same film transcribed twice, or a repaired transcript, should not
     * leave the user with `Movie.fr.srt` and `Movie (1).fr.srt` and no way to tell
     * which one the player will prefer.
     */
    private fun writeToDownloads(
        context: Context,
        name: String,
        text: String,
        expected: ByteArray,
        language: String,
        expectedCueCount: Int
    ): Boolean {
        val resolver = context.applicationContext.contentResolver
        val relativePath = "${android.os.Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_FOLDER"
        val selection = "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
            "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val existing = runCatching {
            resolver.query(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(android.provider.MediaStore.MediaColumns._ID),
                selection,
                arrayOf(name, relativePath),
                null
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
        }.getOrNull()
        if (existing != null) {
            val uri = android.content.ContentUris.withAppendedId(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, existing
            )
            // "wt" truncates: writing over a longer file without it leaves the old
            // tail behind. A null stream is a failure, not a successful write.
            if (writeBytes(resolver, uri, text, "wt")) {
                makeVisible(resolver, uri)
                return visibleSize(resolver, uri) == expected.size.toLong() &&
                    exactContents(resolver, uri, expected) && readableSrt(resolver, uri, name, language, expectedCueCount)
            }
            return false
        }
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return false
        if (!writeBytes(resolver, uri, text, null)) {
            runCatching { resolver.delete(uri, null, null) }
            return false
        }
        // A pending row is invisible to every other app; only return success after
        // the row is visible, has the expected byte count, and parses as an SRT.
        makeVisible(resolver, uri)
        val verified = visibleSize(resolver, uri) == expected.size.toLong() &&
            exactContents(resolver, uri, expected) && readableSrt(resolver, uri, name, language, expectedCueCount)
        if (!verified) {
            runCatching { resolver.delete(uri, null, null) }
            return false
        }
        return true
    }

    private fun writeBytes(
        resolver: android.content.ContentResolver,
        uri: Uri,
        text: String,
        mode: String?
    ): Boolean = runCatching {
        val stream = if (mode == null) resolver.openOutputStream(uri) else resolver.openOutputStream(uri, mode)
        val output = stream ?: return false
        output.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        true
    }.getOrDefault(false)

    private fun exactContents(
        resolver: android.content.ContentResolver,
        uri: Uri,
        expected: ByteArray
    ): Boolean = runCatching {
        resolver.openInputStream(uri)?.use { it.readBytes().contentEquals(expected) } ?: false
    }.getOrDefault(false)

    private fun readableSrt(
        resolver: android.content.ContentResolver,
        uri: Uri,
        name: String,
        language: String,
        expectedCueCount: Int? = null
    ): Boolean = runCatching {
        val text = resolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: return false
        val parsed = OeaSubtitles.parse(name, text, OeaSubtitleLanguages.resolve(language)) ?: return false
        !parsed.isEmpty && (expectedCueCount == null || parsed.cues.size == expectedCueCount)
    }.getOrDefault(false)

    private fun verifiedSrt(file: File, language: String, expectedCueCount: Int? = null): Boolean = runCatching {
        if (!file.isFile || file.length() == 0L) return false
        val parsed = OeaSubtitles.parse(file.name, file.readText(), OeaSubtitleLanguages.resolve(language))
            ?: return false
        !parsed.isEmpty && (expectedCueCount == null || parsed.cues.size == expectedCueCount)
    }.getOrDefault(false)

    private fun makeVisible(resolver: android.content.ContentResolver, uri: Uri) {
        runCatching {
            resolver.update(
                uri,
                android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                },
                null,
                null
            )
        }
    }

    /** Size only when MediaStore can see the row outside its pending write phase. */
    private fun visibleSize(resolver: android.content.ContentResolver, uri: Uri): Long? = runCatching {
        resolver.query(
            uri,
            arrayOf(android.provider.MediaStore.MediaColumns.SIZE, android.provider.MediaStore.MediaColumns.IS_PENDING),
            null,
            null,
            null
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val size = cursor.getLong(0)
            val pending = cursor.getInt(1)
            size.takeIf { it > 0L && pending == 0 }
        }
    }.getOrNull()

    /** The folder inside Downloads the copies are collected in. */
    const val PUBLIC_FOLDER = "VIP subtitles"

    /**
     * Where the visible copies go.
     *
     * OEA's own `Downloads/VIP subtitles` folder, reached on old Android without a
     * storage prompt being assumed and on new Android through MediaStore above.
     */
    fun publicFolder(): File {
        val downloads = android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOWNLOADS
        )
        return File(downloads, PUBLIC_FOLDER)
    }

    /** Finds a non-empty, parseable copy; app-specific external files are not called public. */
    fun findPublicCopy(
        context: Context,
        clipTitle: String,
        language: String,
        written: Boolean = false
    ): Copy? {
        val name = publicName(clipTitle, language, written)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val resolver = context.applicationContext.contentResolver
            val relativePath = "${android.os.Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_FOLDER"
            val found = runCatching {
                resolver.query(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(
                        android.provider.MediaStore.MediaColumns._ID,
                        android.provider.MediaStore.MediaColumns.SIZE,
                        android.provider.MediaStore.MediaColumns.IS_PENDING
                    ),
                    "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                        "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                    arrayOf(name, relativePath),
                    null
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) null else {
                        val id = cursor.getLong(0)
                        val bytes = cursor.getLong(1)
                        val pending = cursor.getInt(2)
                        val uri = android.content.ContentUris.withAppendedId(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, id
                        )
                        if (bytes > 0L && pending == 0 && visibleSize(resolver, uri) == bytes &&
                            readableSrt(resolver, uri, name, language)
                        ) bytes else null
                    }
                }
            }.getOrNull()
            if (found != null) return Copy(name, "Downloads/$PUBLIC_FOLDER", found, isPublic = true)
        }
        val direct = runCatching {
            File(publicFolder(), name).takeIf { it.isFile && it.length() > 0L && verifiedSrt(it, language) }
        }.getOrNull()
        if (direct != null) return Copy(name, "Downloads/$PUBLIC_FOLDER", direct.length(), isPublic = true)
        val external = runCatching {
            val folder = context.applicationContext.getExternalFilesDir(null) ?: return null
            File(File(folder, "subtitles"), name)
                .takeIf { it.isFile && it.length() > 0L && verifiedSrt(it, language) }
        }.getOrNull() ?: return null
        return Copy(name, external.parentFile?.absolutePath ?: "", external.length(), isPublic = false)
    }

    /** A subtitle file in a folder the user can reach — by VIP's own publishing, or dropped in by hand. */
    class PublicFile(val file: File?, val uri: Uri?, val name: String)

    /**
     * Every subtitle file for [clipName]'s film in the reachable copies of
     * `Downloads/VIP subtitles` — the folder VIP publishes into, and the one a
     * user can drop a file into and have the player find it like any sidecar.
     *
     * Three doors again, as publishing: the folder itself where the platform
     * allows reading it, the app-specific external folder, and the Downloads
     * media collection. Only a cheap stem prefilter happens here; matching a
     * file to this film (language, forced, and so on) is the caller's job, so
     * another film's subtitles in the same folder are never attached by guess.
     */
    fun publicFolderFiles(context: Context, clipName: String): List<PublicFile> {
        val stem = clipName.substringAfterLast('/').substringAfterLast('\\')
            .substringBeforeLast('.', "").lowercase(Locale.ROOT)
        if (stem.length < 2) return emptyList()
        val found = LinkedHashMap<String, PublicFile>()
        fun consider(file: File?) {
            if (file == null || !file.isFile || !OeaSubtitleFiles.isSubtitle(file.name)) return
            if (!file.name.lowercase(Locale.ROOT).startsWith(stem)) return
            found.putIfAbsent(file.name.lowercase(Locale.ROOT), PublicFile(file, null, file.name))
        }
        runCatching { publicFolder().listFiles()?.forEach(::consider) }
        runCatching {
            val dir = File(
                context.applicationContext.getExternalFilesDir(null) ?: return@runCatching,
                "subtitles"
            )
            dir.listFiles()?.forEach(::consider)
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            runCatching {
                val resolver = context.applicationContext.contentResolver
                val folder = "%${android.os.Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_FOLDER%"
                resolver.query(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(
                        android.provider.MediaStore.MediaColumns._ID,
                        android.provider.MediaStore.MediaColumns.DISPLAY_NAME
                    ),
                    "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND " +
                        "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                    arrayOf(folder, "$stem%"),
                    null
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0)
                        val name = cursor.getString(1).orEmpty()
                        if (name.isBlank() || !OeaSubtitleFiles.isSubtitle(name)) continue
                        val uri = android.content.ContentUris.withAppendedId(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, id
                        )
                        found.putIfAbsent(name.lowercase(Locale.ROOT), PublicFile(null, uri, name))
                    }
                }
            }
        }
        return found.values.toList()
    }

    /**
     * A cheap token over the same folder [publicFolderFiles] reads, folded into
     * [stamp] so a player left open notices a file dropped in by hand. Media
     * collection rows have no file to stat, so name, size and date are folded.
     */
    private fun publicStamp(context: Context, clipName: String): Long {
        val stem = clipName.substringBeforeLast('.', "").lowercase(Locale.ROOT)
        if (stem.length < 2) return 0L
        var acc = 0L
        var seen = 0
        fun fold(name: String, size: Long, modified: Long) {
            acc = acc * 31L + name.hashCode() + size * 131L + modified
            seen++
        }
        fun consider(file: File?) {
            if (file == null || !file.isFile || !OeaSubtitleFiles.isSubtitle(file.name)) return
            if (!file.name.lowercase(Locale.ROOT).startsWith(stem)) return
            fold(file.name, file.length(), file.lastModified())
        }
        runCatching { publicFolder().listFiles()?.forEach(::consider) }
        runCatching {
            val dir = File(
                context.applicationContext.getExternalFilesDir(null) ?: return@runCatching,
                "subtitles"
            )
            dir.listFiles()?.forEach(::consider)
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            runCatching {
                val resolver = context.applicationContext.contentResolver
                val folder = "%${android.os.Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_FOLDER%"
                resolver.query(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(
                        android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                        android.provider.MediaStore.MediaColumns.SIZE,
                        android.provider.MediaStore.MediaColumns.DATE_MODIFIED
                    ),
                    "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND " +
                        "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                    arrayOf(folder, "$stem%"),
                    null
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(0).orEmpty()
                        if (name.isBlank() || !OeaSubtitleFiles.isSubtitle(name)) continue
                        // DATE_MODIFIED is in seconds; scale it beside file times.
                        fold(name, cursor.getLong(1), cursor.getLong(2) * 1000L)
                    }
                }
            }
        }
        return if (seen == 0) 0L else acc * 31L + seen
    }

    /**
     * The file name a transcript gets when it is copied out for the user.
     *
     * Named after the film with the film's own extension dropped, which is the
     * convention every player follows: `Film (2024).mp4` and `Film (2024).fr.srt`
     * sit beside each other and the player matches them by the part they share.
     * Leaving the extension in — `Film (2024).mp4.fr.srt` — matches nothing.
     */
    fun publicName(clipTitle: String, language: String, written: Boolean = false): String {
        val media = clipTitle.takeIf { looksLikeAMediaPath(it) }
        val name = media?.substringAfterLast('/')?.substringAfterLast('\\') ?: clipTitle
        val stem = media?.let { name.substringBeforeLast('.', name) } ?: name
        // A transcript written from the sound is marked as itself —
        // `Moonlight.ja.vip.src.srt` beside the film, still ending in .srt so
        // every player (VIP's own name matching included) treats it as the
        // film's Japanese subtitle. The file in Downloads says where it came
        // from instead of passing as somebody else's download.
        val marker = if (written) ".vip.src" else ""
        return "${OeaSubtitles.safeFileName(stem.ifBlank { "subtitles" })}.${safe(language)}$marker.srt"
    }

    /**
     * True when [title] is a file name or path of a clip, rather than a title.
     *
     * It matters for one thing: a path is cut at its last separator and its media
     * extension is dropped, and a title must not be. "8/10" is a title with a slash
     * in it, not a folder called "8" holding a file called "10".
     */
    private fun looksLikeAMediaPath(title: String): Boolean {
        val last = title.substringAfterLast('/').substringAfterLast('\\')
        val dot = last.lastIndexOf('.')
        return dot > 0 && last.substring(dot + 1).lowercase(Locale.ROOT) in MEDIA_EXTENSIONS
    }

    /** The extensions a clip is likely to arrive with, and that a subtitle drops. */
    private val MEDIA_EXTENSIONS = setOf(
        "mp4", "m4v", "mkv", "webm", "avi", "mov", "wmv", "flv", "mpg", "mpeg", "ts", "m2ts", "3gp", "ogv"
    )

    // ------------------------------------------------------- a transcript in progress

    /**
     * Where the cues of an unfinished run are kept.
     *
     * A three-hour film used to be all or nothing: stopping at 80% threw away
     * eighty percent of an hour's work, because nothing was written until the end.
     * Now every forty regions the cues so far are written here, in the same SRT
     * the finished track uses, and the next run reads them back. It is a real
     * subtitle file that happens to be short, so recovering it needs no new format
     * and no new parser.
     */
    fun partialFile(context: Context, key: String, language: String): File =
        File(folder(context), partialName(key, language))

    /** `c18a2f.fr.part.srt` — a transcript's name with the "not finished" mark. */
    fun partialName(key: String, language: String): String =
        name(key, language).removeSuffix(".srt") + PARTIAL_SUFFIX

    /**
     * Writes and reads back the cues written so far. Called every few regions.
     * A line is counted as saved only after the partial SRT parses from disk.
     */
    fun savePartial(context: Context, key: String, language: String, cues: List<OeaSubtitles.Cue>): Boolean {
        if (cues.isEmpty()) return false
        val file = partialFile(context, key, language)
        val parent = file.parentFile ?: return false
        val subtitleLanguage = OeaSubtitleLanguages.resolve(language)
        val text = OeaSubtitles.toSrt(OeaSubtitles.Track("Partial", cues, subtitleLanguage))
        val before = OeaSubtitles.parse(file.name, text, subtitleLanguage) ?: return false
        if (before.isEmpty || before.cues.size != cues.size) return false
        val temp = File(parent, ".${file.name}.${System.nanoTime()}.tmp")
        return try {
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return false
            FileOutputStream(temp).use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            // Replace the last checkpoint atomically: a killed run must not leave
            // a truncated SRT that looks like the lines were safely kept.
            android.system.Os.rename(temp.absolutePath, file.absolutePath)
            val savedText = file.takeIf { it.isFile && it.length() > 0L }
                ?.readText(Charsets.UTF_8) ?: return false
            val saved = OeaSubtitles.parse(file.name, savedText, subtitleLanguage) ?: return false
            !saved.isEmpty && saved.cues.size == cues.size
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { temp.delete() }
        }
    }

    /** The cues an interrupted run left behind, or none. */
    fun partialCues(context: Context, key: String, language: String): List<OeaSubtitles.Cue> {
        val file = partialFile(context, key, language)
        if (!file.isFile || file.length() == 0L) return emptyList()
        val text = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        return OeaSubtitles.parse(file.name, text, OeaSubtitleLanguages.resolve(language))?.cues.orEmpty()
    }

    fun clearPartial(context: Context, key: String, language: String) {
        runCatching { partialFile(context, key, language).delete() }
    }

    /** Where a resumed run picks up: the end of the last cue that was kept. */
    fun resumeFrom(cues: List<OeaSubtitles.Cue>): Long = cues.lastOrNull()?.endMs ?: 0L

    /** What a stopped job says about the work it kept, so nothing looks lost. */
    fun stoppedNote(kept: Int, done: Int, total: Int): String {
        val percent = if (total > 0) (done * 100 / total).coerceIn(0, 100) else 0
        val head = if (percent > 0) "Stopped at $percent%" else "Stopped"
        return if (kept > 0) "$head — $kept lines kept; it carries on from there" else head
    }

    /**
     * The same job, asked for in another language.
     *
     * Changing the language of a film that is already waiting is the correction
     * the queue could not make: a film queued as Yoruba because the phone's locale
     * was Yoruba, for a Hindi film, had no way back except removing it and adding
     * it again — and the work already done in the wrong language is thrown away
     * with it. A finished job becomes a new job, because the transcript that
     * exists is in the old language and saying otherwise would be a lie.
     */
    fun retargeted(job: Job, language: String): Job = job.copy(
        language = language,
        state = State.QUEUED,
        done = 0,
        total = 0,
        cues = 0,
        note = ""
    )

    /**
     * Asks for a queued clip in [language], dropping any part of a transcript that
     * was written in the language it was queued with. A running job is refused:
     * the caller stops it first, which is one deliberate tap rather than a silent
     * change of meaning under a run that is already listening.
     */
    fun setLanguage(context: Context, key: String, language: String): Boolean {
        val rows = jobs(context).toMutableList()
        val at = rows.indexOfFirst { it.key == key }
        if (at < 0) return false
        val row = rows[at]
        if (row.state == State.RUNNING) return false
        clearPartial(context, key, row.language)
        clearPartial(context, key, language)
        rows[at] = retargeted(row, language)
        save(context, rows)
        return true
    }

    private fun safe(tag: String): String =
        tag.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9-]"), "").ifBlank { "und" }

    // -------------------------------------------------------------- how a row reads

    /** Waiting, recognized speech sections and saved checkpoint lines, or the failure. */
    fun progressText(job: Job): String = when (job.state) {
        State.QUEUED -> if (job.note.isNotBlank()) "Waiting — ${job.note}" else "Waiting"
        State.RUNNING -> {
            val activity = if (job.total <= 0) {
                "Reading the soundtrack"
            } else {
                "Recognizing ${job.done.coerceIn(0, job.total)} of ${job.total} speech sections (${(job.fraction * 100).toInt()}%)"
            }
            if (job.cues <= 0) activity else {
                val noun = if (job.cues == 1) "subtitle line" else "subtitle lines"
                "$activity • ${job.cues} $noun saved"
            }
        }
        State.DONE -> when {
            job.cues > 0 -> "${job.cues} source subtitles saved in ${job.language.uppercase(Locale.ROOT)}"
            // A row that says "Finished" with no lines in it reads like a clean
            // result and is not one. The service only marks a job done after reading
            // the file back, so this is the row of a file that was emptied later —
            // and it should say so rather than look successful.
            else -> "Finished, but no lines are on disk — run it again"
        }
        State.PARTIAL -> job.note.ifBlank { "Source subtitles saved, but a requested output is incomplete" }
        State.FAILED -> job.note.ifBlank { "Could not be written" }
    }

    /** "1h 42m" for the film, when the queue knows it. */
    fun titleOf(job: Job): String = job.title.ifBlank { job.path?.substringAfterLast('/') ?: "This clip" }

    // ------------------------------------------------------------------- encoding

    /**
     * Rows are one per line and fields are separated by the unit separator, so
     * a title may contain anything except a newline — which is squeezed to a
     * space on the way in so a film called "Part 1\nPart 2" cannot become two
     * broken rows.
     */
    fun encode(jobs: List<Job>): String = jobs.joinToString(ROW) { job ->
        listOf(
            job.uri,
            job.title,
            job.path.orEmpty(),
            job.language,
            job.state.code,
            job.done.toString(),
            job.total.toString(),
            job.cues.toString(),
            job.note,
            job.targetLanguage?.let { if (it.isBlank()) "off" else "lang:$it" } ?: "inherit"
        ).joinToString(FIELD) { it.replace("\n", " ").replace(ROW, " ") }
    }

    fun decode(raw: String): List<Job> {
        if (raw.isBlank()) return emptyList()
        return raw.split(ROW).mapNotNull { line ->
            if (line.isBlank()) return@mapNotNull null
            val parts = line.split(FIELD)
            if (parts.size < 5) return@mapNotNull null
            fun at(index: Int): String = parts.getOrNull(index).orEmpty()
            Job(
                uri = at(0),
                title = at(1),
                path = at(2).ifBlank { null },
                language = at(3),
                state = State.of(at(4)),
                done = at(5).toIntOrNull() ?: 0,
                total = at(6).toIntOrNull() ?: 0,
                cues = at(7).toIntOrNull() ?: 0,
                note = at(8),
                targetLanguage = if (parts.size < 10) {
                    null
                } else {
                    when {
                        at(9) == "inherit" -> null
                        at(9) == "off" -> ""
                        at(9).startsWith("lang:") -> at(9).removePrefix("lang:")
                        else -> at(9).takeIf { it.isNotBlank() }
                    }
                }
            )
        }
    }
}
