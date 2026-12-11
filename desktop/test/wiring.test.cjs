const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

/*
 * The wiring between the page, its scripts and the main process.
 *
 * A renderer that asks for an element the page does not have throws on load and
 * leaves a blank window — the most expensive kind of mistake here, because the
 * app is packaged before anyone sees it. This checks the joins that only a running
 * window would otherwise catch: every id the renderer looks up exists, every page
 * it can show has a title, every icon it uses is drawn, and every bridge method it
 * calls is exposed by the preload.
 */

const root = path.join(__dirname, '..');
const html = fs.readFileSync(path.join(root, 'src', 'index.html'), 'utf8');
const renderer = fs.readFileSync(path.join(root, 'src', 'renderer.js'), 'utf8');
const preload = fs.readFileSync(path.join(root, 'src', 'preload.cjs'), 'utf8');
const main = fs.readFileSync(path.join(root, 'src', 'main.cjs'), 'utf8');

function idsInHtml() {
  return new Set([...html.matchAll(/id="([^"]+)"/gu)].map((match) => match[1]));
}

test('every element the renderer looks up is on the page', () => {
  const present = idsInHtml();
  // An id the renderer assigns itself at render time is not a page element; those
  // are looked up later, inside a guard, and are a different thing.
  const created = new Set([...renderer.matchAll(/\.id = '([^']+)'/gu)].map((match) => match[1]));
  const wanted = [...renderer.matchAll(/document\.getElementById\('([^']+)'\)/gu)]
    .map((match) => match[1])
    .filter((id) => !created.has(id));
  assert.ok(wanted.length > 8, 'the renderer should be looking up its page elements');
  const missing = wanted.filter((id) => !present.has(id));
  assert.deepEqual(missing, [], `the page is missing: ${missing.join(', ')}`);
});

test('every page in the navigation can be shown', () => {
  const pages = [...html.matchAll(/data-page="([^"]+)"/gu)].map((match) => match[1]);
  assert.ok(pages.includes('vip'), 'the films page is in the navigation');
  for (const page of new Set(pages)) {
    assert.match(renderer, new RegExp(`\\b${page}: \\[`, 'u'), `PAGE_DETAILS has no entry for '${page}'`);
  }
});

test('every icon the page asks for is drawn', () => {
  const used = new Set([
    ...[...html.matchAll(/data-icon="([^"]+)"/gu)].map((match) => match[1]),
    ...[...renderer.matchAll(/iconMarkup\('([^']+)'\)/gu)].map((match) => match[1]),
  ]);
  const defined = new Set([...renderer.matchAll(/^\s{2}(\w+):\s*'<svg/gmu)].map((match) => match[1]));
  const missing = [...used].filter((name) => !defined.has(name));
  assert.deepEqual(missing, [], `no icon drawn for: ${missing.join(', ')}`);
});

test('every bridge method the renderer calls is exposed by the preload', () => {
  const called = new Set([...renderer.matchAll(/\bapi\.(\w+)\(/gu)].map((match) => match[1]));
  const exposed = new Set([...preload.matchAll(/^\s{2}(\w+):/gmu)].map((match) => match[1]));
  const missing = [...called].filter((name) => !exposed.has(name));
  assert.deepEqual(missing, [], `the preload exposes no: ${missing.join(', ')}`);
});

test('every bridge method has a handler in the main process', () => {
  const exposed = new Set([...preload.matchAll(/ipcRenderer\.invoke\('([^']+)'/gu)].map((match) => match[1]));
  const handled = new Set([...main.matchAll(/ipcMain\.handle\('([^']+)'/gu)].map((match) => match[1]));
  const missing = [...exposed].filter((name) => !handled.has(name));
  assert.deepEqual(missing, [], `no main-process handler for: ${missing.join(', ')}`);
});

test('the shared matcher loads before the renderer that uses it', () => {
  const searchAt = html.indexOf('shared/search.js');
  const subtitlesAt = html.indexOf('shared/subtitles.js');
  const rendererAt = html.indexOf('renderer.js');
  assert.ok(searchAt >= 0 && subtitlesAt >= 0, 'both shared scripts are on the page');
  assert.ok(subtitlesAt > searchAt && subtitlesAt < rendererAt, 'shared scripts load before renderer.js');
});
