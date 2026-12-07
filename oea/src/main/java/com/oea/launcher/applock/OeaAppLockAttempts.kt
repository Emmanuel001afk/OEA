package com.oea.launcher.applock

/**
 * The failed-attempt record behind the App Lock lockout.
 *
 * ## Why it is a plain value
 *
 * A guess limit is only a guess limit if it survives the obvious ways around it:
 * closing the app, force-stopping it, and rebooting the phone. Keeping the counter in
 * a field on the Activity would reset it on every one of those, which makes a
 * four-digit PIN effectively unlimited attempts. So the state is a [Record] the caller
 * persists however it likes, and the arithmetic is testable without a Context.
 */
internal object OeaAppLockAttempts {

    /**
     * Consecutive wrong attempts, and when they happened.
     *
     * [lastFailureAt] of 0 means no wait is pending: either nothing has failed, or the
     * last failure was long enough ago that its wait has expired.
     */
    data class Record(val failures: Int = 0, val lastFailureAt: Long = 0L)

    sealed interface Verdict {
        /** Attempts are allowed right now. */
        data object Allowed : Verdict
        /** A wait is still running. [remainingMs] is how much is left. */
        data class Wait(val remainingMs: Long) : Verdict
    }

    /** Whether an attempt may be made at [now]. */
    fun check(record: Record, now: Long): Verdict {
        val wait = OeaAppLockPin.waitAfter(record.failures)
        if (wait <= 0L) return Verdict.Allowed
        val elapsed = (now - record.lastFailureAt).coerceAtLeast(0L)
        val remaining = wait - elapsed
        return if (remaining > 0L) Verdict.Wait(remaining) else Verdict.Allowed
    }

    /** Records a wrong attempt at [now]. */
    fun failed(record: Record, now: Long): Record =
        Record(failures = record.failures + 1, lastFailureAt = now)

    /**
     * Records a correct attempt.
     *
     * The counter goes back to zero, so a user who eventually remembers their PIN is
     * not left one mistake away from a long wait for the rest of the day.
     */
    fun passed(): Record = Record()

    /** The count used only for display, e.g. "2 attempts left before a wait". */
    fun attemptsLeft(record: Record): Int =
        (OeaAppLockPin.FREE_ATTEMPTS - record.failures).coerceAtLeast(0)
}
