package com.oea.launcher.miniapps

import java.text.Normalizer
import java.util.Locale

/**
 * The languages VIP can put under a picture, and how it recognises them.
 *
 * A subtitle file almost never says what language it is: SubRip has no header for
 * it and WebVTT's is optional. What files *do* carry is their name — every
 * subtitle site and every downloader writes `Movie.en.srt`, `Movie.English.srt`,
 * `Movie.pt-BR.srt` or `Movie.eng.forced.srt` — so the name is where the answer
 * has to come from, with two fallbacks for the files that carry nothing: a
 * genuinely distinctive writing system, and, last, "unknown". Arabic script
 * cannot separate Arabic, Persian, Urdu or Pashto; Cyrillic cannot distinguish
 * Russian, Ukrainian or Bulgarian, so choosing one from script alone is a guess.
 *
 * The boundaries are deliberate:
 *  * [scriptOf] examines the writing system but only names a language when the
 *    text provides enough evidence. Shared scripts return null instead of
 *    silently selecting the wrong preference or translation source.
 *  * Latin is English, Yoruba, French and dozens more. Its letters alone cannot
 *    name a language, and VIP says "unknown" rather than guessing.
 *  * [resolve] handles the codes and names people write in filenames — ISO
 *    639-1, the two 639-2 codes, BCP-47 regions, and the English/native names.
 */
object OeaSubtitleLanguages {

    /**
     * One language. [tag] is the BCP-47 code VIP stores, normalised to lower
     * case; [english] and [native] are what the picker shows.
     */
    class Language internal constructor(
        val tag: String,
        val english: String,
        val native: String,
        val aliases: List<String> = emptyList(),
        val rightToLeft: Boolean = false
    ) {
        /** The two-letter part — what a `EN` badge and a filename suffix use. */
        val primary: String get() = tag.substringBefore('-')

        /** The badge the subtitle pill and the track rows carry. */
        val badge: String get() = primary.uppercase(Locale.ROOT)

        /**
         * "Français · French"; a language whose two names are the same word is
         * printed once. Accents count as a difference: "Yorùbá · Yoruba" is how a
         * reader of it should see it.
         */
        val label: String
            get() = if (native.equals(english, ignoreCase = true)) english else "$native · $english"

        /**
         * Chinese, Japanese and Korean are drawn wider per character than Latin
         * text at the same point size, so the player gives them a little more.
         */
        val wideGlyphs: Boolean
            get() = tag.startsWith("zh") || tag == "yue" || tag == "nan" || tag == "hak" ||
                tag == "wuu" || tag == "ja" || tag == "ko"

        override fun toString(): String = tag

        override fun equals(other: Any?): Boolean = other is Language && other.tag == tag

        override fun hashCode(): Int = tag.hashCode()
    }

    // ------------------------------------------------------------- the catalogue

