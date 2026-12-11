const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { JSDOM } = require('jsdom');

/*
 * The page, actually run.
 *
 * Reading the renderer as text proves it parses; it does not prove it draws. This
 * loads index.html into a DOM, runs the real search.js, subtitles.js and
 * renderer.js against a stub bridge, and clicks through every page — which is the
 * only cheap way to catch a render function that throws, a page that renders blank,
 * or a film card that forgets to offer its subtitle.
 */

const root = path.join(__dirname, '..');

function makeApp(bridge = {}) {
  const dom = new JSDOM(fs.readFileSync(path.join(root, 'src', 'index.html'), 'utf8'), {
    runScripts: 'outside-only',
    pretendToBeVisual: true,
    url: 'http://localhost/',
  });
  const { window } = dom;
  window.eval(fs.readFileSync(path.join(root, 'src', 'shared', 'search.js'), 'utf8'));
  window.eval(fs.readFileSync(path.join(root, 'src', 'shared', 'subtitles.js'), 'utf8'));
  // No preload in a test: the renderer must fall back to its own preview bridge,
  // which is also what happens if the app is ever opened as a plain page.
  if (bridge) window.oea = bridge;
  window.eval(fs.readFileSync(path.join(root, 'src', 'renderer.js'), 'utf8'));
  return window;
}

function settle(window) {
  return new Promise((resolve) => window.setTimeout(resolve, 0));
}

function clickPage(window, page) {
  const button = window.document.querySelector(`[data-page="${page}"]`);
  assert.ok(button, `no navigation button for '${page}'`);
  button.dispatchEvent(new window.Event('click', { bubbles: true }));
}

test('the window opens on the home page with its content drawn', async (t) => {
  const window = makeApp();
  t.after(() => window.close());
  await settle(window);
  assert.ok(window.document.getElementById('page-content').children.length > 0, 'the home page drew nothing');
  assert.equal(window.document.getElementById('page-title').textContent.length > 0, true);
});

test('every page in the navigation renders without throwing', async (t) => {
  const window = makeApp();
  t.after(() => window.close());
  await settle(window);
  const errors = [];
  window.addEventListener('error', (event) => errors.push(event.message));
  for (const page of ['apps', 'favorites', 'recent', 'vip', 'settings', 'home']) {
    clickPage(window, page);
    await settle(window);
    assert.ok(window.document.getElementById('page-content').children.length > 0, `'${page}' rendered an empty page`);
  }
  assert.deepEqual(errors, []);
});

test('the films page says what it needs before any folder is chosen', async (t) => {
  const window = makeApp();
  t.after(() => window.close());
  await settle(window);
  clickPage(window, 'vip');
  await settle(window);
  const text = window.document.getElementById('page-content').textContent;
  assert.match(text, /Films on this computer/u);
  assert.match(text, /No films here yet|Choose a folder/u);
  // The folder action is offered exactly when it can do something.
  assert.equal(window.document.getElementById('toolbar-action').hidden, false);
});

test('a chosen folder lists each film with its subtitle, and opens the pair', async (t) => {
  const calls = [];
  const bridge = {
    async getBootstrap() {
      return {
        version: '0.1.0',
        host: { os: 'Linux', computer: 'studio', nativeCatalog: true, appCount: 0, warning: '', words: { platform: 'Linux', toolsLabel: 'System tools', catalogReady: 'Applications ready', catalogEmpty: 'No launchers.', sourceOfApps: "this desktop's .desktop launchers" } },
        apps: [],
        preferences: { version: 1, favorites: [], recent: [], accent: 'teal' },
      };
    },
    async refreshApps() { return { apps: [], host: {} }; },
    async getIcon() { return ''; },
    async setAccent() { return {}; },
    async toggleFavorite() { return {}; },
    async launchApp() { return { ok: true }; },
    async launchQuickTool() { return { ok: true }; },
    async chooseFolder() { return { ok: true, folder: '/films' }; },
    async findSubtitles(folder) {
      calls.push(['find', folder]);
      return {
        ok: true,
        films: ['/films/Arrival (2016).mkv', '/films/Dune.mkv'],
        subtitles: ['/films/Arrival (2016).fr.srt', '/films/Arrival (2016).srt', '/films/Dune.en.vtt', '/films/Unrelated.de.srt'],
      };
    },
    async playWithSubtitle(pair) { calls.push(['play', pair]); return { ok: true }; },
  };
  const window = makeApp(bridge);
  t.after(() => window.close());
  await settle(window);
  clickPage(window, 'vip');
  await settle(window);
  window.document.getElementById('toolbar-action').dispatchEvent(new window.Event('click', { bubbles: true }));
  await settle(window);
  await settle(window);

  const text = window.document.getElementById('page-content').textContent;
  assert.match(text, /Arrival \(2016\)\.mkv/u, 'the film is listed');
  assert.match(text, /Dune\.mkv/u);
  assert.match(text, /FR/u, 'the French subtitle reads as French');
  assert.match(text, /1 subtitle file matching no film|matching no film/u, 'the unmatched subtitle is reported, not hidden');
  assert.deepEqual(calls[0], ['find', '/films']);

  const rows = [...window.document.querySelectorAll('.subtitle-row')];
  assert.equal(rows.length, 3, 'three subtitles belong to a film');
  const french = rows.find((row) => /FR/u.test(row.textContent));
  assert.ok(french, 'the French subtitle is offered as a button');
  french.dispatchEvent(new window.Event('click', { bubbles: true }));
  await settle(window);
  const play = calls.find(([kind]) => kind === 'play');
  assert.ok(play, 'clicking a subtitle asks the player to open it');
  assert.equal(play[1].subtitle, '/films/Arrival (2016).fr.srt');
  assert.equal(play[1].video, '/films/Arrival (2016).mkv');
});

test('the copy names the platform the app is actually running on', async (t) => {
  const window = makeApp({
    async getBootstrap() {
      return {
        version: '0.1.0',
        host: { os: 'macOS', computer: 'studio', nativeCatalog: true, appCount: 0, warning: '', words: { platform: 'macOS', toolsLabel: 'System tools', catalogReady: 'Mac apps ready', catalogEmpty: 'No apps.', sourceOfApps: 'the Applications this Mac can open' } },
        apps: [],
        preferences: { version: 1, favorites: [], recent: [], accent: 'teal' },
      };
    },
    async refreshApps() { return { apps: [], host: {} }; },
    async getIcon() { return ''; },
    async setAccent() { return {}; },
    async toggleFavorite() { return {}; },
    async launchApp() { return { ok: true }; },
    async launchQuickTool() { return { ok: true }; },
  });
  t.after(() => window.close());
  await settle(window);
  assert.match(window.document.getElementById('connection-caption').textContent, /Mac apps ready/u);
  clickPage(window, 'settings');
  await settle(window);
  const text = window.document.getElementById('page-content').textContent;
  assert.match(text, /the Applications this Mac can open/u);
  assert.doesNotMatch(text, /Start Menu/u, 'a Mac must not be described with Windows words');
});
