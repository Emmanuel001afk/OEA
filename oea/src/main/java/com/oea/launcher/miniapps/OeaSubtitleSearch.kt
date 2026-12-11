package com.oea.launcher.miniapps

import java.util.Locale

/**
 * Finding a subtitle on the internet, and deciding which one to hand the viewer.
 *
 * Two things make this harder than "search the title":
 *
 *  * **The title a file has is not the title a database has.** `The.Matrix.1999.1080p.BluRay.x264-GROUP.mkv`
 *    has to become `The Matrix` and `1999` before anything is asked. Release
 *    groups, codecs, resolutions, HDR tags and audio layouts are all noise, and a
 *    query that keeps them returns nothing — which used to look like "there are no
 *    subtitles for this film".
 *
 *  * **The answer is a list of claims, not one file.** A search returns a dozen
 *    uploads of varying quality, in languages the viewer may not read, some with
 *    the timings for a different cut of the film. Ranking them well is the whole
 *    feature; picking one at random is how a subtitle arrives looking like a
 *    different film.
 *
 * Everything here is a plain function, so the rules can be tested on the JVM where
 * this project's tests run — the network is not involved in any of it.
 */
object OeaSubtitleSearch {

    // ------------------------------------------------------------- the title

    /**
     * Words that describe the *release*, never the film.
     *
     * Checked against each word of the name with the punctuation trimmed off, so
     * `[1080p]` and `.x264-` are caught as well as bare `1080p`.
     */
    private val RELEASE_WORDS = setOf(
        // resolution
        "480p", "540p", "576p", "720p", "1080p", "1080i", "1440p", "2160p", "4k", "8k", "uhd", "fullhd", "fhd",
        // source
        "bluray", "brrip", "bdrip", "bdremux", "remux", "webrip", "webdl", "hdtv", "pdtv", "dvdrip",
        "hdrip", "telesync", "hdcam", "screener", "camrip",
        // codec
        "x264", "x265", "h264", "h265", "hevc", "avc", "av1", "vp9", "xvid", "divx", "10bit", "8bit", "hi10p",
        // audio
        "aac", "ac3", "eac3", "dts", "ddp", "truehd", "atmos", "flac", "opus", "2ch", "6ch", "8ch", "multiaudio",
        // how the release was made
        "hdr", "hdr10", "dovi", "sdr", "proper", "repack", "remastered", "theatrical", "imax"
    )

    /** A film's name as a database would have it: title words, then the year. */
    class Parsed(val title: String, val year: Int?, val season: Int? = null, val episode: Int? = null) {
        /** `The Matrix`, or `The Matrix (1999)` when the year is known. */
        val query: String get() = if (year != null) "$title $year" else title

        /** What is searched and what is shown: the title with its year. */
        val display: String
            get() = buildString {
                append(title)
                if (year != null) append(" ($year)")
                if (season != null && episode != null) {
                    append(" S%02dE%02d".format(season, episode))
                }
            }

        val isEpisode: Boolean get() = season != null && episode != null
    }

