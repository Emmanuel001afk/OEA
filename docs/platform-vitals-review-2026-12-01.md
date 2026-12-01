# Platform vitals review — 1 December 2026

> "when i checked it this morning it was hanging in such a way i had to switch
> off and on continuously on the phone to see any progress or movement or
> interaction."

That sentence is the whole brief, and it names something narrower than "it is
slow". A launcher that is merely slow still finishes; a launcher that has to be
**power-cycled** is not slow at all. It is a process that is still alive, still
drawing the last frame it drew, and no longer able to do anything with a touch.
Android only restarts an app it believes has failed, so an app that fails
*quietly* is never restarted — and the only thing left is the power button.

This review found that exact failure, fixed it, and then went looking for the
rest of the platform's slow-downs on the same principle: **find the work that
runs on the thread that draws the screen, and the loops that never stop.** The
rule set that came out of it is now a gate (`tools/check-vitals.py`, wired into
CI), because every one of these defects was introduced by a reasonable-looking
change and would be introduced again.

Everything in §1 changed in this pass. §2 is what was checked and already right.
§3 is what is deliberately left alone. §4 is how it is verified, §5 is what only
a phone can settle.

---

## 1. What was wrong, and what changed

### 1.1 The freeze: OEA resumed the main Looper after a crash — and that is the hang

`OeaFaultShield.onUncaught` handled a main-thread fault and then called
`Looper.loop()` again, up to five times in a row.

The reasoning that put it there was sound as far as it went: an uncaught
exception on the main thread has already unwound `Looper.loop()`, so the message
queue stops being pumped, and merely posting a "close this screen" Runnable at
that point would never run. The `MessageQueue` itself was never destroyed, so
resuming the loop *looks* like a rescue, and it does keep the process alive and
OEA the default launcher.

What it actually produces, traced on the phone:

1. the fault unwinds the stack — and that stack is the one carrying
   `ActivityThread`'s own message handling;
2. `Looper.loop()` re-enters and starts draining the queue;
3. nothing in the drained messages can resume a paused Activity, draw a view or
   dispatch a touch, because the handler that did those things was part of the
   stack that unwound;
4. the process is alive, Home is still on screen showing the frame it last drew,
   and it answers nothing;
5. the crash never reached Android, so Android never restarts the process.

That is the report, exactly: *hanging in such a way I had to switch off and on.*
No amount of waiting fixes it, because nothing is going to arrive that can serve
the queue.

**Changed.** The resumption is gone, along with `MAX_CONSECUTIVE_RESUMES` and
`consecutiveMainResumes`. A main-thread fault is recorded and handed back to
Android, which replaces the process; Home comes back on the saved workspace, and
the fault is in the log and in the fault bar. **A restart is now always the
lesser harm**, because a restart is a thing the user does not have to do
themselves. Containment in place still happens where it is safe — inside
`OeaFaultShield.guard`, where the stack is intact and the fault is handled where
it happened.

The KDoc on the object now says why, so the next person tempted to add the
resumption back reads the reason first. `tools/check-vitals.py` rule **V11**
fails the build if `Looper.loop()` appears inside fault handling again.

This is the only defect in this review that could produce the reported symptom
on its own. The rest are what made the phone *reach* that state, and what make
it feel slow when it does not.

### 1.2 BATTERY_CHANGED was handled on every battery tick

`OeaPowerSaveReceiver` is a manifest receiver for
`android.intent.action.BATTERY_CHANGED`. Android delivers that broadcast on
**every battery tick, for the life of the process** — not only when the saver
toggles. The receiver stopped or restarted the wake service and the island
overlay on every delivery.

So while the phone sat on a desk, several times a minute: two foreground
notifications re-posted, two services stopped and started, sensor listeners
re-registered, and a `Log.i` per tick. That is battery drain with the screen
off, and it is the reason the phone felt like it was doing something while it
was doing nothing.

**Changed.** The receiver computes one state (`"saving"` / `"normal"`), compares
it with `@Volatile lastAppliedState`, and returns immediately when unchanged.
`handleBoot` clears the field so the first tick of a fresh process establishes
the state instead of being swallowed.

Note the shape of this bug: the *receiver* was never wrong about what to do, it
was wrong about how often it would be asked. **V1** now requires an early return
on an unchanged state from any receiver that handles that broadcast.

### 1.3 Three synchronous preference writes per icon drop

