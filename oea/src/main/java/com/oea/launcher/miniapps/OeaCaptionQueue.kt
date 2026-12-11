package com.oea.launcher.miniapps

import android.content.Context
import android.net.Uri
import java.io.File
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
        val done: Int,
        val total: Int,
        val cues: Int,
        val note: String
    ) {
        val fraction: Float get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)

        /** Where the transcript is kept once it is written. */
        val key: String get() = OeaCaptionQueue.key(uri, path)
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
    fun enqueue(context: Context, uri: String, title: String, path: String?, language: String): Boolean {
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
                title = title
            )
        } else {
            rows.add(Job(uri, title, path, language, State.QUEUED, 0, 0, 0, ""))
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

    fun update(
        context: Context,
        key: String,
        state: State? = null,
        done: Int? = null,
        total: Int? = null,
        cues: Int? = null,
        note: String? = null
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
            note = note ?: row.note
        )
        save(context, rows)
    }

    /** Puts a running job back in line, for a run that was stopped or killed. */
    fun requeue(context: Context, key: String, note: String = "Stopped before it finished") {
        update(context, key, state = State.QUEUED, done = 0, total = 0, note = note)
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
        // A `file:` URI carries its own path. A `content:` one does not, which is
        // exactly the case where the queue and the player cannot agree by themselves.
        if (uri.startsWith("file:")) {
            val derived = uri.removePrefix("file:").substringBefore('?')
            if (derived.isNotBlank()) keys += key(uri, derived)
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
    fun stamp(context: Context, uri: String, path: String?): Long =
        stampOf(keysFor(context, uri, path).flatMap { key -> transcripts(context, key) }.map { it.lastModified() })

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
    class Written(val file: File, val cues: Int, val firstMs: Long, val lastMs: Long)

    /** Saves a transcript, then reads it back to see what was saved. */
    fun storeVerified(
        context: Context,
        key: String,
        language: String,
        cues: List<OeaSubtitles.Cue>,
        trackName: String,
        translated: Boolean = false
    ): Written? {
        val file = store(context, key, language, cues, trackName, translated) ?: return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val back = OeaSubtitles.parse(file.name, text, OeaSubtitleLanguages.resolve(language)) ?: return null
        if (back.isEmpty) return null
        return Written(file, back.cues.size, back.cues.first().startMs, back.cues.last().endMs)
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
        return runCatching {
            file.parentFile?.mkdirs()
            file.writeText(text)
            file
        }.getOrNull()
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
    fun publishCopy(context: Context, clipTitle: String, language: String, cues: List<OeaSubtitles.Cue>): Copy? {
        if (cues.isEmpty()) return null
        val title = OeaSubtitles.safeFileName(clipTitle.ifBlank { "subtitles" })
        val name = publicName(clipTitle, language)
        val text = OeaSubtitles.toSrt(
            OeaSubtitles.Track(title, cues, OeaSubtitleLanguages.resolve(language))
        )
        // Three doors, in order of how findable the result is. Android 10 and later
        // will not let an app create a file in public Downloads with a plain path
        // any more; MediaStore is the way it is done there, and it needs no
        // permission. Below that the folder is an ordinary path (OEA declares the
        // storage permission up to API 28 for exactly this).
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val collected = runCatching { writeToDownloads(context, name, text) }.getOrNull()
            if (collected != null) return Copy(name, PUBLIC_FOLDER)
        }
        val direct = runCatching {
            val file = File(publicFolder(), name)
            file.parentFile?.mkdirs()
            file.writeText(text)
            file.takeIf { it.isFile && it.length() > 0L }
        }.getOrNull()
        if (direct != null) return Copy(name, PUBLIC_FOLDER)
        // Last resort: OEA's own folder on the shared card. Not in Downloads, but a
        // file manager can see it, and the sheet says where it is rather than
        // pretending it is beside the film.
        val external = runCatching {
            val dir = File(context.applicationContext.getExternalFilesDir(null) ?: return null, "subtitles")
            dir.mkdirs()
            val file = File(dir, name)
            file.writeText(text)
            file.takeIf { it.isFile && it.length() > 0L }
        }.getOrNull() ?: return null
        return Copy(name, external.parentFile?.absolutePath ?: "")
    }

    /** A copy of a transcript that lives outside OEA's private storage. */
    data class Copy(val name: String, val where: String) {
        /** "Download/VIP subtitles" or a full path, whichever was reached. */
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
    private fun writeToDownloads(context: Context, name: String, text: String): String? {
        val resolver = context.applicationContext.contentResolver
        val existing = runCatching {
            resolver.query(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(android.provider.MediaStore.MediaColumns._ID),
                "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(name),
                null
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
        }.getOrNull()
        if (existing != null) {
            val uri = android.content.ContentUris.withAppendedId(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, existing
            )
            // "wt" truncates: writing over a longer file without it leaves the old
            // tail behind, which is how a subtitle file ends up with a stray paragraph.
            val wrote = runCatching {
                resolver.openOutputStream(uri, "wt")?.use { stream -> stream.write(text.toByteArray()) }
                true
            }.getOrDefault(false)
            if (wrote) return name
        }
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "${android.os.Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_FOLDER")
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return null
        val wrote = runCatching {
            resolver.openOutputStream(uri)?.use { stream -> stream.write(text.toByteArray()) }
            true
        }.getOrDefault(false)
        if (!wrote) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        // A pending row is invisible to every other app; clearing the flag is what
        // makes the file appear in the user's Downloads.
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
        return name
    }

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

    /**
     * The file name a transcript gets when it is copied out for the user.
     *
     * Named after the film with the film's own extension dropped, which is the
     * convention every player follows: `Film (2024).mp4` and `Film (2024).fr.srt`
     * sit beside each other and the player matches them by the part they share.
     * Leaving the extension in — `Film (2024).mp4.fr.srt` — matches nothing.
     */
    fun publicName(clipTitle: String, language: String): String {
        val media = clipTitle.takeIf { looksLikeAMediaPath(it) }
        val name = media?.substringAfterLast('/')?.substringAfterLast('\\') ?: clipTitle
        val stem = media?.let { name.substringBeforeLast('.', name) } ?: name
        return "${OeaSubtitles.safeFileName(stem.ifBlank { "subtitles" })}.${safe(language)}.srt"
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

    /** Writes the cues written so far. Called from the run, every few regions. */
    fun savePartial(context: Context, key: String, language: String, cues: List<OeaSubtitles.Cue>) {
        if (cues.isEmpty()) return
        runCatching {
            val file = partialFile(context, key, language)
            file.parentFile?.mkdirs()
            file.writeText(
                OeaSubtitles.toSrt(
                    OeaSubtitles.Track("Partial", cues, OeaSubtitleLanguages.resolve(language))
                )
            )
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

    /** "Waiting", "3 of 40 (8%)", "124 cues", or the reason it failed. */
    fun progressText(job: Job): String = when (job.state) {
        State.QUEUED -> if (job.note.isNotBlank()) "Waiting — ${job.note}" else "Waiting"
        State.RUNNING -> if (job.total <= 0) {
            "Listening to the sound"
        } else {
            "${job.done} of ${job.total} lines (${(job.fraction * 100).toInt()}%)"
        }
        State.DONE -> when {
            job.cues > 0 -> "${job.cues} subtitles written in ${job.language.uppercase(Locale.ROOT)}"
            // A row that says "Finished" with no lines in it reads like a clean
            // result and is not one. The service only marks a job done after reading
            // the file back, so this is the row of a file that was emptied later —
            // and it should say so rather than look successful.
            else -> "Finished, but no lines are on disk — run it again"
        }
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
            job.note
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
                note = at(8)
            )
        }
    }
}