    /**
     * Languages offered in the picker. It is not the full ISO register: it is the
     * set of languages subtitle files actually ship in, plus every language OEA's
     * own copy is written in, so a Yoruba or Hausa track is a first-class choice
     * and not an "other".
     */
    private val CATALOGUE: List<Language> = listOf(
        Language("aa", "Afar", "Afar", listOf("aar")),
        Language("ab", "Abkhaz", "Аҧсуа", listOf("abk")),
        Language("ae", "Avestan", "Avesta", listOf("ave")),
        Language("af", "Afrikaans", "Afrikaans", listOf("afr")),
        Language("ak", "Akan", "Akan", listOf("aka", "twi")),
        Language("am", "Amharic", "አማርኛ", listOf("amh")),
        Language("an", "Aragonese", "Aragonés", listOf("arg")),
        Language("ar", "Arabic", "العربية", listOf("ara"), rightToLeft = true),
        Language("ary", "Moroccan Arabic", "الدارجة", listOf("ary"), rightToLeft = true),
        Language("arz", "Egyptian Arabic", "مصرى", listOf("arz"), rightToLeft = true),
        Language("as", "Assamese", "অসমীয়া", listOf("asm")),
        Language("ast", "Asturian", "Asturianu", listOf("ast")),
        Language("av", "Avar", "Авар", listOf("ava")),
        Language("ay", "Aymara", "Aymar aru", listOf("aym")),
        Language("az", "Azerbaijani", "Azərbaycanca", listOf("aze")),
        Language("azb", "South Azerbaijani", "تۆرکجه", listOf("azb"), rightToLeft = true),
        Language("ba", "Bashkir", "Башҡортса", listOf("bak")),
        Language("bar", "Bavarian", "Boarisch", listOf("bar")),
        Language("be", "Belarusian", "Беларуская", listOf("bel")),
        Language("bem", "Bemba", "Ichibemba", listOf("bem")),
        Language("bg", "Bulgarian", "Български", listOf("bul")),
        Language("bi", "Bislama", "Bislama", listOf("bis")),
        Language("bm", "Bambara", "Bamanankan", listOf("bam")),
        Language("bn", "Bengali", "বাংলা", listOf("ben")),
        Language("bo", "Tibetan", "བོད་སྐད་", listOf("tib", "bod")),
        Language("br", "Breton", "Brezhoneg", listOf("bre")),
        Language("bs", "Bosnian", "Bosanski", listOf("bos")),
        Language("ca", "Catalan", "Català", listOf("cat")),
        Language("ce", "Chechen", "Нохчийн", listOf("che")),
        Language("ceb", "Cebuano", "Cebuano", listOf("ceb")),
        Language("ch", "Chamorro", "Chamoru", listOf("cha")),
        Language("ckb", "Kurdish (Sorani)", "کوردی", listOf("sorani"), rightToLeft = true),
        Language("co", "Corsican", "Corsu", listOf("cos")),
        Language("cr", "Cree", "ᓀᐦᐃᔭᐍᐏᐣ", listOf("cre")),
        Language("cs", "Czech", "Čeština", listOf("cze", "ces")),
        Language("cu", "Church Slavonic", "Словѣньскъ", listOf("chu")),
        Language("cv", "Chuvash", "Чӑвашла", listOf("chv")),
        Language("cy", "Welsh", "Cymraeg", listOf("wel", "cym")),
        Language("da", "Danish", "Dansk", listOf("dan")),
        Language("de", "German", "Deutsch", listOf("ger", "deu")),
        Language("dv", "Dhivehi", "ދިވެހި", listOf("div"), rightToLeft = true),
        Language("dz", "Dzongkha", "རྫོང་ཁ", listOf("dzo")),
        Language("ee", "Ewe", "Eʋegbe", listOf("ewe")),
        Language("el", "Greek", "Ελληνικά", listOf("gre", "ell")),
        Language("en", "English", "English", listOf("eng")),
        Language("eo", "Esperanto", "Esperanto", listOf("epo")),
        Language("es", "Spanish", "Español", listOf("spa")),
        Language("et", "Estonian", "Eesti", listOf("est")),
        Language("eu", "Basque", "Euskara", listOf("baq", "eus")),
        Language("fa", "Persian", "فارسی", listOf("per", "fas"), rightToLeft = true),
        Language("ff", "Fula", "Fulfulde", listOf("ful")),
        Language("fi", "Finnish", "Suomi", listOf("fin")),
        Language("fil", "Filipino", "Filipino", listOf("tl", "tgl")),
        Language("fj", "Fijian", "Vosa Vakaviti", listOf("fij")),
        Language("fo", "Faroese", "Føroyskt", listOf("fao")),
        Language("fr", "French", "Français", listOf("fre", "fra")),
        Language("fy", "Western Frisian", "Frysk", listOf("fry")),
        Language("ga", "Irish", "Gaeilge", listOf("gle")),
        Language("gd", "Scottish Gaelic", "Gàidhlig", listOf("gla")),
        Language("gl", "Galician", "Galego", listOf("glg")),
        Language("gn", "Guarani", "Avañe'ẽ", listOf("grn")),
        Language("gsw", "Swiss German", "Schwyzerdütsch", listOf("gsw")),
        Language("gu", "Gujarati", "ગુજરાતી", listOf("guj")),
        Language("gv", "Manx", "Gaelg", listOf("glv")),
        Language("ha", "Hausa", "Hausa", listOf("hau")),
        Language("hak", "Hakka", "客家話", listOf("hak")),
        Language("haw", "Hawaiian", "ʻŌlelo Hawaiʻi", listOf("haw")),
        Language("he", "Hebrew", "עברית", listOf("heb", "iw"), rightToLeft = true),
        Language("hi", "Hindi", "हिन्दी", listOf("hin")),
        Language("hmn", "Hmong", "Hmoob", listOf("hmn")),
        Language("ho", "Hiri Motu", "Hiri Motu", listOf("hmo")),
        Language("hr", "Croatian", "Hrvatski", listOf("hrv")),
        Language("ht", "Haitian Creole", "Kreyòl ayisyen", listOf("hat")),
        Language("hu", "Hungarian", "Magyar", listOf("hun")),
        Language("hy", "Armenian", "Հայերեն", listOf("arm", "hye")),
        Language("hz", "Herero", "Otjiherero", listOf("her")),
        Language("ia", "Interlingua", "Interlingua", listOf("ina")),
        Language("id", "Indonesian", "Bahasa Indonesia", listOf("ind", "in")),
        Language("ie", "Interlingue", "Interlingue", listOf("ile")),
        Language("ig", "Igbo", "Igbo", listOf("ibo")),
        Language("ii", "Sichuan Yi", "ꆈꌠꉙ", listOf("iii")),
        Language("ik", "Inupiaq", "Iñupiaq", listOf("ipk")),
        Language("ilo", "Ilocano", "Ilokano", listOf("ilo")),
        Language("io", "Ido", "Ido", listOf("ido")),
        Language("is", "Icelandic", "Íslenska", listOf("ice", "isl")),
        Language("it", "Italian", "Italiano", listOf("ita")),
        Language("iu", "Inuktitut", "ᐃᓄᒃᑎᑐᑦ", listOf("iku")),
        Language("ja", "Japanese", "日本語", listOf("jpn")),
        Language("jv", "Javanese", "Basa Jawa", listOf("jav", "jw")),
        Language("ka", "Georgian", "ქართული", listOf("geo", "kat")),
        Language("kab", "Kabyle", "Taqbaylit", listOf("kab")),
        Language("kg", "Kongo", "Kikongo", listOf("kon")),
        Language("ki", "Kikuyu", "Gĩkũyũ", listOf("kik")),
        Language("kj", "Kuanyama", "Kuanyama", listOf("kua")),
        Language("kk", "Kazakh", "Қазақша", listOf("kaz")),
        Language("kl", "Kalaallisut", "Kalaallisut", listOf("kal")),
        Language("km", "Khmer", "ខ្មែរ", listOf("khm")),
        Language("kn", "Kannada", "ಕನ್ನಡ", listOf("kan")),
        Language("ko", "Korean", "한국어", listOf("kor")),
        Language("kr", "Kanuri", "Kanuri", listOf("kau")),
        Language("kri", "Krio", "Krio", listOf("kri")),
        Language("ks", "Kashmiri", "کٲشُر", listOf("kas"), rightToLeft = true),
        Language("ku", "Kurdish", "Kurdî", listOf("kur")),
        Language("kv", "Komi", "Коми", listOf("kom")),
        Language("kw", "Cornish", "Kernewek", listOf("cor")),
        Language("ky", "Kyrgyz", "Кыргызча", listOf("kir")),
        Language("la", "Latin", "Latina", listOf("lat")),
        Language("lb", "Luxembourgish", "Lëtzebuergesch", listOf("ltz")),
        Language("lg", "Luganda", "Luganda", listOf("lug")),
        Language("li", "Limburgish", "Limburgs", listOf("lim")),
        Language("ln", "Lingala", "Lingála", listOf("lin")),
        Language("lo", "Lao", "ລາວ", listOf("lao")),
        Language("lt", "Lithuanian", "Lietuvių", listOf("lit")),
        Language("lu", "Luba-Katanga", "Kiluba", listOf("lub")),
        Language("lv", "Latvian", "Latviešu", listOf("lav")),
        Language("mg", "Malagasy", "Malagasy", listOf("mlg")),
        Language("mh", "Marshallese", "Kajin M̧ajeļ", listOf("mah")),
        Language("mi", "Māori", "Te Reo Māori", listOf("mao", "mri")),
        Language("mk", "Macedonian", "Македонски", listOf("mac", "mkd")),
        Language("ml", "Malayalam", "മലയാളം", listOf("mal")),
        Language("mn", "Mongolian", "Монгол", listOf("mon")),
        Language("mr", "Marathi", "मराठी", listOf("mar")),
        Language("ms", "Malay", "Bahasa Melayu", listOf("may", "msa")),
        Language("mt", "Maltese", "Malti", listOf("mlt")),
        Language("my", "Burmese", "မြန်မာ", listOf("bur", "mya")),
        Language("na", "Nauru", "Dorerin Naoero", listOf("nau")),
        Language("nan", "Min Nan", "閩南語", listOf("nan")),
        Language("nap", "Neapolitan", "Napulitano", listOf("nap")),
        Language("nb", "Norwegian", "Norsk", listOf("nor", "no", "nn")),
        Language("nd", "Northern Ndebele", "isiNdebele", listOf("nde")),
        Language("nds", "Low German", "Plattdüütsch", listOf("nds")),
        Language("ne", "Nepali", "नेपाली", listOf("nep")),
        Language("ng", "Ndonga", "Owambo", listOf("ndo")),
        Language("nl", "Dutch", "Nederlands", listOf("dut", "nld")),
        Language("nr", "South Ndebele", "isiNdebele seSewula", listOf("nbl")),
        Language("nso", "Northern Sotho", "Sesotho sa Leboa", listOf("nso")),
        Language("nv", "Navajo", "Diné bizaad", listOf("nav")),
        Language("ny", "Chichewa", "Chichewa", listOf("nya")),
        Language("nyn", "Nyankole", "Runyankore", listOf("nyn")),
        Language("oc", "Occitan", "Occitan", listOf("oci")),
        Language("oj", "Ojibwe", "Anishinaabemowin", listOf("oji")),
        Language("om", "Oromo", "Afaan Oromoo", listOf("orm")),
        Language("or", "Odia", "ଓଡ଼ିଆ", listOf("ori")),
        Language("os", "Ossetian", "Ирон", listOf("oss")),
        Language("pa", "Punjabi", "ਪੰਜਾਬੀ", listOf("pan")),
        Language("pcm", "Nigerian Pidgin", "Naijá", listOf("pcm")),
        Language("pi", "Pali", "Pāli", listOf("pli")),
        Language("pl", "Polish", "Polski", listOf("pol")),
        Language("prs", "Dari", "دری", listOf("prs"), rightToLeft = true),
        Language("ps", "Pashto", "پښتو", listOf("pus"), rightToLeft = true),
        Language("pt", "Portuguese", "Português", listOf("por")),
        Language("pt-BR", "Brazilian Portuguese", "Português (Brasil)", listOf("pt-br", "ptbr")),
        Language("qu", "Quechua", "Runasimi", listOf("que")),
        Language("rm", "Romansh", "Rumantsch", listOf("roh")),
        Language("rn", "Kirundi", "Ikirundi", listOf("run")),
        Language("ro", "Romanian", "Română", listOf("rum", "ron", "mo")),
        Language("ru", "Russian", "Русский", listOf("rus")),
        Language("rw", "Kinyarwanda", "Ikinyarwanda", listOf("kin")),
        Language("sa", "Sanskrit", "संस्कृतम्", listOf("san")),
        Language("sc", "Sardinian", "Sardu", listOf("srd")),
        Language("scn", "Sicilian", "Sicilianu", listOf("scn")),
        Language("sco", "Scots", "Scots", listOf("sco")),
        Language("sd", "Sindhi", "سنڌي", listOf("snd"), rightToLeft = true),
        Language("se", "Northern Sami", "Davvisámegiella", listOf("sme")),
        Language("sg", "Sango", "Sängö", listOf("sag")),
        Language("si", "Sinhala", "සිංහල", listOf("sin")),
        Language("sk", "Slovak", "Slovenčina", listOf("slo", "slk")),
        Language("sl", "Slovenian", "Slovenščina", listOf("slv")),
        Language("sm", "Samoan", "Gagana Samoa", listOf("smo")),
        Language("sn", "Shona", "chiShona", listOf("sna")),
        Language("so", "Somali", "Soomaali", listOf("som")),
        Language("sq", "Albanian", "Shqip", listOf("alb", "sqi")),
        Language("sr", "Serbian", "Српски", listOf("srp")),
        Language("ss", "Swati", "SiSwati", listOf("ssw")),
        Language("st", "Sesotho", "Sesotho", listOf("sot")),
        Language("su", "Sundanese", "Basa Sunda", listOf("sun")),
        Language("sv", "Swedish", "Svenska", listOf("swe")),
        Language("sw", "Swahili", "Kiswahili", listOf("swa")),
        Language("syr", "Syriac", "ܣܘܪܝܝܐ", listOf("syr"), rightToLeft = true),
        Language("ta", "Tamil", "தமிழ்", listOf("tam")),
        Language("te", "Telugu", "తెలుగు", listOf("tel")),
        Language("tg", "Tajik", "Тоҷикӣ", listOf("tgk")),
        Language("th", "Thai", "ไทย", listOf("tha")),
        Language("ti", "Tigrinya", "ትግርኛ", listOf("tir")),
        Language("tk", "Turkmen", "Türkmençe", listOf("tuk")),
        Language("tn", "Tswana", "Setswana", listOf("tsn")),
        Language("to", "Tongan", "Lea faka-Tonga", listOf("ton")),
        Language("tpi", "Tok Pisin", "Tok Pisin", listOf("tpi")),
        Language("tr", "Turkish", "Türkçe", listOf("tur")),
        Language("ts", "Tsonga", "Xitsonga", listOf("tso")),
        Language("tt", "Tatar", "Татарча", listOf("tat")),
        Language("ty", "Tahitian", "Reo Tahiti", listOf("tah")),
        Language("ug", "Uyghur", "ئۇيغۇرچە", listOf("uig"), rightToLeft = true),
        Language("uk", "Ukrainian", "Українська", listOf("ukr")),
        Language("ur", "Urdu", "اردو", listOf("urd"), rightToLeft = true),
        Language("uz", "Uzbek", "Oʻzbekcha", listOf("uzb")),
        Language("ve", "Venda", "Tshivenda", listOf("ven")),
        Language("vec", "Venetian", "Vèneto", listOf("vec")),
        Language("vi", "Vietnamese", "Tiếng Việt", listOf("vie")),
        Language("vo", "Volapük", "Volapük", listOf("vol")),
        Language("wa", "Walloon", "Walon", listOf("wln")),
        Language("wo", "Wolof", "Wolof", listOf("wol")),
        Language("wuu", "Wu Chinese", "吳語", listOf("wuu")),
        Language("xh", "Xhosa", "isiXhosa", listOf("xho")),
        Language("yi", "Yiddish", "ייִדיש", listOf("yid", "ji"), rightToLeft = true),
        Language("yo", "Yoruba", "Yorùbá", listOf("yor")),
        Language("yue", "Cantonese", "粵語", listOf("yue")),
        Language("za", "Zhuang", "Vahcuengh", listOf("zha")),
        Language("zh-Hans", "Chinese (Simplified)", "简体中文", listOf("zh", "zh-cn", "zh-sg", "chi", "zho")),
        Language("zh-Hant", "Chinese (Traditional)", "繁體中文", listOf("zh-tw", "zh-hk", "zh-mo")),
        Language("zu", "Zulu", "isiZulu", listOf("zul"))
    )

