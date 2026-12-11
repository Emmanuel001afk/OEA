#!/usr/bin/env python3
"""
Static checker for OEA's Kotlin sources.

This workspace has no JDK, no Android SDK and no Maven access, so the Gradle
build cannot run here. What *can* be checked mechanically — and what has
actually caught real breakage in this repo before — is:

  1. a real Kotlin lexer (comments, raw strings, escapes and `${...}` templates
     with nesting) and bracket balance computed over it;
  2. every call made through a known toolkit receiver (`k.`, `kit.`,
     `GameKit.`, …) resolves to a member that really exists;
  3. `Oea*` / `Game*` symbols referenced in the sources this project owns are
     declared somewhere reachable (same package, imported, or same file) — the
     class of mistake a compiler would otherwise catch for us;
  4. class references in manifests exist on disk, and every module in
     `settings.gradle` has a directory.

Run:  python3 tools/check-kotlin.py
"""
from __future__ import annotations

import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODULES = ("oea", "oea-engine", "oea-games")

# --------------------------------------------------------------------- lexer


def lex(src: str):
    """
    Tokenize Kotlin, tracking string/template context.

    Returns a list of (kind, text, line) for code tokens only: `"`, `(`, `[`,
    `{`, `}` and identifiers. Text inside string literals is skipped, but a
    `${ ... }` template is lexed as code, so a brace inside a template is
    counted exactly once.
    """
    toks = []
    i, n, line = 0, len(src), 1
    ctx = []  # ("str", raw:bool) or ("tmpl", depth:int)

    def in_str():
        return bool(ctx) and ctx[-1][0] == "str"

    while i < n:
        c = src[i]

        # ---------------- inside a string literal
        if in_str():
            raw = ctx[-1][1]
            if raw and src.startswith('"""', i):
                ctx.pop()
                i += 3
                continue
            if not raw and c == '"':
                ctx.pop()
                i += 1
                continue
            if c == "\\" and not raw:
                i += 2
                continue
            if src.startswith("${", i):
                ctx.append(("tmpl", 0))
                i += 2
                continue
            if c == "\n":
                line += 1
            i += 1
            continue

        # ---------------- code (or inside a ${ } template)
        if c == "\n":
            line += 1
            i += 1
            continue
        if src.startswith("//", i):
            j = src.find("\n", i)
            i = n if j < 0 else j
            continue
        if src.startswith("/*", i):
            depth = 1
            i += 2
            while i < n and depth:
                if src.startswith("/*", i):
                    depth += 1
                    i += 2
                elif src.startswith("*/", i):
                    depth -= 1
                    i += 2
                else:
                    if src[i] == "\n":
                        line += 1
                    i += 1
            continue
        if src.startswith('"""', i):
            ctx.append(("str", True))
            i += 3
            continue
        if c == '"':
            ctx.append(("str", False))
            i += 1
            continue
        if c == "`":
            # A backtick identifier (the Kotlin style used for test names). It may
            # contain apostrophes - `a form alone keeps the app's own colours` - so
            # it has to be consumed here. Left to the single-quote branch below, an
            # apostrophe opened a char literal that swallowed newlines and the rest
            # of the file, and the checker then reported balance errors on valid
            # code, with the wrong line number.
            j = src.find("`", i + 1)
            if j < 0:
                i += 1
                continue
            line += src.count("\n", i, j)
            i = j + 1
            continue
        if c == "'":
            j = i + 1
            while j < n and src[j] != "'":
                if src[j] == "\\":
                    j += 1
                j += 1
            i = min(j + 1, n)
            continue
        if c.isspace():
            i += 1
            continue
        m = re.match(r"[A-Za-z_][A-Za-z0-9_]*", src[i:])
        if m:
            toks.append(("id", m.group(0), line))
            i += m.end()
            continue
        if c == "{":
            if ctx and ctx[-1][0] == "tmpl":
                ctx[-1] = ("tmpl", ctx[-1][1] + 1)
            toks.append(("{", c, line))
            i += 1
            continue
        if c == "}":
            if ctx and ctx[-1][0] == "tmpl":
                if ctx[-1][1] == 0:
                    ctx.pop()  # back into the enclosing string
                    i += 1
                    continue
                ctx[-1] = ("tmpl", ctx[-1][1] - 1)
            toks.append(("}", c, line))
            i += 1
            continue
        if c in "()[]":
            toks.append((c, c, line))
            i += 1
            continue
        i += 1
    return toks, ctx


def check_balance(rel: str, src: str) -> list[str]:
    toks, leftover = lex(src)
    stack = []
    for kind, text, line in toks:
        if kind in "{([":
            stack.append((kind, line))
        elif kind in "})]":
            if not stack:
                return [f"{rel}:{line}: closing '{text}' with nothing open"]
            open_kind, open_line = stack.pop()
            if "{([" .index(open_kind) != "})]".index(kind):
                return [f"{rel}:{line}: '{text}' closes '{open_kind}' opened at line {open_line}"]
    if stack:
        kind, line = stack[0]
        return [f"{rel}:{line}: '{kind}' never closed ({len(stack)} unclosed)"]
    if leftover:
        return [f"{rel}: unterminated string/template at end of file: {leftover}"]
    return []


