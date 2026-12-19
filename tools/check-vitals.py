#!/usr/bin/env python3
"""Platform vitals: the guards that keep OEA from hanging a phone.

This is not a style checker. Each rule below corresponds to a defect that was
found by *using* the launcher on a phone and that produced a symptom the user
can name: a Home that does not answer until the phone is restarted, taps that
do nothing for seconds, a battery that drains while the screen is off, a widget
refresh that lands mid-swipe, a phone that reboots slower than it did last
month.

Runs with no JVM and no Android SDK, like the other tools here:

    python3 tools/check-vitals.py

Exit code 0 = every guard holds. 1 = at least one thing came back.

The rules
---------
V1  A BATTERY_CHANGED receiver must act only on a change of state: there has
    to be an early return when the state is unchanged. Android delivers that
    broadcast on *every* battery tick for the life of the process, and a
    manifest receiver handles each one on the main thread. Acting on every
    delivery makes the wake service and the island overlay re-post foreground
    notifications and re-register sensor listeners tens of times a minute while
    the phone sits on a desk.

V2  No synchronous `SharedPreferences.commit()` unless the nearest enclosing
    block is a worker (an executor, a thread, or an explicit io/worker pool).
    `commit()` writes to disk and waits; inside a click handler it *is* the
    dropped frame.

V3  A method that binds or paints Home's surface must not reach the
    PackageManager. Resolving an activity or loading an app label is a binder
    round trip into system_server, and on a cold package cache it is the
    difference between a redraw and a blank page. `peek()`/`request()` exist
    for this.

V4  No `Thread.sleep` unless the nearest enclosing block is a worker that the
    file starts itself. A sleep on a caller's thread is a stall by definition.

V5  No `runBlocking` anywhere in the launcher: blocking a caller to wait on a
    coroutine is V4 with a nicer name.

V6  An `AppWidgetProvider` subclass must not enumerate packages or query a
    content provider. Widget updates run in OEA's own process — on the home
    screen — so this is main-thread work by construction.

V7  A file that watches Settings/AppOps must also release the watcher. A watcher
    that leaks keeps re-reading Settings after its screen is gone, and each read
    wakes system_server.

V8  A file that repeats a `postDelayed(this)` loop must be able to stop it
    (removeCallbacks, or a flag the loop checks).

V9  Every component named in the manifest must resolve to a class in this
    repository. A manifest component with no implementation is a startup fault
    on Android's side, which OEA cannot contain.

V10 No legacy external storage: the app declares scoped-storage permissions, so
    a `File("/sdcard/...")` path in code is dead on every supported phone.

V11 No `Looper.loop()` inside fault handling. Resuming the main loop after a
    main-thread crash looks like a rescue and is the opposite: the unwound
    stack takes ActivityThread's message handling with it, so the process keeps
    draining a queue nothing can serve. Home stays on screen, answers no touch,
    and Android never learns the process is broken, so it never restarts it.
    This is the freeze that only a power cycle clears.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MODULE_ROOTS = ("oea/src/main", "oea-engine/src/main", "oea-games/src/main")

problems: list[str] = []
checks: list[str] = []


def kt_files() -> list[Path]:
    out: list[Path] = []
    for module in MODULE_ROOTS:
        out.extend(sorted((ROOT / module).rglob("*.kt")))
    return out


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore")


def strip_comments_and_strings(src: str) -> str:
    """Blank out comments and string literals so rules cannot fire on prose.

    OEA's sources explain their own bugs in comments ("this used to call
    commit() here"); a guard that reads those would fail on its own
    documentation.
    """
    out = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        if c == "/" and i + 1 < n and src[i + 1] == "/":
            while i < n and src[i] != "\n":
                out.append(" ")
                i += 1
        elif c == "/" and i + 1 < n and src[i + 1] == "*":
            out.append("  ")
            i += 2
            while i + 1 < n and not (src[i] == "*" and src[i + 1] == "/"):
                out.append("\n" if src[i] == "\n" else " ")
                i += 1
            out.append("  ")
            i += 2
        elif src.startswith('"""', i):
            out.append("   ")
            i += 3
            while i + 2 < n and not src.startswith('"""', i):
                out.append("\n" if src[i] == "\n" else " ")
                i += 1
            out.append("   ")
            i += 3
        elif c == '"':
            out.append(" ")
            i += 1
            while i < n and src[i] != '"':
                if src[i] == "\\":
                    out.append("  ")
                    i += 2
                    continue
                out.append("\n" if src[i] == "\n" else " ")
                i += 1
            out.append(" ")
            i += 1
        else:
            out.append(c)
            i += 1
    return "".join(out)


