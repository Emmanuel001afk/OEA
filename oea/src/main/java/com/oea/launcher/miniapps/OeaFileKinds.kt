package com.oea.launcher.miniapps

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * What kind of thing a file is, and which OEA app should open it.
 *
 * The launcher is a set of apps that each know one medium: EMAGE knows pictures,
 * VIP knows video and audio. A file manager inside the launcher would be a worse
 * version of itself if it threw every file at Android's chooser and hoped — the
 * user would get a system sheet offering three other apps on the phone and none of
 * OEA's, which is exactly backwards for an app that ships its own gallery and its
 * own player.
 *
 * So the decision is made here, in one place, from three kinds of evidence in
 * decreasing order of trust:
 *
 * 1. **What the file says about itself.** The extension is the cheapest signal and
 *    the one that is wrong most often — a `.zip` that is really a `.cbz`, a `.mp4`
 *    that is really an audio track in a video container.
 * 2. **What the provider says.** A `MIME_TYPE` column from MediaStore or a
 *    `getType()` from a document provider beats the name, because it is what
 *    Android itself believes.
 * 3. **What the bytes say.** The first few bytes of a container are unambiguous,
 *    and they are the only signal that survives a file renamed by someone
 *    guessing. [sniff] reads them through the provider, so a file in another
 *    app's storage works exactly as well as one OEA can see directly.
 *
 * Nothing here opens a file. It answers "which app, and for what reason", and the
 * reason is shown to the user, because a wrong guess that silently opens the wrong
 * app is worse than a right guess that says how it knew.
 */
internal object OeaFileKinds {

    /**
     * The families a file can belong to.
     *
     * These are deliberately coarse. A file manager that claims to distinguish
     * forty formats is really saying "I could not tell", and the routing decision
     * only ever needs to know which app owns it.
     */
    enum class Kind(val label: String) {
        IMAGE("Picture"),
        VIDEO("Video"),
        AUDIO("Audio"),
        DOCUMENT("Document"),
        ARCHIVE("Archive"),
        APK("Installer"),
        FONT("Font"),
        OTHER("File")
    }

    /**
     * Where a file is going.
     *
     * [EMAGE] and [VIP] are OEA's own apps and are the whole point of this: a
     * picture opens in the gallery that has the editor, and a film opens in the
     * player that has subtitles and speed. [SYSTEM] is the honest fallback for
     * the families OEA does not implement — OEA has no PDF reader and no zip
     * extractor, and pretending otherwise would mean shipping a blank screen.
     */
    enum class Route(val label: String) {
        EMAGE("EMAGE"),
        VIP("VIP"),
        /** Console reads it itself: a PDF, a text file, an archive or an installer. */
        CONSOLE("Console"),
        SYSTEM("Another app")
    }

    /** A decision, with the evidence that produced it. */
    data class Verdict(
        val kind: Kind,
        val route: Route,
        val mime: String,
        /** How the kind was decided: "extension", "provider type" or "file header". */
        val evidence: String
    ) {
        /** True when OEA has an app for this and the file never reaches a chooser. */
        val handledInOea: Boolean get() = route != Route.SYSTEM
    }

    // ------------------------------------------------------------------ extensions