# --------------------------------------------------------- symbol resolution

DECL_RE = re.compile(
    r"(?:^|\n)\s*(?:public\s+|internal\s+|private\s+|protected\s+|open\s+|data\s+|sealed\s+|abstract\s+|final\s+|enum\s+|value\s+)*"
    r"(?:class|object|interface|enum class)\s+([A-Z]\w*)"
)


def package_of(src: str) -> str:
    m = re.search(r"^package\s+([\w\.]+)", src, re.M)
    return m.group(1) if m else ""


def build_symbol_table(files) -> dict[str, set[str]]:
    table: dict[str, set[str]] = {}
    for f in files:
        src = open(f, encoding="utf-8").read()
        pkg = package_of(src)
        for name in DECL_RE.findall(src):
            table.setdefault(name, set()).add(pkg)
    return table


def blank_strings(src: str) -> str:
    """
    Blank the contents of string literals, keeping quotes and newlines.

    A name inside a sentence — "see OeaLowMode", a log tag — is not a reference to
    anything. Scanning it as code produced three false "not imported" reports, one of
    them for a string in a different Gradle module that could not import it anyway.
    Templates `${...}` are kept, because those are code.
    """
    out = list(src)
    i, n = 0, len(src)
    raw = False
    in_tmpl = 0
    while i < n:
        if in_tmpl:
            if src[i] == "{":
                in_tmpl += 1
            elif src[i] == "}":
                in_tmpl -= 1
            i += 1
            continue
        if src.startswith('"""', i):
            raw = not raw
            i += 3
            continue
        if src[i] == '"' and not raw:
            # A plain string: blank until the closing quote, but keep ${...} code.
            i += 1
            while i < n and src[i] != '"':
                if src[i] == "\\":
                    out[i] = " "
                    if i + 1 < n:
                        out[i + 1] = " "
                    i += 2
                    continue
                if src.startswith("${", i):
                    # Skip the template expression so its contents stay visible.
                    depth = 0
                    i += 1
                    while i < n:
                        if src[i] == "{":
                            depth += 1
                        elif src[i] == "}":
                            depth -= 1
                            if depth == 0:
                                i += 1
                                break
                        i += 1
                    continue
                if src[i] != "\n":
                    out[i] = " "
                i += 1
            if i < n:
                i += 1
            continue
        if raw and src[i] not in '\n' and not src.startswith('"""', i):
            out[i] = " "
        i += 1
    return "".join(out)


def blank_comments(src: str) -> str:
    """
    Replace comments with spaces, keeping every newline.

    `strip_comments` deletes text, which shifts column and line offsets, so every
    message it produced pointed at the wrong line. Reporting the wrong line is worse
    than reporting nothing: it sends the reader to code that is fine.
    """
    out = list(src)
    i, n = 0, len(src)
    ctx = []
    while i < n:
        c = src[i]
        if ctx and ctx[-1] == "str":
            if src.startswith('"""', i):
                ctx.pop()
                i += 3
                continue
            if c == "\\":
                i += 2
                continue
            if c == '"':
                ctx.pop()
            i += 1
            continue
        if src.startswith("//", i):
            while i < n and src[i] != "\n":
                out[i] = " "
                i += 1
            continue
        if src.startswith("/*", i):
            out[i] = out[i + 1] = " "
            i += 2
            while i < n and not src.startswith("*/", i):
                if src[i] != "\n":
                    out[i] = " "
                i += 1
            if i < n:
                out[i] = out[i + 1] = " "
                i += 2
            continue
        if src.startswith('"""', i):
            ctx.append("str")
            i += 3
            continue
        if c == '"':
            ctx.append("str")
            i += 1
            continue
        i += 1
    return "".join(out)


def strip_comments(src: str) -> str:
    """Remove // and /* */ comments while leaving string literals intact."""
    out = []
    i, n = 0, len(src)
    ctx = []
    while i < n:
        c = src[i]
        if ctx and ctx[-1] == "str":
            if src.startswith('"""', i):
                ctx.pop()
                out.append('"""')
                i += 3
                continue
            if c == "\\":
                out.append(src[i:i + 2])
                i += 2
                continue
            if c == '"':
                ctx.pop()
            out.append(c)
            i += 1
            continue
        if src.startswith('"""', i):
            ctx.append("str")
            out.append('"""')
            i += 3
            continue
        if c == '"':
            ctx.append("str")
            out.append(c)
            i += 1
            continue
        if src.startswith("//", i):
            j = src.find("\n", i)
            i = n if j < 0 else j
            continue
        if src.startswith("/*", i):
            j = src.find("*/", i + 2)
            out.append(" ")
            i = n if j < 0 else j + 2
            continue
        out.append(c)
        i += 1
    return "".join(out)


