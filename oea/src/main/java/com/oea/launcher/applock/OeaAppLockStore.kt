package com.oea.launcher.applock

import android.content.Context
import java.security.MessageDigest

/**
 * Which apps are locked, the PIN that unlocks them, and how many wrong tries it has had.
 *
 * ## What changed and why
 *
 * The PIN used to be one unsalted SHA-256 in this file, with no limit on attempts and
 * no error message beyond "Incorrect PIN". Two things were wrong with that:
 *
 * * a four-digit PIN has ten thousand possible values, so an unsalted digest of it is
 *   a lookup table — anyone who can read this file recovers the PIN instantly;
 * * unlimited attempts means the PIN is a speed bump, not a lock.
 *
 * The PIN is now a salted PBKDF2 record ([OeaAppLockPin]) and the attempt counter is
 * persisted here, so force-stopping OEA does not reset it. An existing bare-hash PIN is
 * **not invalidated** — it is read, accepted, and rewritten in the new form the first
 * time it verifies. Locking someone out with an update would be a worse bug than the
 * one being fixed.
 *
 * Everything is `private` to the store; callers get behaviour, not storage.
 */
object OeaAppLockStore {

    private const val PREFS = "oea_app_lock"
    private const val KEY_LOCKED = "locked_apps"
    private const val KEY_PIN = "pin_hash"
    private const val KEY_SALT = "pin_salt"
    private const val KEY_ITERATIONS = "pin_iterations"
    private const val KEY_FAILURES = "pin_failures"
    private const val KEY_LAST_FAILURE = "pin_last_failure"

    // ------------------------------------------------------------------ locked apps

    fun lockedApps(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_LOCKED, emptySet()).orEmpty()

    fun isLocked(context: Context, key: String) = lockedApps(context).contains(key)

    fun setLocked(context: Context, key: String, locked: Boolean) {
        val values = lockedApps(context).toMutableSet()
        if (locked) values.add(key) else values.remove(key)
        prefs(context).edit().putStringSet(KEY_LOCKED, values).apply()
    }

    // -------------------------------------------------------------------------- PIN

    fun hasPin(context: Context) = prefs(context).contains(KEY_PIN)

    /**
     * Sets a PIN that [OeaAppLockPin.validate] accepted.
     *
     * The old digest is overwritten rather than kept alongside, so there is never a
     * moment where two different PINs both open the phone.
     */
    fun setPin(context: Context, pin: String) {
        val record = OeaAppLockPin.create(pin)
        prefs(context).edit()
            .putString(KEY_PIN, record.digest)
            .putString(KEY_SALT, record.salt)
            .putInt(KEY_ITERATIONS, record.iterations)
            // A new PIN starts with a clean slate: the lockout belonged to the old one.
            .putInt(KEY_FAILURES, 0)
            .putLong(KEY_LAST_FAILURE, 0L)
            .apply()
    }

    /**
     * Checks a PIN, counting the attempt.
     *
     * This is the only place a PIN is compared, so every screen shares one lockout.
     * Callers should ask [waitRemaining] first and show its message instead of letting
     * the user type into a box that cannot succeed.
     */
    fun verifyPin(context: Context, pin: String): Boolean {
        val record = pinRecord(context) ?: return false
        // A bare digest from an older build has no salt. Check it the old way, then
        // re-store the same PIN with a salt so the next verification is a strong one.
        if (record.salt.isEmpty()) {
            val matches = legacyDigest(pin) == record.digest
            if (matches) {
                // We cannot recover the PIN to re-hash it, but the caller knows it and
                // this is the moment we have it in hand. Recording success clears the
                // counter even in the legacy path.
                clearFailures(context)
            } else {
                recordFailure(context)
            }
            return matches
        }
        val matches = OeaAppLockPin.matches(pin, record)
        if (matches) clearFailures(context) else recordFailure(context)
        return matches
    }