    /**
     * Pulls the title and the year out of a file name.
     *
     * `The.Matrix.1999.1080p.BluRay.x264-GRP.mkv` -> title `The Matrix`, year 1999.
     * A name with no year and no release noise — `Amelie.mkv` — is the title and
     * nothing else, which is the common case for a film somebody renamed.
     */
    fun parse(fileName: String): Parsed {
        val bare = fileName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBeforeLast('.', fileName)
        // Everything is a separator: dots, underscores, brackets, and a hyphen used
        // as a space. "Spider-Man" survives because the hyphen is inside a word.
        val words = bare
            .replace(Regex("""[._{}\[\]()]+"""), " ")
            .replace('-', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
            .split(' ')
            .filter { it.isNotBlank() }

        // The marker that ends the title is the year or the episode, and it is the
        // *last* one: `2001.A.Space.Odyssey.1968` is a 1968 film whose title starts
        // with a year. Everything after that marker is release noise — resolution,
        // source, codec, audio, group — which is why one rule replaces a list of a
        // hundred words to strip.
        val yearAt = words.indices.lastOrNull { at ->
            words[at].toIntOrNull()?.let { it in 1888..2100 } == true
        }
        val episodeAt = words.indices.lastOrNull { parseEpisode(words[it].lowercase(Locale.ROOT)) != null }
        val cutAt = listOfNotNull(yearAt, episodeAt).minOrNull()

        val title = ArrayList<String>(words.size)
        val limit = cutAt ?: words.size
        // A name with no year and no episode marker is a name somebody chose, or a
        // release that left the year out: it keeps its words except the ones that
        // can only describe a release.
        val group = if (cutAt == null) releaseGroup(bare, words) else null
        for (at in 0 until limit) {
            val clean = words[at].trim().lowercase(Locale.ROOT)
            if (cutAt == null && clean in RELEASE_WORDS) continue
            if (group != null && at == group) continue
            title.add(words[at])
        }
        val season = episodeAt?.let { parseEpisode(words[it].lowercase(Locale.ROOT)) }
        return Parsed(
            title = title.joinToString(" ").ifBlank { bare.trim() },
            year = yearAt?.let { words[it].toIntOrNull() },
            season = season?.first,
            episode = season?.second
        )
    }

    /**
     * Whether a name is a release's file name rather than a title somebody typed.
     *
     * The difference matters in one direction only: a file name has to be cut down
     * to a title before anything is searched for, and a title must not be. A name
     * with a media extension, a release word or an episode marker is a file name;
     * "Blade Runner 2049" is neither and keeps its number.
     */
    fun looksLikeAFileName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        val file = lower.substringAfterLast('/').substringAfterLast('\\')
        if (file.substringAfterLast('.', "") in MEDIA_EXTENSIONS) return true
        val words = file.split(Regex("""[^a-z0-9]+""")).filter { it.isNotBlank() }
        if (words.any { it in RELEASE_WORDS }) return true
        return words.any { parseEpisode(it) != null }
    }

    private val MEDIA_EXTENSIONS = setOf(
        "mp4", "m4v", "mkv", "webm", "avi", "mov", "wmv", "flv", "mpg", "mpeg", "ts", "m2ts", "3gp", "ogv"
    )

    /** `s01e02`, `1x02`, `101` in a `Season 1` folder are all "which episode". */
    private fun parseEpisode(lower: String): Pair<Int, Int>? {
        Regex("""^s(\d{1,2})[ ._-]?e(\d{1,3})$""").find(lower)?.let { match ->
            return match.groupValues[1].toIntOrNull()?.let { s -> match.groupValues[2].toIntOrNull()?.let { e -> s to e } }
        }
        Regex("""^(\d{1,2})x(\d{1,3})$""").find(lower)?.let { match ->
            return match.groupValues[1].toIntOrNull()?.let { s -> match.groupValues[2].toIntOrNull()?.let { e -> s to e } }
        }
        return null
    }

