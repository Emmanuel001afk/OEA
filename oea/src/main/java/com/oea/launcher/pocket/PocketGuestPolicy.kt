package com.oea.launcher.pocket

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import java.util.UUID
import kotlin.math.roundToInt

internal const val POCKET_ISOLATED_SURFACE_MIN_SDK = 33

/**
 * API 31 added independent SurfacePackage copies; API 33 added the public
 * configuration/detach bridge. Lower versions keep the compatibility renderer.
 */
@ChecksSdkIntAtLeast(api = POCKET_ISOLATED_SURFACE_MIN_SDK)
internal fun supportsIsolatedPocketSurface(): Boolean =
    supportsIsolatedPocketSurface(Build.VERSION.SDK_INT)

internal fun supportsIsolatedPocketSurface(sdkInt: Int): Boolean =
    sdkInt >= POCKET_ISOLATED_SURFACE_MIN_SDK

internal object PocketGuestSlots {
    const val COUNT = 6
    private const val CLASS_PREFIX = "com.oea.launcher.pocket.PocketGuestService"

    fun componentClass(slot: Int): String {
        require(slot in 0 until COUNT) { "Invalid Pocket guest slot $slot" }
        return CLASS_PREFIX + slot
    }

    fun processSuffix(slot: Int): String {
        require(slot in 0 until COUNT) { "Invalid Pocket guest slot $slot" }
        return "pocket$slot"
    }

    fun processName(applicationId: String, slot: Int): String =
        applicationId + ":" + processSuffix(slot)

    fun slotForProcess(processName: String?): Int? {
        val suffix = processName?.substringAfter(':', missingDelimiterValue = "") ?: return null
        if (!suffix.startsWith("pocket")) return null
        val slot = suffix.removePrefix("pocket").toIntOrNull() ?: return null
        return slot.takeIf { it in 0 until COUNT && suffix == processSuffix(it) }
    }

    fun isGuestProcess(processName: String?): Boolean = slotForProcess(processName) != null
}

/**
 * Home-side lease table. Different Pocket records never share a guest process;
 * a second host for the SAME live record may share it during Float/full-screen
 * hand-off. A released process slot stays quarantined briefly so Retry cannot
 * accidentally reuse a surviving ClassLoader or native library.
 */
internal class PocketGuestSlotAllocator(
    private val slotCount: Int = PocketGuestSlots.COUNT,
    private val quarantineMs: Long = 1_500L
) {
    internal data class Lease(val sessionId: String, val recordId: String, val slot: Int)
    private val leases = LinkedHashMap<String, Lease>()
    private val quarantinedUntil = HashMap<Int, Long>()
    /** Last PID a live session reported for its slot; see [noteGuestProcessEnded]. */
    private val processPids = HashMap<String, Int>()

    @Synchronized
    fun acquire(sessionId: String, recordId: String, nowMs: Long): Lease? {
        require(sessionId.isNotBlank() && recordId.isNotBlank())
        leases[sessionId]?.let { existing ->
            require(existing.recordId == recordId) { "A session cannot change Pocket record" }
            return existing
        }
        quarantinedUntil.entries.removeAll { it.value <= nowMs }
        val live = leases.values
        val sameRecord = live.firstOrNull { it.recordId == recordId && !isQuarantined(it.slot, nowMs) }
        val slot = sameRecord?.slot
            ?: (0 until slotCount).firstOrNull { candidate ->
                live.none { it.slot == candidate } && !isQuarantined(candidate, nowMs)
            }
            ?: return null
        return Lease(sessionId, recordId, slot).also { leases[sessionId] = it }
    }

    /**
     * Records the PID a session's guest reported.
     *
     * A bound Service whose process is killed while bound keeps its connection
     * entry, so `bindService` does not start a new process: Android hands back
     * a binder that answers nothing. Without this fact Home cannot tell that
     * apart from a slow guest start, and waits out the 40 s startup deadline on
     * a screen that will never draw. [onGuestProcessEnded] uses it to retire the
     * slot instead.
     */
    @Synchronized
    fun noteGuestPid(sessionId: String, pid: Int) {
        if (pid <= 0) return
        if (leases.containsKey(sessionId)) processPids[sessionId] = pid
    }

    /**
     * The slot died on us. Returns true only when [pid] is the guest this slot
     * was actually running, so a late death report from an older attempt can
     * never end a session that has since been reborn in the same slot.
     */
    @Synchronized
    fun onGuestProcessEnded(sessionId: String, pid: Int, nowMs: Long): Boolean {
        val known = processPids[sessionId] ?: return false
        val lease = leases[sessionId] ?: return false
        if (pid <= 0 || pid != known) return false
        processPids.remove(sessionId)
        leases.remove(sessionId)
        if (leases.values.none { it.slot == lease.slot }) {
            quarantinedUntil[lease.slot] = nowMs + quarantineMs
        }
        return true
    }

    @Synchronized
    fun release(sessionId: String, nowMs: Long): Lease? {
        processPids.remove(sessionId)
        val removed = leases.remove(sessionId) ?: return null
        if (leases.values.none { it.slot == removed.slot }) {
            quarantinedUntil[removed.slot] = nowMs + quarantineMs
        }
        return removed
    }

    @Synchronized
    fun quarantine(slot: Int, nowMs: Long) {
        require(slot in 0 until slotCount)
        quarantinedUntil[slot] = maxOf(quarantinedUntil[slot] ?: Long.MIN_VALUE, nowMs + quarantineMs)
    }

    @Synchronized
    fun leasesForRecord(recordId: String): List<Lease> =
        leases.values.filter { it.recordId == recordId }

    @Synchronized
    fun snapshot(): List<Lease> = leases.values.toList()

    private fun isQuarantined(slot: Int, nowMs: Long): Boolean =
        (quarantinedUntil[slot] ?: Long.MIN_VALUE) > nowMs
}

