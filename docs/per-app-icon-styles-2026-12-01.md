# Per-app icons: form and colour for any app

2026-12-01

## What was asked

Not OEA's own launcher icon. The request was for **other apps' icons** — any app on
Home — to be transformable: different forms, different colours, per app. The
WhatsApp-Premium icon changer was the reference: an identity feature, not a debug
toggle.

An earlier change (PRs #224/#226) built the wrong half of this: a set of ten fixed
identities for OEA's *own* launcher icon, switched through a manifest
`<activity-alias>`. That mechanism cannot restyle another app's icon at all — a
third-party icon is drawn by OEA, not by the phone's launcher — so it answered a
question nobody asked. It is kept (it works, and it is now built from the shared
palette list below) but it is not this feature.

## What exists now

### One look, stored per component

`icons/OeaIconStyles.kt` holds the two axes and nothing else:

- **Forms** — circle, squircle, rounded, teardrop, hexagon, square, leaf, plus
  "follow OEA's icon shape", which is the default.
- **Colours** — ocean, midnight, mono, sunset, forest, ember, violet, paper, slate,
  plus "the app's own colours", which is the default.

A look is stored as one short string, `"circle|sunset"`, against the *component*
(`package/class`), not the package: one app can expose several launcher entries and
OEA's own bundle does. Storage lives in `OeaIconOverrides`, beside the existing
picture and pack overrides, because the two answer one question — how does this app
look on Home — and a reset that cleared one and left the other would be a bug.

### Why "null means unchanged" matters

Every part of a look is optional, and absent means *follow the normal setting*. An
app with no look renders exactly as it did before this existed. An unreadable saved
value — a hand-edited preference, a palette removed in a later version — degrades to
the default look rather than to a blank tile, and a removed palette leaves the rest
of the look applied rather than discarding the whole thing.

### The cache key has to carry the look

`OeaIconController.styleFor(pkg, cls)` folds a component's look into the global
style, and the colour is part of the cache key. Without that, the first app painted
sunset would be served from cache to every later app that shares its shape — a
cache that is correct about size and wrong about identity. This is the one place
where a per-app setting can silently leak between apps, and it is pinned by an
assertion in the workflow.

### How colour is actually applied

A real app icon is multi-coloured, so tinting it does not produce "the blue
version". Colour therefore works exactly like themed icons already did: the icon is
flattened to a silhouette and drawn in the palette's foreground colour over the
palette's field.

- **Adaptive icons with a monochrome layer** (Android 13+): that layer is the
  silhouette, drawn flat. The result is clean.
- **Adaptive icons without one**: the app's own artwork is laid over the field as a
  tinted silhouette at partial alpha, so the shape of the icon survives.
- **Legacy and pack icons**: the same treatment, so one app's palette looks the
  same whichever era its icon is.

Pack and gallery-picture icons keep their own artwork unless a colour has also been
chosen — the colour is the newer, more specific instruction, so it wins.

### Two doors, and a batch action

- Long-press any app on Home → **Change icon** — now also offered for OEA's bundled
  apps and mini-apps, which used to be treated as fixed.
- Settings → Appearance → **Change an app's icon** — the same screen, for an app
  that is not currently on Home.
- Settings → Appearance → **Apply a look to every app** — one form and one palette
  for every app that has not chosen its own. It never overwrites a per-app choice,
  because a bulk action silently undoing hand-picked icons is worse than no bulk
  action.

The picker previews the chosen look in the same tile that shows the current icon,
rendered by the controller's own `previewLook` rather than a second renderer, so the
preview cannot drift from what Home draws.

## Folding in the earlier feature

`OeaAppIconVariants.paletteOf()` now resolves OEA's own identity palettes from
`OeaIconStyles.COLOURS`. There is one definition of "Sunset" in the codebase, so a
palette cannot be corrected in one place and left wrong in the other.

## Verified

- `check-kotlin.py` — 438 sources; `check-vitals.py`; `check-rules.py`.
- `OeaIconStylesTest` (13 cases) plus a Python mirror of the model run against the
  Kotlin source before CI: encodings, degradation, form ids matching what the
  renderer actually draws, palettes that cannot be a solid block.
- The CI step replayed end to end, including the new per-app assertions.

## A checker bug found on the way

`check-kotlin.py` reported a balance error on a valid test file. The cause was its
lexer: a backtick identifier containing an apostrophe (`` `a form alone keeps the
app's own colours` ``) was read as a char literal, which swallowed newlines and the
rest of the file, so the reported line number was wrong too. Backtick identifiers
are now consumed properly, and the fix was checked in both directions — a genuinely
unbalanced file is still caught.
