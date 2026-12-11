package com.oea.launcher.miniapps

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * The subtitle tracks muxed inside an MKV.
 *
 * Android's player will select a text track for you and then hand it over in
 * one format only, and never at all for the tracks most films actually ship. So
 * a downloaded season with `English [SDH]` written into the file was a dead end
 * in VIP: the film had subtitles, and the player said "no subtitle files found".
 *
 * This reads them out of the container itself. Matroska is a tree of
 * length-prefixed elements, so this walks the tree — TrackEntry for what each
 * track *is*, then every Cluster's blocks for what it *says* — and stops at the
 * first thing it does not understand rather than guessing. Text is kept for the
 * formats that are plain text: SubRip/UTF8, WebVTT and the dialogue field of
 * ASS/SSA (its styling is dropped, its words are not). Bitmap formats —
 * PGS, VobSub — are skipped, because turning a picture of a word into a word is
 * a different job entirely.
 *
 * The result is an ordinary [OeaSubtitles.Track], so an embedded language is
 * selectable, pairable and exportable exactly like a file beside the film.
 */
object OeaMatroska {

    /** One subtitle track found in the container, before it becomes a Track. */
    private class Entry(
        val number: Long,
        val codec: String,
        val language: String?,
        val name: String?,
        val forced: Boolean
    ) {
        val ass: Boolean get() = codec.contains("ASS", ignoreCase = true) || codec.contains("SSA", ignoreCase = true)

        fun text(payload: ByteArray): String {
            val raw = String(payload, Charsets.UTF_8)
            val body = if (ass) {
                // ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
                raw.split(",", limit = 9).getOrNull(8) ?: return ""
            } else {
                raw
            }
            // The same cleaner the file reader uses: `{\an8}` styling, `\N` breaks
            // and `&amp;` entities are handled in one place rather than two.
            return OeaSubtitles.cleanAss(body)
        }
    }

    private class Raw(val ticks: Long, val durationTicks: Long?, val text: String)

    private const val ID_SEGMENT = 0x18538067L
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_TRACK_NUMBER = 0xD7L
    private const val ID_TRACK_TYPE = 0x83L
    private const val ID_CODEC_ID = 0x86L
    private const val ID_LANGUAGE = 0x22B59CL
    private const val ID_LANGUAGE_IETF = 0x22B59DL
    private const val ID_TRACK_NAME = 0x536EL
    private const val ID_FLAG_FORCED = 0x55AAL
    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_TIMECODE = 0xE7L
    private const val ID_SIMPLE_BLOCK = 0xA3L
    private const val ID_BLOCK_GROUP = 0xA0L
    private const val ID_BLOCK = 0xA1L
    private const val ID_BLOCK_DURATION = 0x9BL
    private const val ID_TIMESTAMP_SCALE = 0x2AD7B1L
    private const val ID_CUES = 0x1C53BB6BL
    private const val ID_CUE_POINT = 0xBBL
    private const val ID_CUE_TRACK_POSITIONS = 0xB7L
    private const val ID_CUE_TRACK = 0xF7L
    private const val ID_CUE_CLUSTER_POSITION = 0xF1L

    private const val TRACK_TYPE_AUDIO = 0x2L
    private const val TRACK_TYPE_SUBTITLE = 0x11L
    private const val MAX_ELEMENTS = 4_000_000
    private const val MAX_BLOCK_BYTES = 2_000_000
    /** A ceiling on indexed clusters read, so a corrupt index cannot become a hang. */
    private const val MAX_INDEXED_CLUSTERS = 200_000
    private const val MAX_TEXT_FIELD = 512

