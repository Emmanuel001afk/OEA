package com.oea.launcher.miniapps

import android.app.Activity
import android.content.Intent
import android.view.View
import com.oea.launcher.hns.OeaHnsApp
import com.oea.launcher.ui.OeaPalette

/**
 * Launcher bridge for **H&S** (Hide & Secret), mounted on [OeaVoiceActivity] (`"voice"`).
 *
 * Note: OEA's speech recognition & command engine ([com.oea.launcher.voice.OeaSpeechEngine]
 * and [com.oea.launcher.voice.OeaVoiceGrammar]) remain intact for Notes voice dictation
 * and Home voice search, while the standalone launcher mini-app slot now powers **H&S**:
 * Clone Workspace, OEA Multitasking Hub, and Encrypted Secret Vault.
 */
object OeaVoiceApp {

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
