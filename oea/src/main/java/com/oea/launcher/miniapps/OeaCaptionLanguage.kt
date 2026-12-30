package com.oea.launcher.miniapps

import java.util.Locale

/**
 * What language to listen for, and who decides.
 *
 * This is the question every subtitle feature gets wrong in one of two ways. Ask
 * the user every time and a French film is only written correctly if they noticed
 * it was French; guess from the phone and a French film is transcribed as English
 * mangled beyond use, with nothing on screen saying a guess was made.
 *
 * Audio-track tags are metadata, not recognition from sound. A correction saved for
 * this film wins when a tag is wrong. Otherwise the global spoken-language default
 * only selects one of the file's tagged audio tracks; if there is no recognised tag,
 * that default is the fallback, then the phone's language. The plan keeps that source
 * visible so a long run is not mistaken for a sound-based guess.
 *
 * There is no attempt to recognise the language from the sound. Short of shipping
 * a language-identification model, a confident guess made from a few seconds of
 * audio is exactly the "it claims to work" behaviour this is meant to remove:
 * wrong, silent, and expensive to discover after an hour of transcribing.
 */
object OeaCaptionLanguage {

    /** Where a choice came from, and how sure it is allowed to sound. */
    enum class Source(val code: String) {
        /** Audio-track metadata names the language. It is a tag, not speech recognition. */
        FILM("film"),

        /** The user corrected this film's language, including when its metadata is wrong. */
        FILM_OVERRIDE("film-override"),

        /** The global default, used only when the file has no recognised audio tag. */
        CHOSEN("chosen"),

        /** The phone's own language: the final fallback. */
        PHONE("phone"),

        /** Nothing is known — the picker must be opened before the job starts. */
        UNKNOWN("unknown");

        companion object {
            fun of(code: String): Source = entries.firstOrNull { it.code == code } ?: UNKNOWN
        }
    }

    /**
     * The outcome of looking at a film: a language tag, where it came from, and
     * every language the film says it has sound in.
     *
     * [spoken] contains only tags VIP can map to a recognizer language. If the
     * container has no language tag at all, [source] falls back; if it has a
     * non-empty unsupported tag, [unrecognisedTags] records it and the user must
     * correct this film rather than having the global default silently override it.
     */
    data class Plan(
        val tag: String,
        val source: Source,
        val spoken: List<String>,
        /** Non-empty container tags this app cannot map to a recognizer language. */
        val unrecognisedTags: List<String> = emptyList()
    ) {
        /** True when more than one language is on the film and the choice matters. */
        val ambiguous: Boolean get() = spoken.size > 1

        /**
         * What the sheet prints above the button, so nobody starts a two-hour job
         * on a guess they were not told about.
         */
        fun summary(): String {
            val named = OeaSubtitleLanguages.resolve(tag)?.english ?: tag.ifBlank { "unknown" }
            val marked = spoken.firstOrNull()?.let { OeaSubtitleLanguages.resolve(it)?.english ?: it }
            return when (source) {
                Source.FILM -> if (spoken.size > 1) {
                    "The file marks ${spoken.joinToString(", ") { OeaSubtitleLanguages.resolve(it)?.english ?: it }} audio tracks — listening for $named"
                } else {
                    "The file marks its audio as $named — listening for $named (metadata, not a sound-based guess)"
                }
                Source.FILM_OVERRIDE -> if (marked != null && !spoken.contains(tag)) {
                    "Your correction: listen for $named; the file marks the audio as $marked"
                } else {
                    "Your audio-language choice for this film: $named"
                }
                Source.CHOSEN -> "No recognised audio tag — using your default $named as the spoken language"
                Source.PHONE -> "No recognised audio tag — using this phone's language, $named; change it if the film differs"
                Source.UNKNOWN -> if (unrecognisedTags.isNotEmpty()) {
                    "The file has unrecognised audio-language tags (${unrecognisedTags.joinToString()}) — correct this film before starting"
                } else {
                    "No recognised audio tag or default — choose the language spoken before this starts"
                }
            }
        }
    }

    /** Well-known metadata values that mean no single spoken-language tag. */
    private val NO_LANGUAGE_TAGS = setOf("und", "unknown", "mul", "zxx", "auto")

