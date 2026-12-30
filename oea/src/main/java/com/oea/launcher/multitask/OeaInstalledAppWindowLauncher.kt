package com.oea.launcher.multitask

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import kotlin.math.roundToInt

/** The window requested by the user, not a claim that Android will honor it. */
enum class OeaMultitaskMode { FULLSCREEN, FLOAT, SPLIT }

/** Integer bounds keep the policy testable without an Android Rect in JVM tests. */
data class OeaWindowBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    fun isValid(): Boolean = right > left && bottom > top
    fun toRect(): Rect = Rect(left, top, right, bottom)
}

internal object OeaMultitaskWindowPolicy {
    /** A floating request with a tappable margin around it on every screen size. */
    fun floatBounds(width: Int, height: Int, marginPx: Int = 0): OeaWindowBounds? {
        if (width <= 0 || height <= 0) return null
        val marginX = marginPx.coerceAtLeast(0).coerceAtMost((width - 1) / 2)
        val marginY = marginPx.coerceAtLeast(0).coerceAtMost((height - 1) / 2)
        val availableWidth = (width - marginX * 2).coerceAtLeast(1)
        val availableHeight = (height - marginY * 2).coerceAtLeast(1)
        val windowWidth = (availableWidth * 0.78f).roundToInt().coerceIn(1, availableWidth)
        val windowHeight = (availableHeight * 0.56f).roundToInt().coerceIn(1, availableHeight)
        return OeaWindowBounds(
            left = marginX + (availableWidth - windowWidth) / 2,
            top = marginY + (availableHeight - windowHeight) / 2,
            right = marginX + (availableWidth - windowWidth) / 2 + windowWidth,
            bottom = marginY + (availableHeight - windowHeight) / 2 + windowHeight
        )
    }

    /** Match OEA Split's portrait top/bottom and landscape side-by-side layout. */
    fun splitBounds(width: Int, height: Int, landscape: Boolean): OeaWindowBounds? {
        if (width <= 0 || height <= 0) return null
        return if (landscape) {
            OeaWindowBounds(0, 0, (width / 2).coerceAtLeast(1), height)
        } else {
            OeaWindowBounds(0, 0, width, (height / 2).coerceAtLeast(1))
        }
    }
}

/**
 * Explicit fallback for an original app whose Pocket identity checks fail.
 *
 * This starts the real installed package under Android's own UID. It never
 * rewrites that package, UID, process name or signature. Float/Split are
 * requests: Android can ignore launch bounds on a phone and show full screen.
 * The caller must show that limitation instead of promising an embedded window.
 */
internal object OeaInstalledAppWindowLauncher {
    data class Result(
        val opened: Boolean,
        val message: String,
        val boundsRequested: Boolean = false
    )

    fun open(
        context: Context,
        packageName: String,
        displayLabel: String,
        mode: OeaMultitaskMode
    ): Result {
        if (packageName.isBlank() || packageName == context.packageName) {
            return Result(false, "Choose an original installed app, not OEA itself.")
        }
        val launch = runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName)
        }.getOrNull() ?: return Result(
            false, "Android could not find a launchable installed $displayLabel."
        )

        val intent = Intent(launch).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (mode == OeaMultitaskMode.SPLIT) {
            intent.addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
        }
        val metrics = context.resources.displayMetrics
        val bounds = when (mode) {
            OeaMultitaskMode.FULLSCREEN -> null
            OeaMultitaskMode.FLOAT -> OeaMultitaskWindowPolicy.floatBounds(
                metrics.widthPixels, metrics.heightPixels
            )
            OeaMultitaskMode.SPLIT -> OeaMultitaskWindowPolicy.splitBounds(
                metrics.widthPixels, metrics.heightPixels,
                landscape = metrics.widthPixels > metrics.heightPixels
            )
        }

        var usedBounds = false
        val options = ActivityOptions.makeBasic()
        if (bounds != null && Build.VERSION.SDK_INT >= 26) {
            usedBounds = runCatching {
                options.setLaunchBounds(bounds.toRect())
                true
            }.getOrDefault(false)
        }
        val launchOptions = if (usedBounds) options.toBundle() else null
        val first = runCatching {
            context.startActivity(intent, launchOptions)
        }
        if (first.isSuccess) return Result(true, successMessage(displayLabel, mode, usedBounds), usedBounds)

        // Do not automatically retry without bounds. A thrown startActivity
        // exception does not prove that Android did not already accept the
        // first request, so a second start could duplicate the app launch.
        return failureResult(displayLabel, first.exceptionOrNull(), boundsRequested = usedBounds)
    }

    private fun successMessage(label: String, mode: OeaMultitaskMode, bounds: Boolean): String =
        when {
            mode == OeaMultitaskMode.FULLSCREEN -> "Opened the installed $label."
            bounds && mode == OeaMultitaskMode.FLOAT ->
                "Requested a floating window for the installed $label; Android may show full screen."
            bounds -> "Requested Split placement for the installed $label; Android may show full screen."
            else -> "Opened the installed $label; Android chose its window placement."
        }

    private fun failureResult(
        label: String,
        error: Throwable?,
        boundsRequested: Boolean = false
    ): Result {
        val detail = error?.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            .take(160).ifBlank { error?.javaClass?.simpleName.orEmpty() }
        val placement = if (boundsRequested) " with the requested window placement" else ""
        return Result(
            false,
            "Android could not open the installed $label$placement." +
                (if (detail.isBlank()) "" else " ($detail)"),
            boundsRequested = boundsRequested
        )
    }
}
