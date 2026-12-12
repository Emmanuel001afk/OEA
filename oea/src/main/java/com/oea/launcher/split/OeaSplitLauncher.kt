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

    fun launchPair(context: Context, first: String, second: String): Result {
        if (first.isBlank() || second.isBlank() || first == second) {
            return Result(false, "Choose two different original apps.")
        }
        if (first == context.packageName || second == context.packageName) {
            return Result(false, "Choose each OEA mini-app by its own entry, not OEA's shared package name.")
        }
        val c1 = OeaFloatingWindows.resolveTargetByPackage(context, first, first.substringAfterLast('.'))
            ?: return Result(false, "$first is not an original phone app available to Pocket Split.")
        val c2 = OeaFloatingWindows.resolveTargetByPackage(context, second, second.substringAfterLast('.'))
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
        OeaHnsSplitActivity.open(context, first.id, second.id)
        return Result(true, "Opened ${first.displayLabel} and ${second.displayLabel} in OEA Pocket Split Screen.")
    }

    fun launchPair(context: Context, first: OeaAppInfo, second: OeaAppInfo): Result {
        val c1 = OeaFloatingWindows.resolveTarget(context, first)
            ?: return Result(false, "${first.label} is a real clone. Choose its original app for Pocket Split.")
        val c2 = OeaFloatingWindows.resolveTarget(context, second)
            ?: return Result(false, "${second.label} is a real clone. Choose its original app for Pocket Split.")
        return launchTargets(context, c1, c2)
    }
}