def strip_strings_only(src: str) -> str:
    """Blank string literals but keep comments, byte-for-byte in layout.

    Code rules must not read prose, but the background-thread contract this tool
    checks *is* prose: it lives in the KDoc above the function. Both variants
    preserve length, so an offset found in one is valid in the other.
    """
    out = []
    i, n = 0, len(src)
    while i < n:
        if src.startswith('"""', i):
            out.append("   ")
            i += 3
            while i + 2 < n and not src.startswith('"""', i):
                out.append("\n" if src[i] == "\n" else " ")
                i += 1
            out.append("   ")
            i += 3
        elif src[i] == '"':
            out.append(" ")
            i += 1
            while i < n and src[i] != '"':
                if src[i] == "\\":
                    out.append("  ")
                    i += 2
                    continue
                out.append("\n" if src[i] == "\n" else " ")
                i += 1
            out.append(" ")
            i += 1
        else:
            out.append(src[i])
            i += 1
    return "".join(out)


def line_of(src: str, index: int) -> int:
    return src.count("\n", 0, index) + 1


def rel(path: Path) -> str:
    return str(path.relative_to(ROOT))


def last_blank_line(src: str, before: int) -> int:
    """Offset of the start of the last whitespace-only line before [before]."""
    m = None
    for m in re.finditer(r"\n[ \t]*\n", src[:before]):
        pass
    return m.start() + 1 if m else 0


def enclosing_blocks(src: str, index: int) -> list[tuple[str, str]]:
    """Return enclosures of `index`, innermost first, as (header, body).

    `header` is the text between the previous `{`/`}`/`;` and the `{` that opens
    the block, which for a Kotlin class or function is its declaration line.
    """
    blocks: list[tuple[str, str]] = []
    depth = 0
    i = index
    # A declaration line usually opens its block with the brace on a later line,
    # so the text between the previous `{`/`}`/`;` and this `{` spans it. Only
    # scan back to the start of that line instead of a fixed window.
    # Walk backwards to find each opening brace that still encloses index.
    while i > 0:
        i -= 1
        ch = src[i]
        if ch == "}":
            depth += 1
        elif ch == "{":
            if depth == 0:
                start = i
                d = 0
                j = i
                while j < len(src):
                    if src[j] == "{":
                        d += 1
                    elif src[j] == "}":
                        d -= 1
                        if d == 0:
                            break
                    j += 1
                body = src[start:j + 1]
                # Header: everything between the previous statement boundary and
                # the brace, so a multi-line signature (and the doc above it, up
                # to a blank line) stays attached to the block it opens.
                header_start = max(
                    last_blank_line(src, start),
                    src.rfind(";", 0, start),
                    src.rfind("}", 0, start),
                    start - 2000,
                )
                header = src[header_start:start]
                blocks.append((header.strip().splitlines()[-1].strip() if header.strip() else "", body))
            else:
                depth -= 1
    return blocks


WORKER_MARK = re.compile(
    r"(io\.execute|worker\.execute|executor\.execute|Executors\.|Thread\s*[({]|isDaemon|"
    r"Dispatchers\.IO|HandlerThread|coroutineScope|launch\s*\{|withContext|OeaGuard\.start)"
)


# An explicit opt-out, on the function or just above the call:
#     // vitals: background-thread — why this wait is correct here
# A sleep is never waved through by a heuristic; the author has to say which
# thread it runs on and why waiting there is the right thing to do.
BACKGROUND_MARK = re.compile(r"vitals:\s*background-thread")
BACKGROUND_DOC_HINT = re.compile(r"fun |class |object |init \{")

# Comment-preserving copies keyed by the stripped source they match, byte for byte.
CONTRACTS: dict[int, str] = {}


def declared_background_only(src: str, index: int) -> bool:
    """True when the code around [index] declares that it runs on a worker.

    Read from the comment-preserving copy of the file, which has the same
    offsets as the stripped code, so the marker above a sleep is still there.
    """
    annotated = CONTRACTS.get(id(src), src)
    window = annotated[max(0, index - 2000):index]
    if BACKGROUND_MARK.search(window):
        return True
    # The marker often sits above the enclosing declaration rather than above the
    # sleep itself, so every scope that encloses the call is allowed to carry it —
    # but `if`/`while`/`try` fragments are skipped, because their "header" is the
    # condition and the real declaration above would be missed.
    for header, _ in enclosing_blocks(annotated, index):
        stripped = header.strip()
        if stripped.startswith(("if ", "while ", "try", "for ", "when ", "}")):
            continue
        if BACKGROUND_MARK.search(annotated[max(0, index - 4000):index]) and BACKGROUND_DOC_HINT.search(stripped):
            return True
    return bool(BACKGROUND_MARK.search(window))


