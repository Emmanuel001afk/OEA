package com.oea.launcher.miniapps

/**
 * Device-free decisions shared by VIP's system-PiP and overlay-PiP paths.
 * Keeping these rules pure makes the OEM refusal and queue-boundary cases
 * executable in the JVM test suite instead of relying on one handset.
 */
internal data class OeaVipPipQueueActions(
    val previous: Boolean,
    val next: Boolean
)

/**
 * Returns true when VIP must use its own floating window. A PiP-capable device
 * may still refuse an individual transition (including by returning false or
 * throwing), so capability alone is not a successful entry.
 */
internal fun shouldUseOeaVipPipFallback(
    platformPipAvailable: Boolean,
    enterPlatformPip: () -> Boolean
): Boolean {
    if (!platformPipAvailable) return true
    return !runCatching { enterPlatformPip() }.getOrDefault(false)
}

/** Which native PiP queue actions have a destination from [index]. */
internal fun oeaVipPipQueueActions(
    index: Int,
    queueSize: Int,
    loop: OeaVipStore.Loop
): OeaVipPipQueueActions {
    if (queueSize < 2) return OeaVipPipQueueActions(previous = false, next = false)
    if (loop == OeaVipStore.Loop.ALL) return OeaVipPipQueueActions(previous = true, next = true)
    val current = index.coerceIn(0, queueSize - 1)
    return OeaVipPipQueueActions(
        previous = current > 0,
        next = current < queueSize - 1
    )
}

/**
 * A handoff to PiP is not a "continue watching" prompt: it must resume at the
 * exact frame, even in a clip's last fifteen seconds. Clamp stale positions to
 * the last decodable millisecond and treat zero as a normal start.
 */
internal fun oeaVipPipSeekTarget(requestedMs: Long, durationMs: Long): Long? {
    val requested = requestedMs.coerceAtLeast(0L)
    if (requested == 0L) return null
    val target = if (durationMs > 0L) {
        requested.coerceAtMost((durationMs - 1L).coerceAtLeast(0L))
    } else {
        requested
    }
    return target.takeIf { it > 0L }
}

/** Stored progress avoids reopening a clip that was effectively already over. */
internal fun oeaVipResumeTarget(
    requestedMs: Long,
    durationMs: Long,
    exactHandoff: Boolean
): Long? {
    if (exactHandoff) return oeaVipPipSeekTarget(requestedMs, durationMs)
    if (requestedMs <= 3_000L || durationMs <= 0L) return null
    return requestedMs.takeIf { durationMs - it > 15_000L }
}

/** The next clip (or the same one for repeat-one), or null when playback ends. */
internal fun oeaVipPipCompletionIndex(
    loop: OeaVipStore.Loop,
    autoNext: Boolean,
    index: Int,
    queueSize: Int
): Int? {
    if (queueSize <= 0) return null
    val current = index.coerceIn(0, queueSize - 1)
    return when (loop) {
        OeaVipStore.Loop.ONE -> current
        OeaVipStore.Loop.ALL -> (current + 1) % queueSize
        OeaVipStore.Loop.OFF ->
            if (autoNext && current < queueSize - 1) current + 1 else null
    }
}
