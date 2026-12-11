const test = require('node:test');
const assert = require('node:assert/strict');
const { filmStemOf, isFilm, isSubtitle, languageOf, pair } = require('../src/shared/subtitles.js');

test('a subtitle is recognised in the formats desktop players read', () => {
  for (const name of ['Movie.srt', 'Movie.VTT', 'Movie.ass', 'Movie.ssa']) {
    assert.equal(isSubtitle(name), true, name);
  }
  assert.equal(isSubtitle('Movie.mkv'), false);
  assert.equal(isFilm('Movie.MKV'), true);
  assert.equal(isFilm('Movie.srt'), false);
});

test('the language is read off the end of the name, and only when it is one', () => {
  assert.equal(languageOf('Movie (2024).fr.srt'), 'fr');
  assert.equal(languageOf('Movie (2024).eng.srt'), 'eng');
  assert.equal(languageOf('Movie.pt-BR.srt'), 'pt');
  // A release's noise is not a language, and a name that says nothing says so.
  assert.equal(languageOf('Movie.1080p.BluRay.x264.srt'), '');
  assert.equal(languageOf('Movie.srt'), '');
  // A description after the language does not hide it.
  assert.equal(languageOf('Movie.fr.forced.srt'), 'fr');
  assert.equal(languageOf('Movie.en.sdh.srt'), 'en');
});

test('a film and its subtitles are paired by the name they share', () => {
  const films = [
    { path: '/films/Movie (2024).mkv' },
    { path: '/films/Movie (2024) Trailer.mp4' },
    { path: '/films/Other Film.avi' },
  ];
  const subtitles = [
    { path: '/films/Movie (2024).fr.srt' },
    { path: '/films/Movie (2024).en.srt' },
    { path: '/films/Other Film.srt' },
    { path: '/films/Wrong Film.srt' },
  ];
  const result = pair(films, subtitles);
  const byFilm = new Map(result.films.map((entry) => [entry.film.path, entry.subtitles.map((s) => s.path)]));

  // The trailer shares the film's name and is a different film, so its subtitles
  // are not handed to the trailer, and the trailer has none.
  assert.deepEqual(byFilm.get('/films/Movie (2024) Trailer.mp4'), []);
  assert.deepEqual(byFilm.get('/films/Movie (2024).mkv'), [
    '/films/Movie (2024).en.srt',
    '/films/Movie (2024).fr.srt',
  ]);
  assert.deepEqual(byFilm.get('/films/Other Film.avi'), ['/films/Other Film.srt']);
  // A subtitle naming no film in the folder is reported, not dropped silently.
  assert.deepEqual(result.unattached.map((s) => s.path), ['/films/Wrong Film.srt']);
});

test('the longest matching film name wins', () => {
  // A folder holding a first film and its sequel: the sequel's subtitles must not
  // be collected by the shorter name.
  const result = pair(
    [{ path: '/films/Dune.mkv' }, { path: '/films/Dune Part Two.mkv' }],
    [{ path: '/films/Dune Part Two.fr.srt' }, { path: '/films/Dune.fr.srt' }],
  );
  const byFilm = new Map(result.films.map((entry) => [entry.film.path, entry.subtitles.map((s) => s.path)]));
  assert.deepEqual(byFilm.get('/films/Dune Part Two.mkv'), ['/films/Dune Part Two.fr.srt']);
  assert.deepEqual(byFilm.get('/films/Dune.mkv'), ['/films/Dune.fr.srt']);
});

test('a film name keeps the words that look like extensions', () => {
  assert.equal(filmStemOf('Mr. Nobody.mkv'), 'Mr. Nobody');
  assert.equal(filmStemOf('Movie (2024).fr.srt'), 'Movie (2024)');
  assert.equal(filmStemOf('/a/b/Movie.mkv'), 'Movie');
});