/** Pure process-kill gate: never signal a recycled or unrelated PID. */
internal fun shouldForceKillPocketProcess(
    pid: Int,
    binderAlive: Boolean,
    expectedProcess: String,
    procCmdline: String?
): Boolean {
    if (pid <= 0 || !binderAlive) return false
    // hidepid/EACCES (null) falls back to the live same-UID Binder. A readable
    // but empty/different cmdline (including a zombie/recycled PID) never does.
    if (procCmdline == null) return true
    val actual = procCmdline.substringBefore('\u0000').trim()
    return actual == expectedProcess
}

/** True only when the original guest can no longer hold files open. */
internal fun isPocketGuestReaped(
    pid: Int,
    binderAlive: Boolean,
    expectedProcess: String,
    procCmdline: String?
): Boolean {
    if (pid <= 0) return true
    if (binderAlive || procCmdline == null) return false
    // A missing /proc entry is passed as empty by the worker. A zombie also
    // has an empty cmdline and has already closed its file descriptors. Any
    // different name means the numeric PID was recycled after the guest died.
    return procCmdline.substringBefore('\u0000').trim() != expectedProcess
}

internal fun shouldRetirePocketSlot(forceEvenIfShared: Boolean, slotStillLeased: Boolean): Boolean =
    forceEvenIfShared || !slotStillLeased

/**
 * Generation gate for a guest service's delayed self-retirement.
 *
 * Checking a Boolean outside the monitor and then calling killProcess races a
 * new onBind/open. retireIfCurrent holds this monitor through the kill action,
 * so a client either invalidates the token first or connects before retirement
 * is scheduled; it can never slip between the check and the signal.
 */
internal class PocketGuestRetirement {
    private var client = false
    private var generation = 0L

    @Synchronized fun onClientConnected() {
        client = true
        generation++
    }

    @Synchronized fun onClientDisconnected() {
        client = false
        generation++
    }

    @Synchronized fun hasClient(): Boolean = client

    @Synchronized fun retirementToken(): Long? {
        if (client) return null
        generation++
        return generation
    }

    @Synchronized fun retireIfCurrent(token: Long, retire: () -> Unit): Boolean {
        if (client || token != generation) return false
        generation++ // single winner even if an executor accidentally runs a duplicate
        retire()
        return true
    }
}

internal enum class PocketGuestExitKind {
    UNKNOWN,
    EXIT_SELF,
    SIGNALED,
    LOW_MEMORY,
    CRASH,
    CRASH_NATIVE,
    ANR,
    INITIALIZATION_FAILURE,
    PERMISSION_CHANGE,
    EXCESSIVE_RESOURCE_USAGE,
    USER_REQUESTED,
    USER_STOPPED,
    DEPENDENCY_DIED,
    OTHER,
    FREEZER
}

