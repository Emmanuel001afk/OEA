package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The language catalogue, which is the part of VIP's subtitles that has to be
 * right on paper: a bad entry does not crash anything, it quietly puts the
 * German track under a film for a viewer who asked for Yoruba.
 *
 * What is pinned here:
 *  * every way a filename spells a language — `en`, `ENG`, `fre`, `en-GB`,
 *    `zh-CN`, `iw`, `Français`, `Yorùbá` — lands on one entry;
 *  * every entry is reachable by its own tag and by each alias it declares, so
 *    the catalogue cannot contain a language nothing can ever select;
 *  * no two entries claim the same tag, and a language's name is not printed
 *    twice when its native and English spellings agree;
 *  * right-to-left is a property of the language, not a guess;
 *  * script-only fallback names a language only when the writing system is
 *    distinctive, and refuses to guess among languages sharing one.
 */
class OeaSubtitleLanguagesTest {

    @Test fun codesNamesAndRegionsAllLandOnOneLanguage() {
        assertEquals("en", OeaSubtitleLanguages.resolve("EN")?.tag)
        assertEquals("en", OeaSubtitleLanguages.resolve("eng")?.tag)
        assertEquals("en", OeaSubtitleLanguages.resolve("en-GB")?.tag)
        assertEquals("fr", OeaSubtitleLanguages.resolve("fre")?.tag)
        assertEquals("fr", OeaSubtitleLanguages.resolve("fra")?.tag)
        assertEquals("fr", OeaSubtitleLanguages.resolve("fr-CA")?.tag)
        assertEquals("pt", OeaSubtitleLanguages.resolve("pt-PT")?.tag)
        assertEquals("pt-BR", OeaSubtitleLanguages.resolve("pt-br")?.tag)
        // The codes Android still hands out for languages that were renamed.
        assertEquals("he", OeaSubtitleLanguages.resolve("iw")?.tag)
        assertEquals("id", OeaSubtitleLanguages.resolve("in")?.tag)
        assertEquals("yi", OeaSubtitleLanguages.resolve("ji")?.tag)
        assertEquals("nb", OeaSubtitleLanguages.resolve("no")?.tag)
    }

    @Test fun chineseRegionsBecomeScripts() {
        assertEquals("zh-Hans", OeaSubtitleLanguages.resolve("zh")?.tag)
        assertEquals("zh-Hans", OeaSubtitleLanguages.resolve("zh-CN")?.tag)
        assertEquals("zh-Hans", OeaSubtitleLanguages.resolve("zh-SG")?.tag)
        assertEquals("zh-Hant", OeaSubtitleLanguages.resolve("zh-TW")?.tag)
        assertEquals("zh-Hant", OeaSubtitleLanguages.resolve("zh-HK")?.tag)
        // An explicit script subtag is stronger evidence than a customary region.
        assertEquals("zh-Hans", OeaSubtitleLanguages.resolve("zh-Hans-HK")?.tag)
        assertEquals("zh-Hant", OeaSubtitleLanguages.resolve("zh-Hant-CN")?.tag)
    }

    @Test fun aDeviceLocaleKeepsItsRegionAndScriptWhenAvailable() {
        assertEquals("pt-BR", OeaSubtitleLanguages.fromLocale(java.util.Locale.forLanguageTag("pt-BR"))?.tag)
        assertEquals("zh-Hant", OeaSubtitleLanguages.fromLocale(java.util.Locale.forLanguageTag("zh-TW"))?.tag)
        assertEquals("zh-Hant", OeaSubtitleLanguages.fromLocale(java.util.Locale.forLanguageTag("zh-Hant"))?.tag)
        assertEquals("zh-Hans", OeaSubtitleLanguages.fromLocale(java.util.Locale.forLanguageTag("zh-SG"))?.tag)
    }

    @Test fun aGenericLanguageIsAFallbackButConflictingScriptsAreNot() {
        val portuguese = OeaSubtitleLanguages.byTag("pt")!!
        val brazilianPortuguese = OeaSubtitleLanguages.byTag("pt-BR")!!
        val simplified = OeaSubtitleLanguages.byTag("zh-Hans")!!
        val traditional = OeaSubtitleLanguages.byTag("zh-Hant")!!

        assertEquals(0, OeaSubtitleLanguages.preferenceRank(brazilianPortuguese, brazilianPortuguese))
        assertEquals(1, OeaSubtitleLanguages.preferenceRank(portuguese, brazilianPortuguese))
        assertEquals(1, OeaSubtitleLanguages.preferenceRank(brazilianPortuguese, portuguese))
        assertEquals(2, OeaSubtitleLanguages.preferenceRank(simplified, traditional))
        assertEquals(2, OeaSubtitleLanguages.preferenceRank(null, brazilianPortuguese))
        assertEquals(2, OeaSubtitleLanguages.preferenceRank(portuguese, null))
    }