def check_symbols(
    rel: str,
    src: str,
    table: dict[str, set[str]],
    strict_files: set[str],
    only_import_errors: bool = False,
) -> list[str]:
    """
    Names from this project used without a reachable declaration.

    `only_import_errors` skips the "not declared anywhere" branch. That branch is
    noisy on files outside the game shell — manifest aliases, nested classes and
    generated names all look undeclared — but the *other* branch, "declared in a
    package this file neither lives in nor imports", is exact. It is the error a
    compiler reports as an unresolved reference and it is what a missing import
    looks like, which is why it is worth running over every source.
    """
    if rel not in strict_files:
        return []
    problems = []
    # Blanked, not stripped: line numbers in the report must match the file. Strings
    # go too -- a name mentioned in a sentence is not a reference.
    src = blank_strings(blank_comments(src))
    pkg = package_of(src)
    imported_pkgs = set()
    imported_symbols = set()
    # The capture has to be split off the *end*, not left to a greedy group: with
    # `([\w\.]+)(?:\.(\w+))?` the first group swallows the whole dotted name and the
    # optional second group never matches, so no imported symbol was ever recorded and
    # the symbol check silently passed everything.
    for m in re.finditer(r"^[ \t]*import\s+([\w\.]+)", src, re.M):
        path = m.group(1)
        if path.endswith(".*"):
            imported_pkgs.add(path[:-2])
            continue
        head, _, tail = path.rpartition(".")
        if head:
            imported_pkgs.add(head)
            imported_symbols.add(tail)
        else:
            imported_pkgs.add(path)
    local_decls = set(DECL_RE.findall(src))
    for m in re.finditer(r"(?<![\w.\$])((?:Oea|Game)[A-Z]\w*)\b", src):
        name = m.group(1)
        if name in local_decls or name in imported_symbols:
            continue
        packages = table.get(name)
        if not packages:
            if only_import_errors:
                continue
            line = src[: m.start()].count("\n") + 1
            problems.append(f"{rel}:{line}: '{name}' is not declared in any OEA module")
            continue
        if pkg in packages:
            continue
        # Importing one symbol from a package does not bring in the others, so a
        # sibling import must not excuse a missing one. This was a real false negative:
        # OeaSystemToolsActivity imported OeaAppFreezer from the applock package, which
        # made a missing OeaAppLockPin import look fine.
        star = any(ip in imported_pkgs and ip.endswith(".*") for ip in imported_pkgs)
        explicitly_imported_elsewhere = only_import_errors and not star and any(
            ip == p for p in packages for ip in imported_pkgs
        )
        if explicitly_imported_elsewhere:
            line = src[: m.start()].count("\n") + 1
            problems.append(
                f"{rel}:{line}: '{name}' is used but not imported from {sorted(packages)}"
            )
            continue
        if not any(ip == p or p.startswith(ip + ".") or ip.startswith(p + ".") for p in packages for ip in imported_pkgs):
            line = src[: m.start()].count("\n") + 1
            problems.append(f"{rel}:{line}: '{name}' ({sorted(packages)}) is neither in package {pkg} nor imported")
    return problems


# ------------------------------------------------------------- member checks

MEMBER_RE = re.compile(r"(?:^|\n)\s*(?:open |override |internal |private |protected |public |suspend |inline |operator )*fun\s+(?:<[^>]*>\s*)?(\w+)\s*[\(<]")
# Only class-body members: at most one indent level, optionally with a modifier.
PROP_RE = re.compile(r"(?:^|\n)\s{0,8}(?:open |override |internal |private |protected |public |lateinit )*(?:val|var)\s+(\w+)")
SCOPE_FUNCS = {"let", "also", "apply", "run", "with", "takeIf", "takeUnless", "toString", "hashCode", "equals"}


def declared_members(src: str) -> set[str]:
    return set(MEMBER_RE.findall(src)) | set(PROP_RE.findall(src))


def check_receiver_calls(rel: str, src: str, kits: dict[str, set[str]], receivers: dict[str, str]) -> list[str]:
    problems = []
    for recv, kit in receivers.items():
        members = kits.get(kit)
        if not members:
            continue
        for m in re.finditer(r"(?<![\w\.])" + re.escape(recv) + r"\.(\w+)", src):
            name = m.group(1)
            if name in members or name in SCOPE_FUNCS:
                continue
            line = src[: m.start()].count("\n") + 1
            problems.append(f"{rel}:{line}: '{recv}.{name}' is not a member of {kit}")
    return problems


# ------------------------------------------------------------------ manifest

KOTLIN_ESCAPES = set("btnr\\\"'$u") | set("bf") | {"\\"}

RAW_START = '"""'