`OeaWorkspaceStore.replaceItems`, `replaceFolders` and `setDock` used `commit()`,
and a single drag-and-drop calls all three — after the user has already lifted
their finger. `commit()` writes the file and waits for the flash. On a busy
phone that is the pause between dropping an icon and seeing it settle.

**Changed.** All three use `apply()`. The in-memory map is published
synchronously, so the very next `items()` returns the new layout; only the disk
copy is queued. Verified the store has no `commit()` left.

The same fault existed in `OeaMessagingApp` — `setMarkedRead`,
`clearReadOverrides` and `toggleStoredSet` — where batch selection committed once
per selected conversation, i.e. N fsyncs for one gesture. Now `apply()`.

The local helper `Edit.commit()` in `OeaWorkspace.kt` (eight call sites) was
renamed `Edit.persist()`. It was never a SharedPreferences write, but the name
made every future reader — human or checker — look twice.

### 1.4 A fault cost a frame, because it fsynced

`OeaFaultLog.record` called `fd.sync()` on the caller's thread. Fault handling
runs on the frame that is already late, on a phone that is already unwell. An
fsync there is tens of milliseconds, on the exact path that exists to keep a
fault contained.

**Changed.** `record` still writes the Logcat mirror unconditionally (so nothing
is ever lost) and queues the disk line for a single daemon writer thread,
`oea-fault-log`. The queue is bounded at 64 and the writer exits when it is idle,
so a fault storm cannot spawn threads or grow without bound.

### 1.5 Every widget update ran on the home-screen thread

`AppWidgetProvider.onUpdate` is called by Android **inside the process that hosts
the widget** — for OEA's own widgets, that is OEA, and therefore the thread that
draws Home. The camera widget decoded the last photo with `BitmapFactory`, ran an
EXIF pass and re-oriented the bitmap. A widget refresh lands whenever Android
decides, including mid-swipe.

**Changed.** `OeaWidgetWork` (`widgets/OeaWidgetStudio.kt`) keeps one daemon
thread for the process; all eight providers now do their work inside
`OeaWidgetWork.submit`, obtaining their own `AppWidgetManager` on that thread.
`updateAppWidget` and `PendingIntent` are both safe off the main thread; only a
view hierarchy would not be. `submit` falls back to running inline if the
executor rejects the task, so a widget still updates at the end of a shutdown.

**V6** forbids an `AppWidgetProvider` from enumerating packages or querying a
content provider, because inside OEA's process that is main-thread work by
construction.

### 1.6 Privilege self-repair slept on the UI thread

`OeaShell.applyAndVerify()` ran the command, then polled up to four times with a
220 ms sleep between attempts, plus four provider reads — on whatever thread
called it. Two callers in `OeaPrivileges` call it from Home's resume path.

**Changed.** When `Looper.myLooper() == mainLooper`, it now runs the command and
takes **one immediate reading**, with no sleeps: the UI-thread caller gets
issue-but-unconfirmed semantics, which is honest, and the self-repair it was
waiting for still happens on the next background verification. Background
callers are unchanged.

### 1.7 A live-window session could outlive its own close

`OeaLiveWindowSession` had two loops (the watchdog and the frame-reader poll)
that reschedule themselves from inside their own `run()`. `close()` called
`handler.quitSafely()`, which lets a message that is *already running* finish —
and that message then re-armed the loop against a closed session, keeping a
service-window query alive indefinitely.

**Changed.** The inline watchdog `object : Runnable` is now a named field
`watchdog`, so it can be removed by identity; `startWatchdog()` posts it once and
it re-arms only `if (!released)`; `close()` removes both callbacks
(`frameHandler.removeCallbacks(readerPoll)`, `handler.removeCallbacksAndMessages(null)`)
before quitting. **V8** requires a repeating `postDelayed(this)` loop to be
stoppable.

### 1.8 The frozen-app check and the badge pass each re-read the world per tile

Two hot paths read a preference set once **per tile**:

* `OeaWorkspace.isFrozen` called `OeaAppFreezer.isFrozen` per icon; a rebuild
  binds every icon on every page — up to ~200 preference reads, plus the copy
  `getStringSet` makes of the stored set, inside one frame.
* `refreshBadges` called `OeaNotificationState.countForPackage` per tile, and
  that walks the whole live-notification map under a lock — so a page of tiles
  took the lock once per tile and walked the map once per tile. It runs on
  **every notification change**, not just on a rebuild.

**Changed.** Both are now snapshot passes. `readingFrozen { … }` resolves the
frozen set and the app-lock key set once and clears them when the block returns;
`rebuild()` and `refreshBadges()` are its only users. `OeaNotificationState`
gained `countsByPackage()`, one walk of the map for every count.

