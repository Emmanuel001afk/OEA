# What the stability log actually named

_2026-12-10_

The log at `oea-stability-2026-12-10-0045.txt` — 30 records, safe mode on — named
four distinct faults. Three of them restarted the launcher. Each was traced to a
single cause; none needed a guess.

## 1. The calculator: a bare constant pushed half a value

```
miniapp:calculator on main (main_screen)
length=4; index=-1
  step(48)
  iterateCompiled(42)
  readable(60)
```

`length` and `index` are the whole diagnosis if you read them.

`PUSH_RE` — the opcode for a literal constant — wrote **one** double, while every
other opcode writes a `(real, imaginary)` pair. So the value stack drifted one
double out of step for each bare number. `z*2` compiles to `VAR_Z, PUSH_RE, MUL`;
`MUL` does `sp -= 2` and then reads `stack[sp - 2]`, which is `stack[-1]`.

- `index=-1` ⇒ `stack[-1]`, from that underflow.
- `length=4` ⇒ `maxDepth + 2` for a program peaking at two values — the array the
  engine allocates.

Both numbers in the log are one bug.

**Why the presets never crashed.** Not one of the ten preset formulas contains a
bare number. The whole preset list was free of the fault, and the first thing a
person types with a digit in it was not. That is the report — *the calculator
doesn't open or work*: it opens, you type, the launcher restarts.

## 2. The gallery: a header claiming more columns than the grid has

```
miniapp:image: Item at position 0 requires 3 spans but GridLayoutManager has only 2 spans
```

The photo grid is built with `SPAN_DEFAULT = 3`, and its span lookup captured that
number at construction. `setSpan()` changed only the layout manager, so after
tapping the columns chip to 2 the lookup still reported 3 spans for every day
header — and `GridLayoutManager` treats a span larger than the grid as a
programming error rather than clamping it. On the UI thread, so choosing a column
count restarted the launcher.

## 3. The wake service: restarted with nothing to do

```
Context.startForegroundService() did not then call Service.startForeground()
ServiceRecord{... com.oea.launcher/.power.OeaWakeService}
```

Twice, records #28 and #30. `START_STICKY` meant Android restarted the service
with a null intent after killing it. A restarted service must promote itself to the
foreground within the start timeout — but if its sensors were all unregistered by
then, `reloadSettings()` stopped it without ever calling `startForeground()`.

## Two faults the log exposed that nobody was looking for

Both were found by the tests written for the above, and both were in code that had
**never run in CI**: `OeaFractalProgramTest` existed but no workflow step selected
it, so every assertion in it had always passed by not running.

- **`OeaFractalEngine.evaluate` returned 0.0 for every formula.** `push()`
  increments the depth and then stores, so a well-formed formula's single result
  sits in slot 1 — and the caller read slot 0, which is only the floor of the
  stack. Nothing renders through `evaluate`; its only caller is the test that holds
  the compiled path to the interpreter, which is exactly the arrangement meant to
  catch a rewrite silently changing an answer. It could not do that job while the
  reference was always zero.
- **`|z + c|` was unreadable in both halves.** Inside modulus bars, both the
  interpreter and the compiler took a single primary rather than a full expression,
  so `|z + c|` read `z`, met the `+` and gave up. They had the same defect, which is
  why comparing them agreed — the test only failed on the case where *neither* could
  read it.

## Still open, deliberately

- `home:stall` ×5 — six-second UI stalls during dexopt and APK asset loads
  (`loadApkAssets`), two inside `performTraversals` (`setStopped`, `_release`), and
  one in a sensor transaction. These are stalls, not crashes, and want their own
  measurement rather than being folded into a crash fix.
- `fractal: IndexOutOfBounds` on a worker thread — **contained**, so it never
  restarted anything. Same class as #1 and worth chasing next.

## What the log format had to gain

A record carries the frame, the method and the line, but **not the message** for
uncaught faults. `length=4; index=-1` was enough here, but only because an
`ArrayIndexOutOfBoundsException` puts its numbers in the message. A `Throwable`'s
`message` is what a person needs to act on, and it was the one field missing.
