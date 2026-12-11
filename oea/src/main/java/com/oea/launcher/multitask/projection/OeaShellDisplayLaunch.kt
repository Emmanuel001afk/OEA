package com.oea.launcher.multitask.projection

import com.oea.launcher.privilege.OeaAdbAuthority

/**
 * Starts an activity on a private display through OEA's shell bridge.
 *
 * Every in-process route is stopped by one gate,
 * `ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay`, which lets a caller
 * through only when the caller is the system or holds `INTERNAL_SYSTEM_WINDOW`.
 * The shell uid (2000) holds that permission — which is why `am start --display`
 * from adb lands where `startActivity` with `launchDisplayId` from an app is
 * refused with the SecurityException the user photographed.
 *
 * This is therefore the only route that can place a *third-party* activity on a
 * display OEA created. It needs OEA Authority paired; when it is not, the route
 * is skipped entirely and the caller falls through to the in-process routes, so
 * nothing changes for a user who has not paired.
 */
object OeaShellDisplayLaunch {

    /** A dotted Java identifier: package names and class names, and nothing else. */
    private val IDENTIFIER = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")

    /**
     * The command this route issues, or null when the input is not safe to pass.
     *
     * Both parts are matched against a strict identifier pattern rather than
     * escaped, because a component name is an identifier and anything else here
     * would be a way to run a second command.
     */
    fun commandFor(displayId: Int, packageName: String, activityName: String): String? {
        if (displayId <= 0) return null
        if (!IDENTIFIER.matches(packageName)) return null
        if (!IDENTIFIER.matches(activityName)) return null
        return "am start --user 0 --display $displayId -n $packageName/$activityName"
    }

    /**
     * Runs the launch and reports whether the target actually reached the display.
     *
     * `am start` exits 0 even when nothing appears, so the exit code is not
     * evidence on its own. The verdict comes from asking the phone what is on the
     * display afterwards — the same test every other route is held to.
     */
    fun startOnDisplay(
        displayId: Int,
        packageName: String,
        activityName: String,
        controller: OeaProjectionController
    ): OeaLaunchRouteAttempt {
        val label = "shell route, am start --display (uid 2000 holds INTERNAL_SYSTEM_WINDOW)"
        val command = commandFor(displayId, packageName, activityName)
            ?: return OeaLaunchRouteAttempt(
                label, "refused: component name is not a plain identifier", false, ""
            )
        if (!OeaAdbAuthority.isSessionReady()) {
            return OeaLaunchRouteAttempt(label, "OEA Authority is not paired", false, "")
        }
        val (ok, output) = OeaAdbAuthority.runShell(command)
        if (!ok) {
            return OeaLaunchRouteAttempt(
                label, output.ifBlank { "the shell refused the launch" }, false, output
            )
        }
        // Placement is asynchronous; the display is asked until the package shows
        // up or the budget runs out, so a launch that silently landed back on the
        // phone is reported as a failure rather than as an empty window.
        repeat(10) {
            if (controller.packageOnDisplay(displayId, packageName)) {
                return OeaLaunchRouteAttempt(label, null, true, "reached the display")
            }
            waitQuiet(120)
        }
        return OeaLaunchRouteAttempt(
            label,
            "the shell accepted the launch but the activity never reached the display",
            false,
            output
        )
    }

    /**
     * vitals: background-thread — the launch ladder runs on a worker, so the
     * placement poll never blocks a caller's thread.
     */
    private fun waitQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: Throwable) {
        }
    }
}
