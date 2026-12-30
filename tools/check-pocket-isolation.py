#!/usr/bin/env python3
"""Architecture invariants for Pocket's disposable cross-process UI boundary.

JVM tests prove the pure lease/deadline/navigation policies. This guard proves
that the Android wiring still uses them on every host and cannot quietly turn
the Home -> guest channel back into a synchronous call.
"""
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "oea/src/main/java/com/oea/launcher"
POCKET = SRC / "pocket"
HNS = SRC / "hns"
ANDROID = "{http://schemas.android.com/apk/res/android}"
problems: list[str] = []
checks = 0


def require(condition: bool, message: str) -> None:
    global checks
    checks += 1
    if not condition:
        problems.append(message)


def text(path: Path) -> str:
    return path.read_text(encoding="utf-8")


manifest = ET.parse(ROOT / "oea/src/main/AndroidManifest.xml").getroot()
services = {
    node.attrib.get(ANDROID + "name", ""): node
    for node in manifest.findall("./application/service")
}
for slot in range(6):
    name = f"com.oea.launcher.pocket.PocketGuestService{slot}"
    node = services.get(name)
    require(node is not None, f"missing manifest guest service {name}")
    if node is None:
        continue
    require(node.attrib.get(ANDROID + "process") == f":pocket{slot}", f"{name} has wrong process")
    require(node.attrib.get(ANDROID + "exported") == "false", f"{name} must not be exported")
    # Same UID is required for OEA's private Pocket files; process isolation is
    # the stability boundary, not Android's UID-less isolatedProcess sandbox.
    require(node.attrib.get(ANDROID + "isolatedProcess") == "false", f"{name} must share OEA UID")
    require((POCKET / f"PocketGuestService{slot}.kt").is_file(), f"{name} implementation missing")
require(
    not any(name.startswith("com.oea.launcher.pocket.PocketGuestService") and
            name.rsplit("Service", 1)[-1] not in {str(i) for i in range(6)} for name in services),
    "unexpected Pocket guest service slot",
)

service_aidl = text(ROOT / "oea/src/main/aidl/com/oea/launcher/pocket/IPocketGuestService.aidl")
callback_aidl = text(ROOT / "oea/src/main/aidl/com/oea/launcher/pocket/IPocketGuestCallback.aidl")
require("oneway interface IPocketGuestService" in service_aidl, "every Home -> guest call must be one-way")
require("requestBack(String sessionId, long requestId)" in service_aidl, "Back must be asynchronous")
require("heartbeat(String sessionId, long nonce)" in service_aidl, "guest Looper heartbeat missing")
require("rebindSurface(String sessionId, IBinder hostToken)" in service_aidl,
        "Split Swap/rotation must rebind a retained guest surface without resetting its stack")
require("SurfacePackage" in callback_aidl, "SurfacePackage callback missing")
require("oneway void onStartupStage(String stage);" in callback_aidl,
        "guest startup milestones must never synchronously wait on Home's Binder pool")
require("oneway void onGuestTouch(int actionMasked);" in callback_aidl and
        "queryTextInput(String sessionId, long requestId)" in service_aidl,
        "embedded touch/text probes must use bounded one-way IPC")
policy = text(POCKET / "PocketGuestPolicy.kt")
require("POCKET_ISOLATED_SURFACE_MIN_SDK = 33" in policy and "@ChecksSdkIntAtLeast" in policy,
        "API 30–32 lack the complete public SurfacePackage ownership/configuration bridge")
require((ROOT / "oea/src/main/aidl/android/view/SurfaceControlViewHost.aidl").is_file(), "framework SurfacePackage declaration missing")

app = text(SRC / "OeaApplication.kt")
gate = app.find("isCloneBuildProcess(process) || isPocketGuestProcess(process)")
home_init = app.find("OeaDataStore.get(this)")
require(0 <= gate < home_init, "guest processes must return before Home store/runtime/watchdog init")
require("installIsolatedWorker()" in app, "guest process must use minimal worker fault handling")

runtime = text(HNS / "OeaHnsRuntime.kt")
isolated = runtime.find("if (supportsIsolatedPocketSurface())")
fallback = runtime.find("mountPocketAsync(", isolated + 1)
require(0 <= isolated < fallback, "API 33+ isolated mount must precede legacy fallback")
require("fun navigateBack(" in runtime and "BACK_TIMEOUT_MS" in runtime, "Home-side Back deadline missing")
require(
    0 <= runtime.find("controller.requestBackOutcome") < runtime.find("main.postDelayed(fallback, BACK_TIMEOUT_MS)") and
    "if (outcome == PocketBackOutcome.UNHANDLED) onUnhandled()" in runtime,
    "mount Back watchdog must win before Home fallback, and recovery must not become root navigation",
)
require("enum class PocketBackOutcome" in policy and "RECOVERED" in policy,
        "Back must distinguish guest recovery from unhandled root navigation")