    /**
     * Extensions, longest first so `.tar.gz` is not read as `.gz`.
     *
     * Every entry here is one a real phone contains. The lists are not exhaustive
     * on purpose: an unknown extension falls through to the provider's MIME type
     * and then to the header, which is the whole design.
     */
    private val IMAGE = listOf(
        "jpg", "jpeg", "jpe", "png", "gif", "bmp", "webp", "heic", "heif", "avif",
        "tif", "tiff", "dng", "raw", "cr2", "nef", "arw", "orf", "rw2", "svg", "ico",
        "jxl", "psd"
    )
    private val VIDEO = listOf(
        "mp4", "m4v", "mkv", "webm", "avi", "mov", "qt", "wmv", "flv", "f4v", "3gp",
        "3g2", "mpeg", "mpg", "m2ts", "mts", "ts", "ogv", "divx", "vob", "rmvb", "asf"
    )
    private val AUDIO = listOf(
        "mp3", "m4a", "aac", "flac", "wav", "wave", "ogg", "oga", "opus", "wma", "aiff",
        "aif", "alac", "amr", "mid", "midi", "mka", "ape", "dsf", "dff"
    )
    private val DOCUMENT = listOf(
        "pdf", "txt", "md", "markdown", "rtf", "doc", "docx", "odt", "xls", "xlsx",
        "ods", "csv", "tsv", "ppt", "pptx", "odp", "epub", "mobi", "azw", "azw3",
        "djvu", "fb2", "json", "xml", "html", "htm", "yaml", "yml", "log", "ini",
        "srt", "vtt", "ass", "ssa", "sub"
    )
    private val ARCHIVE = listOf(
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz2", "xz", "txz", "zst",
        "lz", "lzma", "cab", "iso", "img", "jar", "war", "apks", "xapk", "cbz", "cbr"
    )
    private const val APK = "apk"
    private val FONT = listOf("ttf", "otf", "woff", "woff2", "ttc")

