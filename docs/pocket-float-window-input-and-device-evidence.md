# Pocket floating window: input and startup evidence

## Window footprint and touch ownership

Pocket Float uses an OEA-owned overlay (`TYPE_ACCESSIBILITY_OVERLAY` while the
OEA floating-window service is bound; otherwise `TYPE_APPLICATION_OVERLAY`).
The overlay owns touches **inside its rectangle** so the guest app can be used;
Android should dispatch touches **outside** it to the app below because the
window is non-modal (`FLAG_NOT_TOUCH_MODAL`). When the guest needs keyboard
focus, OEA removes `FLAG_NOT_FOCUSABLE`, but must keep both non-modal and
outside-touch flags. The first outside touch also returns keyboard focus to the
app underneath.

The previous Pocket default was 88% of the screen width and 64% of the available
height. On a phone that leaves only 6% width on either side, making a normal
floating window feel close to full-screen. Pocket now opens at 78% by 56%; the
user can still drag and resize it. Non-Pocket windows retain their existing
80% by 58% default. The header chevron minimizes to a bubble; the close button
removes the overlay.

API 33+ isolated Pocket no longer starts OEA's transparent Activity host merely
to draw the guest surface. That Activity was unnecessary on this path and could
pause or cover the screen underneath while adding a task transition. OEA mini-app
Views and the API 26–32 compatibility renderer still obtain it. An isolated
guest that later requests `startActivityForResult` obtains the host on demand,
so this startup optimization does not remove the result-launch path.

The follow-up focus-lease hardening in
`pocket-play-delivery-and-float-focus.md` also prevents isolated first frame and
bubble restore from granting SCVH/overlay focus without an active text editor.
When the optional companion is absent, actual overlay window-focus loss is the
primary task-switch cleanup signal; companion pause/stop is an additional path
when a legacy/mini-app/result host does exist.

A system Home action returns to the home task; it does not, by itself, close an
application overlay. The overlay is intentionally persistent over Home so that
it can float over other apps. To clear the content area use the chevron (keep
the Pocket session alive as a bubble) or X (close it). This is separate from
touch pass-through outside the rectangle.

## Startup timing

Stability now appends `guestBindToFirstPreDrawMs` to a successful isolated
Pocket mount. It measures from the host's bind request to the guest's first
pre-draw, using a monotonic clock, and is retained across later surface rebinds
for the same attempt. Cached `bindMs`, `guestToSurfaceMs`,
`surfaceToPreDrawMs`, and mount `startupMs` further separate process/binder
acceptance, guest UI creation, and surface/pre-draw. These exclude creation of
an optional transparent float host before the mount and app work after first
pre-draw (for example WebView content paint or catalog/network refresh). They
are useful startup segments, not a promise that the full app is ready then.

## Play Store compatibility is not one failure mode

A recent Stability export contains several distinct guest-side failures:

- GTBank's `com.pairip.application.Application.attachBaseContext` fails while
  loading `libpairipcore.so` from an ABI split.
- A Flutter guest reaches native `FlutterJNI` attach and then exits with
  `SIGSEGV` in `libflutter.so`.
- Other reports show guest calls rejected by Google services because the caller
  package/UID is not the installed app's real identity, and WhatsApp's own
  Breakpad setup fails.

These are evidence of native-loader, native-runtime, and real-install-identity
limits—not evidence that every app downloaded from Play is rejected by the
store source itself. Pocket includes the installed package's base APK and split
APK paths, but it cannot give an embedded guest a separate Android UID or a
trusted Play Integrity/install identity. The export does not record installer
provenance, so those particular log entries alone cannot prove which store each
app came from. The application-owned failure must be diagnosed by package and
stack; process isolation keeps a guest failure from killing Home but does not
make an incompatible guest run.
