package com.oea.launcher.split

import android.content.Context
import com.oea.launcher.hns.OeaHnsSplitActivity
import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.multitask.OeaFloatingWindows
import com.oea.launcher.multitask.OeaMultitaskTarget

/** Pocket two-pane split policy. Real installed clones are never Split inputs. */
object OeaSplitLauncher {
    data class Result(val success: Boolean, val message: String)

    internal fun isDuplicatePlatform(
        first: OeaMultitaskTarget,
        second: OeaMultitaskTarget,
        hostPackage: String
    ): Boolean = first.sourcePackage != hostPackage && first.sourcePackage == second.sourcePackage

    /**
     * Returns the pane that should remain when [closingId] asks to close.
     * Target IDs, rather than the current top/bottom roles, are important here:
     * Swap reuses both live controllers in opposite slots, so a guest callback
     * captured for its original mount must still close that same app afterwards.
     */
    internal fun remainingPaneId(topId: String, bottomId: String, closingId: String): String? = when {
        closingId == topId && closingId != bottomId -> bottomId
        closingId == bottomId && closingId != topId -> topId
        else -> null
    }

    fun launchPair(context: Context, first: String, second: String): Result {
        if (first.isBlank() || second.isBlank() || first == second) {
            return Result(false, "Choose two different original apps.")
        }
        if (first == context.packageName || second == context.packageName) {
            return Result(false, "Choose each OEA mini-app by its own entry, not OEA's shared package name.")
        }
        for (pkg in listOf(first, second)) {
            // A Pocket row is real storage for a real app: never create one for
            // a package this phone does not have, and never for one with no
            // launcher entry — the split pane behind it could only ever fail.
            val installed = runCatching { context.packageManager.getApplicationInfo(pkg, 0) }.isSuccess
            if (!installed) return Result(false, "$pkg is not installed on this phone.")
            val launchable = runCatching {
                context.packageManager.getLaunchIntentForPackage(pkg)?.component?.className
            }.getOrNull()
            if (launchable.isNullOrBlank()) {
                return Result(false, "$pkg has no launchable app on this phone.")
            }
        }
        val c1 = OeaFloatingWindows.resolveTargetByPackage(context, first)
            ?: return Result(false, "$first is not an original phone app available to Pocket Split.")
        val c2 = OeaFloatingWindows.resolveTargetByPackage(context, second)
            ?: return Result(false, "$second is not an original phone app available to Pocket Split.")
        return launchTargets(context, c1, c2)
    }

    fun launchTargets(
        context: Context,
        first: OeaMultitaskTarget,
        second: OeaMultitaskTarget
    ): Result {
        if (first.id == second.id || isDuplicatePlatform(first, second, context.packageName)) {
            return Result(false, "Choose two different original apps for Pocket Split Screen.")
        }
        if (!OeaHnsSplitActivity.open(context, first.id, second.id)) {
            return Result(false, "Android could not open OEA Pocket Split Screen.")
        }
        return Result(true, "Opened ${first.displayLabel} and ${second.displayLabel} in OEA Pocket Split Screen.")
    }

    fun launchPair(context: Context, first: OeaAppInfo, second: OeaAppInfo): Result {
        val c1 = OeaFloatingWindows.resolveTarget(context, first)
            ?: return Result(false, OeaFloatingWindows.unavailableReason(context, first))
        val c2 = OeaFloatingWindows.resolveTarget(context, second)
            ?: return Result(false, OeaFloatingWindows.unavailableReason(context, second))
        return launchTargets(context, c1, c2)
    }

    /**
     * Divider weight for a touch measured against the split root's OUTER
     * bounds. The panes lay out inside the root's padding (status bar, cutout
     * and IME insets), and the fixed divider is not weight-bearing, so the raw
     * position has to be re-based onto the content box and the divider height
     * removed before it can become a weight. Using the outer bounds directly
     * left the divider trailing the finger by roughly the top inset.
     */
    internal fun paneRatioForTouch(
        rawPosition: Float,
        viewSize: Int,
        contentStart: Int,
        contentEnd: Int,
        dividerSize: Int,
        minRatio: Float = 0.20f,
        maxRatio: Float = 0.80f
    ): Float {
        val content = (viewSize - contentStart - contentEnd).coerceAtLeast(1)
        val span = (content - dividerSize).coerceAtLeast(1)
        val within = (rawPosition - contentStart).coerceIn(0f, content.toFloat())
        return (within / span).coerceIn(minRatio, maxRatio)
    }

    /**
     * Honest status for a saved app pair that cannot open: one or both of its
     * apps are no longer available (uninstalled, hidden, or an OEA screen that
     * was turned off). Never blames the pair itself, and never opens — or
     * hides — a half pair silently.
     */
    internal fun pairUnavailableMessage(missingNames: List<String>): String = when {
        missingNames.isEmpty() ->
            "This pair cannot open: one of its two apps is no longer available (uninstalled or hidden)."
        missingNames.size == 1 ->
            "This pair cannot open: ${missingNames[0]} is no longer available on this phone (uninstalled or hidden)."
        else ->
            "This pair cannot open: ${missingNames.joinToString(", ")} are no longer available on this phone."
    }
}