    /** Every language in the picker, alphabetical by its English name. */
    val all: List<Language> = CATALOGUE.sortedWith(compareBy<Language>({ it.english }, { it.tag }))

    private val tagIndex: Map<String, Language> = LinkedHashMap<String, Language>().apply {
        CATALOGUE.forEach { language ->
            // Keys are lower case because every lookup is: a stored "zh-Hant" and
            // a filename's "zh-hant" have to reach the same entry, and "zh-hant"
            // must be Traditional Chinese rather than the "zh" alias's Simplified.
            putIfAbsent(language.tag.lowercase(Locale.ROOT), language)
            language.aliases.forEach { putIfAbsent(it.lowercase(Locale.ROOT), language) }
        }
    }

    private val nameIndex: Map<String, Language> = LinkedHashMap<String, Language>().apply {
        CATALOGUE.forEach { language ->
            putIfAbsent(nameKey(language.english), language)
            putIfAbsent(nameKey(language.native), language)
        }
    }

    /**
     * Legacy and region spellings that have to land on one entry: the old Java
     * codes Android still hands out (`iw`, `in`, `ji`), Chinese regions before
     * they mean a script, and `no`/`nn` which both mean the Norwegian VIP ships.
     */
    private val SPELLINGS: Map<String, String> = mapOf(
        "iw" to "he",
        "in" to "id",
        "ji" to "yi",
        "jw" to "jv",
        "mo" to "ro",
        "no" to "nb",
        "nn" to "nb",
        "zh-cn" to "zh-hans",
        "zh-sg" to "zh-hans",
        "zh-my" to "zh-hans",
        "zh-hans" to "zh-hans",
        "zh-tw" to "zh-hant",
        "zh-hk" to "zh-hant",
        "zh-mo" to "zh-hant",
        "zh-hant" to "zh-hant",
        "pt-pt" to "pt",
        "pt-br" to "pt-br",
        "sr-latn" to "sr",
        "sr-cyrl" to "sr",
        "nb-no" to "nb"
    )

