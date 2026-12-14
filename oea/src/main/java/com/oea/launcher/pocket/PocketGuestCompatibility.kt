package com.oea.launcher.pocket

/**
 * How many times one Pocket record's guest has ended without ever producing a
 * frame, and what that means for the person looking at the panel.
 *
 * Process isolation contains a guest death; it does not make the guest app
 * compatible. The distinction matters because the two failures look identical
 * on screen and call for opposite actions:
 *
 *  - **A first, isolated death** — a memory kill, a one-off native fault, an OEM
 *    kill — is worth retrying in a fresh process. Android took it; nothing says
 *    the app cannot run.
 *  - **Every attempt dying before the first frame** is the app refusing the
 *    environment: a native library that misbehaves outside its own installer
 *    (`CRASH_NATIVE`/`SIGSEGV`, as the design doc records for WhatsApp's
 *    Breakpad), an anti-tamper check, or a `:remote` component that never runs
 *    here. Retrying is not recovery in that case; it is the same failure with a
 *    new PID, and telling the user to keep pressing Try again is a lie dressed
 *    as a button.
 *
 * This is deliberately a *record-scoped* history, not a global one: one app
 * that cannot run says nothing about the next one. It resets when a guest does
 * reach its first frame, because that proves the environment works for this app
 * and the next death is a new event, not a pattern.
 */
internal object PocketGuestCompatibility {
    /** Consecutive startup deaths, with no successful frame between them. */
    const val STARTUP_DEATHS_BEFORE_UNSUPPORTED = 2

    data class History(
        val startupDeaths: Int = 0,
        val lastDeathAt: Long = 0L,
        /** Stage of the last death, for the report only. */
        val lastStage: String = ""
    ) {
        fun isUnsupported(): Boolean = startupDeaths >= STARTUP_DEATHS_BEFORE_UNSUPPORTED
    }

    /**
     * Records a death that happened before the guest ever drew a frame.
     *
     * [nowMs] and [lastDeathAt] are passed in so the decay rule is testable and
     * so a clock change cannot make a history permanent.
     */
    fun afterStartupDeath(previous: History, stage: String, nowMs: Long): History {
        // A death from a previous day is not "consecutive" in any sense a person
        // would recognise; the app may have been updated, or the phone rebooted
        // with different memory pressure.
        // No timestamp at all means there is no previous death to be consecutive
        // with -- a default History, or one whose time was never set. Treating
        // that as "very old" is the same answer and one rule instead of two.
        val hasPrevious = previous.lastDeathAt > 0L &&
            nowMs - previous.lastDeathAt <= MAX_HISTORY_AGE_MS
        val count = if (hasPrevious) previous.startupDeaths + 1 else 1
        return History(
            startupDeaths = count.coerceAtMost(STARTUP_DEATHS_BEFORE_UNSUPPORTED + 3),
            lastDeathAt = nowMs,
            lastStage = stage.take(64)
        )
    }

    /** A guest reached its first frame: the environment works for this app. */
    fun afterFrameDrawn(): History = History()

    const val MAX_HISTORY_AGE_MS = 6L * 60L * 60L * 1_000L

    /**
     * The sentence shown above the actions, or null while a retry is still the
     * honest thing to offer.
     */
    fun verdictLine(history: History, displayLabel: String): String? {
        if (!history.isUnsupported()) return null
        return "$displayLabel has failed to start in Pocket ${history.startupDeaths} times in a row " +
            "and never drew a frame. That usually means its native code or an integrity check refuses " +
            "to run outside its own install, which Pocket cannot change. It still works as the " +
            "installed app."
    }

    /**
     * Whether "Try again" should still be the primary action. Once the verdict
     * is known, opening the installed app is the action that actually works, so
     * retry is demoted rather than removed — a user may have fixed the cause
     * (updated the app, freed memory) between attempts.
     */
    fun retryIsPrimary(history: History): Boolean = !history.isUnsupported()
}

/**
 * Per-record history, in memory only.
 *
 * Deliberately not persisted: a stored "this app never works" verdict would
 * outlive an app update that fixed the very incompatibility it recorded, and
 * the user would be told their app cannot run long after it started running.
 * Living for the Home process's lifetime matches the lifespan of the problem.
 */
internal object PocketGuestCompatibilityRegistry {
    private val histories = java.util.concurrent.ConcurrentHashMap<String, PocketGuestCompatibility.History>()

    fun of(recordId: String): PocketGuestCompatibility.History =
        histories[recordId] ?: PocketGuestCompatibility.History()

    fun recordStartupDeath(recordId: String, stage: String, nowMs: Long = System.currentTimeMillis()) {
        histories.compute(recordId) { _, previous ->
            PocketGuestCompatibility.afterStartupDeath(
                previous ?: PocketGuestCompatibility.History(), stage, nowMs
            )
        }
    }

    fun recordFrameDrawn(recordId: String) {
        histories.remove(recordId)
    }

    fun clear(recordId: String) {
        histories.remove(recordId)
    }

    internal fun resetForTests() = histories.clear()
}
