package com.oea.launcher.security

import java.util.Locale

/**
 * An installed app, explained in terms of what it can actually do.
 *
 * ## Why this exists
 *
 * The security screen could tell you an app *was* risky, and could not tell you *why* in
 * any more detail than the one rule that fired. The permission list was collected on
 * every scan and thrown away. So a person who wanted to check an app by hand had to
 * leave OEA, open Android's own per-app screen, and read a wall of permission names
 * with no explanation of which ones are dangerous.
 *
 * This turns an [OeaThreatEngine.AppFacts] — already gathered, already on the device —
 * into three groups a human can read:
 *
 * * **[Tier.DANGEROUS]** — access that can cost money or privacy on its own.
 * * **[Tier.SENSITIVE]** — access worth knowing about but ordinary for many apps.
 * * **[Tier.ACCESS]** — system-level powers granted through a settings page rather
 *   than a permission dialog: overlay, accessibility, notification access, admin.
 *
 * ## Honest by construction
 *
 * Nothing here is a verdict. A browser that holds `CAMERA` is not suspicious, and the
 * grouping says *what* it is in those words rather than scoring it. The rule findings
 * remain the only thing OEA calls a finding, and they are shown separately.
 */
internal object OeaAppPermissionDetail {

    /** How much a permission can cost the user if it is misused. */
    enum class Tier(val label: String) {
        DANGEROUS("Can cost you money or privacy"),
        SENSITIVE("Worth knowing"),
        ACCESS("System access granted outside the permission dialog"),
    }

    /** One permission, with the plain-English sentence for it. */
    data class Line(
        val permission: String,
        val shortName: String,
        val explanation: String,
        val tier: Tier,
        /** True when the app actually holds it, not merely asks for it. */
        val granted: Boolean,
    )

    /**
     * What each permission means, in the words a person would use.
     *
     * Only the ones that are worth a sentence are here. An unknown permission is shown
     * with its own name rather than dropped — silently omitting one would make the list
     * look shorter than the truth.
     */
    private val EXPLANATIONS: Map<String, Pair<String, Tier>> = mapOf(
        "android.permission.READ_SMS" to ("Read your text messages" to Tier.DANGEROUS),
        "android.permission.RECEIVE_SMS" to ("Receive your text messages" to Tier.DANGEROUS),
        "android.permission.SEND_SMS" to ("Send text messages as you" to Tier.DANGEROUS),
        "android.permission.READ_CALL_LOG" to ("Read your call history" to Tier.DANGEROUS),
        "android.permission.WRITE_CALL_LOG" to ("Change your call history" to Tier.DANGEROUS),
        "android.permission.CALL_PHONE" to ("Make calls without asking" to Tier.DANGEROUS),
        "android.permission.PROCESS_OUTGOING_CALLS" to ("See and redirect calls you make" to Tier.DANGEROUS),
        "android.permission.READ_CONTACTS" to ("Read your contacts" to Tier.SENSITIVE),
        "android.permission.WRITE_CONTACTS" to ("Change your contacts" to Tier.DANGEROUS),
        "android.permission.READ_PHONE_STATE" to ("See your phone number, network and IMEI" to Tier.SENSITIVE),
        "android.permission.READ_PHONE_NUMBERS" to ("See your phone number" to Tier.SENSITIVE),
        "android.permission.CAMERA" to ("Use the camera" to Tier.SENSITIVE),
        "android.permission.RECORD_AUDIO" to ("Use the microphone" to Tier.SENSITIVE),
        "android.permission.ACCESS_FINE_LOCATION" to ("Know your exact location" to Tier.DANGEROUS),
        "android.permission.ACCESS_COARSE_LOCATION" to ("Know roughly where you are" to Tier.SENSITIVE),
        "android.permission.ACCESS_BACKGROUND_LOCATION" to ("Know where you are while closed" to Tier.DANGEROUS),
        "android.permission.READ_EXTERNAL_STORAGE" to ("Read your files" to Tier.SENSITIVE),
        "android.permission.WRITE_EXTERNAL_STORAGE" to ("Change your files" to Tier.DANGEROUS),
        "android.permission.READ_MEDIA_IMAGES" to ("Read your photos" to Tier.SENSITIVE),
        "android.permission.READ_MEDIA_VIDEO" to ("Read your videos" to Tier.SENSITIVE),
        "android.permission.READ_MEDIA_AUDIO" to ("Read your music and recordings" to Tier.SENSITIVE),
        "android.permission.MANAGE_EXTERNAL_STORAGE" to ("Read and change every file on the phone" to Tier.DANGEROUS),
        "android.permission.REQUEST_INSTALL_PACKAGES" to ("Install other apps" to Tier.DANGEROUS),
        "android.permission.INSTALL_PACKAGES" to ("Install other apps silently" to Tier.DANGEROUS),
        "android.permission.SYSTEM_ALERT_WINDOW" to ("Draw over other apps" to Tier.ACCESS),
        "android.permission.BIND_ACCESSIBILITY_SERVICE" to ("Read the screen and tap for you" to Tier.ACCESS),
        "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" to ("Read every notification" to Tier.ACCESS),
        "android.permission.BIND_DEVICE_ADMIN" to ("Act as a device administrator" to Tier.ACCESS),
        "android.permission.POST_NOTIFICATIONS" to ("Show you notifications" to Tier.SENSITIVE),
        "android.permission.BODY_SENSORS" to ("Read your body sensors" to Tier.SENSITIVE),
        "android.permission.ACTIVITY_RECOGNITION" to ("Track your movement" to Tier.SENSITIVE),
        "android.permission.READ_CALENDAR" to ("Read your calendar" to Tier.SENSITIVE),
        "android.permission.WRITE_CALENDAR" to ("Change your calendar" to Tier.DANGEROUS),
        "android.permission.BLUETOOTH_CONNECT" to ("Connect to nearby Bluetooth devices" to Tier.SENSITIVE),
        "android.permission.QUERY_ALL_PACKAGES" to ("See every app you have installed" to Tier.SENSITIVE),
    )