    // ------------------------------------------------------------------ lookups

    /**
     * Turns a code, a region or a name into a language, or null.
     *
     * Accepts `en`, `EN`, `eng`, `en-GB`, `fr-CA`, `fre`, `fra`, `zh-CN`,
     * `iw`, `English`, `Français`, `Yorùbá`, `yoruba`, `brazilian portuguese`.
     */
    fun resolve(raw: String?): Language? {
        val cleaned = clean(raw) ?: return null
        val spelled = SPELLINGS[cleaned]
        if (spelled != null) tagIndex[spelled]?.let { return it }
        tagIndex[cleaned]?.let { return it }
        nameIndex[nameKey(cleaned)]?.let { return it }
        // Chinese is the exception to blindly dropping subtags: the region and
        // script distinguish Traditional from Simplified. Looking up only `zh`
        // first used to label a Traditional-Chinese phone as Simplified.
        val primary = cleaned.substringBefore('-')
        if (primary == "zh") {
            val subtags = cleaned.split('-').drop(1)
            when {
                "hant" in subtags -> tagIndex["zh-hant"]?.let { return it }
                "hans" in subtags -> tagIndex["zh-hans"]?.let { return it }
                subtags.any { it == "tw" || it == "hk" || it == "mo" } ->
                    tagIndex["zh-hant"]?.let { return it }
                subtags.any { it == "cn" || it == "sg" || it == "my" } ->
                    tagIndex["zh-hans"]?.let { return it }
            }
        }
        // Region and script subtags: `fr-CA` is French, `en-US` is English.
        // For languages without a distinct regional entry, the primary subtag is
        // the only thing BCP-47 promises.
        if (primary != cleaned) {
            val base = SPELLINGS[primary]
            if (base != null) tagIndex[base]?.let { return it }
            tagIndex[primary]?.let { return it }
        }
        return null
    }

