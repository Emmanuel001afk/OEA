package com.oea.launcher.miniapps

import android.app.Activity
import android.content.Intent

/**
 * The lifecycle hooks a mini-app screen uses to talk back to the activity that hosts it.
 *
 * Screens are handed a plain [Activity], because the same builder is reused by the
 * index page, a launcher shortcut and a share sheet. When the host really is
 * [OeaMiniAppActivity] the hook lands on it; when it is not, installing a hook is a
 * no-op and the screen still works — it just will not be told about an
 * activity result it never asked for.
 */
internal var Activity.miniResultHook: ((requestCode: Int, resultCode: Int, data: Intent?) -> Boolean)?
    get() = (this as? OeaMiniAppActivity)?.resultHook
    set(value) {
        (this as? OeaMiniAppActivity)?.let { it.resultHook = value }
    }

/**
 * Which Console tab is on screen, for screens that draw asynchronously.
 *
 * A mini-app that finishes a background task after the user changed tab must ask before
 * writing, or it paints its own page over a different tab's and the bar keeps saying the
 * other tab's name. Empty when this is not a Console host.
 */
internal var Activity.miniTab: String
    get() = (this as? OeaMiniAppActivity)?.consoleTab.orEmpty()
    set(value) {
        (this as? OeaMiniAppActivity)?.let { it.consoleTab = value }
    }

/** Called only after Android returns a runtime-permission result. */
internal var Activity.miniPermissionHook: (() -> Unit)?
    get() = (this as? OeaMiniAppActivity)?.permissionHook
    set(value) {
        (this as? OeaMiniAppActivity)?.let { it.permissionHook = value }
    }

/** Called on every resume, so an app can reload what it has open without a rebuild. */
internal var Activity.miniResumeHook: (() -> Unit)?
    get() = (this as? OeaMiniAppActivity)?.resumeHook
    set(value) {
        (this as? OeaMiniAppActivity)?.let { it.resumeHook = value }
    }

/** Called just before the screen is backgrounded — flush unsaved text, stop the clock. */
internal var Activity.miniPauseHook: (() -> Unit)?
    get() = (this as? OeaMiniAppActivity)?.pauseHook
    set(value) {
        (this as? OeaMiniAppActivity)?.let { it.pauseHook = value }
    }

/** Called when a host activity is destroyed, even if its root never detaches. */
internal var Activity.miniDestroyHook: (() -> Unit)?
    get() = (this as? OeaMiniAppActivity)?.destroyHook
    set(value) {
        (this as? OeaMiniAppActivity)?.let { it.destroyHook = value }
    }

/** Called before the host finishes on Back; return true when the mini-app handled it. */
internal var Activity.miniBackHook: (() -> Boolean)?
    get() = (this as? OeaMiniAppActivity)?.backHook
    set(value) {
        (this as? OeaMiniAppActivity)?.let { it.backHook = value }
    }

/** Back callback when opened inside the Mini-apps index, or null for standalone apps. */
internal fun Activity.miniIndexBack(): (() -> Unit)? {
    val host = this as? OeaMiniAppActivity ?: return null
    return if (host.showsIndexBack) ({ host.show(null) }) else null
}