    /** The short name of a permission: the part after the last dot. */
    fun shortName(permission: String): String = permission.substringAfterLast('.')

    /**
     * Every permission worth showing, grouped and ordered.
     *
     * Dangerous first, then sensitive, then system access; inside each group by name, so
     * the list does not reshuffle between scans.
     */
    fun lines(facts: OeaThreatEngine.AppFacts): List<Line> {
        val out = ArrayList<Line>()
        facts.permissions.sorted().forEach { permission ->
            val known = EXPLANATIONS[permission]
            out.add(
                Line(
                    permission = permission,
                    shortName = shortName(permission),
                    explanation = known?.first ?: shortName(permission),
                    tier = known?.second ?: Tier.SENSITIVE,
                    granted = facts.holds(permission)
                )
            )
        }
        // Powers that are not in the manifest's permission list at all, but are granted
        // through a settings screen. They are the ones people forget they gave away.
        if (facts.enabledAccessibility || facts.declaresAccessibility) {
            out.add(accessLine("Accessibility", "Read the screen and tap for you", facts.enabledAccessibility))
        }
        if (facts.enabledNotificationListener || facts.declaresNotificationListener) {
            out.add(accessLine("Notification access", "Read every notification", facts.enabledNotificationListener))
        }
        if (facts.drawsOverOtherApps) {
            out.add(accessLine("Draw over other apps", "Appear on top of whatever you are using", true))
        }
        if (facts.deviceAdmin) {
            out.add(accessLine("Device administrator", "Lock the screen or refuse to be uninstalled", true))
        }
        return out.sortedWith(compareBy({ it.tier.ordinal }, { it.shortName.lowercase(Locale.US) }))
    }

    private fun accessLine(name: String, explanation: String, enabled: Boolean) = Line(
        permission = "special:$name",
        shortName = name,
        explanation = if (enabled) explanation else "$explanation (declared, not currently on)",
        tier = Tier.ACCESS,
        granted = enabled
    )

    /** How many lines fall in each tier, for the one-line summary. */
    fun counts(lines: List<Line>): Map<Tier, Int> =
        Tier.entries.associateWith { tier -> lines.count { it.tier == tier } }

    /**
     * The one sentence under the permission list.
     *
     * It has to make the same point every time: holding a permission is not a finding.
     */
    fun summary(count: Int): String = if (count == 0) {
        "This app asks for no permissions at all."
    } else {
        "Holding a permission is not evidence of anything — a camera app needs the camera. " +
            "What matters is which of these an app holds together, and that is what the rules " +
            "look for."
    }
}
