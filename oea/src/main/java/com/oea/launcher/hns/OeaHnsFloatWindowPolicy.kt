package com.oea.launcher.hns

import android.view.WindowManager

/** Pure layout/input policy for OEA's overlay-hosted floating windows. */
internal object OeaHnsFloatWindowPolicy {
    data class DefaultSize(val widthFraction: Float, val heightFraction: Float)
    data class Position(val x: Int, val y: Int)
    data class Size(val width: Int, val height: Int)

    /**
     * Clamps an overlay to the display without asking [Int.coerceIn] for an
     * invalid range on a small/rotated screen. The top inset is a preference,
     * not a reason to throw when the available window is shorter than it.
     */
    fun clampPosition(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        screenWidth: Int,
        screenHeight: Int,
        topInset: Int = 0,
        bottomInset: Int = 0
    ): Position {
        val safeWidth = width.coerceAtLeast(1)
        val safeHeight = height.coerceAtLeast(1)
        val maxX = (screenWidth - safeWidth).coerceAtLeast(0)
        val maxY = (screenHeight - safeHeight - bottomInset).coerceAtLeast(0)
        val minY = topInset.coerceAtLeast(0).coerceAtMost(maxY)
        return Position(x.coerceIn(0, maxX), y.coerceIn(minY, maxY))
    }

    /**
     * Sizes a bottom/right resize gesture without allowing the minimum size to
     * exceed the space left by the window's current top/left position.
     */
    fun clampSize(
        requestedWidth: Int,
        requestedHeight: Int,
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        minWidth: Int,
        minHeight: Int
    ): Size {
        val safeX = x.coerceAtLeast(0)
        val safeY = y.coerceAtLeast(0)
        val maxWidth = (screenWidth - safeX).coerceAtLeast(1)
        val maxHeight = (screenHeight - safeY).coerceAtLeast(1)
        return Size(
            width = requestedWidth.coerceIn(
                minWidth.coerceAtLeast(1).coerceAtMost(maxWidth), maxWidth
            ),
            height = requestedHeight.coerceIn(
                minHeight.coerceAtLeast(1).coerceAtMost(maxHeight), maxHeight
            )
        )
    }

    /**
     * Pocket apps used to open at 88% of the screen width, leaving only 6% on
     * either side for the app underneath. Keep a useful phone-app viewport but
     * expose a real, tappable region around it from the first frame.
     */
    fun defaultSize(isPocket: Boolean): DefaultSize =
        if (isPocket) DefaultSize(widthFraction = 0.78f, heightFraction = 0.56f)
        else DefaultSize(widthFraction = 0.80f, heightFraction = 0.58f)

    /**
     * OEA Views need an Activity to build their real View tree. The API 26–32
     * Pocket renderer also retains its Activity result host. API 33+ isolated
     * Pocket starts as a guest process and needs no transparent Activity unless
     * that guest later requests an external Activity result.
     */
    fun requiresActivityHost(isPocket: Boolean, isolatedPocketSurface: Boolean): Boolean =
        !isPocket || !isolatedPocketSurface

    /**
     * Keyboard focus must never make the overlay modal to touches. The guest
     * owns input inside its rectangle; touches outside it go to the underlying
     * app both before and after a text field takes focus. WatchOutsideTouch is
     * retained so the caller can also return keyboard focus on that first tap.
     */
    fun keyboardFocusFlags(currentFlags: Int, focusable: Boolean): Int {
        val passThroughOutside = currentFlags or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        return if (focusable) {
            passThroughOutside and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            passThroughOutside or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
    }
}
