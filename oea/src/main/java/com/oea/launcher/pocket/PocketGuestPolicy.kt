package com.oea.launcher.pocket

import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import java.util.UUID
import kotlin.math.roundToInt

/** SDK gate for Android's public cross-process embedded-View surface API. */
internal fun supportsIsolatedPocketSurface(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= 30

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

    @Synchronized
    fun release(sessionId: String, nowMs: Long): Lease? {
        val removed = leases.remove(sessionId) ?: return null
        if (leases.values.none { it.slot == removed.slot }) {
            quarantinedUntil[removed.slot] = nowMs + quarantineMs
        }
        return removed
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
    val actual = procCmdline?.substringBefore('\u0000')?.trim().orEmpty()
    // If the kernel permits reading /proc, identity is a hard requirement. If
    // hidepid denies it, the live non-exported same-UID Binder is the witness.
    return actual.isEmpty() || actual == expectedProcess
}

internal fun shouldRetirePocketSlot(forceEvenIfShared: Boolean, slotStillLeased: Boolean): Boolean =
    forceEvenIfShared || !slotStillLeased

internal fun pocketWebViewSuffix(recordId: String): String {
    val safe = buildString {
        recordId.take(64).forEach { ch -> append(if (ch.isLetterOrDigit() || ch == '_') ch else '_') }
    }.trim('_')
    return "oea_pocket_" + safe.ifEmpty { UUID.nameUUIDFromBytes(recordId.toByteArray()).toString().replace("-", "") }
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

internal fun pocketGuestConfiguration(
    host: Configuration,
    width: Int,
    height: Int,
    densityDpi: Int
): Configuration = Configuration(host).apply {
    val widthDp = PocketGuestSizePolicy.dp(width, densityDpi)
    val heightDp = PocketGuestSizePolicy.dp(height, densityDpi)
    screenWidthDp = widthDp
    screenHeightDp = heightDp
    smallestScreenWidthDp = minOf(widthDp, heightDp)
    orientation = PocketGuestSizePolicy.orientation(width, height)
    this.densityDpi = densityDpi
}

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

/** Single-winner completion for asynchronous guest Back with a Home-side deadline. */
internal class PocketBackCompletion {
    private var finished = false
    @Synchronized fun complete(): Boolean = if (finished) false else { finished = true; true }
}