def check_string_escapes(rel, src):
    """Escapes Kotlin accepts inside an ordinary string or char literal.

    The compiler refuses an escape it does not know. A raw literal takes none at
    all — but a plain quote ends a raw literal early, and what follows is ordinary
    code with ordinary escapes. That distinction is a compile error nothing else
    here catches until CI, so it is caught here.
    """
    problems = []
    i, n, line = 0, len(src), 1
    while i < n:
        c = src[i]
        if c == "\n":
            line += 1
            i += 1
            continue
        if src.startswith("//", i):
            j = src.find("\n", i)
            i = n if j < 0 else j
            continue
        if src.startswith("/*", i):
            j = src.find("*/", i + 2)
            stop = n if j < 0 else j + 2
            line += src.count("\n", i, stop)
            i = stop
            continue
        if src.startswith(RAW_START, i):
            # The first `"""` after the opening one closes it; any quotes run into
            # it belong to the content.
            j = src.find(RAW_START, i + 3)
            if j < 0:
                i = n
                continue
            while j > i + 3 and src[j - 1] == '"':
                j -= 1
            line += src.count("\n", i, j)
            i = j + 3
            continue
        if c in ('"', "'"):
            quote = c
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    nxt = src[j + 1] if j + 1 < n else ""
                    if quote == '"' and nxt == "u":
                        hexes = src[j + 2:j + 6]
                        if len(hexes) == 4 and all(h in "0123456789abcdefABCDEF" for h in hexes):
                            j += 6
                            continue
                        problems.append(
                            "%s:%d: '\\u' needs four hex digits in a Kotlin string" % (rel, line)
                        )
                        j += 2
                        continue
                    if nxt not in KOTLIN_ESCAPES:
                        problems.append(
                            "%s:%d: unsupported escape '\\%s' in a Kotlin literal" % (rel, line, nxt)
                        )
                    if nxt == "n":
                        line += 1
                    j += 2
                    continue
                if src[j] == quote or (quote == "'" and src[j] == "\n"):
                    break
                if src[j] == "\n":
                    line += 1
                j += 1
            i = j + 1
            continue
        i += 1
    return problems


def check_manifest_classes(path: str) -> list[str]:
    src = open(path, encoding="utf-8").read()
    gradle = os.path.join(os.path.dirname(os.path.dirname(path)), "build.gradle")
    pkg = None
    if os.path.exists(gradle):
        m = re.search(r'namespace\s+[\'"]([^\'"]+)[\'"]', open(gradle, encoding="utf-8").read())
        if m:
            pkg = m.group(1)
    if not pkg:
        return []
    mod = os.path.relpath(path, ROOT).split(os.sep)[0]
    root = os.path.join(ROOT, mod, "src", "main", "java")
    problems = []
    for m in re.finditer(r'android:name="([^"]+)"', src):
        name = m.group(1)
        fq = pkg + name if name.startswith(".") else name
        if "." not in fq or fq.startswith("android"):
            continue
        rel = fq.replace(".", os.sep)
        if not (os.path.exists(os.path.join(root, rel + ".kt")) or os.path.exists(os.path.join(root, rel + ".java"))):
            problems.append(f"{os.path.relpath(path, ROOT)}: component not found on disk: {fq}")
    return problems


# -------------------------------------------------------- app registration