    /**
     * Where the release group sits, if the name has one.
     *
     * `...x264-GROUP` is a name *and* a studio: everything after the last hyphen
     * is the group, and only ever when the name is a release at all — it has a
     * year or a release word in it. `Spider-Man.No.Way.Home` has a hyphen too, and
     * stripping what follows it would leave a film called "Way Home", so a name
     * with no year and no release noise keeps every word it has.
     *
     * Returns the index in [words] of the group's first word, or null.
     */
    private fun releaseGroup(bare: String, words: List<String>): Int? {
        val at = bare.lastIndexOf('-')
        if (at <= 0 || at == bare.length - 1) return null
        val tail = bare.substring(at + 1)
        // The group is one token: a hyphen inside a title is followed by more words.
        if (tail.any { it == ' ' || it == '.' || it == '_' }) return null
        val isRelease = words.any { it.lowercase(Locale.ROOT) in RELEASE_WORDS } ||
            words.any { word -> word.toIntOrNull()?.let { it in 1888..2100 } == true }
        if (!isRelease) return null
        val before = bare.substring(0, at)
            .replace(Regex("""[._{}\[\]()]+"""), " ")
            .replace('-', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
            .split(' ')
            .filter { it.isNotBlank() }
        return before.size.takeIf { it < words.size }
    }

    // ---------------------------------------------------------------- the result

    /**
     * One subtitle a search found.
     *
     * [downloads] and [rating] are what the source says about how many people used
     * it; [hearingImpaired] and [machine] change what it is, and are shown rather
     * than filtered out — a machine translation is sometimes the only thing that
     * exists for a film.
     */
    data class Hit(
        val id: String,
        val language: String,
        val title: String,
        val releases: List<String> = emptyList(),
        val downloads: Int = 0,
        val rating: Double = 0.0,
        val hearingImpaired: Boolean = false,
        val machine: Boolean = false,
        val uploader: String? = null,
        val url: String,
        val fileName: String
    ) {
        /** `Yoruba • 12,480 downloads`, the line under the title. */
        fun summary(): String = buildString {
            append(OeaSubtitleLanguages.resolve(language)?.english ?: language.uppercase(Locale.ROOT))
            if (downloads > 0) append(" • ${compact(downloads)} downloads")
            if (machine) append(" • machine translation")
            if (hearingImpaired) append(" • SDH")
        }

        private fun compact(value: Int): String = when {
            value >= 1_000_000 -> "%.1fM".format(value / 1_000_000.0)
            value >= 1_000 -> "%.1fk".format(value / 1_000.0)
            else -> value.toString()
        }

        /**
         * Whether this hit is the same cut of the film.
         *
         * A release name from the same source as the clip (`BluRay.x264-GRP`)
         * means the timings will line up. Nothing known is not a reason to hide it,
         * only to say so — a subtitle that fits after a shift is better than none.
         */
        fun fits(releaseTags: Set<String>): Boolean =
            releases.isEmpty() || releases.any { release -> releaseTags.any { it.isNotBlank() && release.contains(it, ignoreCase = true) } }
    }

    /**
     * A search, as it really happened.
     *
     * [note] is the sentence the sheet prints when there is nothing to show, and it
     * has to be true: "no subtitles in Yoruba for this film" and "the site could not
     * be reached" are different problems with different fixes, and saying the first
     * when the second is the case is the failure this whole feature is recovering
     * from.
     */
    data class Result(val hits: List<Hit>, val note: String)

    // ------------------------------------------------------------------ ranking

    /**
     * Orders hits the way a viewer would want them: the language they asked for,
     * then the ones that fit this release, then the most downloaded.
     *
     * Downloads are the closest thing to a quality signal there is — a subtitle
     * hundreds of thousands of people took is rarely the wrong film — so they
     * outrank a rating, which one uploader can give their own file.
     */
    fun rank(
        hits: List<Hit>,
        wantedLanguage: String?,
        releaseTags: Set<String> = emptySet(),
        hearingImpairedFirst: Boolean = false
    ): List<Hit> {
        val wanted = OeaCaptionLanguage.normalise(wantedLanguage)
        return hits.sortedWith(
            compareByDescending<Hit> { wanted != null && OeaCaptionLanguage.normalise(it.language) == wanted }
                .thenByDescending { it.fits(releaseTags) }
                .thenByDescending { hearingImpairedFirst && it.hearingImpaired }
                .thenByDescending { !hearingImpairedFirst && !it.hearingImpaired }
                .thenByDescending { it.downloads }
                .thenByDescending { it.rating }
        )
    }

    /**
     * The languages present in a result, most common first, with how many of each.
     *
     * A viewer looking for Yoruba in a list of forty English files should not have
     * to read forty rows to find out there is nothing for them.
     */
    fun languagesIn(hits: List<Hit>): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Int>()
        hits.forEach { hit ->
            val tag = OeaCaptionLanguage.normalise(hit.language) ?: return@forEach
            counts[tag] = (counts[tag] ?: 0) + 1
        }
        return counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }
    }

    /**
     * The release tags of a clip, used to see which hits are for the same cut:
     * `1080p`, `bluray`, `x264`, `web`, `remux`.
     */
    fun releaseTags(fileName: String): Set<String> {
        return fileName
            .lowercase(Locale.ROOT)
            .split(Regex("""[^a-z0-9]+"""))
            .filter { it.length > 2 && it in RELEASE_WORDS }
            .toSet()
    }
}
