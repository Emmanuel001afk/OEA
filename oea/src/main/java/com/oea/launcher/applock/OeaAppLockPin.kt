package com.oea.launcher.applock

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The App Lock PIN: how it is stored, checked, and how hard it is to guess.
 *
 * ## Why this is its own object
 *
 * The PIN protects the thing a phone is most private about. It used to be stored as a
 * single unsalted SHA-256 with no limit on attempts, inside a 3000-line Activity where
 * it could not be tested — and four separate places each had their own copy of the
 * "4–8 digits" validation. A guess limit that lives in one screen is a guess limit that
 * can be walked around by using a different screen.
 *
 * So the policy is here, in one place, with no Android in it:
 *
 * * **Salted PBKDF2** instead of a bare hash. A phone PIN is four digits, so there are
 *   only ten thousand of them; a bare SHA-256 of a four-digit PIN is a lookup table.
 *   Stretching with a random salt per device makes recovering it cost real work even
 *   when someone has the preference file in front of them.
 * * **A lockout that survives the app being closed.** Attempts are counted in the
 *   caller's storage, so force-stopping OEA does not reset the counter — which is the
 *   bug a purely in-memory counter would have.
 * * One [validate] so every entry point agrees on what a valid PIN is.
 *
 * ## What it does not claim
 *
 * This is a barrier against someone picking up an unlocked phone, not against an
 * attacker with the device and unlimited time. A four-digit PIN cannot be made strong;
 * it can only be made expensive. The lockout is what does that work.
 */
internal object OeaAppLockPin {

    /** Stretching parameters. High enough to cost, low enough to feel instant on a phone. */
    private const val ITERATIONS = 60_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16

    /** Failed attempts allowed before a wait. */
    const val FREE_ATTEMPTS = 5
    /** Longest wait the lockout will impose, so a mistyped PIN is never a bricked phone. */
    const val MAX_WAIT_MS = 5L * 60 * 1000

    /**
     * How many digits a PIN may have.
     *
     * Four is the floor Android itself uses and eight is the ceiling because longer is
     * unreadable when typed on a lock screen in a hurry.
     */
    const val MIN_LENGTH = 4
    const val MAX_LENGTH = 8

    /** A record as it is stored: the algorithm, its parameters, the salt, the digest. */
    data class Record(val salt: String, val digest: String, val iterations: Int)

    /** Whether [pin] is something this store will accept at all. */
    fun validate(pin: String): String? = when {
        pin.length < MIN_LENGTH -> "PIN must be at least $MIN_LENGTH digits"
        pin.length > MAX_LENGTH -> "PIN must be at most $MAX_LENGTH digits"
        !pin.all { it.isDigit() } -> "PIN must be digits only"
        pin.toSet().size == 1 -> "PIN cannot be the same digit repeated"
        isRun(pin) -> "PIN cannot be a run like 1234 or 4321"
        else -> null
    }

    /**
     * True for a straight sequence of consecutive digits.
     *
     * Cycled digit by digit, so 1234, 2345, 7890 and their reverses are all caught.
     * A four-digit PIN in a sequence is the second thing anyone tries after 0000.
     */
    private fun isRun(pin: String): Boolean {
        if (pin.length < 2) return false
        val digits = pin.map { it - '0' }
        val up = digits.zipWithNext().all { (a, b) -> (a + 1) % 10 == b }
        val down = digits.zipWithNext().all { (a, b) -> (a + 9) % 10 == b }
        return up || down
    }

    /** Builds a fresh record for a PIN that [validate] accepted. */
    fun create(pin: String): Record {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        return Record(
            salt = salt.toHex(),
            digest = derive(pin, salt, ITERATIONS).toHex(),
            iterations = ITERATIONS
        )
    }

    /**
     * Checks [pin] against a stored record.
     *
     * The comparison is constant-time-ish through [MessageDigest.isEqual]: a byte-by-byte
     * early exit would leak how much of the digest matched, which is a real attack on a
     * value with only ten thousand possible inputs.
     */
    fun matches(pin: String, record: Record): Boolean {
        val salt = record.salt.unhex() ?: return false
        val expected = record.digest.unhex() ?: return false
        val actual = derive(pin, salt, record.iterations)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            // The spec holds the PIN in a char array; clearing it early is the cheapest
            // courtesy we can pay to the idea that it is not lying around in memory.
            spec.clearPassword()
        }
    }

    /**
     * How long the user must wait after [failures] consecutive wrong attempts.
     *
     * Zero below the free allowance, then doubling: 30 s, 1 min, 2 min, capped at
     * [MAX_WAIT_MS]. The cap matters as much as the delay — an uncapped exponential is
     * how a legitimate user gets locked out of their own phone for an hour after
     * fat-fingering a PIN five times.
     */
    fun waitAfter(failures: Int): Long {
        if (failures <= FREE_ATTEMPTS) return 0L
        val step = failures - FREE_ATTEMPTS - 1
        // Guard the shift: 1L shl 40 is a very long wait and a pointless computation.
        if (step >= 10) return MAX_WAIT_MS
        return (30_000L shl step).coerceAtMost(MAX_WAIT_MS)
    }

    /** The sentence shown while a wait is running. */
    fun waitMessage(remainingMs: Long): String {
        val seconds = (remainingMs / 1000).coerceAtLeast(1)
        return if (seconds < 60) {
            "Too many attempts. Try again in $seconds s."
        } else {
            val minutes = (seconds + 59) / 60
            "Too many attempts. Try again in $minutes min."
        }
    }

    // ------------------------------------------------------------------ encoding

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.unhex(): ByteArray? {
        if (length % 2 != 0) return null
        return runCatching {
            ByteArray(length / 2) { index ->
                substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }
}