    /** The language VIP uses when the setting says "the phone's own". */
    fun deviceDefault(): Language? = fromLocale(Locale.getDefault())

    /**
     * Resolves a device locale without throwing away its region or script first:
     * `pt-BR` and `zh-TW` must not collapse to generic Portuguese or Simplified
     * Chinese just because their primary language subtags match.
     */
    fun fromLocale(locale: Locale): Language? =
        resolve(locale.toLanguageTag()) ?: resolve(locale.language)

    /**
     * A catalogue entry by a tag VIP stored. The same lookup as [resolve], so a
     * stored `en-GB` still finds English and an old stored code still works after
     * the catalogue is renamed.
     */
    fun byTag(tag: String?): Language? = resolve(tag)

    /**
     * How well a track language satisfies a preferred language: `0` is an exact
     * tag match, `1` is a same-language fallback where one side is unqualified
     * (for example generic Portuguese for a Brazilian-Portuguese preference),
     * and `2` is no match. Conflicting script variants such as Simplified and
     * Traditional Chinese never fall back to one another.
     */
    fun preferenceRank(
        track: Language?,
        preferred: Language?
    ): Int = when {
        track == null || preferred == null -> 2
        track.tag == preferred.tag -> 0
        track.primary == preferred.primary &&
            (track.tag == track.primary || preferred.tag == preferred.primary) -> 1
        else -> 2
    }