    /**
     * Decides what to listen for.
     *
     * [spokenTags] are the audio languages the container reported, in track order.
     * [chosenTag] is the global spoken-language default, or blank/auto when it is
     * not set. It only selects among metadata-listed tracks, and falls back when
     * metadata is absent. [filmOverrideTag] is a correction for this exact film and
     * is allowed to override incorrect metadata. [phoneTag] is the last-resort
     * fallback. Nothing here touches Android, so the rule can be tested without one.
     */
    fun plan(
        spokenTags: List<String>,
        chosenTag: String?,
        phoneTag: String?,
        filmOverrideTag: String? = null
    ): Plan {
        val spoken = spokenTags
            .mapNotNull { tag -> normalise(tag) }
            .distinct()
        val override = normalise(filmOverrideTag)
        val chosen = normalise(chosenTag)
        val phone = normalise(phoneTag)
        val unrecognised = spokenTags
            .map { it.trim() }
            .filter { tag ->
                val lower = tag.lowercase(Locale.ROOT)
                tag.isNotBlank() && lower !in NO_LANGUAGE_TAGS && normalise(tag) == null
            }
            .distinct()

        // A correction attached to this exact film is the only choice allowed to
        // overrule a single metadata tag. The global default is not: it is only a
        // fallback when no language metadata is present, or a selector among the
        // recognised audio tracks the file actually lists.
        if (override != null) return Plan(override, Source.FILM_OVERRIDE, spoken, unrecognised)
        if (spoken.isNotEmpty()) {
            val pick = spoken.firstOrNull { it == chosen } ?: spoken.first()
            return Plan(pick, Source.FILM, spoken, unrecognised)
        }
        // A present but unsupported tag is not absence. Do not silently ignore it
        // and pretend the user's global default selected that track.
        if (unrecognised.isNotEmpty()) return Plan("", Source.UNKNOWN, emptyList(), unrecognised)
        if (chosen != null) return Plan(chosen, Source.CHOSEN, emptyList())
        if (phone != null) return Plan(phone, Source.PHONE, emptyList())
        return Plan("", Source.UNKNOWN, emptyList())
    }

    /**
     * Selects the audio stream whose metadata matches the planned spoken language.
     *
     * The recognizer must be given the same audio that its language tag describes:
     * asking it for French while decoding the first (English) stream of a dual-audio
     * file silently produces nonsense. A missing/unknown tag is not a match; callers
     * may fall back to the first stream only when no matching stream exists.
     */
    fun preferredAudioTrackIndex(trackTags: List<String?>, spokenTag: String?): Int? {
        val wanted = normalise(spokenTag) ?: return null
        return trackTags.indexOfFirst { normalise(it) == wanted }.takeIf { it >= 0 }
    }

    /**
     * A language tag safe to hand a recognizer: lowercase, no region, and only the
     * shape `OeaSubtitleLanguages` understands. `fr-FR` and `fre` both become `fr`,
     * because a recognizer refuses the first and does not know the second.
     */
    fun normalise(tag: String?): String? {
        val raw = tag?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (raw.isBlank() || raw == OeaVipStore.LANGUAGE_AUTO) return null
        val base = raw.substringBefore('-').substringBefore('_')
        if (base.isBlank() || base == "und" || base == "unknown" || base == "mul" || base == "zxx") return null
        // The catalogue is the authority on what VIP can act on: every alias a
        // container writes (Matroska's `fre`, an MP4's `ger`) resolves here to the
        // one tag the recognizer is given. A tag the catalogue has never heard of
        // is not turned into a recognizer request — an unknown language is exactly
        // the silent wrong guess this is meant to remove.
        val language = OeaSubtitleLanguages.resolve(raw) ?: return null
        // Speech recognition accepts the base Portuguese tag, not the subtitle
        // catalogue's regional `pt-BR` variant. Keep Chinese script variants,
        // which identify distinct recognizer locales, but drop ordinary regions.
        return if (language.tag.startsWith("zh-", ignoreCase = true)) {
            language.tag.lowercase(Locale.ROOT)
        } else {
            language.primary.lowercase(Locale.ROOT)
        }
    }

    /**
     * Whether the recognizer asked for [tag] is the one the film is actually in.
     *
     * Used to decide whether to offer a correction *before* a long job instead of
     * after it: a job queued in the wrong language is hours of garbage.
     */
    fun mismatch(jobLanguage: String?, spoken: List<String>): Boolean {
        val job = normalise(jobLanguage) ?: return false
        val film = spoken.mapNotNull { normalise(it) }.distinct()
        return film.isNotEmpty() && film.none { it == job }
    }
}