    @Test fun aNameMatchesInItsOwnSpellingOrInEnglish() {
        assertEquals("yo", OeaSubtitleLanguages.resolve("Yorùbá")?.tag)
        assertEquals("yo", OeaSubtitleLanguages.resolve("YORUBA")?.tag)
        assertEquals("fr", OeaSubtitleLanguages.resolve("Français")?.tag)
        assertEquals("de", OeaSubtitleLanguages.resolve("Deutsch")?.tag)
        assertEquals("tr", OeaSubtitleLanguages.resolve("Türkçe")?.tag)
        assertEquals("es", OeaSubtitleLanguages.resolve("spanish")?.tag)
        assertEquals("pt-BR", OeaSubtitleLanguages.resolve("Brazilian Portuguese")?.tag)
        assertEquals("zh-Hans", OeaSubtitleLanguages.resolve("Chinese (Simplified)")?.tag)
    }

    @Test fun aWordThatIsNotALanguageIsNotGuessed() {
        assertNull(OeaSubtitleLanguages.resolve("Klingon"))
        assertNull(OeaSubtitleLanguages.resolve("1080p"))
        assertNull(OeaSubtitleLanguages.resolve("x264"))
        assertNull(OeaSubtitleLanguages.resolve(""))
        assertNull(OeaSubtitleLanguages.resolve(null))
    }

    @Test fun everyEntryIsReachableByItsOwnTagAndItsAliases() {
        OeaSubtitleLanguages.all.forEach { language ->
            assertEquals("tag ${language.tag}", language.tag, OeaSubtitleLanguages.resolve(language.tag)?.tag)
            language.aliases.forEach { alias ->
                assertEquals("alias $alias of ${language.tag}", language.tag, OeaSubtitleLanguages.resolve(alias)?.tag)
            }
        }
    }

    @Test fun noTwoEntriesShareATagOrAName() {
        val tags = OeaSubtitleLanguages.all.map { it.tag }
        assertEquals(tags.size, tags.distinct().size)
        val english = OeaSubtitleLanguages.all.map { it.english }
        assertEquals(english.size, english.distinct().size)
        // Every alias is a code somebody might write in a filename; two languages
        // claiming the same one would make the picker depend on list order.
        val claimed = HashMap<String, String>()
        OeaSubtitleLanguages.all.forEach { language ->
            (language.aliases + language.tag).forEach { code ->
                val owner = claimed.put(code.lowercase(), language.tag)
                if (owner != null) assertEquals("code $code", owner, language.tag)
            }
        }
    }

    @Test fun rightToLeftIsAPropertyOfTheLanguage() {
        assertTrue(OeaSubtitleLanguages.byTag("ar")!!.rightToLeft)
        assertTrue(OeaSubtitleLanguages.byTag("he")!!.rightToLeft)
        assertTrue(OeaSubtitleLanguages.byTag("fa")!!.rightToLeft)
        assertTrue(OeaSubtitleLanguages.byTag("ur")!!.rightToLeft)
        assertTrue(OeaSubtitleLanguages.byTag("ps")!!.rightToLeft)
        assertFalse(OeaSubtitleLanguages.byTag("en")!!.rightToLeft)
        assertFalse(OeaSubtitleLanguages.byTag("yo")!!.rightToLeft)
        assertFalse(OeaSubtitleLanguages.byTag("hi")!!.rightToLeft)
    }

    @Test fun theBadgeIsShortAndTheLabelIsNotRepeated() {
        assertEquals("EN", OeaSubtitleLanguages.byTag("en-GB")!!.badge)
        assertEquals("PT", OeaSubtitleLanguages.byTag("pt-BR")!!.badge)
        assertEquals("ZH", OeaSubtitleLanguages.byTag("zh-Hant")!!.badge)
        assertEquals("English", OeaSubtitleLanguages.byTag("en")!!.label)
        assertEquals("Français · French", OeaSubtitleLanguages.byTag("fr")!!.label)
        assertEquals("Yorùbá · Yoruba", OeaSubtitleLanguages.byTag("yo")!!.label)
    }

    @Test fun cjkIsMarkedForALittleMoreSize() {
        assertTrue(OeaSubtitleLanguages.byTag("ja")!!.wideGlyphs)
        assertTrue(OeaSubtitleLanguages.byTag("ko")!!.wideGlyphs)
        assertTrue(OeaSubtitleLanguages.byTag("zh-Hans")!!.wideGlyphs)
        assertFalse(OeaSubtitleLanguages.byTag("en")!!.wideGlyphs)
        assertFalse(OeaSubtitleLanguages.byTag("ar")!!.wideGlyphs)
    }

