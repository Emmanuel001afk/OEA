package com.oea.launcher.icons

/**
 * The look of one app's icon: a form and a colour, chosen per app.
 *
 * This is the thing the request actually asked for — a way to transform *any*
 * app's icon, not OEA's own. It is deliberately orthogonal to which picture is
 * used ([OeaIconOverrides]): you can keep an app's real icon, a pack icon or a
 * photo and still give it a round form and a sunset palette.
 *
 * Two rules keep per-app settings from becoming a trap:
 *
 *  1. **null means "follow the normal setting".** A look with no shape uses the
 *     global icon shape; no colour means the app keeps its real colours. So an
 *     untouched app behaves exactly as it did before this existed.
 *  2. **A look is data, not a bitmap.** The app stores a short string such as
 *     `circle|sunset`, so a saved look survives restarts, backups and code
 *     changes, and can be read by tests without Android.
 *
 * Kept free of Android types on purpose: choosing and parsing a look is testable
 * on the JVM, and only [OeaIconController] needs a Canvas.
 */
object OeaIconStyles {

    /** One selectable form. [id] matches the shape ids OeaIconController knows. */
    data class Form(val id: String?, val label: String) {
        val isDefault: Boolean get() = id == null
    }

    /**
     * One selectable colour: a flat field behind a single-colour glyph.
     *
     * Colour is applied the way themed icons already are — the icon is reduced to
     * a silhouette and drawn in [fg] on [bg] — because a real app icon is
     * multi-coloured and no tint of it reads as "the blue version" unless it is
     * flattened first.
     */
    data class Colour(val id: String?, val label: String, val bg: Int, val fg: Int) {
        val isDefault: Boolean get() = id == null
    }

    /**
     * An opaque colour from its ARGB hex.
     *
     * Written as a literal rather than through `android.graphics.Color`, which is a
     * stubbed class in JVM unit tests: reading a palette must not need Android, or
     * the tests that guard the palettes would assert against a stub.
     */
    private fun argb(value: Long): Int = value.toInt()

    /**
     * The forms offered per app. Deliberately a shorter list than the global
     * shape setting: every extra row here is a row repeated for every app the
     * user opens, so only the shapes that read clearly at 48dp are offered.
     */
    val FORMS: List<Form> = listOf(
        Form(null, "Follow OEA's icon shape"),
        Form("circle", "Circle"),
        Form("squircle", "Squircle"),
        Form("rounded", "Rounded square"),
        Form("teardrop", "Teardrop"),
        Form("hexagon", "Hexagon"),
        Form("square", "Square"),
        Form("leaf", "Leaf"),
    )

    /** The palettes, carried over from OEA's own icon set so the two agree. */
    val COLOURS: List<Colour> = listOf(
        Colour(null, "The app's own colours", argb(0x00000000L), argb(0x00000000L)),
        Colour("ocean", "Ocean", argb(0xFF0E2F52L), argb(0xFF9BE7FFL)),
        Colour("midnight", "Midnight", argb(0xFF15161AL), argb(0xFFE8ECF5L)),
        Colour("mono", "Mono", argb(0xFF2A2A2AL), argb(0xFFFFFFFFL)),
        Colour("sunset", "Sunset", argb(0xFF5E1730L), argb(0xFFFFC97AL)),
        Colour("forest", "Forest", argb(0xFF10402EL), argb(0xFFB6FFD9L)),
        Colour("ember", "Ember", argb(0xFF3A1108L), argb(0xFFFFC97AL)),
        Colour("violet", "Violet", argb(0xFF2F1160L), argb(0xFFE2C4FFL)),
        Colour("paper", "Paper", argb(0xFFF3F5FAL), argb(0xFF16213AL)),
        Colour("slate", "Slate", argb(0xFF2A2F3AL), argb(0xFFAFC4E0L)),
    )

    private val FORM_BY_ID = FORMS.filter { it.id != null }.associateBy { it.id!! }
    private val COLOUR_BY_ID = COLOURS.filter { it.id != null }.associateBy { it.id!! }

    /** A saved look. Both halves are optional, and absent means "unchanged". */
    data class Look(val form: String?, val colour: String?) {
        val isDefault: Boolean get() = form == null && colour == null

        /** The stored form, or null for "follow the normal setting". */
        fun formOrNull(): String? = FORM_BY_ID[form]?.id

        /** The palette to paint with, or null to keep the app's own colours. */
        fun colourOrNull(): Colour? = COLOUR_BY_ID[colour]

        fun summary(): String {
            val f = FORM_BY_ID[form]?.label ?: "OEA's shape"
            val c = COLOUR_BY_ID[colour]?.label ?: "its own colours"
            return "$f, $c"
        }

        /** The stored form. Empty halves collapse, so `"|"`, `""` and null are all
         *  the default look rather than four different spells of it. */
        fun encode(): String? = if (isDefault) null else "${form ?: ""}|${colour ?: ""}"

        companion object {
            val DEFAULT = Look(null, null)
        }
    }

    /**
     * Reads a stored look. Anything unreadable — a hand-edited preference, a
     * palette removed in a later version — degrades to the default look rather
     * than to a blank icon, because a wrong-but-visible icon beats a hole.
     */
    fun decode(raw: String?): Look {
        if (raw.isNullOrBlank()) return Look.DEFAULT
        val parts = raw.split('|', limit = 2)
        val form = parts.getOrNull(0)?.takeIf { it.isNotBlank() }?.let { FORM_BY_ID[it]?.id }
        val colour = parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { COLOUR_BY_ID[it]?.id }
        return Look(form, colour)
    }

    /** The form OEA should draw for [look], falling back to the global setting. */
    fun shapeFor(look: Look, globalShape: String): String = look.formOrNull() ?: globalShape

    /**
     * The form and colour the picker shows as selected, resolved against what is
     * actually drawn, so the UI never claims a look the renderer would ignore.
     */
    fun effective(look: Look, globalShape: String): Look =
        Look(shapeFor(look, globalShape), look.colourOrNull()?.id)
}