def innermost_worker_scope(src: str, index: int) -> bool:
    blocks = enclosing_blocks(src, index)
    if not blocks:
        return False
    # The fault log's own writer thread drains a queue of closures.
    for header, body in blocks[:2]:
        if WORKER_MARK.search(header) or WORKER_MARK.search(body[:600]):
            return True
    return False


# --------------------------------------------------------------------- V1

def manifest_blocks(tag: str) -> list[str]:
    """Every `<tag …>…</tag>` (and self-closing `<tag … />`) block in the manifest.

    A regex with a non-greedy body cannot do this: receivers carry self-closing
    children (`<action … />`), and `(?:/>|</tag>)` stops at the *first* one, so
    the captured text ends before the intent filter it was supposed to be read
    for. This walks the tags instead.
    """
    manifest = read(ROOT / "oea/src/main/AndroidManifest.xml")
    blocks = []
    for m in re.finditer(rf"<{tag}\b", manifest):
        i = m.start()
        close = manifest.find(">", i)
        if close < 0:
            continue
        if manifest[close - 1] == "/":
            blocks.append(manifest[i:close + 1])
            continue
        end = manifest.find(f"</{tag}>", close)
        blocks.append(manifest[i:end + len(tag) + 3] if end >= 0 else manifest[i:])
    return blocks


TICK_DEDUP = re.compile(r"if\s*\([\s\S]{0,120}?==\s*\w*[Ll]ast\w*\s*\)\s*return")


def check_battery_receiver():
    """A BATTERY_CHANGED receiver must act only on a *change* of state.

    Android delivers that broadcast on every battery tick for the life of the
    process, and a manifest receiver handles each one on the main thread. A
    receiver that stops or starts the wake service and the island overlay on
    every delivery re-posts foreground notifications and re-registers sensor
    listeners several times a minute while the phone sits untouched — which is
    what drains the battery and makes the next unlock feel slow. The rule is
    therefore about deduplication, not about which service is touched: with an
    early return on "unchanged", the service calls below it run once.
    """
    for block in manifest_blocks("receiver"):
        if "android.intent.action.BATTERY_CHANGED" not in block:
            continue
        name = re.search(r'android:name="([^"]+)"', block)
        if not name:
            continue
        cls = name.group(1).lstrip(".")
        fq = cls if cls.startswith("com.oea") else "com.oea.launcher." + cls
        path = ROOT / ("oea/src/main/java/" + fq.replace(".", "/") + ".kt")
        if not path.is_file():
            continue
        src = strip_comments_and_strings(read(path))
        if not TICK_DEDUP.search(src):
            problems.append(
                f"V1 {rel(path)}: handles BATTERY_CHANGED without an early return on an "
                f"unchanged state -- every battery tick re-runs its service work"
            )
    checks.append("V1 battery-tick receivers act only on a change of state")


# --------------------------------------------------------------------- V2

def check_commit_on_main():
    for path in kt_files():
        src = strip_comments_and_strings(read(path))
        for m in re.finditer(r"prefs?\.edit\(\)[\s\S]{0,400}?\.commit\(\)", src):
            if innermost_worker_scope(src, m.start()):
                continue
            problems.append(
                f"V2 {rel(path)}:{line_of(src, m.start())}: SharedPreferences.commit() with no "
                f"worker around it -- use apply()"
            )
    checks.append("V2 no synchronous preference commit outside a worker")


# --------------------------------------------------------------------- V3

BIND_METHOD = re.compile(
    r"\bfun\s+(bindTile|bindFolderTile|bindShortcutTile|bindDock\w*|rebuild|buildPage|refreshBadges|"
    r"renderBanner|refresh|createHomeSurface|onHostResumed|attach)\s*\("
)
PM_CALL = re.compile(
    r"(packageManager\.(queryIntentActivities|getActivityIcon|getApplicationIcon|getApplicationLabel|"
    r"getApplicationInfo|getPackageInfo|resolveActivity|getInstalled)|"
    r"\.loadLabel\(|\.loadIcon\()"
)


