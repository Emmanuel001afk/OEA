package com.oea.launcher.fault

/**
 * The rule that decides whether the UI thread has stalled, frozen, or is fine.
 *
 * ## Why this is its own object
 *
 * The watchdog in [OeaFaultShield] samples the main Looper from a daemon thread. That
 * arithmetic is the whole diagnosis, and it lives next to Android calls that cannot be
 * run in a unit test — so it was never tested, and it was wrong twice:
 *
 * * the sampler reset its served token to the *newest* token after a long stall, so a
 *   ten second freeze was recorded as one short stall and the real duration was lost;
 * * the thirty second cooldown that stops a stutter flooding the log also swallowed a
 *   freeze that arrived shortly after a stutter — the one incident worth reading.
 *
 * Both are arithmetic, not Android. Extracting them here means they are pinned by
 * tests instead of by a comment.
 */
internal object OeaStallPolicy {

    /** One sample interval of the watchdog. */
    const val TICK_MS = 1_000L

    /** Consecutive unserved ticks that mean something blocked the thread. */
    const val STALL_TICKS = 6L

    /**
     * Silence past this is no longer a stall.
     *
     * Android's own ANR dialog fires at five seconds for a foreground app, so anything
     * past twenty is already far outside what the system tolerates. This is the state a
     * user describes as frozen — nothing moves, and only a reboot appears to help.
     */
    const val FROZEN_MS = 20_000L

    /** Stop a stutter flooding the log. */
    const val COOLDOWN_MS = 30_000L

    /** What the sampler found. */
    enum class Verdict {
        /** The thread answered in time. */
        FINE,
        /** It was blocked for a while. Worth a line, not an action. */
        STALL,
        /** It stopped responding long enough that the user would call it frozen. */
        FROZEN,
    }

    /** How long [unservedTicks] of silence is, in milliseconds. */
    fun blockedMs(unservedTicks: Long): Long = unservedTicks * TICK_MS

    /**
     * The verdict for a run of unserved ticks.
     *
     * The order matters: a freeze is a stall, so it has to be tested first or the
     * stronger condition would never be reached.
     */
    fun verdict(unservedTicks: Long): Verdict = when {
        unservedTicks < STALL_TICKS -> Verdict.FINE
        blockedMs(unservedTicks) >= FROZEN_MS -> Verdict.FROZEN
        else -> Verdict.STALL
    }

    /**
     * Whether this verdict is recorded, given when the last one was.
     *
     * A freeze is always recorded. Suppressing it because a stutter was logged half a
     * minute earlier would drop exactly the incident the log exists for.
     */
    fun shouldRecord(verdict: Verdict, sinceLastRecordMs: Long): Boolean = when (verdict) {
        Verdict.FINE -> false
        Verdict.FROZEN -> true
        Verdict.STALL -> sinceLastRecordMs >= COOLDOWN_MS
    }
}