require("PocketIsolatedMount(" in runtime, "runtime does not create the isolated surface mount")
for host in ("OeaHnsFloatManager.kt", "OeaHnsHostActivities.kt"):
    body = text(HNS / host)
    require("OeaHnsRuntime.mount(" in body, f"{host} bypasses shared runtime")
    require(".goBack()" not in body, f"{host} still performs synchronous guest Back")

mount = text(HNS / "PocketIsolatedMount.kt")
for needle, message in (
    ("setZOrderOnTop(true)", "embedded SurfaceView would not receive input"),
    ("surfaceView.hostToken", "guest must receive the attached host input token"),
    ("setChildSurfacePackage(surfacePackage)", "Home must attach through SurfaceView"),
    ("surfacePackage.release()", "stale received SurfacePackage leaks"),
    ("START_TIMEOUT_MS", "startup deadline missing"),
    ("FRAME_TIMEOUT_MS", "first-frame black-surface deadline missing"),
    ("PocketHeartbeatDecision.EXPIRED", "runtime Looper hang detection missing"),
    ("shouldForceKillPocketProcess", "PID identity/binder kill gate missing"),
    ("shouldRetirePocketSlot", "live hand-off process lifetime gate missing"),
    ("BACK_REPLY_TIMEOUT_MS", "mount must expire ignored Back requests itself"),
    ("completeBacks(owner, PocketBackOutcome.RECOVERED)", "guest failure must not drain Back as host root navigation"),
    ("expired.value.callback(PocketBackOutcome.RECOVERED)", "Back watchdog must preserve its recovery UI and Split peer"),
    ("owner.reportedFailure = decoded", "guest JVM report must be retained before death can overtake main"),
    ("PocketGuestExitDiagnostics.lookup(", "unreported process death must query Android exit evidence"),
    ("PROCESS_EXIT_TIMEOUT_MS", "exit-info lookup needs a bounded Home UI deadline"),
    ("originProcess = guestProcess", "isolated fault export must supply guest process/PID provenance"),
    ("keep startRequested=true", "process death must not auto-relaunch during exit diagnostics"),
    ("reconcileSurfaceAttachment", "detached SurfaceView must rebind after Swap/rotation"),
    ("owner.service?.rebindSurface(owner.sessionId, token)", "retained guest surface rebind call missing"),
    ("mayForwardExternalIntent", "host self-package navigation guard missing"),
    ("PocketResultRouter.launch", "external Activity results must route through a real OEA Activity"),
    ("owner.startupOrdinal.compareAndSet(current, incoming)", "guest startup stages must be monotonic across Binder threads"),
    ("frames = origin.frames", "native process death must export the tombstone frames, not Home observer frames"),
    ("frames = initialOrigin.frames", "an unknown guest thread must not inherit Home's processEnded stack"),
    ("errorClass = \"PocketGuestProcessExit\"", "Home process observation must not masquerade as a guest IllegalStateException"),
    ("pocketTerminalMountDiagnostics(", "terminal native exit evidence must precede older mount diagnostics"),
    ("shouldGrantEmbeddedWindowFocus(overlayInputMode, hostResumed, embeddedFocusRequested)",
     "Float first frame must not grant SCVH focus outside an active text lease"),
    ("TEXT_INPUT_REPLY_TIMEOUT_MS", "guest text-input query needs a non-fatal Home deadline"),
    ("owner.textInputs.take(requestId)", "late text-input replies must be removed before completion"),
    ("syncEmbeddedFocus(regrant = true)", "SurfacePackage rebind must re-grant an active embedded lease"),
    ("startupMs=$totalMs", "isolated mount must separate startup phases from catalog timing"),
):
    require(needle in mount, message)

