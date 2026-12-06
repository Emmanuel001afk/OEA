## What was wrong

Two screens the user compared against real apps, and both lost on sight.

**Files** opened on an explanation and an "Add a folder" button, and showed
nothing until a folder had been granted. Files by Google and the phone's own
manager both open on a search box, a storage bar, and a grid of categories with
the size of each one. OEA had none of the three.

**Security** was four equally weighted buttons and a report that was one long
string. AVG opens on a single scan button with the last-scan time printed under
it, offers an automatic scan with the hour stated as a sentence, and gives every
finding an action.

## Files

- `OeaFileCategory` — which category a file belongs to. **Type first, folder
  second**: a photo downloaded into `Download` is an image, and an APK is an
  installer wherever it landed. `Download` is the folder for files with no type.
- `OeaFileIndex` — walks the granted roots **once**, bounded at 20 000 entries
  and 6 levels, caches the result, and reports its age, whether it was cut short,
  and how many grants it could not read. Sizes are never walked on the render path.
- `OeaFilesBrowse` — the page: search field, one storage bar per volume with
  used / free and a near-full warning, a 2-column category grid with sizes and
  counts, and Locations.
- Images, Videos and Audio come from the system media index, which the launcher
  already holds `READ_MEDIA_*` for — so **three tiles are real on a fresh install
  with no grant at all**. The tab subscribes on open and disposes on detach.
- A category with no readable source says *why* ("Add a folder to count these")
  instead of showing `0 B`. Zero and "could not look" are different statements.
- Search searches the whole index and the media library, not the folder in view.

## Security

- **Scan now** is the one dominant action. It runs both engines — the hash pass,
  which needs an imported list, and the code read, which needs nothing — and
  reports apps read, files hashed, findings, duration and unreadable count in
  AVG's summary shape.
- **Automatic scan** is now real: a preference *and* an armed
  `setInexactRepeating` alarm, the schedule written as "Daily at 03:00 · next in
  20 h", the system time picker, a `BroadcastReceiver`, and a boot /
  package-replaced receiver that re-arms. A run that fails writes a record rather
  than leaving a silent gap in the history.
- A finished scan opens a **findings screen**: each package the report names is a
  row that opens its own Settings page, where Android offers uninstall. A package
  that has since been removed is shown as history, not as current state.

## Tests

- `OeaFileCategoryTest` — 10 cases covering type-before-folder, mime fallback,
  fonts, and the download-folder test not being fooled by `MyDownloads`.
- `OeaFileIndexTest` — totals, `-1` sizes not shrinking a sum, search by name and
  by folder, and "built but empty" staying distinguishable from "never built".
- `OeaScanScheduleTest` — a passed time rolls to tomorrow, arming for the current
  minute does not fire immediately, every hour lands within 24 h.

Category rules were also cross-checked against `OeaFileKinds`' own extension
tables (19/19) before CI. That check caught a real bug: `looksLikeDownloadFolder`
was testing for a leading `/` and returned false for the bare folder name the
browser actually passes.

Workflow gained 24 verification greps; each was executed against the tree before
pushing.
