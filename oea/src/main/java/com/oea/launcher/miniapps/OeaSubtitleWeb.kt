package com.oea.launcher.miniapps

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Subtitles from the internet, through OpenSubtitles.
 *
 * VIP could already find a subtitle beside the film, inside it, or write one from
 * the soundtrack. What it could not do was fetch the one that exists for a film
 * nobody transcribed — the ordinary case for a downloaded film. This is that.
 *
 * The rules this file keeps, because the rest of the feature is only as honest as
 * they are:
 *
 *  * **Every failure says what failed.** "No subtitles for this film" and "the
 *    site could not be reached" are different sentences, and the old habit of
 *    showing the first when the second was true is what this whole area is
 *    recovering from.
 *  * **Nothing is guessed.** No title means no search, not a search for something
 *    close. A reply that cannot be read is a failure, not an empty result.
 *  * **What came back is written down.** The language, the file it came from and
 *    what it was matched to travel with the subtitle, so a file arriving from the
 *    internet is not indistinguishable from one the user chose.
 *
 * OpenSubtitles' REST API requires a key, which is the user's own: an app that
 * shipped a key would be shipping something that gets banned the moment it is
 * popular, and would spend somebody else's quota. Without a key the search says so
 * and offers the key field, rather than quietly doing nothing.
 */
object OeaSubtitleWeb {

    /** OpenSubtitles' documented endpoint. Kept here so there is one place to change. */
    const val ENDPOINT = "https://api.opensubtitles.com/api/v1"

    /** What one search was asked for. */
    data class Query(
        val title: String,
        val year: Int? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val language: String? = null
    ) {
        /**
         * The `query` parameter.
         *
         * A file name is turned into a title — `The.Matrix.1999.1080p...` is not a
         * query — but a title is left exactly as it is written. Parsing every input
         * as a file name quietly ate the year off "Blade Runner 2049" and turned
         * "2001: A Space Odyssey" into "A Space Odyssey", which is a search for a
         * different film.
         */
        val text: String
            get() {
                val parsed = OeaSubtitleSearch.parse(title)
                return if (parsed.title.isNotBlank() && OeaSubtitleSearch.looksLikeAFileName(title)) {
                    parsed.title
                } else {
                    title.trim()
                }
            }

        /** A stable string for logs and for remembering what was searched. */
        fun describe(): String = buildString {
            append(text)
            year?.let { append(" ($it)") }
            if (season != null && episode != null) append(" S%02dE%02d".format(season, episode))
            language?.let { append(" in ") ; append(OeaSubtitleLanguages.resolve(it)?.english ?: it) }
        }
    }

    /**
     * A failure, in words a viewer can act on.
     *
     * [retryable] is the difference between "wait and tap again" and "this will not
     * work until you change something", and the sheet offers a different button for
     * each.
     */
    class Failure(
        // `message` is Throwable's own; overriding it is what lets a caller read
        // `failure.message` without knowing this type.
        override val message: String,
        val retryable: Boolean = false,
        val needsKey: Boolean = false
    ) : Exception(message)

    // ------------------------------------------------------------------ the search