/** Android-owned ApplicationExitInfo evidence, kept free of framework classes for JVM tests. */
internal data class PocketGuestExitEvidence(
    val pid: Int,
    val processName: String,
    val kind: PocketGuestExitKind,
    val rawReason: Int,
    val status: Int,
    val description: String,
    val importance: Int,
    val pssKb: Long,
    val rssKb: Long,
    val timestampMs: Long,
    val traceSummary: String = "",
    /** Best-effort subtype from Android's public diagnostic string; 0 when unavailable. */
    val subReason: Int = 0,
    val systemSummary: String = "",
    val nativeCrash: PocketNativeCrashSummary? = null
)

/** Reject recycled PIDs, another slot's death and stale/future exit records. */
internal fun selectPocketGuestExitEvidence(
    candidates: List<PocketGuestExitEvidence>,
    pid: Int,
    processName: String,
    disconnectedAtMs: Long,
    processStartedAtMs: Long = Long.MIN_VALUE
): PocketGuestExitEvidence? = candidates
    .asSequence()
    .filter {
        it.pid == pid && it.processName == processName &&
            it.timestampMs >= processStartedAtMs &&
            it.timestampMs >= disconnectedAtMs - 10_000L &&
            it.timestampMs <= disconnectedAtMs + 60_000L
    }
    .maxByOrNull { it.timestampMs }

internal fun pocketExitSignalName(status: Int): String = when (status) {
    4 -> "SIGILL"
    5 -> "SIGTRAP"
    6 -> "SIGABRT"
    7 -> "SIGBUS"
    8 -> "SIGFPE"
    9 -> "SIGKILL"
    11 -> "SIGSEGV"
    15 -> "SIGTERM"
    31 -> "SIGSYS"
    else -> "signal $status"
}

/**
 * getSubReason() is @hide, but ApplicationExitInfo.toString() publicly includes
 * `subreason=N (...)` on AOSP. Like getDescription(), that text has no stable
 * cross-OEM format contract, so this is supplemental best-effort evidence only.
 */
internal fun pocketExitSubReasonFromSummary(summary: String): Int =
    Regex("(?:^|\\s)subreason=(\\d+)(?:\\s|\\()").find(summary)
        ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

/** Stable API 33 ApplicationExitInfo subreason numbers, kept JVM-testable. */
internal fun pocketExitSubReasonName(subReason: Int): String = when (subReason) {
    1 -> "WAIT_FOR_DEBUGGER"
    2 -> "TOO_MANY_CACHED"
    3 -> "TOO_MANY_EMPTY"
    4 -> "TRIM_EMPTY"
    5 -> "LARGE_CACHED"
    6 -> "MEMORY_PRESSURE"
    7 -> "EXCESSIVE_CPU"
    8 -> "SYSTEM_UPDATE_DONE"
    9 -> "KILL_ALL_FG"
    10 -> "KILL_ALL_BG_EXCEPT"
    11 -> "KILL_UID"
    12 -> "KILL_PID"
    13 -> "INVALID_START"
    14 -> "INVALID_STATE"
    15 -> "IMPERCEPTIBLE"
    16 -> "REMOVE_LRU"
    17 -> "ISOLATED_NOT_NEEDED"
    18 -> "CACHED_IDLE_FORCED_APP_STANDBY"
    19 -> "FREEZER_BINDER_IOCTL"
    20 -> "FREEZER_BINDER_TRANSACTION"
    21 -> "FORCE_STOP"
    22 -> "REMOVE_TASK"
    23 -> "STOP_APP"
    24 -> "KILL_BACKGROUND"
    25 -> "PACKAGE_UPDATE"
    else -> "SUBREASON_$subReason"
}

private fun cleanExitText(raw: String, limit: Int): String =
    raw.replace(Regex("\\s+"), " ").trim().take(limit)

