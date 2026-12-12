package com.oea.launcher.miniapps

import android.app.Activity
import android.content.Intent
import android.view.View
import com.oea.launcher.hns.OeaHnsApp
import com.oea.launcher.ui.OeaPalette

/**
 * The `"hns"` mini-app entry: H&S as its own launchable app.
 *
 * It has its own activity, icon and task. Real clones and Pocket have separate
 * stores and screens inside it; neither is routed through another mini-app.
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