    /**
     * Searches, on a worker thread the caller owns.
     *
     * Returns the hits already ranked for this clip: the viewer's language first,
     * then the uploads whose release matches the file, then the most downloaded.
     */
    fun search(context: Context, query: Query, clipName: String? = null): OeaSubtitleSearch.Result {
        val key = apiKey(context)
        if (key.isBlank()) {
            throw Failure(
                "Searching needs an OpenSubtitles API key. It is free, and it is yours — VIP does not ship one.",
                needsKey = true
            )
        }
        if (query.text.isBlank()) throw Failure("This clip has no name to search for.")
        val params = StringBuilder("query=").append(encode(query.text))
        query.year?.let { params.append("&year=").append(it) }
        query.season?.let { params.append("&season_number=").append(it) }
        query.episode?.let { params.append("&episode_number=").append(it) }
        params.append("&order_by=download_count")
        // `languages` takes the catalog codes; asking for one language is a filter
        // on the server, not something done to the answer afterwards.
        OeaCaptionLanguage.normalise(query.language)?.let { params.append("&languages=").append(encode(it)) }

        val body = get("$ENDPOINT/subtitles?$params", key)
        val root = try {
            OeaJson.objectOf(body) ?: throw Failure("OpenSubtitles sent something VIP could not read.")
        } catch (e: OeaJson.Malformed) {
            throw Failure("OpenSubtitles sent something VIP could not read: ${e.message}")
        }
        val data = OeaJson.list(root["data"])
        if (data.isEmpty()) {
            return OeaSubtitleSearch.Result(
                emptyList(),
                "OpenSubtitles has nothing for \"${query.text}\"" +
                    (query.year?.let { " ($it)" } ?: "") +
                    (query.language?.let { " in ${OeaSubtitleLanguages.resolve(it)?.english ?: it}" } ?: "") +
                    ". That is an answer, not an error — try without the year or another language."
            )
        }
        val hits = data.mapNotNull { parseHit(it) }
        if (hits.isEmpty()) throw Failure("OpenSubtitles answered, but none of the results could be read.")
        val ranked = OeaSubtitleSearch.rank(
            hits,
            wantedLanguage = query.language,
            releaseTags = clipName?.let { OeaSubtitleSearch.releaseTags(it) } ?: emptySet()
        )
        val languages = OeaSubtitleSearch.languagesIn(ranked)
        val note = buildString {
            append(if (ranked.size == 1) "1 subtitle" else "${ranked.size} subtitles")
            if (languages.size > 1) {
                append(" in ${languages.size} languages: ")
                append(languages.take(4).joinToString(", ") { (tag, count) ->
                    "${OeaSubtitleLanguages.resolve(tag)?.english ?: tag} ($count)"
                })
                if (languages.size > 4) append(", …")
            }
        }
        return OeaSubtitleSearch.Result(ranked, note)
    }

    /**
     * One row of the answer.
     *
     * The API nests everything under `attributes`, and every field is optional in
     * practice — a hit without a file name is unusable (there is nothing to save
     * it as), so it is dropped rather than shown as a broken row.
     */
    private fun parseHit(raw: Any?): OeaSubtitleSearch.Hit? {
        val outer = OeaJson.obj(raw)
        val attributes = OeaJson.obj(outer["attributes"] ?: outer)
        val files = OeaJson.list(attributes["files"])
        val firstFile = OeaJson.obj(files.firstOrNull())
        val fileName = OeaJson.string(firstFile["file_name"])
            ?: OeaJson.string(attributes["release"])
            ?: return null
        val id = OeaJson.string(outer["id"]) ?: OeaJson.string(attributes["subtitle_id"]) ?: fileName
        val language = OeaJson.string(attributes["language"]) ?: "und"
        val releases = (OeaJson.list(attributes["release"]) + OeaJson.list(attributes["releases"]))
            .mapNotNull { OeaJson.string(it) }
        val single = OeaJson.string(attributes["release"])
        return OeaSubtitleSearch.Hit(
            id = id,
            language = language,
            title = OeaJson.string(attributes["comments"])?.takeIf { it.isNotBlank() }
                ?: OeaJson.string(attributes["feature_details"])
                ?: fileName,
            releases = (releases + listOfNotNull(single)).distinct(),
            downloads = OeaJson.int(attributes["download_count"]) ?: 0,
            rating = OeaJson.double(attributes["ratings"]) ?: 0.0,
            hearingImpaired = OeaJson.bool(attributes["hearing_impaired"]) ?: false,
            machine = OeaJson.bool(attributes["machine_translated"]) ?: false,
            uploader = OeaJson.obj(attributes["uploader"]).let { OeaJson.string(it["name"]) },
            url = fileName,
            fileName = fileName
        )
    }

    // ----------------------------------------------------------------- the download

