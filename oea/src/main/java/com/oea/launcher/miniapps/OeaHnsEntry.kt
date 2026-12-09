package com.oea.launcher.miniapps

import android.app.Activity
import android.content.Intent
import android.view.View
import com.oea.launcher.hns.OeaHnsApp
import com.oea.launcher.ui.OeaPalette

/**
 * The `"hns"` mini-app entry: H&S as its own launchable app.
 *
 * H&S used to squat on the `"voice"` slot, so the app list showed one icon that
 * opened a clone manager under the name Voice. It now has its own activity, its
 * own icon and its own task, and Voice is back to being Voice.
 */
object OeaHnsEntry {

    fun build(host: Activity, palette: OeaPalette): View {
        val hooks = object : OeaHnsApp.HostHooks {
            override fun onResultHook(hook: (Int, Int, Intent?) -> Boolean) {
                host.miniResultHook = hook
            }

            override fun onResumeHook(hook: () -> Unit) {
                host.miniResumeHook = hook
            }

            override fun onDestroyHook(hook: () -> Unit) {
                host.miniDestroyHook = hook
            }
        }
        return OeaHnsApp.build(
            host = host,
            palette = palette,
            hooks = hooks,
            onBack = host.miniIndexBack()
        )
    }
}
