package com.oea.launcher.split

import android.content.Context
import com.oea.launcher.hns.OeaHnsSplitActivity
import com.oea.launcher.hns.OeaHnsStore
import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.multitask.OeaFloatingWindows

/**
 * OEA Split Screen policy. Phone apps always run as their one in-process
 * Pocket; real installed clones remain real apps everywhere except Float and
 * Split, where they deliberately resolve back to that Pocket. No path here
 * invokes Android LAUNCH_ADJACENT or an OEM private-display split.
 */
object OeaSplitLauncher {
    data class Result(val success: Boolean, val message: String)

    /** Pure singleton-platform rule shared by launch validation and JVM tests. */
    internal fun isDuplicatePlatform(
        first: OeaHnsStore.CloneRecord,
        second: OeaHnsStore.CloneRecord,
        hostPackage: String
    ): Boolean = first.sourcePackage != hostPackage && first.sourcePackage == second.sourcePackage

    /** Splits two phone packages through their single Pocket instances. */
    fun launchPair(context: Context, first: String, second: String): Result {
        if (first.isBlank() || second.isBlank() || first == second) {
            return Result(false, "Choose two different apps.")
        }
        val own = context.packageName
        if (first == own || second == own) {
            return Result(
                false,
                "OEA's own apps share one package. Split those from Home, where each app has its own name."
            )
        }
        val c1 = OeaFloatingWindows.resolveOeaCloneByPackage(
            context, first, first.substringAfterLast('.')
        ) ?: return Result(false, "$first cannot be prepared for Pocket.")
        val c2 = OeaFloatingWindows.resolveOeaCloneByPackage(
            context, second, second.substringAfterLast('.')
        ) ?: return Result(false, "$second cannot be prepared for Pocket.")
        return launchRecords(context, c1, c2)
    }

    /**
     * The one split policy for Home, H&S, Overview and voice: every original
     * or installed real clone becomes its platform's single Pocket. Thus a
     * mixed Pocket/real-clone selection is also an all-in-process pair and
     * never asks XOS/Android for a private display or adjacent task.
     */
    fun launchRecords(
        context: Context,
        requestedFirst: OeaHnsStore.CloneRecord,
        requestedSecond: OeaHnsStore.CloneRecord
    ): Result {
        val first = OeaHnsStore.floatTarget(context, requestedFirst)
        val second = OeaHnsStore.floatTarget(context, requestedSecond)
        if (first.virtual && second.virtual && first.sourcePackage == second.sourcePackage) {
            return Result(
                false,
                "${first.displayLabel} has one Pocket instance and one signed-in account. Choose a different app for the other half."
            )
        }
        // Two Views of the same OEA mini-app are independent already; do not
        // manufacture a hidden "clone" record just to give the second pane an id.
        if (first.id == second.id && !first.ownApp) {
            return Result(false, "Choose two different apps.")
        }
        if (isDuplicatePlatform(first, second, context.packageName)) {
            return Result(false, "Choose two different apps for Pocket Split Screen.")
        }

        // Both phone apps are VIRTUAL here; OEA mini-apps are OEA_VIEW. The
        // only remaining host is therefore OEA's in-process two-pane Activity.
        OeaHnsSplitActivity.open(context, first.id, second.id)
        return Result(true, "Opened ${first.displayLabel} and ${second.displayLabel} in OEA Pocket Split Screen.")
    }

    /** Splits two app entries; third-party entries always use Pocket. */
    fun launchPair(context: Context, first: OeaAppInfo, second: OeaAppInfo): Result {
        if (first.packageName == second.packageName &&
            (first.packageName != context.packageName || first.className == second.className)
        ) {
            return Result(false, "Choose two different apps.")
        }
        val c1 = OeaFloatingWindows.resolveOeaClone(context, first)
            ?: return Result(false, "${first.label} cannot be prepared for Pocket Split.")
        val c2 = OeaFloatingWindows.resolveOeaClone(context, second)
            ?: return Result(false, "${second.label} cannot be prepared for Pocket Split.")
        return launchRecords(context, c1, c2)
    }

}