    /**
     * Fetches one hit's file and saves it to `file`.
     *
     * OpenSubtitles hands out a short-lived download link and counts the download,
     * so this is two requests: ask for a link, then take it. The link is fetched
     * rather than built, and it expires — which is why the failure for a refused
     * one says to try again instead of blaming the file.
     *
     * The bytes are decoded by [OeaTextDecoding.decode] and parsed before this
     * returns, so a download that is not a subtitle is a failure here rather than a
     * track that draws nothing later.
     */
    fun download(context: Context, hit: OeaSubtitleSearch.Hit, file: File): Int {
        val key = apiKey(context)
        if (key.isBlank()) throw Failure("Searching and downloading need an OpenSubtitles API key.", needsKey = true)
        val id = hit.id.toLongOrNull()
            ?: throw Failure("This result has no file id, so it cannot be downloaded.", retryable = true)
        val linkBody = post("$ENDPOINT/download", key, "{\"file_id\":$id}")
        val link = OeaJson.objectOf(linkBody)?.let { OeaJson.string(it["link"]) }
            ?: throw Failure("OpenSubtitles would not give a download link for this file.", retryable = true)
        val bytes = raw(link, null)
        val text = OeaTextDecoding.decode(bytes)
        val cues = OeaSubtitles.parse(hit.fileName, text)?.cues.orEmpty()
        if (cues.isEmpty()) {
            throw Failure("What OpenSubtitles sent is not a subtitle file VIP can read (${hit.fileName}).", retryable = true)
        }
        file.parentFile?.mkdirs()
        // The parsed cues are written back out rather than the raw bytes: an .ass or
        // a Windows-encoded .srt then arrives as a clean UTF-8 .srt that the player,
        // a file manager and every other app can open.
        file.writeText(OeaSubtitles.toSrt(OeaSubtitles.Track(hit.fileName, cues, OeaSubtitleLanguages.resolve(hit.language))))
        return cues.size
    }

    // ------------------------------------------------------- off the UI thread

    /**
     * [search] on a worker, with the answer handed back on the UI thread.
     *
     * A search is a network round trip, and the player's main thread is drawing a
     * film: blocking it for a request is how a subtitle search looks like a freeze.
     * [onResult] always runs, with either the result or the failure — a sheet that
     * says "asking…" forever is the failure mode this avoids.
     */
    fun searchLater(
        context: Context,
        query: Query,
        clipName: String?,
        onResult: (Result<OeaSubtitleSearch.Result>) -> Unit
    ) {
        val app = context.applicationContext
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread({
            val outcome = runCatching { search(app, query, clipName) }
            main.post { onResult(outcome) }
        }, "OeaSubtitleSearch").start()
    }

    /** [download] on a worker, handing back the cue count or the failure. */
    fun downloadLater(
        context: Context,
        hit: OeaSubtitleSearch.Hit,
        file: File,
        onResult: (Result<Int>) -> Unit
    ) {
        val app = context.applicationContext
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread({
            val outcome = runCatching { download(app, hit, file) }
            main.post { onResult(outcome) }
        }, "OeaSubtitleDownload").start()
    }

    // ------------------------------------------------------------------- the key

    /**
     * The user's OpenSubtitles API key, or blank.
     *
     * Stored in VIP's own preferences, never in a log and never sent anywhere but
     * OpenSubtitles' own endpoint.
     */
    fun apiKey(context: Context): String =
        context.applicationContext.getSharedPreferences("oea_vip_v3", Context.MODE_PRIVATE)
            .getString(KEY_API, "")?.trim().orEmpty()

    fun setApiKey(context: Context, key: String) {
        context.applicationContext.getSharedPreferences("oea_vip_v3", Context.MODE_PRIVATE)
            .edit().putString(KEY_API, key.trim()).apply()
    }

    fun hasKey(context: Context): Boolean = apiKey(context).isNotBlank()

    private const val KEY_API = "opensubtitles_api_key"

    // ------------------------------------------------------------------ transport

    private fun get(url: String, key: String): String = request("GET", url, key, null).let { (code, body) ->
        interpret(code, body)
    }

    private fun post(url: String, key: String, json: String): String {
        val (code, body) = request("POST", url, key, json)
        return interpret(code, body)
    }