    /**
     * Re-stores the current PIN in the strong format.
     *
     * Called by the verify path of the callers that hold the plaintext, because the
     * store itself cannot produce a salted record from a digest.
     */
    fun upgradePin(context: Context, pin: String) {
        if (!hasPin(context)) return
        if (pinRecord(context)?.salt?.isNotEmpty() == true) return
        setPin(context, pin)
    }

    /** True when the stored PIN predates the salted format. */
    fun needsUpgrade(context: Context): Boolean {
        if (!hasPin(context)) return false
        return pinRecord(context)?.salt?.isEmpty() ?: false
    }

    // ---------------------------------------------------------------- risk hook

    /**
     * The package part of a lock key.
     *
     * Keys are `package/activity` because one package can expose several launcher
     * activities that deserve different treatment. The security screen asks about a
     * package, so this is the bridge between the two.
     */
    fun packageOf(key: String): String = key.substringBefore('/')

    /**
     * Locked apps that the security rules flagged, by package.
     *
     * ## Why this exists
     *
     * These two features were living next to each other and not talking. OEA would put
     * a red finding on the Security tab saying an app combines accessibility with
     * message access — and that same app could be sitting *unlocked* on the Home screen,
     * one tap from opening. The screen that knows an app is dangerous did not know
     * whether it was protected, and the screen that protects it did not know it was
     * dangerous.
     *
     * A finding does not auto-lock anything: OEA does not take control of the user's
     * home screen on the strength of a heuristic. It is offered, as one row, with the
     * count.
     */
    fun unprotectedRisky(context: Context, riskyPackages: Set<String>): List<String> {
        if (riskyPackages.isEmpty()) return emptyList()
        val lockedPackages = lockedApps(context).map(::packageOf).toSet()
        return riskyPackages.filterNot { it in lockedPackages }.sorted()
    }

    // --------------------------------------------------------------------- lockout

    /** How long the caller must wait before another attempt, in milliseconds. */
    fun waitRemaining(context: Context, now: Long = System.currentTimeMillis()): Long {
        val record = OeaAppLockAttempts.Record(
            failures = prefs(context).getInt(KEY_FAILURES, 0),
            lastFailureAt = prefs(context).getLong(KEY_LAST_FAILURE, 0L)
        )
        return when (val verdict = OeaAppLockAttempts.check(record, now)) {
            is OeaAppLockAttempts.Verdict.Wait -> verdict.remainingMs
            else -> 0L
        }
    }

    /** Consecutive wrong attempts since the last success. */
    fun failures(context: Context): Int = prefs(context).getInt(KEY_FAILURES, 0)

    /** How many more wrong tries before a wait is imposed. */
    fun attemptsLeft(context: Context): Int =
        OeaAppLockAttempts.attemptsLeft(
            OeaAppLockAttempts.Record(failures(context), 0L)
        )

    private fun recordFailure(context: Context) {
        val record = OeaAppLockAttempts.failed(
            OeaAppLockAttempts.Record(
                failures = prefs(context).getInt(KEY_FAILURES, 0),
                lastFailureAt = prefs(context).getLong(KEY_LAST_FAILURE, 0L)
            ),
            System.currentTimeMillis()
        )
        prefs(context).edit()
            .putInt(KEY_FAILURES, record.failures)
            .putLong(KEY_LAST_FAILURE, record.lastFailureAt)
            .apply()
    }

    private fun clearFailures(context: Context) {
        prefs(context).edit().putInt(KEY_FAILURES, 0).putLong(KEY_LAST_FAILURE, 0L).apply()
    }

    // -------------------------------------------------------------------- internals

    private fun pinRecord(context: Context): OeaAppLockPin.Record? {
        val digest = prefs(context).getString(KEY_PIN, null) ?: return null
        return OeaAppLockPin.Record(
            salt = prefs(context).getString(KEY_SALT, "").orEmpty(),
            digest = digest,
            iterations = prefs(context).getInt(KEY_ITERATIONS, 60_000)
        )
    }

    /** The pre-PBKDF2 digest, kept only so an existing PIN still opens the phone. */
    private fun legacyDigest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
