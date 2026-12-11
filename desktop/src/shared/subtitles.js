(function attachOeaSubtitles(root, factory) {
  const subtitles = factory();
  if (typeof module === 'object' && module.exports) module.exports = subtitles;
  if (root) root.OeaSubtitles = subtitles;
})(typeof globalThis !== 'undefined' ? globalThis : this, function createOeaSubtitles() {
  // The video formats a film arrives in. A subtitle carries one of these names
  // after its own extension, and the film's is dropped to make the pair obvious.
  const VIDEO_EXTENSIONS = new Set([
    'mp4', 'm4v', 'mkv', 'webm', 'avi', 'mov', 'wmv', 'flv', 'mpg', 'mpeg', 'ts', 'm2ts', '3gp', 'ogv',
  ]);

  const SUBTITLE_EXTENSIONS = new Set(['srt', 'vtt', 'ass', 'ssa']);

  // Two-letter and three-letter language tags, the way subtitle files spell them:
  // Movie.fr.srt, Movie.eng.srt, Movie.pt-BR.srt.
  const LANGUAGE_TAGS = new Set([
    'en', 'eng', 'fr', 'fre', 'fra', 'es', 'spa', 'de', 'ger', 'deu', 'it', 'ita', 'pt', 'por', 'nl', 'dut',
    'nld', 'ru', 'rus', 'ar', 'ara', 'tr', 'tur', 'pl', 'pol', 'sv', 'swe', 'no', 'nor', 'da', 'dan', 'fi',
    'fin', 'el', 'gre', 'ell', 'he', 'heb', 'hi', 'hin', 'ta', 'tam', 'te', 'tel', 'yo', 'yor', 'ig', 'ibo',
    'ha', 'hau', 'sw', 'swa', 'zu', 'zul', 'af', 'afr', 'cs', 'cze', 'ces', 'sk', 'slo', 'slk', 'hu', 'hun',
    'ro', 'rum', 'ron', 'uk', 'ukr', 'vi', 'vie', 'th', 'tha', 'id', 'ind', 'ms', 'may', 'msa', 'ja', 'jpn',
    'ko', 'kor', 'zh', 'chi', 'zho', 'fa', 'per', 'fas', 'ur', 'urd', 'bn', 'ben', 'tl', 'fil',
  ]);

  // Words that describe a subtitle rather than a language: they are skipped when
  // reading the language off the end of a name.
  const NOISE = new Set([
    'sub', 'subs', 'subtitle', 'subtitles', 'caption', 'captions', 'default', 'full', 'forced', 'foreign',
    'sdh', 'cc', 'hoh', 'und', 'unknown', 'multi', 'multisub', 'hdr', 'web', 'bluray', 'bdrip', 'webrip',
  ]);

  function extensionOf(name) {
    const index = String(name).lastIndexOf('.');
    return index > 0 ? String(name).slice(index + 1).toLocaleLowerCase() : '';
  }

  /** The name without its extension: `Movie (2024).fr.srt` → `Movie (2024).fr`. */
  function stemOf(name) {
    const base = String(name).split(/[\\/]/u).pop() || '';
    const index = base.lastIndexOf('.');
    return index > 0 ? base.slice(0, index) : base;
  }

  /** The name a film and a subtitle share: `Movie (2024).mkv` → `Movie (2024)`. */
  function filmStemOf(name) {
    const base = stemOf(name);
    const index = base.lastIndexOf('.');
    if (index > 0 && LANGUAGE_TAGS.has(base.slice(index + 1).toLocaleLowerCase())) return base.slice(0, index);
    return base;
  }

  function normalize(value) {
    return String(value ?? '')
      .toLocaleLowerCase()
      .replace(/[._-]+/gu, ' ')
      .replace(/\s+/gu, ' ')
      .trim();
  }

  /**
   * The language a subtitle's name claims, or '' when it claims none.
   *
   * Read from the end, the way releases write it: `Movie (2024).fr.srt` is French,
   * `Movie.eng.forced.srt` is English and forced, `Movie.srt` claims nothing. A
   * name that says nothing is not guessed at — an invented language is worse than
   * an honest "not named".
   */
  function languageOf(name) {
    // Not split on `-`: `pt-BR` and `en-US` are one language with a region, and
    // splitting them left a bare `BR` that matched nothing and lost the language.
    const parts = stemOf(name).split(/[.[\](){} _]+/u).filter(Boolean).reverse();
    let skipped = 0;
    for (const part of parts) {
      const token = String(part).toLocaleLowerCase();
      if (/^\d+$/u.test(token) || NOISE.has(token)) {
        skipped += 1;
        // More than two noise words after the language is a description, not a
        // language: `Movie.1080p.BluRay.x264.srt` names no language at all.
        if (skipped > 2) return '';
        continue;
      }
      const base = token.split('-')[0];
      if (LANGUAGE_TAGS.has(token)) return token;
      if (LANGUAGE_TAGS.has(base)) return base;
      return '';
    }
    return '';
  }

  function isSubtitle(name) {
    return SUBTITLE_EXTENSIONS.has(extensionOf(name));
  }

  function isFilm(name) {
    return VIDEO_EXTENSIONS.has(extensionOf(name));
  }

  /**
   * Pairs each film with the subtitles that belong to it.
   *
   * The rule is the one every player uses: the subtitle's name starts with the
   * film's name, followed by something — a separator and a language, `.forced`, or
   * nothing at all. `Movie (2024) Trailer.srt` belongs to no film in the folder and
   * is left unattached rather than handed to whichever film is nearest.
   *
   * Films carry [path], subtitles carry [path]; the folder is only for display.
   */
  function pair(films, subtitles) {
    const byFilm = new Map();
    for (const film of films) {
      byFilm.set(film.path, { film, subtitles: [] });
    }
    const unattached = [];
    for (const subtitle of subtitles) {
      const name = (subtitle.path || subtitle.name || '').split(/[\\/]/u).pop() || '';
      const wanted = normalize(filmStemOf(name));
      let matched = null;
      for (const [filmPath, entry] of byFilm) {
        const filmName = (filmPath || '').split(/[\\/]/u).pop() || '';
        const filmBase = normalize(filmStemOf(filmName));
        if (!filmBase) continue;
        if (wanted === filmBase || wanted.startsWith(`${filmBase} `)) {
          // The longest film name wins, so a saga's first film does not collect
          // the subtitles of every sequel in the folder.
          if (!matched || filmBase.length > matched.length) matched = { filmPath, length: filmBase.length };
        }
      }
      if (matched) byFilm.get(matched.filmPath).subtitles.push(subtitle);
      else unattached.push(subtitle);
    }
    const paired = [...byFilm.values()].map((entry) => ({
      ...entry,
      subtitles: entry.subtitles.sort((left, right) => {
        const leftLanguage = languageOf(left.path || left.name || '');
        const rightLanguage = languageOf(right.path || right.name || '');
        return leftLanguage.localeCompare(rightLanguage) || String(left.path).localeCompare(String(right.path));
      }),
    }));
    return { films: paired, unattached };
  }

  return Object.freeze({
    filmStemOf,
    isFilm,
    isSubtitle,
    languageOf,
    normalize,
    pair,
    stemOf,
  });
});