    /**
     * The image extensions whose MIME type is not simply `image/<extension>`.
     *
     * Written out because a derived type is wrong for exactly the formats people
     * actually have: `image/jpe` and `image/tif` are not real types, and `svg`
     * needs `+xml`. A file manager that offers a wrong type gets the wrong app
     * from the chooser, so this is not cosmetic.
     */
    private val IMAGE_MIME = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "jpe" to "image/jpeg",
        "png" to "image/png", "gif" to "image/gif", "bmp" to "image/bmp",
        "webp" to "image/webp", "heic" to "image/heic", "heif" to "image/heif",
        "avif" to "image/avif", "tif" to "image/tiff", "tiff" to "image/tiff",
        "svg" to "image/svg+xml", "ico" to "image/x-icon", "jxl" to "image/jxl",
        "dng" to "image/x-adobe-dng", "raw" to "image/x-raw",
        "cr2" to "image/x-canon-cr2", "nef" to "image/x-nikon-nef",
        "arw" to "image/x-sony-arw", "orf" to "image/x-olympus-orf",
        "rw2" to "image/x-panasonic-rw2", "psd" to "image/vnd.adobe.photoshop"
    )

    /** The archive formats that are really picture books or comic books. */
    private val COMIC_BOOK = setOf("cbz", "cbr")

    private val BY_EXTENSION: Map<String, Kind> = buildMap {
        IMAGE.forEach { put(it, Kind.IMAGE) }
        VIDEO.forEach { put(it, Kind.VIDEO) }
        AUDIO.forEach { put(it, Kind.AUDIO) }
        DOCUMENT.forEach { put(it, Kind.DOCUMENT) }
        ARCHIVE.forEach { put(it, Kind.ARCHIVE) }
        FONT.forEach { put(it, Kind.FONT) }
        put(APK, Kind.APK)
    }

    /**
     * The extension of a name, lowercased, with `.tar.gz` folded into `tar.gz`.
     *
     * A name with no dot, or a dot with nothing after it (`.bashrc` is a name, not
     * an extension), returns an empty string rather than guessing.
     */
    fun extensionOf(name: String): String {
        // Only the last path segment counts. A folder called `my.photos` followed by
        // a file called `IMG_0001` would otherwise "end" in `.photos/IMG_0001`, and
        // a browser hands us display names that sometimes contain a path.
        val leaf = name.trim()
            .substringBeforeLast('?').substringBeforeLast('#')
            .substringAfterLast('/')
            .substringAfterLast('\\')
        val dot = leaf.lastIndexOf('.')
        if (dot <= 0 || dot == leaf.length - 1) return ""
        return leaf.substring(dot + 1).lowercase()
    }

    /** True when the name looks like a two-part archive, e.g. `backup.tar.gz`. */
    fun compoundExtensionOf(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".tar.gz") -> "tar.gz"
            lower.endsWith(".tar.bz2") -> "tar.bz2"
            lower.endsWith(".tar.xz") -> "tar.xz"
            lower.endsWith(".tar.zst") -> "tar.zst"
            else -> extensionOf(name)
        }
    }

    /** The kind implied by a name alone, or [Kind.OTHER] when the name says nothing. */
    fun kindOfName(name: String): Kind = BY_EXTENSION[extensionOf(name)] ?: Kind.OTHER

    // ------------------------------------------------------------------ MIME types

    /**
     * The MIME type OEA would offer for a name.
     *
     * Used when a provider returns no type at all, which document providers do
     * more often than they should. It is not used to override a provider that did
     * answer — see [Verdict.evidence].
     */
    fun mimeOfName(name: String): String = when (val kind = kindOfName(name)) {
        Kind.IMAGE -> IMAGE_MIME[extensionOf(name)] ?: "image/*"
        Kind.VIDEO -> "video/" + extensionOf(name).ifEmpty { "mp4" }
        Kind.AUDIO -> "audio/" + extensionOf(name).ifEmpty { "mpeg" }
        Kind.APK -> "application/vnd.android.package-archive"
        Kind.FONT -> "font/" + extensionOf(name)
        Kind.ARCHIVE -> when (extensionOf(name)) {
            "zip" -> "application/zip"
            "jar" -> "application/java-archive"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "gz", "tgz", "tar" -> "application/gzip"
            "xz", "txz" -> "application/x-xz"
            "bz2", "tbz2" -> "application/x-bzip2"
            "zst" -> "application/zstd"
            "iso" -> "application/x-iso9660-image"
            else -> "application/octet-stream"
        }
        else -> when (extensionOf(name)) {
            "pdf" -> "application/pdf"
            "txt", "md", "markdown", "log", "ini" -> "text/plain"
            "csv" -> "text/csv"
            "tsv" -> "text/tab-separated-values"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "html", "htm" -> "text/html"
            "yaml", "yml" -> "application/yaml"
            "epub" -> "application/epub+zip"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "srt", "vtt", "ass", "ssa", "sub" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    /**
     * The kind implied by a MIME type, or [Kind.OTHER] when the type says nothing.
     *
     * `application/ogg` is genuinely ambiguous — it is used for video, audio and
     * even a plain text file — so it is decided by the name first and only lands
     * here when the name had nothing to say, in which case audio is the safer
     * guess for a player.
     */
    fun kindOfMime(mime: String?): Kind {
        val type = mime?.trim()?.lowercase().orEmpty()
        if (type.isEmpty() || type == "application/octet-stream" || type == "*/*") return Kind.OTHER
        return when {
            type.startsWith("image/") -> Kind.IMAGE
            type.startsWith("video/") -> Kind.VIDEO
            type.startsWith("audio/") -> Kind.AUDIO
            type.startsWith("font/") -> Kind.FONT
            type.startsWith("text/") -> Kind.DOCUMENT
            type == "application/vnd.android.package-archive" -> Kind.APK
            type.startsWith("application/epub") -> Kind.DOCUMENT
            type == "application/pdf" -> Kind.DOCUMENT
            type.startsWith("application/vnd.openxmlformats-officedocument") -> Kind.DOCUMENT
            type.startsWith("application/vnd.oasis.opendocument") -> Kind.DOCUMENT
            type.startsWith("application/msword") ||
                type.startsWith("application/vnd.ms-excel") ||
                type.startsWith("application/vnd.ms-powerpoint") -> Kind.DOCUMENT
            type.startsWith("application/json") || type == "application/xml" -> Kind.DOCUMENT
            type == "application/ogg" -> Kind.AUDIO
            type.contains("zip") || type.contains("rar") || type.contains("7z") ||
                type.contains("compressed") || type.contains("tar") ||
                type.contains("bzip") || type.contains("x-xz") || type.contains("zstd") -> Kind.ARCHIVE
            type.startsWith("application/java-archive") -> Kind.ARCHIVE
            else -> Kind.OTHER
        }
    }

    // ------------------------------------------------------------------ the bytes

    /**
     * A file kind read from its first bytes, or null when the header is not one
     * this knows.
     *
     * Every signature here is a fixed byte string at offset zero, which is what
     * makes this reliable: containers were designed to be identified this way.
     * The check is deliberately *narrow* — it returns null for anything it is not
     * certain about rather than guessing, so an unknown header falls back to the
     * name and the provider type instead of overriding them with a wrong answer.
     *
     * @param head the first (at least 16) bytes of the file.
     */
    fun sniff(head: ByteArray): Kind? {
        // Two bytes is the shortest signature here (gzip's 1F 8B). Requiring four
        // would refuse to identify a short file that is unambiguous.
        if (head.size < 2) return null
        fun ascii(offset: Int, length: Int): String? {
            if (offset + length > head.size) return null
            return String(head, offset, length, Charsets.US_ASCII)
        }
        fun bytes(offset: Int, vararg value: Int): Boolean {
            if (offset + value.size > head.size) return false
            return value.indices.all { (head[offset + it].toInt() and 0xFF) == value[it] }
        }

        // --- pictures
        if (bytes(0, 0xFF, 0xD8, 0xFF)) return Kind.IMAGE                        // JPEG
        if (bytes(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) return Kind.IMAGE  // PNG
        if (ascii(0, 6) == "GIF87a" || ascii(0, 6) == "GIF89a") return Kind.IMAGE
        if (ascii(0, 2) == "BM") return Kind.IMAGE                               // BMP
        if (ascii(0, 4) == "RIFF") {
            // RIFF is a container: WEBP is a picture, WAVE an audio file, AVI a video.
            return when (ascii(8, 4)) {
                "WEBP" -> Kind.IMAGE
                "WAVE" -> Kind.AUDIO
                "AVI " -> Kind.VIDEO
                else -> null
            }
        }
        if (bytes(4, 0x66, 0x74, 0x79, 0x70)) {
            // ISO base media: ftyp at offset 4 covers MP4, MOV, 3GP, HEIC and AVIF,
            // which is why the brand decides rather than the container.
            val brand = ascii(8, 4)?.lowercase().orEmpty()
            return when {
                brand.startsWith("heic") || brand.startsWith("heix") ||
                    brand.startsWith("hevc") || brand.startsWith("hevx") ||
                    brand.startsWith("mif1") || brand.startsWith("msf1") ||
                    brand.startsWith("avif") -> Kind.IMAGE
                brand.startsWith("m4a") || brand.startsWith("m4b") ||
                    brand.startsWith("f4a") -> Kind.AUDIO
                brand.startsWith("qt") -> Kind.VIDEO
                else -> Kind.VIDEO
            }
        }

        // --- video containers
        if (bytes(0, 0x1A, 0x45, 0xDF, 0xA3)) return Kind.VIDEO                  // Matroska / WebM
        if (ascii(0, 3) == "FLV" && head.size > 3 && head[3].toInt() == 0x01) return Kind.VIDEO
        if (bytes(0, 0x00, 0x00, 0x01, 0xBA)) return Kind.VIDEO                  // MPEG program stream
        if (bytes(0, 0x00, 0x00, 0x01, 0xB3)) return Kind.VIDEO                  // MPEG video
        if (bytes(0, 0x47) && head.size > 188 && (head[188].toInt() and 0xFF) == 0x47) return Kind.VIDEO // MPEG-TS

        // --- audio
        if (ascii(0, 4) == "fLaC") return Kind.AUDIO
        if (ascii(0, 4) == "OggS") {
            // Ogg holds Vorbis, Opus, and Theora video. The codec is in the first page.
            val text = String(head, 0, head.size, Charsets.ISO_8859_1)
            return if (text.contains("theora", ignoreCase = true)) Kind.VIDEO else Kind.AUDIO
        }
        if (ascii(0, 4) == "FORM") return Kind.AUDIO                              // AIFF
        if (ascii(0, 3) == "ID3") return Kind.AUDIO
        if (bytes(0, 0xFF, 0xFB) || bytes(0, 0xFF, 0xF3) || bytes(0, 0xFF, 0xF2)) return Kind.AUDIO // MP3 frame
        if (bytes(0, 0x30, 0x26, 0xB2, 0x75)) return Kind.AUDIO                  // WMA / ASF

        // --- archives, installers, documents
        if (bytes(0, 0x50, 0x4B, 0x03, 0x04) || bytes(0, 0x50, 0x4B, 0x05, 0x06) ||
            bytes(0, 0x50, 0x4B, 0x07, 0x08)) {
            // A zip, but an APK and a JAR are zips too. The first entry name decides.
            return if (String(head, 0, head.size, Charsets.ISO_8859_1) .contains("AndroidManifest.xml")) {
                Kind.APK
            } else {
                Kind.ARCHIVE
            }
        }
        if (ascii(0, 6) == "Rar!\u001A\u0007") return Kind.ARCHIVE
        if (bytes(0, 0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)) return Kind.ARCHIVE    // 7z
        // tar keeps its magic at offset 257 (the 512-byte header's checksum area is
        // before it), so this only fires when the caller passed a full header. The
        // extension covers the rest.
        if (ascii(257, 5) == "ustar") return Kind.ARCHIVE
        if (bytes(0, 0x1F, 0x8B)) return Kind.ARCHIVE                            // gzip
        if (bytes(0, 0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00)) return Kind.ARCHIVE    // xz
        if (ascii(0, 3) == "BZh") return Kind.ARCHIVE
        if (bytes(0, 0x28, 0xB5, 0x2F, 0xFD)) return Kind.ARCHIVE                // zstd
        if (bytes(0, 0x25, 0x50, 0x44, 0x46)) return Kind.DOCUMENT               // %PDF
        if (bytes(0, 0x7F, 0x45, 0x4C, 0x46)) return Kind.OTHER                  // ELF binary
        if (bytes(0, 0x4D, 0x5A)) return Kind.OTHER                              // PE / exe
        if (bytes(0, 0x00, 0x01, 0x00, 0x00)) return Kind.FONT                    // TrueType
        if (ascii(0, 4) == "OTTO" || ascii(0, 4) == "wOFF" || ascii(0, 4) == "wOF2") return Kind.FONT
        return null
    }

    // ------------------------------------------------------------------ the verdict

    /**
     * Decides what [name] is, given what the provider said and what its first
     * bytes are, in that order of trust after the name itself.
     *
     * The order is: a header that OEA recognises wins outright, because bytes do
     * not lie; then the provider's MIME type; then the extension. A header is only
     * absent, never wrong, so this can only improve the answer.
     */
    fun decide(name: String, declaredMime: String?, head: ByteArray? = null): Verdict {
        val fromExtension = kindOfName(name)
        val fromMime = kindOfMime(declaredMime)
        val fromHeader = head?.let { sniff(it) }

        val kind = when {
            fromHeader != null -> fromHeader
            fromMime != Kind.OTHER -> fromMime
            else -> fromExtension
        }
        val evidence = when {
            fromHeader != null -> "file header"
            fromMime != Kind.OTHER -> "provider type"
            fromExtension != Kind.OTHER -> "extension"
            else -> "nothing recognisable"
        }
        // A comic book is an archive of pictures. It is still an archive, but the
        // label should say what it is, because "Archive" for a .cbz is unhelpful.
        val mime = declaredMime?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: mimeOfName(name)
        // A .cbz/.cbr is a picture book, and the COMIC_BOOK set exists so the
        // sub-kind can be reported without a separate enum case. It stays an
        // ARCHIVE for routing: OEA has no comic reader either.
        return Verdict(kind, routeFor(kind), mime, evidence)
    }

    /**
     * Which app owns a kind.
     *
     * This is the whole routing table, and it is deliberately short. OEA has
     * EMAGE and VIP; it has no document reader, no archive extractor and no
     * installer, so those go to Android's chooser rather than to a screen that
     * would show nothing. Adding a reader later means changing one line here.
     */
    /**
     * Which OEA app owns a kind of file.
     *
     * Console is a route now, not just the place the browser lives: it reads PDFs
     * and text itself, browses archives, and reads an APK's manifest. A kind only
     * goes to [Route.SYSTEM] when OEA genuinely has nothing, which is the honest
     * answer for a spreadsheet or a font.
     */
    fun routeFor(kind: Kind): Route = when (kind) {
        Kind.IMAGE -> Route.EMAGE
        Kind.VIDEO, Kind.AUDIO -> Route.VIP
        Kind.ARCHIVE, Kind.APK -> Route.CONSOLE
        else -> Route.SYSTEM
    }

    /**
     * A human sentence for the verdict, shown under the file in the browser.
     *
     * The wording follows what OEA actually has. A PDF is read by OEA itself; a zip
     * is browsed by OEA itself; an APK is read and handed to the system installer.
     * Saying "no OEA app reads documents" while Console opens one would be a lie in
     * the one place the user is reading to find out what will happen.
     */
    fun explain(verdict: Verdict): String = when (verdict.route) {
        Route.EMAGE -> "Opens in EMAGE — ${verdict.kind.label.lowercase()} · decided by ${verdict.evidence}"
        Route.VIP -> "Opens in VIP — ${verdict.kind.label.lowercase()} · decided by ${verdict.evidence}"
        Route.CONSOLE -> when (verdict.kind) {
            Kind.ARCHIVE -> "Opens in Console — archive · decided by ${verdict.evidence}"
            Kind.APK -> "Console reads it, then Android installs it · decided by ${verdict.evidence}"
            else -> "Opens in Console — ${verdict.kind.label.lowercase()} · decided by ${verdict.evidence}"
        }
        Route.SYSTEM -> when {
            verdict.kind == Kind.ARCHIVE ->
                "Opens in Console — archive · decided by ${verdict.evidence}"
            verdict.kind == Kind.APK ->
                "Console reads it, then Android installs it · decided by ${verdict.evidence}"
            verdict.mime == "application/pdf" ->
                "Opens in Console's reader — PDF · decided by ${verdict.evidence}"
            verdict.mime.startsWith("text/") ->
                "Opens in Console's reader — text · decided by ${verdict.evidence}"
            else -> "No OEA app reads ${verdict.kind.label.lowercase()}s — Android will offer an app that does"
        }
    }

    // ------------------------------------------------------------------ opening

    /**
     * An intent that opens [uri] in the OEA app that owns it, or null when no OEA
     * app should have it.
     *
     * `FLAG_GRANT_READ_URI_PERMISSION` is added because the receiving activity is
     * a different task with its own grant; without it a `content://` URI from
     * another app's storage arrives unreadable and the player shows an error that
     * looks like a corrupt file.
     */
    fun intentFor(context: Context, uri: Uri, verdict: Verdict): Intent? {
        val type = verdict.mime.ifBlank { mimeOfName(uri.lastPathSegment.orEmpty()) }
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        return when (verdict.route) {
            Route.EMAGE -> Intent(context, OeaImageActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                setDataAndType(uri, type)
                addFlags(flags)
                putExtra(OeaImageApp.EXTRA_OPEN_URI, uri.toString())
            }
            Route.VIP -> Intent(context, OeaVipActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                setDataAndType(uri, type)
                addFlags(flags)
                putExtra(OeaVideoApp.EXTRA_OPEN_URI, uri.toString())
            }
            // Console does not need an intent to open its own file: the browser is
            // already the caller and swaps in the right screen directly. Returning
            // null keeps that decision in one place instead of routing through an
            // activity that would have to look the URI up again.
            Route.CONSOLE -> null
            Route.SYSTEM -> null
        }
    }

    /**
     * The chooser for a file OEA has no app for, or null when Android has nothing
     * either.
     *
     * `ACTION_VIEW` with the declared MIME type, falling back to `*&#47;*` when the
     * type is one no app claims. A chooser is created rather than the intent being
     * started directly, because a file could genuinely have several handlers and
     * the user should see them.
     */
    fun systemChooser(uri: Uri, type: String, title: String = "Open with"): Intent =
        Intent.createChooser(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, type.ifBlank { "application/octet-stream" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
            title
        )
}
