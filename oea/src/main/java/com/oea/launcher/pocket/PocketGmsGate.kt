package com.oea.launcher.pocket

/**
 * Google Play services is installed on the phone but must be unreachable
 * from inside a Pocket guest.
 *
 * A guest runs app code under OEA's Linux UID while presenting the app's own
 * package name to its code. Every identity-checked GMS interaction therefore
 * ends the same way: GMS validates the claimed package against the calling
 * UID inside Google's own process and answers `SecurityException: Unknown
 * calling package name '<app>'`. On the guest's main thread that exception
 * is uncaught, the window's session fails and the guest dies before the app
 * ever shows — the defect recorded for TikTok (2026-12-19), Cowrywise (#19)
 * and Carlcare (#20). The check is kernel/Binder-enforced; no client answer
 * can satisfy it, and claiming another package would be identity spoofing,
 * which the project boundaries forbid.
 *
 * The honest presentation is the one a phone without Play services gives:
 * GMS service binds are refused and GMS's code-loading context is absent, so
 * SDKs follow their shipped no-GMS paths (measurement disables itself,
 * GoogleApi surfaces a normal connection failure, push degrades) instead of
 * reaching an IPC that can only be rejected. The phone's real GMS is
 * untouched for OEA itself — only the guest's view is gated, at the two
 * doors every GMS call must pass through: binding its services, and loading
 * its code. Content-provider queries to GMS are not gated here; they remain
 * a documented per-class limit unless evidence shows them at startup.
 */
internal object PocketGmsGate {
    /** The single package every GMS service and code-loading context lives under. */
    const val GMS_PACKAGE = "com.google.android.gms"

    fun isGmsPackage(packageName: String?): Boolean = packageName == GMS_PACKAGE

    /**
     * True when a service intent targets GMS: explicit component package,
     * intent package, or the package the system resolves it to. Any one of
     * the three is enough — dynamite sets the package, others set a component.
     */
    fun isGmsService(
        componentPackage: String?,
        intentPackage: String?,
        resolvedPackage: String?
    ): Boolean =
        isGmsPackage(componentPackage) || isGmsPackage(intentPackage) || isGmsPackage(resolvedPackage)
}
