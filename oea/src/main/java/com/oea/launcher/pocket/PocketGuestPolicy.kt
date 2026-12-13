package com.oea.launcher.pocket

import android.content.Intent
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

internal fun mayForwardExternalTarget(
    sourcePackage: String,
    componentPackage: String?,
    intentPackage: String?
): Boolean = componentPackage != sourcePackage && intentPackage != sourcePackage

/** Host-side last line of defence: a self-package Intent never crosses to ATMS. */
internal fun mayForwardExternalIntent(sourcePackage: String, intent: Intent): Boolean =
    mayForwardExternalTarget(sourcePackage, intent.component?.packageName, intent.`package`)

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