def check_binding_does_not_touch_package_manager():
    for path in kt_files():
        src = strip_comments_and_strings(read(path))
        for m in BIND_METHOD.finditer(src):
            i = src.find("{", m.end())
            if i < 0:
                continue
            depth = 0
            j = i
            while j < len(src):
                if src[j] == "{":
                    depth += 1
                elif src[j] == "}":
                    depth -= 1
                    if depth == 0:
                        break
                j += 1
            body = src[i:j]
            for pm in PM_CALL.finditer(body):
                # A background hop inside the bind is the correct shape.
                if innermost_worker_scope(body, pm.start()):
                    continue
                problems.append(
                    f"V3 {rel(path)}:{line_of(src, i + pm.start())}: {m.group(1)}() reaches the "
                    f"PackageManager on the frame -- resolve off-thread (peek/request)"
                )
    checks.append("V3 surface binds stay off the PackageManager")


# --------------------------------------------------------------------- V4 / V5

def check_blocking_calls():
    for path in kt_files():
        raw = read(path)
        src = strip_comments_and_strings(raw)
        # Same length, so offsets match; comments survive for contract checks.
        CONTRACTS[id(src)] = strip_strings_only(raw)
        for m in re.finditer(r"\brunBlocking\s*\{", src):
            problems.append(f"V5 {rel(path)}:{line_of(src, m.start())}: runBlocking in the launcher")
        for m in re.finditer(r"\bThread\.sleep\s*\(", src):
            if innermost_worker_scope(src, m.start()):
                continue
            if declared_background_only(src, m.start()):
                continue
            problems.append(
                f"V4 {rel(path)}:{line_of(src, m.start())}: Thread.sleep() with no worker around it"
            )
    checks.append("V4/V5 no blocking sleep or runBlocking on a caller's thread")


# --------------------------------------------------------------------- V6

PHONE_QUERY = re.compile(
    r"(getInstalledApplications|getInstalledPackages|queryIntentActivities|"
    r"contentResolver\.query|MediaStore\.|queryUsageStats|queryEvents)"
)


def check_widget_updates_are_self_contained():
    for path in kt_files():
        src = strip_comments_and_strings(read(path))
        if "AppWidgetProvider" not in src:
            continue
        for m in PHONE_QUERY.finditer(src):
            if innermost_worker_scope(src, m.start()):
                continue
            blocks = enclosing_blocks(src, m.start())
            in_provider = any("AppWidgetProvider" in header for header, _ in blocks)
            if not in_provider:
                continue
            problems.append(
                f"V6 {rel(path)}:{line_of(src, m.start())}: {m.group(1)} inside an "
                f"AppWidgetProvider -- widget updates run on the home screen's process"
            )
    checks.append("V6 widget updates read only OEA's own stores")


# --------------------------------------------------------------------- V7

def check_observers_are_balanced():
    reg = re.compile(r"(registerContentObserver|startWatchingMode)\s*\(")
    unreg = re.compile(r"(unregisterContentObserver|stopWatchingMode)\s*\(")
    for path in kt_files():
        raw = read(path)
        src = strip_comments_and_strings(raw)
        if reg.search(src) and not unreg.search(src):
            problems.append(
                f"V7 {rel(path)}: watches Settings/AppOps but never releases the watcher"
            )
    checks.append("V7 every Settings/AppOps watcher is released")


# --------------------------------------------------------------------- V8

def check_loops_are_cancellable():
    for path in kt_files():
        src = strip_comments_and_strings(read(path))
        repeats = re.search(r"postDelayed\s*\(\s*this\b", src)
        if not repeats:
            continue
        if re.search(r"removeCallbacks\s*\(", src) or re.search(r"\.cancel\(\)", src):
            continue
        # A watchdog that nulls its own reference when the queue empties stops
        # itself: `watchdog = null` in the else branch of a `postDelayed(this)`.
        if re.search(r"postDelayed\s*\(\s*this[\s\S]{0,400}?=\s*null", src):
            continue
        problems.append(
            f"V8 {rel(path)}: repeats itself with postDelayed(this) but never removes callbacks"
        )
    checks.append("V8 repeating handlers can be stopped")


# --------------------------------------------------------------------- V9