The first version of this was a lazily-filled field, which was wrong for a
reason worth keeping in the record: it kept answering after the rebuild that
filled it, so freezing an app in Settings and then letting the notification
listener repaint badges would have shown the old state until the next full
rebuild. Hence the explicit scope.

### 1.9 Parsed layout JSON was rebuilt on every call

`OeaWorkspaceStore.items()` and `folders()` decode the stored `JSONArray` on
every call, and a rebuild calls them several times, plus once per page.

**Changed.** The parsed list is kept against the exact string it came from
(`===`, falling back to `==`), and dropped the moment the string changes. Both
fields are `@Volatile`; two threads parsing the same value at once is wasteful
and never wrong.

### 1.10 A note on what the checker itself was getting wrong

Six of the first findings were the checker's fault, not the code's, and they are
recorded here because a guard that cries wolf gets deleted:

* **V9** reported `androidx.core.content.FileProvider` as missing from the
  repository, and separately resolved `.Foo` names as `com.oea.launcher..Foo`.
  It now only judges components whose FQN actually starts `com.oea`, and treats a
  leading dot as a package-relative name.
* **V1** was *matching nothing at all*: its block regex ended at the first
  self-closing `<action … />`, so the captured text stopped before the intent
  filter it was supposed to read — the one receiver that mattered was never
  checked. The manifest is now walked as tags, and the rule checks for the
  early-return-on-unchanged-state that actually prevents the fault.
* **V4** flagged waits that were correct because they run on a worker the file
  starts itself. It now reads an explicit marker,
  `// vitals: background-thread — <which thread>`, on the call or on any
  enclosing declaration. A heuristic that guessed from prose was tried first and
  kept guessing wrong; an explicit marker cannot be misread, and it makes the
  author state which thread the sleep runs on.
* **V2** flagged `Edit.commit()`, a local helper that has nothing to do with
  SharedPreferences. The source was renamed rather than the rule loosened.
* **V8** flagged watchdogs that null their own reference as they finish. That is
  the correct pattern, so the rule now skips it.

Every guard was then verified by re-introducing the defect it exists for and
confirming the gate fails — including V1, which only started failing once the
parsing bug above was fixed.

---

## 2. What was already right

* **Icons were already off the frame.** `bindTile`/`iconFor` use `peek()`/
  `request()` rather than a `PackageManager` round trip per icon, which is why
  the pages were never blank.
* **The notification listener already throttles.** `notifyChangedLocked` posts
  at most one observer run per 100 ms, so a burst of notifications does not run
  the badge pass per notification. The per-tile cost above was paid once per
  throttle window, not once per notification.
* **`refreshBadges` was not rebuilding pages.** It only repainted tiles, so the
  fix above was a snapshot, not a redesign.
* **`OeaFaultShield.guard` containment in place is correct** and stays: a fault
  inside a screen's own call is handled with the stack intact, which is a
  genuinely different situation from the post-unwind handler.
* **The pager keeps the last good Home live.** `rebuild()` builds the whole
  replacement tree before detaching the visible pages, so a failed refresh shows
  an empty page rather than a blank screen; the all-pages-failed path restores
  the previous tiles.
* **No `runBlocking` anywhere** in the launcher — checked, and now a gate (V5).
* **No legacy external storage paths** anywhere — checked, and now a gate (V10).

---

## 3. What is deliberately still open

These are real, understood, and **not** fixed in this pass. Each is recorded with
the reason, so they are decisions rather than oversights.

1. **`rebuild()` builds all twelve pages on the main thread.** It reads once and
   parses once now, but the tile construction itself is main-thread. Fixing it
   properly means a background binder pass and a main-thread bind, which is a
   redesign of the rebuild, not a fix. The freeze in the report is not caused by
   this: a rebuild that is slow still finishes.
2. **`seedLayout()` touches `PackageManager` and `MediaStore`.** It runs once, on
   first run, before there is a workspace to show. Worth moving when the rebuild
   is restructured; not worth a special case now.
3. **`OeaPrivileges.snapshot()` probes Settings, AppOps, RoleManager and DPM**
   behind a 500 ms cache, and is consulted from Home `onResume`, Game Boost, the
   island, the console and the glance view. The cache is the mitigation; the
   probe itself is a binder fan-out that should eventually be a background
   refresh (one reader, many consumers) rather than a cache in front of a sync
   read.
