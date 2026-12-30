package com.oea.launcher.miniapps

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Turning a track VIP already has into another language, on the phone.
 *
 * This is the honest version of "translate my subtitles". The translation runs
 * on the device through ML Kit, so the film never leaves it; the model for the
 * language you asked for — about thirty megabytes — is downloaded from Play
 * services the first time and kept. What comes back is a new track with exactly
 * the timings of the original: the words change, the clock does not, which is
 * the whole reason translating a subtitle file is a sane operation and
 * transcribing a film is a hard one.
 *
 * ML Kit translates through English, so anything that is not English is
 * translated to English and out again, and the result reads like it. That is
 * said in the sheet rather than discovered afterwards. Its models cover the
 * languages below and not every language in [OeaSubtitleLanguages] — Yoruba,
 * Igbo, Hausa, Amharic and Zulu are not in the list, and VIP does not pretend
 * otherwise: those rows are simply not offered.
 */
object OeaTranslate {

    /**
     * The languages ML Kit's on-device translator has models for.
     *
     * Kept as codes rather than names so the mapping is checkable at a glance:
     * every one of these is a tag [OeaSubtitleLanguages] can resolve.
     */
    val TAGS = listOf(
        "af", "ar", "be", "bg", "bn", "ca", "cs", "cy", "da", "de",
        "el", "en", "eo", "es", "et", "fa", "fi", "fr", "ga", "gl",
        "gu", "he", "hi", "hr", "ht", "hu", "id", "is", "it", "ja",
        "kn", "ko", "lt", "lv", "mk", "mr", "ms", "mt", "nl", "no",
        "pl", "pt", "ro", "ru", "sk", "sl", "sq", "sv", "sw", "ta",
        "te", "th", "tl", "tr", "uk", "ur", "vi", "zh"
    )

    /** The languages VIP can offer, named and in alphabetical order. */
    fun languages(): List<OeaSubtitleLanguages.Language> =
        TAGS.mapNotNull { OeaSubtitleLanguages.byTag(it) }.distinctBy { it.tag }.sortedBy { it.english }

    /**
     * The code to hand ML Kit for a VIP tag.
     *
     * Three things happen here. A Chinese tag loses its script because ML Kit
     * has one model for both; Norwegian is "no" whichever written form the
     * track used; and the legacy codes VIP still reads in file names (`iw`,
     * `in`, `ji`, `fil`) become the modern ones the models answer to.
     */
    fun code(tag: String?): String? {
        val primary = tag?.trim()?.lowercase(Locale.ROOT)?.substringBefore('-')?.substringBefore('_')
        if (primary.isNullOrEmpty()) return null
        val modern = when (primary) {
            "iw" -> "he"
            "in" -> "id"
            "ji" -> "yi"
            "fil", "tgl" -> "tl"
            "nb", "nn" -> "no"
            "zh" -> "zh"
            "cmn" -> "zh"
            else -> primary
        }
        return if (modern in TAGS) modern else null
    }

    /** True when VIP can translate [tag] on this phone. */
    fun supports(tag: String?): Boolean = code(tag) != null

    /**
     * True when a track spoken in [fromTag] can be put into [toTag] here.
     *
     * Both ends have to have a model, and translating a language into itself is
     * not a translation. This is the question the queue asks before it spends
     * minutes on a translation nobody asked for.
     */
    fun canTranslate(fromTag: String?, toTag: String?): Boolean {
        val from = code(fromTag) ?: return false
        val to = code(toTag) ?: return false
        return from != to
    }

    /**
     * The language rows to show for a track in [source]: everything it is not.
     *
     * Empty when the source itself has no model (Yoruba, Malayalam, ...): listing
     * targets then would offer rows that can only fail, which is how a track
     * written from the sound in such a language ended in a dead Translate sheet.
     */
    fun targets(source: OeaSubtitleLanguages.Language?): List<OeaSubtitleLanguages.Language> {
        val from = code(source?.tag) ?: return emptyList()
        return languages().filter { code(it.tag) != from }
    }