    @Test fun sharedScriptsDoNotMasqueradeAsOneOfTheirLanguages() {
        // Arabic script can be Arabic, Persian, Urdu, Pashto and others.
        assertNull(OeaSubtitleLanguages.scriptOf("مرحبا بكم في البيت"))
        assertNull(OeaSubtitleLanguages.scriptOf("فارسی زبان زیبا است"))
        assertNull(OeaSubtitleLanguages.scriptOf("اردو ایک خوبصورت زبان ہے"))
        // Hebrew and Cyrillic are shared too; none of these justify a language tag.
        assertNull(OeaSubtitleLanguages.scriptOf("שלום לכולם"))
        assertNull(OeaSubtitleLanguages.scriptOf("Привет, как дела"))
        assertNull(OeaSubtitleLanguages.scriptOf("नमस्ते दुनिया"))
        assertNull(OeaSubtitleLanguages.scriptOf("你好，世界"))
        assertNull(OeaSubtitleLanguages.scriptOf("བོད་ཡིག་གི་ཚིག"))
    }

    @Test fun distinctiveScriptsStillProvideUsefulFallbacks() {
        assertEquals("el", OeaSubtitleLanguages.scriptOf("Καλημέρα σε όλους")?.tag)
        assertEquals("th", OeaSubtitleLanguages.scriptOf("สวัสดีทุกคน")?.tag)
        assertEquals("ko", OeaSubtitleLanguages.scriptOf("안녕하세요 여러분")?.tag)
        assertEquals("ja", OeaSubtitleLanguages.scriptOf("こんにちは世界")?.tag)
    }

    @Test fun theCatalogueCoversTheWorldRatherThanAShortlist() {
        // Every ISO 639-1 language plus the majors that only have a 639-3 code:
        // a film in Kabyle, Cantonese, Cebuano or Nigerian Pidgin can be named.
        assertTrue("catalogue is only ${OeaSubtitleLanguages.all.size}", OeaSubtitleLanguages.all.size >= 200)
        listOf("pcm", "yue", "ceb", "kab", "haw", "nso", "ti", "ckb", "ilo", "wuu", "scn", "tpi", "syr", "prs", "arz")
            .forEach { tag -> assertEquals(tag, OeaSubtitleLanguages.resolve(tag)?.tag) }
    }

    @Test fun noEntryIsUnreachableAndNoTwoShareATag() {
        val tags = OeaSubtitleLanguages.all.map { it.tag }
        assertEquals(tags.size, tags.toSet().size)
        OeaSubtitleLanguages.all.forEach { language ->
            assertEquals(language.tag, OeaSubtitleLanguages.resolve(language.tag)?.tag)
            language.aliases.forEach { alias ->
                assertEquals(language.tag, OeaSubtitleLanguages.resolve(alias)?.tag)
            }
            // "pt-BR" and "zh-Hans" carry a region or a script subtag; every
            // tag is a language code first.
            assertTrue(language.tag, language.tag.matches(Regex("[a-z]{2,3}(-[A-Za-z]{2,4})*")))
            assertTrue(language.tag, language.label.isNotBlank())
        }
    }

    @Test fun theWorldsScriptsAreRegisteredForWidth() {
        assertTrue(OeaSubtitleLanguages.resolve("yue")?.wideGlyphs == true)
        assertTrue(OeaSubtitleLanguages.resolve("ja")?.wideGlyphs == true)
        assertFalse(OeaSubtitleLanguages.resolve("pcm")?.wideGlyphs == true)
    }

    @Test fun theNewRightToLeftLanguagesReadRightToLeft() {
        assertTrue(OeaSubtitleLanguages.resolve("ks")?.rightToLeft == true)
        assertTrue(OeaSubtitleLanguages.resolve("prs")?.rightToLeft == true)
        assertTrue(OeaSubtitleLanguages.resolve("ary")?.rightToLeft == true)
    }

    @Test fun latinLettersAreNotALanguage() {
        // English, Yoruba, French and eighty others share these letters. Naming
        // one of them would be a guess, and VIP does not guess.
        assertNull(OeaSubtitleLanguages.scriptOf("Hello, this is a line of dialogue"))
        assertNull(OeaSubtitleLanguages.scriptOf("Ẹ kú àárọ̀, ṣé àlàáfíà ni"))
        assertNull(OeaSubtitleLanguages.scriptOf(""))
        assertNull(OeaSubtitleLanguages.scriptOf("1234 5678"))
    }

    @Test fun aSingleStrayCharacterIsNotAWholeScript() {
        assertNull(OeaSubtitleLanguages.scriptOf("ok はい"))
    }
}