def check_app_registration() -> list[str]:
    """
    The invariant behind "the app is there but nothing happens".

    A mini-app or game that is listed in Kotlin but not declared in the
    manifest (or vice versa) is invisible to Android: no icon, no task, no
    launch. Every entry below is a list in code that the manifest must agree
    with, so it is checked mechanically instead of by eye.
    """
    problems: list[str] = []
    manifest_path = os.path.join(ROOT, "oea", "src", "main", "AndroidManifest.xml")
    if not os.path.exists(manifest_path):
        return problems
    manifest = open(manifest_path, encoding="utf-8").read()

    # 1. Every mini-app's activity is declared.
    mini = os.path.join(ROOT, "oea", "src", "main", "java", "com", "oea", "launcher", "miniapps", "OeaMiniApps.kt")
    if os.path.exists(mini):
        src = open(mini, encoding="utf-8").read()
        for m in re.finditer(r'"(\w+)"\s*,\s*"[^"]*"\s*,\s*"[^"]*"\s*,\s*R\.drawable\.\w+\s*,\s*(\w+)::class\.java', src):
            app_id, activity = m.group(1), m.group(2)
            if f'android:name="com.oea.launcher.miniapps.{activity}"' not in manifest:
                problems.append(f"OeaMiniApps: mini-app '{app_id}' -> {activity} is not declared in the launcher manifest")

    # 2. Every game entry activity is declared and known to Game Boost.
    entries = os.path.join(ROOT, "oea", "src", "main", "java", "com", "oea", "launcher", "games", "OeaGameEntries.kt")
    if os.path.exists(entries):
        src = open(entries, encoding="utf-8").read()
        declared = {
            m.group(1) for m in re.finditer(r"class\s+(Oea\w+Activity)\s*:\s*OeaStandaloneGameActivity", src)
        }
        for name in sorted(declared):
            fq = f"com.oea.launcher.games.{name}"
            if f'android:name="{fq}"' not in manifest:
                problems.append(f"OeaGameEntries: {name} is not declared in the launcher manifest")
            if f"{name}::class.java.name" not in src:
                problems.append(
                    f"OeaGameEntries: {name} is missing from oeaGameEntryScreens, so Game Boost "
                    f"ends the session the moment the game opens"
                )

    # 3. Every in-launcher game entry ships a real game id that the
    #    engine registers, and every built-in game has an entry.
    games = os.path.join(ROOT, "oea-games", "src", "main", "java", "com", "oea", "games", "OeaGames.kt")
    known_ids = set()
    if os.path.exists(games):
        gsrc = open(games, encoding="utf-8").read()
        m = re.search(r"val builtInIds: List<String> = listOf\(([^)]*)\)", gsrc)
        if m:
            known_ids = {x.strip().strip('"') for x in m.group(1).split(",") if x.strip()}
    if os.path.exists(entries):
        esrc = open(entries, encoding="utf-8").read()
        entry_ids = {m.group(1) for m in re.finditer(r'override val standaloneGameId: String = "([^"]+)"', esrc)}
        if known_ids:
            for game_id in sorted(entry_ids):
                if game_id not in known_ids:
                    problems.append(
                        f"OeaGameEntries: standaloneGameId '{game_id}' is not a registered built-in game {sorted(known_ids)}"
                    )
            missing = known_ids - entry_ids - HUB_ONLY_IDS
            if missing:
                problems.append(
                    f"OeaGameEntries: built-in game(s) {sorted(missing)} have no launcher entry, "
                    f"so they are unplayable in the single APK"
                )
    return problems


# Built-in ids that are engine demos reachable from the games hub
# rather than games with their own launcher entry.
HUB_ONLY_IDS = {"lab"}


# ------------------------------------------------------- lightweight typing

DATA_CLASS_RE = re.compile(r"(?:^|\n)\s*(?:public |internal |data )*data class\s+(\w+)\s*\(")
PARAM_RE = re.compile(r"(?:^|\n)\s*(?:val|var)\s+(\w+)\s*:\s*[\w\.<>,\s\?]+?(?=[,)=\n])", re.M)
CLASS_VAR_RE = re.compile(r"(?:^|\n)\s{4}(?:var|val)\s+(\w+)\s*:")


def class_body(src: str, header_end: int) -> str:
    """Return the text of the class body that starts at or after [header_end]."""
    i, n, depth = header_end, len(src), 0
    in_str = False
    raw = False
    while i < n:
        c = src[i]
        if in_str:
            if raw and src.startswith('"""', i):
                in_str = False
                i += 3
                continue
            if not raw and c == "\\":
                i += 2
                continue
            if not raw and c == '"':
                in_str = False
            elif raw is False and c == "'":
                pass
            i += 1
            continue
        if src.startswith('"""', i):
            in_str, raw = True, True
            i += 3
            continue
        if c == '"':
            in_str, raw = True, False
            i += 1
            continue
        if c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
        elif c == "{" and depth == 0:
            # Found the body: brace-match it.
            j, d = i, 0
            while j < n:
                if src[j] == "{":
                    d += 1
                elif src[j] == "}":
                    d -= 1
                    if d == 0:
                        return src[i + 1:j]
                j += 1
            return src[i + 1:]
        i += 1
    return ""


def build_type_model(files) -> dict[str, set[str]]:
    """
    Model the project's own types well enough to catch `opt.description`.

    A compiler rejects a member access that does not exist; without one that is
    the single most likely mistake to survive a review, so the model is built
    from the declarations themselves — constructor `val`s, body `val`/`var`s
    and body functions — rather than from a hand-written list that goes stale.
    """
    model: dict[str, set[str]] = {}

    def add(cls, names):
        if names:
            model.setdefault(cls, set()).update(names)

    for f in files:
        src = open(f, encoding="utf-8").read()
        for cm in re.finditer(r"(?:^|\n)\s*(?:public |internal |open |sealed |abstract )*data class\s+(\w+)", src):
            cls = cm.group(1)
            header_end = cm.end()
            # constructor parameter properties
            if src.startswith("(", header_end) or re.match(r"\s*(?:internal\s+)?constructor\s*\(", src[header_end:header_end + 40]):
                i = src.index("(", header_end)
                depth, j = 0, i
                while j < len(src):
                    if src[j] == "(":
                        depth += 1
                    elif src[j] == ")":
                        depth -= 1
                        if depth == 0:
                            break
                    j += 1
                params = src[i + 1:j]
                for line in params.split("\n"):
                    pm = re.match(r"\s*(?:val|var)\s+(\w+)\s*:", line.strip().rstrip(","))
                    if pm:
                        add(cls, {pm.group(1)})
            # Body members too (data classes are small and their bodies rarely
            # contain a brace inside a string, which is what defeats the
            # brace-matching used for ordinary classes).
            limit = len(src)
            nm = re.search(r"(?:^|\n)(?:@\w+\s+)*(?:public |internal |open |sealed |abstract |data |enum )*(?:class|object|interface|fun)\s", src[header_end:])
            if nm:
                limit = header_end + nm.start()
            body = class_body(src[:limit], header_end)
            if body:
                add(cls, {m.group(1) for m in re.finditer(r"(?:^|\n)\s{4}(?:@\w+\s+)*(?:val|var)\s+(\w+)\s*[:=]", body)})
                add(cls, {m.group(1) for m in re.finditer(r"(?:^|\n)\s{4}(?:open |override |internal |private |protected |public |suspend |inline |operator )*fun\s+(\w+)", body)})
    return model