service = text(POCKET / "PocketGuestService.kt")
for needle, message in (
    ("SurfaceControlViewHost(viewContext, display, hostToken)", "guest must construct SCVH with host token"),
    ("windowContextAttached(owner)", "non-throwing WindowContext attachment failure must be detected"),
    ("pocketConfigurationApplied(sized, derived.resources.configuration)", "derived WindowContext must apply pane configuration"),
    ("surface.setView(view, session.width, session.height)", "guest View must mount into SCVH"),
    ("SurfaceControlViewHost.SurfacePackage(retained)", "outbound package needs independent ownership"),
    ("sendSurfacePackage(session)", "initial mount and rebind must share package ownership handling"),
    ("outbound.release()", "guest must release its outbound package copy"),
    ("surface.relayout(session.width, session.height)", "remote resize missing"),
    ("notifyConfigurationChanged", "remote configuration forwarding missing"),
    ("PocketGuestFatalReporter.install", "uncaught guest fault flush missing"),
    ("prepareWebViewStorage(recordId)", "per-process WebView data suffix missing"),
    ("Binder.getCallingUid() != Process.myUid()", "guest endpoint must remain same-UID"),
    ("retirement.retireIfCurrent(token)", "guest self-retirement must reject stale rebind generations"),
    ("touchObservingRoot(session, guestView)", "SCVH content touches must be observed inside the guest ViewRoot"),
    ("!session.closed && session.touchReporting", "only Float listeners may enable guest touch IPC"),
    ("imm?.isActive(focused)", "WebView/Compose need an active input connection, not text capability alone"),
    ("focused is EditText && focused.onCheckIsTextEditor()", "native editor timing fallback missing"),
):
    require(needle in service, message)
require("if (!hasClient)" not in service, "unsynchronized guest retirement race has returned")
require("main.post { sessions.values.toList()" not in service,
        "onUnbind must not close a later snapshot containing a newly rebound session")
open_body = service[service.find("override fun open("):service.find("override fun relayout(")]
require(0 <= open_body.find("callback.onAccepted(Process.myPid())") < open_body.find("prepareWebViewStorage(recordId)"),
        "guest PID and WebView milestone must be published before optional WebView native initialization")
exit_diagnostics = text(POCKET / "PocketGuestExitDiagnostics.kt")
require("getHistoricalProcessExitReasons" in exit_diagnostics and "pocket-exit-info" in exit_diagnostics,
        "ApplicationExitInfo Binder reads must stay off Home's main thread")
require("info.subReason" not in exit_diagnostics and "getSubReason(" not in exit_diagnostics,
        "exit diagnostics must not depend on hidden ApplicationExitInfo.getSubReason")
require("REASON_CRASH_NATIVE" in exit_diagnostics and "PocketNativeTombstoneParser.parse(input, info.pid)" in exit_diagnostics,
        "native exit diagnostics must decode Android's protobuf tombstone for the exact PID")
tombstone = text(POCKET / "PocketNativeTombstone.kt")
require("MAX_INPUT_BYTES = 8 * 1024 * 1024" in tombstone and "readBytes(" not in tombstone,
        "native tombstone parsing must be streaming and strictly byte-bounded")
require("if (pid != expectedPid) return null" in tombstone,
        "a tombstone for another PID must never be attributed to this guest")
require("selectPocketGuestExitEvidence" in policy and "retireIfCurrent" in policy,
        "pure exit matching and retirement generation policies missing")
barrier = text(POCKET / "PocketCrashBarrier.kt")
require("OeaFaultShield.noteGuest(" in barrier and "originThread = report.threadName" in barrier,
        "Pocket fault records must distinguish guest origin from Home observer")
game_boost = text(ROOT / "oea/src/main/java/com/oea/launcher/gameboost/OeaGameBoostService.kt")
require("Exclude the whole OEA process before expanding pkgList" in game_boost,
        "GameBoost must not target an OEA :pocketN process through a secondary pkgList entry")

stack = text(POCKET / "PocketActivityStack.kt")
session = text(POCKET / "PocketSession.kt")
require(session.count("advanceStage(Stage.") == 6 and "onStageChanged(next)" in session,
        "all six PocketSession startup transitions must publish their existing stage observer")
context = text(POCKET / "PocketContext.kt")
require(
    "if (route(intent, target, requestCode, options)) return null" in stack,
    "null-Activity Instrumentation callers can bypass self-package routing",
)
require(
    0 <= session.find("created.installRouting()") < session.find("environment.requireApplication()"),
    "Pocket routing must exist before Application.onCreate",
)
require("environment.activeRouting" in context and "routing?.external" in context and "routing?.fault" in context,
        "Context navigation must use one contained atomic routing snapshot")
require("else if (!mayForwardExternalIntent(" in context and
        "resolvePocketIntent(environment.sourceContext.packageManager, intent)" in context and
        "Contained navigation after Pocket teardown" in context,
        "an absent router after teardown must consume resolved self-intents and contain late failures")
require("environment.uninstallRouting(environmentRouting)" in stack,
        "closing a newer window must restore the surviving window router")
