# TikTok Pocket layout crash — 2026-12-16

## Evidence

The supplied OEA 0.4.0-alpha21 Stability export on Infinix X6525 reports
TikTok 47.6.3, SplashActivity, failing on the guest main thread after the
SurfacePackage attached but before first frame. `FrameLayout.onMeasure` casts
`WindowManager.LayoutParams` to `FrameLayout.LayoutParams` and throws. This is
a layout type mismatch, not evidence of a Play security/integrity rejection.
The export has only eight stack frames and does not identify the particular
FrameLayout or which view replaced the parameters.

## Candidate correction

Pocket embeds each Activity's decor as a direct child of a FrameLayout, even
though Android normally treats it as a WindowManager root. Window attributes
may consequently leave WindowManager parameters on that embedded decor after
it is added. `PocketDecorFrameLayout` restores the host's match-parent FrameLayout
parameters for direct children with WindowManager parameters before and during
measurement and before layout. It does not rewrite descendants, bypass security,
or alter the real window. All Pocket Activity stack hosts share this path.
The instrumentation regression simulates the direct-child mismatch, including
replacement during measurement, and checks ordinary child parameters. This is a **hypothesis**:
the truncated trace does not prove that this direct child was the offender;
a nested guest FrameLayout would not be repaired by this change.

## Device acceptance

Build and install a same-signing-key upgrade without clearing data; reproduce
TikTok Float and Split on the same phone and app version. Check first content,
input, navigation and resize, and test an AEM app as a control. If it still
fails, export a fresh Stability log; collect a full guest logcat stack and view
hierarchy/parameter ownership with user consent before broadening the fix.
Reaching first frame does not establish login, playback or overall compatibility.
