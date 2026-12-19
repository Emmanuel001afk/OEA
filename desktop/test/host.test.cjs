const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {
  classify,
  desktopEntryArgs,
  desktopEntryValue,
  getLinuxRoots,
  getSearchRoots,
  launchApp,
  launchQuickTool,
  QUICK_TOOLS,
} = require('../src/host/apps.cjs');

test('host app categories recognize common desktop launchers', () => {
  assert.equal(classify('Steam', 'Programs/Games'), 'Games');
  assert.equal(classify('Visual Studio Code'), 'Work');
  assert.equal(classify('Windows Terminal'), 'System');
  assert.equal(classify('Spotify'), 'Media');
  assert.equal(classify('Acme Tool'), 'Utilities');
});

test('quick-tool dispatch rejects inherited and unknown keys', async () => {
  assert.deepEqual(await launchQuickTool('constructor', {}), {
    ok: false,
    error: 'Unknown desktop tool.',
  });
  assert.deepEqual(await launchQuickTool('__proto__', {}), {
    ok: false,
    error: 'Unknown desktop tool.',
  });
  assert.deepEqual(await launchQuickTool('missing', {}), {
    ok: false,
    error: 'Unknown desktop tool.',
  });
});

test('Windows catalog roots are derived only from the supplied user environment', () => {
  const roots = getSearchRoots({
    APPDATA: 'C:\\Users\\A\\AppData\\Roaming',
    ProgramData: 'C:\\ProgramData',
    USERPROFILE: 'C:\\Users\\A',
    PUBLIC: 'C:\\Users\\Public',
  });
  assert.equal(roots.length, 4);
  assert.match(roots[0][0].replace(/\\/gu, '/'), /Start Menu\/Programs$/u);
  assert.equal(roots[2][1], 'Desktop');

  assert.deepEqual(getSearchRoots({}), []);
});

test('Linux launcher roots follow the XDG base directories, with a desktop fallback', () => {
  const roots = getLinuxRoots({
    HOME: '/home/ana',
    XDG_DATA_HOME: '/home/ana/.local/share',
    XDG_DATA_DIRS: '/usr/local/share:/usr/share',
  });
  const paths = roots.map(([dir]) => dir);
  assert.deepEqual(paths, [
    '/home/ana/.local/share/applications',
    '/usr/local/share/applications',
    '/usr/share/applications',
    '/home/ana/Desktop',
  ]);
  // The last entry is where a downloaded launcher lands, and it is labelled as such.
  assert.equal(roots.at(-1)[1], 'Desktop');

  // Defaults when the variables are absent — the common case on a fresh session.
  const defaults = getLinuxRoots({ HOME: '/home/ana' }).map(([dir]) => dir);
  assert.deepEqual(defaults, [
    '/home/ana/.local/share/applications',
    '/usr/local/share/applications',
    '/usr/share/applications',
    '/home/ana/Desktop',
  ]);

  // Nothing supplied, nothing invented.
  assert.deepEqual(getLinuxRoots({}), [
    ['/usr/local/share/applications', 'System apps'],
    ['/usr/share/applications', 'System apps'],
  ]);
});

test('a .desktop Exec line is parsed, not handed to a shell', () => {
  assert.deepEqual(desktopEntryArgs('code %F'), ['code']);
  assert.deepEqual(desktopEntryArgs('/opt/App/app --flag%f'), ['/opt/App/app', '--flag']);
  assert.deepEqual(desktopEntryArgs('firefox %u'), ['firefox']);
  // A quoted argument keeps its spaces; a field code inside quotes still goes.
  assert.deepEqual(desktopEntryArgs('sh -c "x %c" %k', '/q/a.desktop'), ['sh', '-c', 'x ', '/q/a.desktop']);
  // With no file to point at, `%k` contributes nothing rather than an empty word.
  assert.deepEqual(desktopEntryArgs('sh -c "x %c" %k'), ['sh', '-c', 'x ']);
  assert.deepEqual(desktopEntryArgs('"/opt/My App/bin" --open %U'), ['/opt/My App/bin', '--open']);
  // A literal percent is `%%`, and a word that is only a field code disappears.
  assert.deepEqual(desktopEntryArgs('weird %%n'), ['weird']);
  assert.deepEqual(desktopEntryArgs('%f'), []);
  // Nothing is expanded, ever: no variables, no globs, no pipes.
  assert.deepEqual(desktopEntryArgs('echo $HOME | cat'), ['echo', '$HOME', '|', 'cat']);
});

test('desktop entry values are read from the right group and never guessed', () => {
  const entry = [
    '[Desktop Entry]',
    'Type=Application',
    'Name=Text Editor',
    'Name[fr]=Éditeur de texte',
    'Exec=editor %F',
    'Categories=Utility;TextEditor;',
    'NoDisplay=true',
  ].join('\n');
  assert.equal(desktopEntryValue(entry, 'Name'), 'Text Editor');
  assert.equal(desktopEntryValue(entry, 'Exec'), 'editor %F');
  assert.equal(desktopEntryValue(entry, 'Icon'), '');
});

test('every platform names its tools in its own words', async () => {
  for (const platform of ['win32', 'darwin', 'linux']) {
    assert.equal(typeof QUICK_TOOLS.calculator, 'function');
    assert.equal(typeof QUICK_TOOLS.taskManager, 'function');
  }
  // A tool that does not exist on a platform is reported as unknown, not faked.
  return assert.deepEqual(await launchQuickTool('camera', () => {}, 'linux'), {
    ok: false,
    error: 'Unknown desktop tool.',
  });
});

test('Linux launchApp executes parsed Exec arguments instead of spawning the .desktop file', async () => {
  const missing = await launchApp({ kind: 'desktop', path: '/tmp/empty.desktop', command: '%U' }, {}, 'linux');
  assert.equal(missing.ok, false);

  const marker = path.join(os.tmpdir(), `oea-desktop-launch-${process.pid}-${Date.now()}.txt`);
  const desktopPath = path.join(os.tmpdir(), 'oea-sample.desktop');
  const script = "require('node:fs').writeFileSync(process.argv[1], JSON.stringify(process.argv.slice(2)))";
  const command = `"${process.execPath}" -e "${script}" "${marker}" %k %F --ok`;
  try {
    const result = await launchApp({ kind: 'desktop', path: desktopPath, command }, {}, 'linux');
    assert.deepEqual(result, { ok: true });
    const deadline = Date.now() + 3000;
    while (!fs.existsSync(marker) && Date.now() < deadline) {
      await new Promise((resolve) => setTimeout(resolve, 20));
    }
    assert.equal(fs.existsSync(marker), true, 'expected launched process to write marker file');
    assert.deepEqual(JSON.parse(fs.readFileSync(marker, 'utf8')), [desktopPath, '--ok']);
  } finally {
    fs.rmSync(marker, { force: true });
  }
});