internal fun pocketGuestExitDetail(evidence: PocketGuestExitEvidence): String = buildString {
    append("androidExit=").append(evidence.kind.name).append('(').append(evidence.rawReason).append(')')
    append(" status=").append(evidence.status)
    if (evidence.subReason != 0) {
        append(" subReason=").append(pocketExitSubReasonName(evidence.subReason))
            .append('(').append(evidence.subReason).append(')')
    }
    if (evidence.kind == PocketGuestExitKind.SIGNALED || evidence.kind == PocketGuestExitKind.CRASH_NATIVE) {
        append('/').append(pocketExitSignalName(evidence.status))
    }
    append(" pid=").append(evidence.pid)
    append(" process=").append(evidence.processName)
    append(" importance=").append(evidence.importance)
    append(" pssKb=").append(evidence.pssKb).append(" rssKb=").append(evidence.rssKb)
    append(" exitedAt=").append(evidence.timestampMs)
    evidence.nativeCrash?.let { append(pocketNativeCrashDetail(it)) }
    if (evidence.kind == PocketGuestExitKind.CRASH_NATIVE && evidence.nativeCrash == null) {
        append(" nativeTrace=\"unavailable or unreadable; faulting thread/library unknown\"")
    }
    if (evidence.description.isNotBlank()) {
        append(" system=\"").append(cleanExitText(evidence.description, 220)).append('"')
    }
    if (evidence.systemSummary.isNotBlank()) {
        append(" record=\"").append(cleanExitText(evidence.systemSummary, 320)).append('"')
    }
    if (evidence.traceSummary.isNotBlank()) {
        append(" trace=\"").append(cleanExitText(evidence.traceSummary, 360)).append('"')
    }
}.take(3_600)

internal const val POCKET_MOUNT_DIAGNOSTIC_LIMIT = 5_200

/** Terminal exit evidence must win the snapshot budget over older startup chatter. */
internal fun pocketTerminalMountDiagnostics(prior: String, exitDetail: String, fault: String): String {
    val terminal = listOf(exitDetail.trim(), fault.trim()).filter { it.isNotEmpty() }.joinToString(" ")
    val history = prior.trim().takeLast(1_200)
    return (terminal + if (history.isEmpty()) "" else " prior=$history")
        .take(POCKET_MOUNT_DIAGNOSTIC_LIMIT)
}

/** Human wording follows Android's evidence; it never guesses native vs LMK vs self-kill. */
internal fun pocketGuestExitMessage(evidence: PocketGuestExitEvidence, phase: String = "unknown"): String {
    val status = if (evidence.status > 0 &&
        (evidence.kind == PocketGuestExitKind.SIGNALED || evidence.kind == PocketGuestExitKind.CRASH_NATIVE)
    ) {
        "${pocketExitSignalName(evidence.status)} (${evidence.status})"
    } else {
        "status ${evidence.status}"
    }
    val core = when (evidence.kind) {
        PocketGuestExitKind.CRASH_NATIVE -> evidence.nativeCrash?.let {
            pocketNativeCrashMessage(it, evidence.status)
        } ?: ("Android confirmed a native crash in the guest process ($status), but no readable native " +
            "tombstone was available; the faulting thread/library is unknown. Home stayed alive; " +
            "process isolation contains the crash but does not make the guest app compatible.")
        PocketGuestExitKind.CRASH ->
            "Android confirmed an uncaught JVM crash in the guest process, but its detailed report " +
                "did not reach Home before disconnection."
        PocketGuestExitKind.SIGNALED -> if (evidence.status == 9) {
            "Android reported SIGKILL (9) for the guest process. This can be OEM/LMK memory pressure " +
                "on devices without LMK reporting, force-stop, or an explicit kill—not a JVM crash."
        } else {
            "Android reported that a signal ended the guest process ($status)."
        }
        PocketGuestExitKind.LOW_MEMORY ->
            "Android's low-memory killer ended the guest process. Home stayed alive and Pocket data was kept."
        PocketGuestExitKind.ANR ->
            "Android ended the guest process for an ANR (application not responding)."
        PocketGuestExitKind.EXIT_SELF ->
            "The guest process exited itself with code ${evidence.status}. If its window was still open, " +
                "this points to process retirement/lifecycle code rather than a guest Java crash."
        PocketGuestExitKind.INITIALIZATION_FAILURE ->
            "Android could not initialise the guest process before the UI started."
        PocketGuestExitKind.FREEZER ->
            "Android's app freezer ended the guest process."
        PocketGuestExitKind.USER_REQUESTED ->
            "Android reports a user/system force-stop or task removal ended the guest process."
        PocketGuestExitKind.PERMISSION_CHANGE ->
            "Android ended the guest process after a runtime permission change."
        PocketGuestExitKind.EXCESSIVE_RESOURCE_USAGE ->
            "Android ended the guest process for excessive resource use."
        PocketGuestExitKind.USER_STOPPED -> "Android stopped the Android user running the guest process."
        PocketGuestExitKind.DEPENDENCY_DIED -> "A process dependency of the guest service died."
        PocketGuestExitKind.OTHER -> if (evidence.subReason != 0) {
            "Android ended the guest process (${pocketExitSubReasonName(evidence.subReason)})."
        } else {
            "Android ended the guest process for a system/other reason."
        }
        PocketGuestExitKind.UNKNOWN -> "Android recorded the guest exit with an unknown reason."
    }
    val system = cleanExitText(evidence.description, 220)
    val safePhase = cleanExitText(phase, 48).ifEmpty { "unknown" }
    val sub = if (evidence.subReason == 0) "" else {
        " subreason=${pocketExitSubReasonName(evidence.subReason)}"
    }
    return "[${evidence.kind.name} status=${evidence.status}$sub phase=$safePhase] " + core +
        (if (system.isEmpty()) "" else " Android detail: $system")
}