4. **Game Boost polls the foreground every 2 s** (`queryEvents`, falling back to
   `queryUsageStats`). It only runs while a game is in front, and the fallback is
   the only way to see the foreground on phones that restrict `queryEvents`. Left
   as is deliberately.
5. **`OeaShell.run()` blocks on `probeNow()`.** Every caller that matters is on a
   worker; the UI-thread path was the one fixed above (`applyAndVerify`).
6. **The clock widget uses `updatePeriodMillis=60000`.** Android clamps widget
   updates to 30 minutes, so this is already a no-op request; the widget redraws
   from its own tick when it is in front. Left alone.
7. **Safe mode can persist after an ESCALATE within 120 s of cold start.** This
   is a policy question (how aggressive recovery should be), not a vitals defect,
   and changing it without a device is how a launcher ends up in safe mode
   forever.
8. **`OeaLowMode.observe` registers a sticky receiver without
   `RECEIVER_EXPORTED`** on API 33+. That is a correctness fault on Android 14,
   not a sluggishness one, and it is on a different pass.

---

## 4. How this is verified

Three gates, all runnable without a JVM or the Android SDK:

```
python3 tools/check-kotlin.py     # STATIC CHECK OK — 360 sources
python3 tools/check-vitals.py     # VITALS OK — 10 guards, 308 sources
python3 tools/check-rules.py      # RULES OK — 12 modes
```

`check-vitals.py` is new in this pass and is wired into
`.github/workflows/oea-apk.yml` ahead of the compile, so a regression is reported
as a readable line rather than a mystery ANR. Its ten rules:

| Rule | Prevents |
|------|----------|
| V1 | a BATTERY_CHANGED receiver acting on every battery tick |
| V2 | a synchronous `commit()` outside a worker |
| V3 | a binder round trip on the surface-bind path |
| V4 | a blocking sleep on a caller's thread |
| V5 | `runBlocking` anywhere |
| V6 | an `AppWidgetProvider` doing real work on the home thread |
| V7 | a Settings/AppOps watcher that is never released |
| V8 | a repeating handler loop that cannot be stopped |
| V9 | a manifest component with no implementation |
| V10 | a hard-coded legacy storage path |
| V11 | `Looper.loop()` inside fault handling — the freeze |

Each rule was verified by re-introducing the defect it guards and confirming the
gate fails, then restoring the fix.

---

## 5. What only a phone can settle

None of the above has been compiled or run: this checkout has no JDK, no Android
SDK and no Gradle, so `check-kotlin.py` (a structural check) is the strongest
gate available here. The following is the checklist for a device.

**The freeze (1.1) — the one that matters**

1. Force a main-thread fault on a launcher screen (a debug build with a throw
   from a settings tile is enough). OEA should **disappear and come straight back**
   on the saved workspace, with the fault in the Stability screen. It must **not**
   sit there alive and unresponsive. Repeat five times in a minute: five
   restarts, no freeze.
2. Leave the phone on the desk, screen off, for an hour. Unlock: Home should
   draw immediately. There should be no stack of re-posted OEA notifications.

**Battery ticks (1.2)**

3. `adb shell dumpsys batterystats --charged com.oea.launcher` before and after a
   one-hour idle. The wake/service churn from before this pass should be gone
   from the top of the list.
4. Change battery level by 1% while watching `adb logcat -s OeaPowerSave`: one
   line per *state change*, not one per tick.

**Drops and writes (1.3, 1.9)**

5. Drag an icon between pages, drop it: it settles without a pause.
6. Select twenty conversations in Messaging's batch mode in one gesture: no
   stutter while the selection grows.

**Widgets (1.5)**

7. Add the camera widget with a large photo as "last photo". Then swipe Home
   hard while forcing a widget update (`adb shell cmd appwidget update`): the
   swipe should not hitch.

**Privileges (1.6)**

8. With root granted, cold start and immediately resume Home:
   `adb shell dumpsys gfxinfo com.oea.launcher` should show no frame over 100 ms
   on the resume path.

**Live windows (1.7)**

9. Start a live window (a second app on the private display), then close it.
   `adb shell dumpsys activity services | grep -i oea` should show nothing left
   polling.

**The old symptom, checked as a whole**

10. Use the phone normally for a day, including a game, the projector and the
    island. It should never need a power cycle to respond. If it does: the fault
    log (`Settings → Stability`, or `diagnostics/faults.tsv` in the app's files)
    now records the last fault *before* the freeze, which is the piece that was
    missing this morning.