require("resourceOverride = windowResources" in stack and "windowResources.updateConfiguration" in stack,
        "each embedded Activity stack must own its pane-sized Resources")
store = text(POCKET / "PocketStore.kt")
require("awaitReaped(witnesses," in store and "Pocket data was NOT erased" in store,
        "Pocket reset/delete must await confirmed guest reaping and fail closed")

require("PocketStore.reconcileLauncherAsync(appCtx, it)" in runtime and
        "launcherReconcileExecutor" in store,
        "launcher reconciliation must stay off Float's main/first-frame path")
reconcile_body = store[store.index("private fun reconcileLauncher("):store.index("private fun installedLauncherClass(")]
require("@Synchronized" not in reconcile_body and
        reconcile_body.index("installedLauncherClass(") < reconcile_body.index("synchronized(this)"),
        "launcher PackageManager IPC must not hold the store monitor needed by Float's main thread")
floating = text(HNS / "OeaHnsFloatManager.kt")
require("controller.setOverlayInputMode(true)" in floating and
        "session.controller.queryTextInput(deliver)" in floating and
        "session.focusLease.expire(token)" in floating,
        "Float content focus must use the bounded generation-checked editor lease")
restore_body = floating[floating.find("fun restoreSession("):floating.find("fun closeSession(")]
require("releaseTextFocus(session)" in restore_body and
        "setWindowKeyboardFocus(session, true)" not in restore_body,
        "bubble restore must never borrow text focus")
require("stack.addView(footer" in floating, "Float resize grip needs its Home-owned footer outside Z-on-top surface")
require("windowRoot.addView(resizeHandle" not in floating, "guest Z-on-top surface would cover Float resize grip")
require("findOnBackInvokedDispatcher()" in floating and "releaseOverlayBack(session)" in floating,
        "Float must register and release Android 13 gesture Back on its overlay ViewRootImpl")
require("KEYCODE_BACK" in floating and "onUnhandled = atRoot" in floating and "minimiseSession(session)" in floating,
        "Float key/header Back must share the non-blocking root-to-bubble policy")
require("openForHandoff(" in floating and "OeaHnsHostActivity.open(" not in floating,
        "Float Expand must wait for a destination acknowledgement before closing its live session")
float_policy = text(HNS / "OeaHnsFloatWindowPolicy.kt")
require("widthFraction = 0.78f" in float_policy and "heightFraction = 0.56f" in float_policy,
        "Pocket Float must leave a tappable region of the underlying screen by default")
require("requiresActivityHost(record.pocket, supportsIsolatedPocketSurface())" in floating,
        "API 33+ isolated Pocket must not start an unnecessary transparent Activity host")
require("keyboardFocusFlags(p.flags, focusable)" in floating and
        "FLAG_NOT_TOUCH_MODAL" in float_policy and "FLAG_WATCH_OUTSIDE_TOUCH" in float_policy and
        "MotionEvent.ACTION_OUTSIDE" in floating,
        "taking IME focus must not make Pocket Float modal to outside touches")
require("guestBindToFirstPreDrawMs=" in mount,
        "Pocket Float Stability evidence must include measured guest bind-to-first-frame latency")
external_launch = mount[mount.find("private fun launchExternal("):]
require("OeaHnsFloatHostActivity.obtain(" in external_launch and "if (host != null)" in external_launch,
        "a lazily created Activity host must still support guest startActivityForResult")
float_host = text(HNS / "OeaHnsFloatHostActivity.kt")
require("HOST_START_TIMEOUT_MS = 5_000L" in float_host and "releaseIfUnused()" in float_host,
        "transparent Float host startup must be bounded and failed mounts must release it")
require(float_host.count("OeaHnsFloatManager.onHostTaskFocusLost()") >= 2,
        "companion pause/stop must revoke every Float text-focus lease")
hosts = text(HNS / "OeaHnsHostActivities.kt")
require(hosts.count("openFloatingForHandoff(") == 2,
        "full-screen and Split must close their source only after actual Float attachment")
require("HANDOFF_TIMEOUT_MS = 5_000L" in hosts and "completeHandoff(handoffId, true, null)" in hosts,
        "background Activity launch refusal must not silently destroy a hand-off source")
require("backTargetsTop" in hosts and "onUnhandled = onClosePane" in hosts and "onTimeout = close" not in hosts,
        "Split Back must follow the active pane and never kill its peer on timeout")

if problems:
    for problem in problems:
        print("FAIL", problem, file=sys.stderr)
    sys.exit(1)
print(f"POCKET ISOLATION OK — {checks} architecture guards")