// Explicit protocol order: Stage's enum order is diagnostic taxonomy, not a timeline.
private val POCKET_GUEST_STARTUP_STAGES = listOf(
    Stage.WEBVIEW,
    Stage.WINDOW_CONTEXT,
    Stage.SURFACE_HOST,
    Stage.ATTACH,
    Stage.RESOLVE,
    Stage.LOAD,
    Stage.APPLICATION,
    Stage.CREATE_VIEW,
    Stage.MOUNT,
    Stage.VIEW_ATTACH,
    Stage.SURFACE_TRANSFER
)

/** Only protocol-known stages may advance Home's monotonic guest startup observation. */
internal fun pocketGuestStartupOrdinal(raw: String?): Int {
    if (raw == null || raw.length > 40) return -1
    val stage = Stage.entries.firstOrNull { it.name == raw } ?: return -1
    return POCKET_GUEST_STARTUP_STAGES.indexOf(stage)
}

internal fun pocketGuestStartupPhase(ordinal: Int): String =
    POCKET_GUEST_STARTUP_STAGES.getOrNull(ordinal)
        ?.name?.lowercase()?.replace('_', '-') ?: "startup-after-bind"

internal fun pocketWebViewSuffix(recordId: String): String {
    val safe = buildString {
        recordId.take(64).forEach { ch -> append(if (ch.isLetterOrDigit() || ch == '_') ch else '_') }
    }.trim('_')
    return "oea_pocket_" + safe.ifEmpty { UUID.nameUUIDFromBytes(recordId.toByteArray()).toString().replace("-", "") }
}

/** Latest-active router with restoration of the surviving window on close. */
internal class PocketLatestRouter<T> {
    private val active = ArrayList<T>()
    @Synchronized fun install(value: T) {
        active.remove(value)
        active += value
    }
    @Synchronized fun uninstall(value: T) { active.remove(value) }
    @Synchronized fun current(): T? = active.lastOrNull()
    @Synchronized fun size(): Int = active.size
}

internal enum class PocketNavigationDisposition { ROUTE_INTERNAL, CONSUME_CLOSED, FORWARD_EXTERNAL }

internal fun pocketNavigationDisposition(closed: Boolean, internal: Boolean): PocketNavigationDisposition = when {
    !internal -> PocketNavigationDisposition.FORWARD_EXTERNAL
    closed -> PocketNavigationDisposition.CONSUME_CLOSED
    else -> PocketNavigationDisposition.ROUTE_INTERNAL
}

/**
 * The PackageManager answer for an implicit Intent. `resolvedPackage` is the
 * activity Android would choose; `candidatePackages` is the complete matching
 * set. Keeping both matters: a single preferred activity must not hide another
 * app that would also participate in the same Intent resolution.
 */
internal data class PocketIntentResolution(
    val resolvedPackage: String?,
    val candidatePackages: List<String?>,
    /** False when PackageManager could not provide a trustworthy answer. */
    val complete: Boolean = true
)