    // ------------------------------------------------------------------- script

    /**
     * A language whose writing system is identifiable in [text], or null when the
     * script is shared by several languages. Script is not language detection:
     * Arabic script can be Arabic, Persian, Urdu or Pashto; Cyrillic can be
     * Russian, Ukrainian, Bulgarian and many more. Naming one of those from the
     * letters alone silently selects the wrong subtitle preference.
     */
    fun scriptOf(text: String): Language? {
        if (text.isBlank()) return null
        val counts = HashMap<String, Int>()
        var letters = 0
        for (ch in text) {
            if (!Character.isLetter(ch)) continue
            val script = scriptOfChar(ch) ?: continue
            letters++
            counts[script] = (counts[script] ?: 0) + 1
        }
        if (letters < 4) return null
        // Japanese is Han plus kana: kana wins, because Han alone cannot say which.
        counts["ja"]?.let { kana ->
            val han = counts["zh-Hans"] ?: 0
            if (kana * 4 >= han) return byTag("ja")
        }
        val ranked = counts.entries.sortedWith(
            compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }
        )
        val best = ranked.firstOrNull() ?: return null
        // A tie between scripts or a script shared by languages is not enough
        // evidence to name a track. Deterministic unknown is better than a guess.
        if (ranked.getOrNull(1)?.value == best.value || best.value * 2 <= letters) return null
        if (best.key in AMBIGUOUS_SCRIPT_TAGS) return null
        return resolve(best.key)
    }

    /** Script groups which cannot, by themselves, name one language reliably. */
    private val AMBIGUOUS_SCRIPT_TAGS = setOf(
        "he", "ar", "syr", "am", "ru", "hi", "bn", "zh-Hans", "bo", "my"
    )

    private fun scriptOfChar(ch: Char): String? {
        val code = ch.code
        return when {
            code in 0x0590..0x05FF || code in 0xFB1D..0xFB4F -> "he"
            code in 0x0600..0x06FF || code in 0x0750..0x077F || code in 0x0870..0x089F ||
                code in 0x08A0..0x08FF || code in 0xFB50..0xFDFF || code in 0xFE70..0xFEFF -> "ar"
            code in 0x0700..0x074F -> "syr"
            code in 0x0780..0x07BF -> "dv"
            code in 0x1200..0x137F -> "am"
            code in 0x0400..0x052F -> "ru"
            code in 0x0370..0x03FF -> "el"
            code in 0x0530..0x058F -> "hy"
            code in 0x10A0..0x10FF -> "ka"
            code in 0x0900..0x097F -> "hi"
            code in 0x0980..0x09FF -> "bn"
            code in 0x0A00..0x0A7F -> "pa"
            code in 0x0A80..0x0AFF -> "gu"
            code in 0x0B80..0x0BFF -> "ta"
            code in 0x0C00..0x0C7F -> "te"
            code in 0x0C80..0x0CFF -> "kn"
            code in 0x0D00..0x0D7F -> "ml"
            code in 0x0D80..0x0DFF -> "si"
            code in 0x0E00..0x0E7F -> "th"
            code in 0x0E80..0x0EFF -> "lo"
            code in 0x0F00..0x0FFF -> "bo"
            code in 0x1000..0x109F -> "my"
            code in 0x1780..0x17FF -> "km"
            code in 0x1100..0x11FF || code in 0x3130..0x318F || code in 0xAC00..0xD7AF -> "ko"
            code in 0x3040..0x30FF -> "ja"
            code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF -> "zh-Hans"
            else -> null
        }
    }

    // -------------------------------------------------------------------- names

    /**
     * Case- and accent-insensitive key: "Yorùbá" and "YORUBA" are one key, so a
     * file called `Movie.yoruba.srt` matches the catalogue entry written in the
     * language's own spelling.
     */
    fun nameKey(value: String): String {
        val folded = Normalizer.normalize(value, Normalizer.Form.NFD)
        val builder = StringBuilder(folded.length)
        for (ch in folded) {
            when {
                ch.code in 0x0300..0x036F -> Unit             // combining accents
                ch.isLetterOrDigit() -> builder.append(ch.lowercaseChar())
            }
        }
        return builder.toString()
    }

    /** Strips quoting and separators, lower-cases, and keeps `-` inside tags. */
    private fun clean(raw: String?): String? {
        val text = raw?.trim() ?: return null
        val value = text.lowercase(Locale.ROOT).replace('_', '-')
        if (value.length > 40) return null
        return value.trim('-', '.', ' ', '[', ']', '(', ')').takeIf { it.isNotBlank() }
    }
}