def check_field_access(rel: str, src: str, model: dict[str, set[str]], strict_files: set[str]) -> list[str]:
    if rel not in strict_files:
        return []
    src = strip_comments(src)

    # Collect every binding of a name to a modelled type. A name bound to two
    # different types in the same file is ambiguous (a lambda parameter
    # shadowing a field, most often), so it is left alone.
    bindings: dict[str, set[str]] = {}

    def note(name: str, type_name: str):
        type_name = type_name.rstrip("?").split(".")[-1]
        if type_name in model:
            bindings.setdefault(name, set()).add(type_name)

    for m in re.finditer(r"(?:val|var)\s+(\w+)\s*:\s*([\w\.]+)", src):
        note(m.group(1), m.group(2))
    for m in re.finditer(r"\bfun\s+\w+\s*(?:<[^>]*>)?\s*\(([^)]*)\)", src):
        for param in m.group(1).split(","):
            pm = re.match(r"\s*(?:val|var)?\s*(\w+)\s*:\s*([\w\.<>]+)", param)
            if pm:
                note(pm.group(1), pm.group(2))
    for m in re.finditer(r"(?:val|var)\s+(\w+)\s*=\s*(\w+)\s*\?:", src):
        for t in bindings.get(m.group(2), ()):
            note(m.group(1), t)

    shadowed = set()
    for m in re.finditer(r"\{([^{}]*?)->", src):
        for part in m.group(1).split(","):
            pm = re.match(r"\s*(\w+)\s*$", part)
            if pm:
                shadowed.add(pm.group(1))
    typed = {
        name: next(iter(types))
        for name, types in bindings.items()
        if len(types) == 1 and name not in shadowed
    }

    problems = []
    for m in re.finditer(r"(?<![\w\.'])(\w+)\.(\w+)", src):
        var, field = m.group(1), m.group(2)
        type_name = typed.get(var)
        if not type_name:
            continue
        allowed = model.get(type_name)
        if not allowed or field in allowed:
            continue
        line = src[: m.start()].count("\n") + 1
        problems.append(
            f"{rel}:{line}: '{var}.{field}' — {type_name} has no member '{field}' "
            f"(has: {', '.join(sorted(allowed)[:12])})"
        )
    return problems


# ----------------------------------------------------------------------- main