/** Resolve only implicit Intents; explicit component/package decisions are local and need no IPC. */
internal fun resolvePocketIntent(
    packageManager: PackageManager,
    intent: Intent
): PocketIntentResolution? {
    if (intent.component != null || intent.`package` != null) return null
    return runCatching {
        val resolvedPackage = packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
        val candidatePackages = packageManager.queryIntentActivities(intent, 0)
            .map { it.activityInfo?.packageName }
        PocketIntentResolution(resolvedPackage, candidatePackages)
    }.getOrElse {
        // Do not turn a PackageManager/SecurityException into permission to
        // launch an unknown implicit Intent in the real installed app.
        PocketIntentResolution(null, emptyList(), complete = false)
    }
}

/**
 * Whether an Intent belongs to the app being emulated. Explicit targets are
 * decided locally; if either explicit surface names the source package, fail
 * closed instead of forwarding a contradictory Intent. For an implicit Intent,
 * require one complete, unambiguous, source-only resolution. A mixed or failed
 * resolution is not a safe Pocket route and must not be forwarded as though it
 * were a genuinely external Intent.
 */
internal fun pocketIntentIsInternal(
    sourcePackage: String,
    componentPackage: String?,
    intentPackage: String?,
    resolution: PocketIntentResolution?
): Boolean {
    if (componentPackage != null || intentPackage != null) {
        return componentPackage == sourcePackage || intentPackage == sourcePackage
    }
    if (resolution == null || !resolution.complete) return false
    return resolution.resolvedPackage == sourcePackage &&
        resolution.candidatePackages.isNotEmpty() &&
        resolution.candidatePackages.all { it == sourcePackage }
}

internal fun mayForwardExternalTarget(
    sourcePackage: String,
    componentPackage: String?,
    intentPackage: String?,
    resolution: PocketIntentResolution? = null
): Boolean {
    val internal = pocketIntentIsInternal(sourcePackage, componentPackage, intentPackage, resolution)
    if (internal) return false
    // Explicit external targets need no PackageManager lookup. An implicit
    // target without a resolution is unknown, not permission to launch.
    if (componentPackage != null || intentPackage != null) return true
    if (resolution == null || !resolution.complete) return false
    // A mixed resolution is not safe to forward either: Android may select the
    // real source app automatically instead of showing its chooser. Only an
    // implicit resolution with no source-app match is genuinely external.
    return resolution.resolvedPackage != sourcePackage &&
        resolution.candidatePackages.none { it == sourcePackage }
}

/**
 * Host-side last line of defence: a self-package Intent never crosses to ATMS.
 * Explicit targets use their local component/package fields. Implicit targets
 * require a resolution; an omitted or failed resolution is refused.
 */
internal fun mayForwardExternalIntent(
    sourcePackage: String,
    intent: Intent,
    resolution: PocketIntentResolution? = null
): Boolean = mayForwardExternalTarget(
    sourcePackage,
    intent.component?.packageName,
    intent.`package`,
    resolution
)

internal object PocketGuestSizePolicy {
    const val MAX_DIMENSION = 8_192
    fun valid(width: Int, height: Int): Boolean = width in 1..MAX_DIMENSION && height in 1..MAX_DIMENSION

    fun dp(pixels: Int, densityDpi: Int): Int =
        (pixels.coerceAtLeast(1) * 160f / densityDpi.coerceAtLeast(1)).roundToInt().coerceAtLeast(1)

    fun orientation(width: Int, height: Int): Int = when {
        width > height -> Configuration.ORIENTATION_LANDSCAPE
        height > width -> Configuration.ORIENTATION_PORTRAIT
        else -> Configuration.ORIENTATION_SQUARE
    }

    /** Relayout every pixel during a divider drag, but only reconfigure on a real qualifier change. */
    fun configurationChanged(
        oldWidthDp: Int,
        oldHeightDp: Int,
        oldOrientation: Int,
        newWidthDp: Int,
        newHeightDp: Int,
        newOrientation: Int
    ): Boolean = oldWidthDp != newWidthDp || oldHeightDp != newHeightDp || oldOrientation != newOrientation
}