    /** A conservative check for blank/unchanged lines or a cue-count mismatch. */
    data class Quality(
        val unchangedLines: Int,
        val missingLines: Int,
        val extraLines: Int
    ) {
        val complete: Boolean get() = unchangedLines == 0 && missingLines == 0 && extraLines == 0
    }

    fun quality(source: List<OeaSubtitles.Cue>, translated: List<OeaSubtitles.Cue>): Quality {
        val compared = minOf(source.size, translated.size)
        val unchanged = (0 until compared).count { index ->
            normaliseLine(source[index].text) == normaliseLine(translated[index].text)
        }
        return Quality(
            unchangedLines = unchanged,
            missingLines = (source.size - translated.size).coerceAtLeast(0),
            extraLines = (translated.size - source.size).coerceAtLeast(0)
        )
    }

    private fun normaliseLine(value: String): String =
        value.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

    /**
     * A translated track: same cues, same clock, new words.
     *
     * Pure, so the one thing that must never be wrong about a translation — the
     * timing — is pinned by a test rather than by a device. A cue the translator
     * returned nothing for keeps its original words instead of becoming a blank
     * rectangle over somebody's face.
     */
    fun translated(
        track: OeaSubtitles.Track,
        target: OeaSubtitleLanguages.Language,
        texts: List<String>
    ): OeaSubtitles.Track {
        val cues = track.cues.mapIndexed { index, cue ->
            val translated = texts.getOrNull(index)?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
            if (translated.isEmpty()) cue else cue.copy(text = OeaCaptions.wrap(translated))
        }
        return track.copy(
            name = "${track.name} · ${target.badge}",
            cues = cues,
            language = target,
            forced = false,
            sdh = false,
            origin = null
        )
    }

    /**
     * Translates [track] into [target], blocking the calling thread.
     *
     * Never call this on the UI thread: the first call for a language downloads
     * a model over the network. Returns null when the phone cannot do it, which
     * the caller should say out loud rather than show as an empty track.
     */
    fun translate(
        track: OeaSubtitles.Track,
        target: OeaSubtitleLanguages.Language,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false }
    ): OeaSubtitles.Track? {
        if (cancelled()) return null
        val source = code(track.language?.tag) ?: return null
        val destination = code(target.tag) ?: return null
        if (source == destination) return null
        val options = runCatching {
            TranslatorOptions.Builder()
                .setSourceLanguage(source)
                .setTargetLanguage(destination)
                .build()
        }.getOrNull() ?: return null
        val translator = runCatching { Translation.getClient(options) }.getOrNull() ?: return null
        return try {
            val ready = runCatching {
                Tasks.await(translator.downloadModelIfNeeded(), MODEL_SECONDS, TimeUnit.SECONDS)
            }.isSuccess
            if (!ready) return null
            val texts = ArrayList<String>(track.cues.size)
            track.cues.forEachIndexed { index, cue ->
                // Checked between cues: a film has thousands, and a translation
                // that cannot be stopped is a long wait behind a dead button.
                if (cancelled()) return null
                // One cue at a time: joining them into a paragraph lets the model
                // reflow the sentences, and then the words no longer belong to
                // the moments they were timed for.
                texts += runCatching {
                    Tasks.await(translator.translate(cue.text.replace('\n', ' ')), CUE_SECONDS, TimeUnit.SECONDS)
                }.getOrDefault("")
                onProgress(index + 1, track.cues.size)
            }
            translated(track, target, texts)
        } catch (error: Throwable) {
            null
        } finally {
            runCatching { translator.close() }
        }
    }

    /** What the sheet says before the first model for a language is fetched. */
    const val DOWNLOAD_NOTE = "The first translation into a language downloads a model of about 30 MB from Play services. Everything after that runs on the phone."

    private const val MODEL_SECONDS = 180L
    private const val CUE_SECONDS = 45L
}
