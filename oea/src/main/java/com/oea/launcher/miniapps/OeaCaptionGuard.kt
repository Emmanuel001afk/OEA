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
     * Is this failure worth one more attempt on its own?
     *
     * A run can fail for a reason that has already changed by the time anybody
     * reads the row: the phone reclaimed storage mid-decode, the recognizer was
     * started while another app held it, the network dropped for the online
     * engine. Those deserve a second attempt from the checkpoint without the user
     * hunting for a button. A failure that is a property of the phone does not:
     * retrying "needs Android 13" or "no speech recognizer" a hundred times is
     * just noise, and a film with no dialogue in it will not grow any.
     */
    fun isTransient(reason: String): Boolean {
        val why = reason.lowercase(java.util.Locale.ROOT)
        // A run that decoded the film, tried the selected language and then got
        // no text is not a transient service hiccup. Replaying every speech region
        // for another hour cannot fix a wrong language, music-only audio, or a
        // recognizer that has no pack. Only retry this after the user changes the
        // language/model or explicitly asks for another attempt.
        val permanent = listOf(
            "android 13",
            "no speech recognizer",
            "microphone permission",
            "has no sound to read",
            "not enough free space",
            "no words",
            "no speech was found",
            "returned no text",
            "no text was returned"
        )
        return permanent.none { why.contains(it) }
    }

    /**
     * One sentence for the queue row when a run dies with an exception.
     *
     * The row said things like
     * `/data/user/0/com.oea.launcher/cache/vip-caption-…pcm: open failed: ENOENT
     * (No such file or directory)`, which is a stack trace wearing a subtitle's
     * clothes: it names no cause a viewer can act on and no action they can take.
     * Each common failure gets its cause and its sentence; the rare one keeps its
     * type, which is at least honest.
     */
    fun friendlyFailure(error: Throwable): String {
        val message = (error.message ?: "").lowercase(java.util.Locale.ROOT)
        return when {
            error is java.io.FileNotFoundException || message.contains("enoent") ->
                "The working audio went missing while it was being read — the phone reclaims storage under " +
                    "pressure. Free some space and run it again; anything already written is kept."
            message.contains("enospc") || message.contains("no space left") ->
                "The phone ran out of space while reading the film's audio. Free some space and run it again."
            error is SecurityException ->
                "Android refused access to the clip's file. Open the film again from VIP and retry."
            else -> "The soundtrack could not be read (${error.javaClass.simpleName})."
        }
    }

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