    /**
     * Turns an HTTP status into either a body or a [Failure] that says what to do.
     *
     * OpenSubtitles is unusually chatty about *why* it refused (quota, key, rate),
     * and repeating its own message is more useful than a generic one — but the
     * statuses have to be interpreted anyway, so a quota error says "wait" and a key
     * error says "check the key".
     */
    private fun interpret(code: Int, body: String): String = when {
        code in 200..299 -> body
        code == 401 || code == 403 -> throw Failure(
            "OpenSubtitles refused the API key. Check it in Settings — a free key is issued on their site.",
            needsKey = true
        )
        code == 406 -> throw Failure("OpenSubtitles has no more downloads left for this key today. Try again tomorrow.", retryable = true)
        code == 429 -> throw Failure("OpenSubtitles is rate-limiting this key. Wait a minute and try again.", retryable = true)
        code in 500..599 -> throw Failure("OpenSubtitles is having trouble (HTTP $code). Try again later.", retryable = true)
        else -> throw Failure("OpenSubtitles said no (HTTP $code). ${serverMessage(body)}".trim(), retryable = code in 400..499)
    }

    /** The API's own `message` field, when it sent one. */
    private fun serverMessage(body: String): String =
        OeaJson.objectOf(body)?.let { OeaJson.string(it["message"]) }.orEmpty()

    private fun request(method: String, url: String, key: String, json: String?): Pair<Int, String> {
        val connection = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("Api-Key", key)
                setRequestProperty("User-Agent", "OEA-VIP/1.0 (Android)")
                setRequestProperty("Accept", "application/json")
                if (json != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
        } catch (e: Exception) {
            throw Failure("No connection to OpenSubtitles: ${e.message ?: e.javaClass.simpleName}", retryable = true)
        }
        try {
            if (json != null) {
                connection.outputStream.use { it.write(json.toByteArray()) }
            }
            val code = try {
                connection.responseCode
            } catch (e: Exception) {
                throw Failure("No connection to OpenSubtitles: ${e.message ?: "the request was cut off"}", retryable = true)
            }
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.let { readAll(it) }.orEmpty()
            return code to body
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /** Raw bytes, for the download link itself. */
    private fun raw(url: String, key: String?): ByteArray {
        val connection = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "OEA-VIP/1.0 (Android)")
                key?.let { setRequestProperty("Api-Key", it) }
            }
        } catch (e: Exception) {
            throw Failure("The download could not start: ${e.message ?: e.javaClass.simpleName}", retryable = true)
        }
        try {
            val code = runCatching { connection.responseCode }.getOrElse {
                throw Failure("The download was cut off before it started.", retryable = true)
            }
            if (code !in 200..299) {
                throw Failure("The download link was refused (HTTP $code). Ask for the file again.", retryable = true)
            }
            return connection.inputStream.use { it.readBytes() }
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /**
     * Reads a body, gunzipping it when the server sent it that way.
     *
     * Android's own connection does not decode `Content-Encoding: gzip` by default,
     * and OpenSubtitles uses it: without this the JSON arrived as binary and every
     * search looked like a broken reply.
     */
    private fun readAll(stream: java.io.InputStream): String {
        val bytes = readCapped(stream)
        val looksGzip = bytes.size > 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()
        val plain = if (looksGzip) {
            runCatching { GZIPInputStream(bytes.inputStream()).use { it.readBytes() } }.getOrDefault(bytes)
        } else {
            bytes
        }
        return String(plain, Charsets.UTF_8)
    }

    /**
     * A body, capped.
     *
     * A subtitle search is a few hundred kilobytes at most. A cap means a wrong
     * URL pointing at a film cannot fill the phone's memory.
     */
    private fun readCapped(stream: java.io.InputStream): ByteArray {
        val limit = 8 * 1024 * 1024
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            total += read
            if (total > limit) throw Failure("The reply was too large to be a subtitle list.")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** Percent-encoding for a query parameter, without pulling in a library. */
    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