def check_inherited_nested_types() -> list[str]:
    """
    Catch `OeaAppKit.Tone` when `Tone` is declared on `OeaKit`.

    A nested type is reachable through its owner *and through subclasses of the
    owner* — but only one direction. Writing it through a subclass that does not
    declare it is an error, and it reached CI as `Unresolved reference 'Tone'`
    in three places at once.

    Deliberately narrow, because the general version of this check needs a real
    type model and produced hundreds of false positives against enums and
    ordinary classes. This one only fires when:

      * the owner is a class in this tree that has a supertype in this tree,
      * that supertype (or one of its ancestors) *does* declare the nested type,
      * and no class along the chain from the owner down to it does.

    In other words: the name exists, and it exists on the wrong class in the
    same hierarchy. Silence everywhere else.
    """
    problems: list[str] = []
    files = [f for f in all_sources() if f.endswith(".kt") and "/src/main/" in f.replace(os.sep, "/")]
    supertypes: dict[str, str] = {}
    nested: dict[str, set[str]] = {}

    for f in files:
        src = open(f, encoding="utf-8").read()
        for cm in re.finditer(
            r"(?:^|\n)\s*(?:public |internal |open |sealed |abstract |data |enum )*class\s+(\w+)"
            r"\s*(?:\([^)]*\))?\s*:\s*([\w.]+)",
            src
        ):
            supertypes.setdefault(cm.group(1), cm.group(2).split(".")[-1])
        # Declarations that sit one level inside a class body.
        for cm in re.finditer(r"(?:^|\n)\s*(?:public |internal |open |sealed |abstract |data |enum )*(?:class|interface|object|enum class)\s+(\w+)", src):
            pass
        # Map nested type -> owner by walking each class body.
        for cm in re.finditer(r"(?:^|\n)(?:public |internal |open |sealed |abstract |data )*class\s+(\w+)", src):
            owner, start = cm.group(1), cm.end()
            brace = src.find("{", start)
            if brace < 0:
                continue
            depth, j = 0, brace
            while j < len(src):
                if src[j] == "{":
                    depth += 1
                elif src[j] == "}":
                    depth -= 1
                    if depth == 0:
                        break
                j += 1
            body = src[brace + 1:j]
            for nm in re.finditer(
                r"(?:^|\n)\s{2,}(?:public |internal |open |sealed |abstract |data |enum |annotation )*(?:class|interface|object)\s+(\w+)",
                body
            ):
                nested.setdefault(owner, set()).add(nm.group(1))

    for f in files:
        rel = os.path.relpath(f, ROOT)
        src = open(f, encoding="utf-8").read()
        for m in re.finditer(r"(?<![\w.])([A-Z]\w*)\.([A-Z]\w*)", src):
            owner, member = m.group(1), m.group(2)
            if owner not in supertypes:
                continue
            if member in nested.get(owner, set()):
                continue
            # Walk up to find the ancestor that declares it.
            cls, seen, declarer = supertypes.get(owner), set(), None
            while cls and cls not in seen:
                seen.add(cls)
                if member in nested.get(cls, set()):
                    declarer = cls
                    break
                cls = supertypes.get(cls)
            if declarer is None:
                continue
            # An intermediate class between the owner and that ancestor may redeclare
            # the name, which makes the use legal again. Stop *before* the declarer —
            # including it here is what made the first version of this check always
            # return nothing, because the class that declares the member was also the
            # one whose declaration suppressed the finding.
            between, cur = [], owner
            while True:
                nxt = supertypes.get(cur)
                if nxt is None or nxt == declarer:
                    break
                between.append(nxt)
                cur = nxt
            if any(member in nested.get(b, set()) for b in between):
                continue
            line = src[:m.start()].count("\n") + 1
            problems.append(
                f"{rel}:{line}: '{owner}.{member}' — {member} is declared on a supertype "
                f"of {owner}, so write it as the declaring class"
            )
    return problems


def all_sources() -> list[str]:
    out = []
    for base in MODULES:
        for dirpath, _, names in os.walk(os.path.join(ROOT, base, "src")):
            for nm in names:
                if nm.endswith(".kt"):
                    out.append(os.path.join(dirpath, nm))
    return out


def check_drawables_exist() -> list[str]:
    """Every `R.drawable.x` must have a resource file behind it.

    This is a compile error the static check used to walk straight past: the build
    failed on `R.drawable.oic_my_location` -- a name that looks exactly like the 133
    real `oic_*` icons beside it -- and nothing here noticed until CI did. Referencing
    a drawable is a symbol lookup, and this checker's job is symbols.
    """
    problems = []
    res = os.path.join(ROOT, "oea", "src", "main", "res")
    declared: set[str] = set()
    for dirpath, _, names in os.walk(res):
        for nm in names:
            base = nm.split(".")[0]
            if dirpath.rstrip("/").split("/")[-1].startswith("drawable") or "drawable" in dirpath:
                declared.add(base)
    for f in all_sources():
        if not f.endswith(".kt"):
            continue
        src = open(f, encoding="utf-8").read()
        rel = os.path.relpath(f, ROOT)
        # `android.R.drawable.*` is the platform's own set, which is not in this
        # repository and needs no check; only this app's `R.drawable` is ours.
        for m in re.finditer(r"(?<![\w.])R\.drawable\.(\w+)", src):
            if m.group(1) in declared:
                continue
            line = src[: m.start()].count("\n") + 1
            problems.append(f"{rel}:{line}: R.drawable.{m.group(1)} does not exist in res/drawable")
    return problems


def check_manifest_xml_is_well_formed() -> list[str]:
    """
    Android's manifest merger refuses a manifest that is not well-formed XML, and
    the failure it gives names the file and little else. A double hyphen inside a
    comment did exactly that once: the Kotlin was fine, every other check passed,
    and the APK job died at merge time.

    So the file is parsed here, with the real parser, where the error can name the
    line.
    """
    import xml.etree.ElementTree as ElementTree

    problems: list[str] = []
    for relative in ("oea/src/main/AndroidManifest.xml",):
        path = os.path.join(ROOT, relative)
        if not os.path.exists(path):
            continue
        try:
            ElementTree.parse(path)
        except ElementTree.ParseError as error:
            problems.append(f"{relative}: not well-formed XML ({error})")
    return problems


