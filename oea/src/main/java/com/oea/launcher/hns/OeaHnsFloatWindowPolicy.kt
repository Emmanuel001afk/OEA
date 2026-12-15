package com.oea.launcher.hns

import android.view.WindowManager

/** Pure layout/input policy for OEA's overlay-hosted floating windows. */
internal object OeaHnsFloatWindowPolicy {
    data class DefaultSize(val widthFraction: Float, val heightFraction: Float)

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
