# Pocket on-device matrix — slice 6 sign-off

Date: 2026-12-12 · Status: **pending device** — every step runs on the
target phone (the Infinix/XOS device from the display-gate investigation);
CI cannot stand in for it. Sign-off in the table below flips slice 6 to
shipped and is the gate for turning the pocket switch on by default.

Prereqs: a build containing slices 1–5 installed over the existing OEA (same
signature, upgrades in place); the original app under test (WhatsApp) **is
installed and signed in normally** — the pocket runs the original's APK from
its own data, it does not replace the original.

## Matrix

| # | Step | Expected |
|---|------|----------|
| 1 | H&S → Settings → enable **Pocket apps (virtual)** | Switch on; its copy states the native-crash limit. Off by default everywhere until this matrix signs off. |
| 2 | Pocket tab → **+ Add Pocket App** → pick WhatsApp | Sheet lists device apps only (no OEA, no clones); entry appears in Pocket with `Pocket app — runs inside OEA`. |
| 3 | Pick WhatsApp a second time (via + again) | WhatsApp is not offered (one entry per app); if raced, `already has a Pocket entry` — never a second record. |
| 4 | Check Home, search, all-apps for the pocket entry | Absent everywhere — Pocket is H&S-only. |
| 5 | Tap the pocket entry (full-screen in H&S) | WhatsApp's own UI opens **in-process** — no install prompt, no browser stand-in. |
| 6 | Sign up / sign in inside the pocket | Full UI stack works; TLS succeeds (OEA's INTERNET permission); after force-stopping OEA and relaunching, still signed in (instance data dir holds the session). |
| 7 | Float from the **pocket entry** | Opens in an OEA floating window showing the pocket's account. |
| 8 | Float from the **original** record — Home / all-apps long-press, or a row in the OEA FLOAT workspace panel — with switch on | Shows **the pocket's account** (float-from-any-record targeting), not the original's login. The workspace panel is a float door too: a pocketed platform there opens the pocket, never a projection. |
| 9 | Float from a **clone** record of the same app with switch on | Same: the pocket's account — one instance, any door. |
| 10 | Ball: minimise and restore the floating pocket window | Session survives; no re-login; window restores with the app's state. |
| 11 | Split a pair including a pocketed app | The pocket's half opens in-process (or an honest pocket result — never an install offer). |
| 12 | Crash drill: a fault thrown inside the pocket session (a throw-on-tap in a fixture app, or any pocket fault on-device) | Only that window closes, on the contained-failure notice; logcat `PocketCrash` shows `record=… component=…` naming stage + top frame; the same line is in Stability; **OEA Home stays alive**. |
| 13 | Restart persistence: force-stop OEA → relaunch → reopen pocket | Entry still there (JSON round-trip), still signed in, no duplicate entries. |
| 14 | Switch **off** → float the original | Behaves exactly as before this feature: original floats itself / install path as usual — no pocket swap. |

## Known limits to observe (not failures)

- WebView-based logins share the process's single WebView data directory
  (documented v1 limit; native login UI — WhatsApp's — is unaffected).
- A crash in **native code** inside the shared process is not containable —
  step 12 only covers JVM-level faults, which is what the enable copy says.
- Push/FCM, widgets, jobs/alarms, `android:process` apps and Play Integrity
  are out of scope by design (see the engine doc's "What breaks").

## Sign-off

| Gate | Result |
|------|--------|
| Matrix steps 1–14 pass | ☐ pending |
| Crash drill contained (step 12) | ☐ pending |
| Persistence holds (step 13) | ☐ pending |
| Enable for the user's phone (default on) | ☐ pending — after all of the above |