def main() -> int:
    files = []
    for base in MODULES:
        for dirpath, _, names in os.walk(os.path.join(ROOT, base, "src")):
            for nm in names:
                if nm.endswith((".kt", ".java")):
                    files.append(os.path.join(dirpath, nm))

    problems: list[str] = []
    strict = {
        "oea-games/src/main/java/com/oea/games/OeaStandaloneGameActivity.kt",
        "oea-games/src/main/java/com/oea/games/ui/GameUi.kt",
        "oea-games/src/main/java/com/oea/games/OeaGames.kt",
        # The game front screens and their shared base: each game's own menu is
        # built here, so these are checked like the shell they plug into.
        "oea-games/src/main/java/com/oea/games/OeaGameFront.kt",
        "oea-games/src/main/java/com/oea/games/ArenaFront.kt",
        "oea-games/src/main/java/com/oea/games/ChessFront.kt",
        "oea-games/src/main/java/com/oea/games/RunnerFront.kt",
        "oea/src/main/java/com/oea/launcher/games/OeaGameEntries.kt",
        "oea/src/main/java/com/oea/launcher/games/OeaGamesArt.kt",
    }
    # Every main source gets the import-reachability check, not just the nine game
    # files above. A missing import is the one class of mistake the compiler catches
    # and this workspace cannot, and restricting the check to nine files meant the
    # rest of the app had no protection from the cheapest check we have.
    wide = set(strict)
    for f in files:
        rel_path = os.path.relpath(f, ROOT).replace(os.sep, "/")
        if rel_path.endswith(".kt") and "/src/main/" in rel_path:
            wide.add(rel_path)

    table = build_symbol_table(files)
    type_model = build_type_model(files)

    for f in files:
        src = open(f, encoding="utf-8").read()
        rel = os.path.relpath(f, ROOT)
        problems += check_balance(rel, src)
        problems += check_symbols(rel, src, table, strict)
        problems += check_symbols(rel, src, table, wide, only_import_errors=True)
        problems += check_field_access(rel, src, type_model, strict)

    # GameKit usage inside the standalone shell.
    ui = os.path.join(ROOT, "oea-games", "src", "main", "java", "com", "oea", "games", "ui", "GameUi.kt")
    kits: dict[str, set[str]] = {}
    if os.path.exists(ui):
        ui_src = open(ui, encoding="utf-8").read()
        kits["GameKit"] = declared_members(ui_src) | {"palette", "context"}
        kits["GameColors"] = declared_members(ui_src)
        kits["GameInsets"] = declared_members(ui_src)
        kits["GameType"] = declared_members(ui_src)
        kits["GameToggle"] = declared_members(ui_src)

    # Every file that drives the games' toolkit: the shell plus each game's own
    # front screen. A `kit.` call that does not exist in GameUi.kt is the exact
    # mistake a compiler catches for us, and it is the one that slipped through
    # when the kit grew new primitives.
    for activity in (
        "oea-games/src/main/java/com/oea/games/OeaStandaloneGameActivity.kt",
        "oea-games/src/main/java/com/oea/games/ArenaFront.kt",
        "oea-games/src/main/java/com/oea/games/ChessFront.kt",
        "oea-games/src/main/java/com/oea/games/RunnerFront.kt",
        "oea-games/src/main/java/com/oea/games/OeaGameFront.kt",
    ):
        path = os.path.join(ROOT, activity)
        if not os.path.exists(path):
            continue
        rel = os.path.relpath(path, ROOT)
        problems += check_receiver_calls(rel, open(path, encoding="utf-8").read(), kits,
                                         {"k": "GameKit", "kit": "GameKit", "toolkit()": "GameKit"})

    for manifest in (
        "oea/src/main/AndroidManifest.xml",
    ):
        p = os.path.join(ROOT, manifest)
        if os.path.exists(p):
            problems += check_manifest_classes(p)

    # Every Kotlin file: an escape the compiler rejects is a build failure that CI
    # would only find minutes later.
    for f in files:
        if f.endswith(".kt"):
            problems += check_string_escapes(
                os.path.relpath(f, ROOT).replace(os.sep, "/"), open(f, encoding="utf-8").read()
            )

    problems += check_inherited_nested_types()
    problems += check_app_registration()
    problems += check_drawables_exist()
    problems += check_manifest_xml_is_well_formed()

    settings = open(os.path.join(ROOT, "settings.gradle"), encoding="utf-8").read()
    for m in re.finditer(r'include\(":([^"]+)"\)', settings):
        if not os.path.isdir(os.path.join(ROOT, m.group(1))):
            problems.append(f"settings.gradle: module :{m.group(1)} has no directory")

    if problems:
        print(f"STATIC CHECK: {len(problems)} problem(s)")
        for p in problems:
            print("  -", p)
        return 1
    print(f"STATIC CHECK OK — {len(files)} sources: brackets balanced, kit calls resolve, "
          f"OEA symbols declared, manifests consistent")
    return 0


if __name__ == "__main__":
    sys.exit(main())
