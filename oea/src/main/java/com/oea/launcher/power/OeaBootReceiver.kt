package com.oea.launcher.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.perf.OeaLowMode

/**
 * Restores OEA state after reboot or after Ultra Power Saving Mode exit.
 *
 * Manufacturers' Ultra Power Saving Mode often kills background services and
 * may clear secondary SharedPreferences. This receiver:
 * - restores wave/lift settings from backup
 * - re-syncs wake service
 * - re-applies Low mode state
 * - re-syncs Dynamic Island overlay if permission still granted
 */
class OeaBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        val app = context.applicationContext
        val pending = runCatching { goAsync() }.getOrNull()
        worker.execute {
            try {
                OeaFaultShield.guard("boot:restore") {
                    Log.i(TAG, "Boot/restore received: $action")
                    OeaPower.restoreIfNeeded(app)
                    try { OeaLowMode.observe(app) } catch (_: Throwable) {}
                    if (OeaLowMode.active(app)) {
                        try { OeaLowMode.apply(app) } catch (_: Throwable) {}
                    } else {
                        try { OeaPower.syncWakeService(app) } catch (_: Throwable) {}
                        try { com.oea.launcher.workspace.OeaDynamicIslandOverlayService.ensureRunning(app) } catch (_: Throwable) {}
                    }
                }
            } finally {
                runCatching { pending?.finish() }
            }
        }
    }

    companion object {
        private const val TAG = "OeaBoot"
        private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "oea-boot-restore").apply { isDaemon = true }
        }
    }
}