    /** True when [file] starts with the Matroska/WebM signature. */
    fun looksMatroska(file: File): Boolean = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 4L) {
                false
            } else {
                val head = ByteArray(4)
                raf.readFully(head)
                head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                    head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
            }
        }
    }.getOrDefault(false)

    /** Every subtitle track in [file], named, timed and ready to draw. */
    fun read(file: File): List<OeaSubtitles.Track> = runCatching {
        if (!file.isFile || !looksMatroska(file)) return@runCatching emptyList()
        RandomAccessFile(file, "r").use { raf ->
            val entries = LinkedHashMap<Long, Entry>()
            val cues = LinkedHashMap<Long, MutableList<Raw>>()
            var scale = 1_000_000L
            var guard = 0
            while (raf.filePointer < raf.length() && guard++ < MAX_ELEMENTS) {
                val id = ident(raf) ?: break
                val size = length(raf) ?: break
                val end = endOf(raf, size, raf.length())
                when (id) {
                    // The Segment's data start is the origin CueClusterPosition is
                    // measured from, so it is captured before anything inside it moves.
                    ID_SEGMENT -> scale = segment(raf, raf.filePointer, end, entries, cues, scale)
                    else -> Unit
                }
                raf.seek(end)
            }
            build(file, entries, cues, scale)
        }
    }.getOrDefault(emptyList())

    /**
     * The languages of the film's *sound*, in the order the tracks appear.
     *
     * Subtitle tracks say what the dialogue is in only for viewers who can read;
     * the audio track says it outright, and muxers write it. This is what lets VIP
     * recognise a French film as French instead of asking a Paris-set Hollywood
     * film's viewer to correct a guess. A track with no language field is `und` and
     * is dropped — "unknown" is not a language to recognise.
     */
    fun audioLanguages(file: File): List<String> = runCatching {
        if (!file.isFile || !looksMatroska(file)) return@runCatching emptyList()
        val found = ArrayList<String>(2)
        RandomAccessFile(file, "r").use { raf ->
            var guard = 0
            while (raf.filePointer < raf.length() && guard++ < MAX_ELEMENTS) {
                val id = ident(raf) ?: break
                val size = length(raf) ?: break
                val end = endOf(raf, size, raf.length())
                if (id == ID_SEGMENT) audioLanguagesIn(raf, raf.filePointer, end, found)
                raf.seek(end)
            }
        }
        found
    }.getOrDefault(emptyList())

    private fun audioLanguagesIn(raf: RandomAccessFile, start: Long, end: Long, out: MutableList<String>) {
        raf.seek(start)
        var guard = 0
        while (raf.filePointer < end && guard++ < MAX_ELEMENTS) {
            val id = ident(raf) ?: return
            val size = length(raf) ?: return
            val dataEnd = endOf(raf, size, end)
            if (id == ID_TRACKS) {
                var inner = raf.filePointer
                while (inner < dataEnd) {
                    raf.seek(inner)
                    val child = ident(raf) ?: break
                    val childSize = length(raf) ?: break
                    val childEnd = endOf(raf, childSize, dataEnd)
                    if (child == ID_TRACK_ENTRY) audioLanguageOf(raf, childEnd, out)
                    inner = childEnd
                }
            }
            raf.seek(dataEnd)
        }
    }

    private fun audioLanguageOf(raf: RandomAccessFile, end: Long, out: MutableList<String>) {
        var type = -1L
        var language: String? = null
        var ietf: String? = null
        var guard = 0
        while (raf.filePointer < end && guard++ < MAX_ELEMENTS) {
            val id = ident(raf) ?: break
            val size = length(raf) ?: break
            val dataEnd = endOf(raf, size, end)
            when (id) {
                ID_TRACK_TYPE -> type = unsigned(raf, size)
                ID_LANGUAGE -> language = text(raf, size)
                ID_LANGUAGE_IETF -> ietf = text(raf, size)
            }
            raf.seek(dataEnd)
        }
        if (type != TRACK_TYPE_AUDIO) return
        val tag = (ietf ?: language)?.trim()?.lowercase(Locale.ROOT) ?: return
        if (tag.isBlank() || tag == "und" || tag == "unknown") return
        if (!out.contains(tag)) out.add(tag)
    }

    // ------------------------------------------------------------------- the tree

    private fun segment(
        raf: RandomAccessFile,
        dataStart: Long,
        end: Long,
        entries: MutableMap<Long, Entry>,
        cues: MutableMap<Long, MutableList<Raw>>,
        scale: Long
    ): Long {
        var current = scale
        var guard = 0
        var firstCluster = -1L
        // Where the walk has already read a cluster's body. A file whose Cues sits at
        // the end has been fully walked by the time the index is known, and reading
        // those clusters a second time would double every line on screen.
        val walked = HashSet<Long>()
        // Where the index says each subtitle track's clusters begin. Collected as the
        // walk passes Cues, which muxers write near the front of the file.
        val index = LinkedHashMap<Long, MutableList<Long>>()
        var indexed = false
        while (raf.filePointer < end && guard++ < MAX_ELEMENTS) {
            val id = ident(raf) ?: break
            val size = length(raf) ?: break
            val dataEnd = endOf(raf, size, end)
            when (id) {
                ID_TIMESTAMP_SCALE -> current = unsigned(raf, size).coerceAtLeast(1L)
                ID_TRACKS -> tracks(raf, dataEnd, entries)
                ID_CLUSTER -> {
                    // Kept only as a fallback origin for files that measure their
                    // index from the first cluster instead of the Segment's data.
                    if (firstCluster < 0L) firstCluster = raf.filePointer
                    // Read only while the walk is still before Cues. Muxers write the
                    // index near the front, but an older ffmpeg writes it at the end,
                    // so by the time a cluster is reached the answer is normally known
                    // - and when it is not, walking is the safe thing to do.
                    if (!indexed) {
                        walked.add(raf.filePointer)
                        cluster(raf, dataEnd, entries, cues)
                    } else {
                        // The index is in hand, so stepping over the rest of the film
                        // one element at a time is pure cost: it is exactly the walk
                        // this index exists to avoid. Leaving the loop here is why a
                        // film opens in the time it takes to read its index instead of
                        // the time it takes to read the film.
                        break
                    }
                }
                ID_CUES -> {
                    cues(raf, dataEnd, index)
                    indexed = index.isNotEmpty()
                }
                else -> Unit
            }
            raf.seek(dataEnd)
        }
        // Whatever the walk did not reach is named by the index, so the clusters it
        // points at are read directly - a few thousand seeks instead of one per video
        // frame in the file.
        if (indexed) {
            indexedClusters(raf, dataStart, end, firstCluster, walked, entries, cues, index)
        }
        return current
    }

    /**
     * The subtitle cues of a file *without* walking the whole thing.
     *
     * Walking every cluster of a film to find the few hundred subtitle frames means
     * seeking past every video frame in it: on a 4 GB film that is over a hundred
     * million seeks and minutes of a spinner for something the viewer asked to see
     * now. Matroska already carries the answer in `Cues`, an index that names the
     * cluster holding every subtitle frame, so the same work becomes a few thousand
     * seeks. [index] is that table, read from the file itself rather than assumed.
     */
    private fun indexedClusters(
        raf: RandomAccessFile,
        dataStart: Long,
        segmentEnd: Long,
        firstCluster: Long,
        walked: MutableSet<Long>,
        entries: Map<Long, Entry>,
        cues: MutableMap<Long, MutableList<Raw>>,
        index: Map<Long, List<Long>>
    ) {
        // A cluster can appear in the index once per track; reading it twice would
        // double every cue in it, so each position is visited once.
        val positions = LinkedHashSet<Long>()
        entries.keys.forEach { track -> index[track]?.let { positions.addAll(it) } }
        val ordered = positions.sorted().take(MAX_INDEXED_CLUSTERS)
        if (ordered.isEmpty()) return
        // The specification measures CueClusterPosition from the first byte of the
        // Segment's data; a minority of older muxers measure it from the first
        // cluster instead. Rather than believe either, the first entry is tried both
        // ways and the one that lands on an actual cluster is used for all of them.
        val origin = when {
            lands(raf, dataStart + ordered.first(), segmentEnd) -> dataStart
            firstCluster >= 0L && lands(raf, firstCluster + ordered.first(), segmentEnd) -> firstCluster
            else -> return
        }
        ordered.forEach { relative ->
            val at = origin + relative
            if (at < dataStart || at >= segmentEnd) return@forEach
            runCatching {
                raf.seek(at)
                val id = ident(raf) ?: return@runCatching
                if (id != ID_CLUSTER) return@runCatching
                val size = length(raf) ?: return@runCatching
                // Already read while walking past it; reading it again would repeat
                // every cue it holds.
                if (!walked.add(raf.filePointer)) return@runCatching
                cluster(raf, endOf(raf, size, segmentEnd), entries, cues)
            }
        }
    }

    /** Whether a cluster element starts at [at], without disturbing the read cursor. */
    private fun lands(raf: RandomAccessFile, at: Long, segmentEnd: Long): Boolean {
        if (at < 0L || at >= segmentEnd) return false
        val back = raf.filePointer
        return runCatching {
            raf.seek(at)
            ident(raf) == ID_CLUSTER
        }.getOrDefault(false).also { raf.seek(back) }
    }

    /**
     * Reads the `Cues` index: for every subtitle track, the cluster positions that
     * hold its frames.
     *
     * Only the fields needed for that are kept. Cue times are deliberately ignored —
     * the frames themselves carry the authoritative timing once their cluster is
     * read, and trusting an index time over the frame would reintroduce the drift
     * this reader exists to avoid.
     */
    private fun cues(raf: RandomAccessFile, end: Long, out: MutableMap<Long, MutableList<Long>>) {
        while (raf.filePointer < end) {
            val id = ident(raf) ?: return
            val size = length(raf) ?: return
            val dataEnd = endOf(raf, size, end)
            if (id == ID_CUE_POINT) cuePoint(raf, dataEnd, out) else raf.seek(dataEnd)
        }
    }

    private fun cuePoint(raf: RandomAccessFile, end: Long, out: MutableMap<Long, MutableList<Long>>) {
        var track = -1L
        var position = -1L
        while (raf.filePointer < end) {
            val id = ident(raf) ?: return
            val size = length(raf) ?: return
            val dataEnd = endOf(raf, size, end)
            when (id) {
                ID_CUE_TRACK_POSITIONS -> {
                    // Reset per entry: two tracks can share a cluster, and carrying
                    // the previous entry's values forward would file one track's
                    // cluster under the other.
                    track = -1L
                    position = -1L
                    cueTrackPositions(raf, dataEnd) { t, p -> track = t; position = p }
                    if (track > 0L && position >= 0L) {
                        out.getOrPut(track) { ArrayList() }.add(position)
                    }
                }
                // An old-style top-level cluster position, still emitted by some
                // muxers alongside the per-track entries.
                ID_CUE_CLUSTER_POSITION -> position = unsigned(raf, size)
                else -> Unit
            }
            raf.seek(dataEnd)
        }
    }

    private fun cueTrackPositions(raf: RandomAccessFile, end: Long, onDone: (Long, Long) -> Unit) {
        var track = -1L
        var position = -1L
        while (raf.filePointer < end) {
            val id = ident(raf) ?: return
            val size = length(raf) ?: return
            val dataEnd = endOf(raf, size, end)
            when (id) {
                ID_CUE_TRACK -> track = unsigned(raf, size)
                ID_CUE_CLUSTER_POSITION -> position = unsigned(raf, size)
                else -> Unit
            }
            raf.seek(dataEnd)
        }
        onDone(track, position)
    }

    private fun tracks(raf: RandomAccessFile, end: Long, out: MutableMap<Long, Entry>) {
        while (raf.filePointer < end) {
            val id = ident(raf) ?: return
            val size = length(raf) ?: return
            val dataEnd = endOf(raf, size, end)
            if (id == ID_TRACK_ENTRY) trackEntry(raf, dataEnd, out)
            raf.seek(dataEnd)
        }
    }

    private fun trackEntry(raf: RandomAccessFile, end: Long, out: MutableMap<Long, Entry>) {
        var number = -1L
        var type = -1L
        var codec = ""
        var language: String? = null
        var ietf: String? = null
        var name: String? = null
        var forced = false
        while (raf.filePointer < end) {
            val id = ident(raf) ?: break
            val size = length(raf) ?: break
            val dataEnd = endOf(raf, size, end)
            when (id) {
                ID_TRACK_NUMBER -> number = unsigned(raf, size)
                ID_TRACK_TYPE -> type = unsigned(raf, size)
                ID_CODEC_ID -> codec = text(raf, size)
                ID_LANGUAGE -> language = text(raf, size)
                ID_LANGUAGE_IETF -> ietf = text(raf, size)
                ID_TRACK_NAME -> name = text(raf, size)
                ID_FLAG_FORCED -> forced = unsigned(raf, size) != 0L
            }
            raf.seek(dataEnd)
        }
        if (number <= 0L || type != TRACK_TYPE_SUBTITLE) return
        if (!supported(codec)) return
        out[number] = Entry(number, codec, ietf ?: language, name, forced)
    }

    private fun cluster(
        raf: RandomAccessFile,
        end: Long,
        entries: Map<Long, Entry>,
        cues: MutableMap<Long, MutableList<Raw>>
    ) {
        var timecode = 0L
        var guard = 0
        while (raf.filePointer < end && guard++ < MAX_ELEMENTS) {
            val id = ident(raf) ?: return
            val size = length(raf) ?: return
            val dataEnd = endOf(raf, size, end)
            when (id) {
                ID_TIMECODE -> timecode = unsigned(raf, size)
                ID_SIMPLE_BLOCK -> block(raf, dataEnd, timecode, entries, cues, null)
                ID_BLOCK_GROUP -> group(raf, dataEnd, timecode, entries, cues)
                else -> Unit
            }
            raf.seek(dataEnd)
        }
    }

    private fun group(
        raf: RandomAccessFile,
        end: Long,
        timecode: Long,
        entries: Map<Long, Entry>,
        cues: MutableMap<Long, MutableList<Raw>>
    ) {
        var duration: Long? = null
        var blockStart = -1L
        var blockEnd = -1L
        while (raf.filePointer < end) {
            val id = ident(raf) ?: return
            val size = length(raf) ?: return
            val dataEnd = endOf(raf, size, end)
            when (id) {
                ID_BLOCK_DURATION -> duration = unsigned(raf, size)
                ID_BLOCK -> {
                    blockStart = raf.filePointer
                    blockEnd = dataEnd
                }
                else -> Unit
            }
            raf.seek(dataEnd)
        }
        if (blockStart < 0L) return
        raf.seek(blockStart)
        block(raf, blockEnd, timecode, entries, cues, duration)
    }

    private fun block(
        raf: RandomAccessFile,
        end: Long,
        timecode: Long,
        entries: Map<Long, Entry>,
        cues: MutableMap<Long, MutableList<Raw>>,
        durationTicks: Long?
    ) {
        // A block starts with the track number as a VINT, then a signed
        // 16-bit offset from the cluster's timecode, then flags.
        val trackNumber = length(raf) ?: return
        if (raf.filePointer + 3 > end) return
        val high = raf.read()
        val low = raf.read()
        val relative = (((high shl 8) or low).toShort()).toLong()
        val flags = raf.read()
        // Laced blocks pack several frames together. Subtitle frames are almost
        // never laced, and splitting one wrongly would shift every later cue, so
        // a laced block is skipped rather than guessed at.
        if (flags and 0x06 != 0) return
        val entry = entries[trackNumber] ?: return
        val remaining = end - raf.filePointer
        if (remaining <= 0L || remaining > MAX_BLOCK_BYTES) return
        val payload = ByteArray(remaining.toInt())
        raf.readFully(payload)
        val body = entry.text(payload)
        if (body.isBlank()) return
        cues.getOrPut(trackNumber) { ArrayList() }.add(Raw(timecode + relative, durationTicks, body))
    }

    // ------------------------------------------------------------------ assembling

    private fun build(
        file: File,
        entries: Map<Long, Entry>,
        cues: Map<Long, List<Raw>>,
        scale: Long
    ): List<OeaSubtitles.Track> {
        val perMs = scale / 1_000_000.0
        val tracks = ArrayList<OeaSubtitles.Track>(entries.size)
        entries.forEach { (number, entry) ->
            val raw = cues[number]?.sortedBy { it.ticks } ?: return@forEach
            if (raw.isEmpty()) return@forEach
            val list = ArrayList<OeaSubtitles.Cue>(raw.size)
            raw.forEachIndexed { index, item ->
                val start = (item.ticks * perMs).toLong().coerceAtLeast(0L)
                val next = raw.getOrNull(index + 1)?.let { (it.ticks * perMs).toLong() }
                val declared = item.durationTicks?.let { (it * perMs).toLong() }
                // A cue's length is whatever the file declares. When it declares
                // nothing — which plenty of muxers do not — the next cue is the
                // natural end, but never so far away that one line sits on the
                // screen through a scene change, and never shorter than a breath.
                val natural = declared?.takeIf { it > 0L } ?: (next?.minus(start) ?: 2_000L)
                var end = start + natural.coerceIn(600L, 7_000L)
                if (next != null && end > next) end = next
                list.add(OeaSubtitles.Cue(start, end, item.text))
            }
            val language = OeaSubtitleLanguages.resolve(entry.language)
            val sdh = entry.name?.let { SDH.containsMatchIn(it.lowercase(Locale.ROOT)) } ?: false
            tracks.add(
                OeaSubtitles.Track(
                    name = "${file.name}#$number",
                    cues = list,
                    language = language,
                    forced = entry.forced,
                    sdh = sdh,
                    origin = "${ORIGIN_PREFIX}${file.absolutePath}#$number"
                )
            )
        }
        return tracks.sortedWith(
            compareBy<OeaSubtitles.Track> { if (it.forced) 1 else 0 }
                .thenBy { it.language?.english ?: "" }
        )
    }

    // -------------------------------------------------------------- the container

    /** The origin prefix VIP stores so an embedded track can be found again. */
    const val ORIGIN_PREFIX = "embedded:"

    private val SDH = Regex("""(sdh|hearing|deaf|hoh)""")

    private fun supported(codec: String): Boolean {
        val upper = codec.uppercase(Locale.ROOT)
        return upper.startsWith("S_TEXT/") || upper.startsWith("D_WEBVTT/")
    }

    /** Reads an element ID, marker bits included, which is what makes it an ID. */
    private fun ident(raf: RandomAccessFile): Long? {
        if (raf.filePointer >= raf.length()) return null
        val first = raf.read()
        if (first <= 0) return null
        val extra = (Integer.numberOfLeadingZeros(first) - 24).coerceIn(0, 3)
        var value = first.toLong()
        repeat(extra) {
            val next = raf.read()
            if (next < 0) return null
            value = (value shl 8) or next.toLong()
        }
        return value
    }

    /** Reads an element size, marker bit stripped. Negative means "unknown". */
    private fun length(raf: RandomAccessFile): Long? {
        if (raf.filePointer >= raf.length()) return null
        val first = raf.read()
        if (first <= 0) return null
        val extra = Integer.numberOfLeadingZeros(first) - 24
        if (extra > 7) return null
        var value = (first.toLong() and (0xFFL ushr (extra + 1)))
        repeat(extra) {
            val next = raf.read()
            if (next < 0) return null
            value = (value shl 8) or (next.toLong() and 0xFF)
        }
        val unknown = (1L shl (7 * (extra + 1))) - 1L
        return if (value == unknown) -1L else value
    }

    private fun endOf(raf: RandomAccessFile, size: Long, limit: Long): Long =
        if (size < 0L) limit else minOf(raf.filePointer + size, limit)

    private fun unsigned(raf: RandomAccessFile, size: Long): Long {
        if (size <= 0L) return 0L
        val count = minOf(size, 8L).toInt()
        var value = 0L
        for (index in 0 until count) {
            val next = raf.read()
            if (next < 0) return value
            value = (value shl 8) or next.toLong()
        }
        // Step over the bytes beyond the eight a Long can hold.
        if (size > count) raf.seek(raf.filePointer + (size - count))
        return value
    }

    private fun text(raf: RandomAccessFile, size: Long): String {
        if (size <= 0L) return ""
        val count = minOf(size, MAX_TEXT_FIELD.toLong()).toInt()
        val bytes = ByteArray(count)
        val read = runCatching { raf.read(bytes) }.getOrDefault(-1)
        if (read <= 0) return ""
        if (size > count) raf.seek(raf.filePointer + (size - count))
        return String(bytes, 0, read, Charsets.UTF_8).trimEnd('\u0000').trim()
    }
}
