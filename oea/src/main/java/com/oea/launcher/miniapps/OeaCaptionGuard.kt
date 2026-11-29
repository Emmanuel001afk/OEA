package com.oea.launcher.miniapps

/**
 * The two conditions that decide whether writing subtitles from the sound is
 * worth starting at all, kept as plain functions so they can be tested without a
 * phone.
 *
 * Both were learned the hard way.
 *
 * * **The version.** Handing a recognizer a file instead of a microphone needs
 *   Android 13. Asking before a film is queued turns "20 minutes later it said
 *   no" into a refusal at the moment the button is tapped.
 * * **The heat.** A phone held at full tilt for an hour throttles, and a
 *   throttled recognizer is not merely slower — it starts dropping sessions and
 *   the transcript gets holes. Parking the run at `THERMAL_STATUS_SEVERE` and
 *   carrying on when the phone has cooled costs wall-clock time and keeps the
 *   words, which is the right trade for a job nobody is watching.
 */
object OeaCaptionGuard {

    /** The first Android version that lets a recognizer read audio we supply. */
    const val MIN_SDK = 33

    /**
     * `PowerManager.THERMAL_STATUS_SEVERE`: the phone is hot enough to be
     * throttling. Critical and above are past the point of asking.
     */
    const val HEAT_PAUSE_STATUS = 3

    /** True when the run should wait for the phone to cool before the next region. */
    fun shouldPauseForHeat(status: Int): Boolean = status >= HEAT_PAUSE_STATUS

    /**
     * Why subtitles cannot be written here, or null when they can.
     *
     * Deliberately about *capability*, not permission: the microphone permission
     * is asked for when the run starts, because that is what the recognizer's own
     * contract requires, and a refusal at that point is reported in full.
     */
    fun blocker(sdk: Int, recognizerAvailable: Boolean): String? = when {
        sdk < MIN_SDK -> "Writing subtitles from the sound needs Android 13 or newer"
        !recognizerAvailable -> "This phone has no speech recognizer installed"
        else -> null
    }
}