def check_manifest_components_exist():
    manifest = read(ROOT / "oea/src/main/AndroidManifest.xml")
    sources = "\n".join(read(p) for p in kt_files())
    declared = set(re.findall(r"\b(?:class|object)\s+(\w+)", sources))
    for tag in ("activity", "service", "receiver", "provider"):
        for m in re.finditer(rf"<{tag}\b[^>]*?android:name=\"([^\"]+)\"", manifest):
            name = m.group(1)
            if tag == "activity" and m.group(0).startswith("<activity-alias"):
                continue
            if "${" in name:
                continue
            cls = name.lstrip(".")
            if cls.startswith(("com.", "androidx.", "android.")):
                fq = cls
            elif name.startswith("."):
                fq = "com.oea.launcher" + name
            else:
                fq = "com.oea.launcher." + cls
            # Framework and library components live outside this repository.
            if fq.startswith(("androidx.", "android.", "com.google.")):
                continue
            simple = fq.rsplit(".", 1)[-1]
            # Components owned by a library keep their FQN verbatim (no leading
            # dot): androidx.core.content.FileProvider, for instance, is declared
            # by androidx and only *named* here.
            if not fq.startswith("com.oea"):
                continue
            path = ROOT / ("oea/src/main/java/" + fq.replace(".", "/") + ".kt")
            if path.is_file() or simple in declared:
                continue
            if tag == "activity" and "alias" in name.lower():
                continue
            problems.append(f"V9 manifest <{tag}> {name}: no class named {simple} in this repository")
    checks.append("V9 every manifest component resolves to a class")


# --------------------------------------------------------------------- V10

def check_no_legacy_storage_paths():
    pattern = re.compile(r'"/(?:sdcard|storage/emulated|mnt/sdcard)[^"]*"')
    for path in kt_files():
        src = read(path)
        for m in pattern.finditer(src):
            problems.append(
                f"V10 {rel(path)}:{line_of(src, m.start())}: hard-coded {m.group(0)} -- the app is "
                f"scoped-storage only"
            )
    checks.append("V10 no hard-coded external storage paths")


# --------------------------------------------------------------------- V11

def check_no_looper_resumption():
    """A main-thread uncaught handler must never pump the Looper itself.

    `Looper.loop()` in an uncaught-exception handler looks like a rescue — the
    queue was not destroyed, only the pump returned — but the stack that unwound
    is the one carrying `ActivityThread`'s message handling. Re-entering leaves a
    process that drains messages no handler can serve: Home stays on screen,
    answers nothing, and because the crash never reaches Android nothing restarts
    it. That is the "switch it off and on again" freeze. See
    docs/platform-vitals-review-2026-12-01.md.
    """
    call = re.compile(r"\bLooper\.loop\s*\(")
    for path in kt_files():
        src = strip_comments_and_strings(read(path))
        for m in call.finditer(src):
            start = max(0, m.start() - 400)
            # A single loop() at the top of a main entry point is the whole point
            # of a looper thread; a second one inside a handler is the fault.
            if "setDefaultUncaughtExceptionHandler" in src or "onUncaught" in strip_comments_and_strings(read(path))[start:m.start()]:
                problems.append(
                    f"V11 {rel(path)}:{line_of(src, m.start())}: Looper.loop() inside fault handling -- "
                    f"resuming the loop after a main-thread fault leaves a process that answers nothing"
                )
    checks.append("V11 fault handling never resumes the main Looper")


# --------------------------------------------------------------------- V12

def check_no_unbounded_process_wait():
    for path in kt_files():
        src = strip_comments_and_strings(read(path))
        for m in re.finditer(r"\.\s*waitFor\s*\(\s*\)", src):
            problems.append(
                f"V12 {rel(path)}:{line_of(src, m.start())}: unbounded Process.waitFor() -- "
                f"pass an explicit timeout and destroyForcibly() if it expires"
            )
    checks.append("V12 no unbounded Process.waitFor() without a timeout")


def main() -> int:
    check_battery_receiver()
    check_commit_on_main()
    check_binding_does_not_touch_package_manager()
    check_blocking_calls()
    check_widget_updates_are_self_contained()
    check_observers_are_balanced()
    check_loops_are_cancellable()
    check_manifest_components_exist()
    check_no_legacy_storage_paths()
    check_no_looper_resumption()
    check_no_unbounded_process_wait()

    for c in checks:
        prefix = c.split()[0].split("/")
        failed = any(p.split()[0] in prefix for p in problems)
        print(("FAIL " if failed else "ok   ") + c)
    if problems:
        print(f"\nVITALS: {len(problems)} problem(s)", file=sys.stderr)
        for p in problems:
            print("  -", p, file=sys.stderr)
        return 1
    print(f"\nVITALS OK — {len(checks)} guards, {len(kt_files())} sources")
    return 0


if __name__ == "__main__":
    sys.exit(main())
