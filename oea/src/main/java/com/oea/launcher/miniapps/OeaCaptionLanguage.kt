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
 * The answer is neither, and it is the order that matters: **the film says what it
 * is in first** — its audio track carries an ISO language code, which is a fact,
 * not an inference — then the user's own last choice, then the phone's language,
 * and whatever the sheet opened with is always visible before the job starts so it
 * can be changed in one tap. The user always chooses; the system does the work of
 * choosing *for* them, and never hides which.
 *
 * There is no attempt to recognise the language from the sound. Short of shipping
 * a language-identification model, a confident guess made from a few seconds of
 * audio is exactly the "it claims to work" behaviour this is meant to remove:
 * wrong, silent, and expensive to discover after an hour of transcribing.
 */
object OeaCaptionLanguage {

    /** Where a choice came from, and how sure it is allowed to sound. */
    enum class Source(val code: String) {
        /** The film's own audio track names a language. */
        FILM("film"),

        /** The language the user last wrote a film in. */
        CHOSEN("chosen"),

        /** The phone's own language: the fallback, and what "auto" means. */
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
     * [spoken] is empty when the container names no language at all, which is the
     * normal case for anything re-encoded by a hand-rolled script. [source] then
     * falls back, and the sheet says so.
     */
    data class Plan(
        val tag: String,
        val source: Source,
        val spoken: List<String>
    ) {
        /** True when more than one language is on the film and the choice matters. */
        val ambiguous: Boolean get() = spoken.size > 1

        /**
         * What the sheet prints above the button, so nobody starts a two-hour job
         * on a guess they were not told about.
         */
        fun summary(): String {
            val named = OeaSubtitleLanguages.resolve(tag)?.english ?: tag.ifBlank { "unknown" }
            return when (source) {
                Source.FILM -> "The film's sound is in $named — that is what will be listened for"
                Source.CHOSEN -> "Listened for as $named, the language you chose last"
                Source.PHONE -> "Listened for as $named, this phone's language — change it if the film is in another"
                Source.UNKNOWN -> "The film does not say what language it is in — pick one before this starts"
            }
        }
    }

    /**
     * Decides what to listen for.
     *
     * [spokenTags] are the audio languages the container reported, in track order.
     * [chosenTag] is the language the user picked in VIP, or blank/auto for "not
     * chosen". [phoneTag] is the phone's language. Nothing here touches Android, so
     * the rule can be tested without one.
     */
    fun plan(spokenTags: List<String>, chosenTag: String?, phoneTag: String?): Plan {
        val spoken = spokenTags
            .mapNotNull { tag -> normalise(tag) }
            .distinct()
        val chosen = normalise(chosenTag)
        val phone = normalise(phoneTag)

        // The film is the only party that knows what it sounds like. When it names
        // several languages (a dual-audio release), the one the user picked wins if
        // it is among them — otherwise the first track, which is the one that plays.
        if (spoken.isNotEmpty()) {
            val pick = spoken.firstOrNull { it == chosen } ?: spoken.first()
            return Plan(pick, Source.FILM, spoken)
        }
        if (chosen != null) return Plan(chosen, Source.CHOSEN, emptyList())
        if (phone != null) return Plan(phone, Source.PHONE, emptyList())
        return Plan("", Source.UNKNOWN, emptyList())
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
        return OeaSubtitleLanguages.resolve(raw)?.tag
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