internal data class PocketPaneConfiguration(
    val widthDp: Int,
    val heightDp: Int,
    val smallestWidthDp: Int,
    val orientation: Int,
    val densityDpi: Int
) {
    fun matches(
        widthDp: Int,
        heightDp: Int,
        smallestWidthDp: Int,
        orientation: Int,
        densityDpi: Int
    ): Boolean = this.widthDp == widthDp && this.heightDp == heightDp &&
        this.smallestWidthDp == smallestWidthDp && this.orientation == orientation &&
        this.densityDpi == densityDpi

    companion object {
        fun of(width: Int, height: Int, densityDpi: Int): PocketPaneConfiguration {
            val widthDp = PocketGuestSizePolicy.dp(width, densityDpi)
            val heightDp = PocketGuestSizePolicy.dp(height, densityDpi)
            return PocketPaneConfiguration(
                widthDp, heightDp, minOf(widthDp, heightDp),
                PocketGuestSizePolicy.orientation(width, height), densityDpi
            )
        }
    }
}

internal fun pocketGuestConfiguration(
    host: Configuration,
    width: Int,
    height: Int,
    densityDpi: Int
): Configuration {
    val pane = PocketPaneConfiguration.of(width, height, densityDpi)
    return Configuration(host).apply {
        screenWidthDp = pane.widthDp
        screenHeightDp = pane.heightDp
        smallestScreenWidthDp = pane.smallestWidthDp
        orientation = pane.orientation
        this.densityDpi = pane.densityDpi
    }
}

internal fun pocketConfigurationApplied(expected: Configuration, actual: Configuration): Boolean =
    PocketPaneConfiguration(
        expected.screenWidthDp, expected.screenHeightDp, expected.smallestScreenWidthDp,
        expected.orientation, expected.densityDpi
    ).matches(
        actual.screenWidthDp, actual.screenHeightDp, actual.smallestScreenWidthDp,
        actual.orientation, actual.densityDpi
    )

internal enum class PocketHeartbeatDecision { SEND_PING, WAIT, EXPIRED }

/** Runtime heartbeat state; timestamps must come from a monotonic clock. */
internal class PocketGuestHeartbeat(private val timeoutMs: Long = 20_000L) {
    private var sentAt: Long? = null

    fun onTick(nowMs: Long): PocketHeartbeatDecision {
        val pending = sentAt
        if (pending != null) {
            return if (nowMs - pending >= timeoutMs) PocketHeartbeatDecision.EXPIRED
            else PocketHeartbeatDecision.WAIT
        }
        sentAt = nowMs
        return PocketHeartbeatDecision.SEND_PING
    }

    fun onPong() { sentAt = null }
    fun reset() { sentAt = null }
    fun expired(nowMs: Long): Boolean = sentAt?.let { nowMs - it >= timeoutMs } == true
}

/**
 * Terminal outcome of one Home-initiated Back action.
 *
 * RECOVERED means Home stopped a failed/wedged guest and presented its recovery
 * UI. The host must not mistake that for root navigation and destroy the pane
 * (or its healthy Split peer) before Retry/diagnostics can be used.
 */
enum class PocketBackOutcome {
    HANDLED,
    UNHANDLED,
    RECOVERED
}

/** Single-winner completion for asynchronous guest Back with a Home-side deadline. */
internal class PocketBackCompletion {
    private var finished = false
    @Synchronized fun complete(): Boolean = if (finished) false else { finished = true; true }
    @Synchronized fun isComplete(): Boolean = finished
}

/** Request table whose expiry removes the ID, making every late reply a no-op. */
internal class PocketBackRequests<T> {
    data class Entry<T>(val value: T, val completion: PocketBackCompletion = PocketBackCompletion())
    private val entries = LinkedHashMap<Long, Entry<T>>()

    @Synchronized
    fun start(id: Long, value: T): Entry<T> {
        require(!entries.containsKey(id)) { "Duplicate Pocket Back request $id" }
        return Entry(value).also { entries[id] = it }
    }

    /** Used by both a guest reply and the local deadline. */
    @Synchronized fun take(id: Long): Entry<T>? = entries.remove(id)
    @Synchronized fun drain(): List<Entry<T>> = entries.values.toList().also { entries.clear() }
    @Synchronized fun size(): Int = entries.size
}
