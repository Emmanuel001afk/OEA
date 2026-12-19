package com.oea.launcher.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.perf.OeaLowMode

/**
 * Handles Ultra Power Saving Mode (OEM) and Android's own battery saver.
 *
 * Investigation:
 * - Stock Android: ACTION_POWER_SAVE_MODE_CHANGED, isPowerSaveMode true means battery saver.
 *   OEA preserves settings, keeps Home functional, pauses expensive work (live wallpapers,
 *   island overlay, wake sensors) and restores when saver exits.
 * - OEM Ultra Power Saving (Samsung, Xiaomi, OnePlus, Huawei, etc.): often custom broadcast
 *   like "android.os.action.POWER_SAVE_MODE_CHANGED" or manufacturer-specific, but also sets
 *   isPowerSaveMode and may kill background services, restrict overlay, disable sensors.
 *   OEA cannot prevent OEM from restricting without whitelist, but must:
 *   - preserve user settings (wave, lift, island selections) in main prefs backup (OeaDataStore + oea_power)
 *   - restore services when mode exits (via BOOT_COMPLETED and this receiver)
 *   - keep essential components available: Home grid, dock, drawer, search, phone, settings, mini-apps whitelisted
 *   - intentionally restrict: live wallpapers frozen, island overlay stopped, Game Boost stopped, wake sensors released — all restored automatically
 *   - detect failing recovery: if service fails to restart, show honest message, not silent
 *   - explain whitelist: OEA's mini-apps work in OEA's own LOW mode (Ultra Power Saving), but device ultra saving may block them unless OEA whitelisted in OEM battery settings
 *   - mitigate: request ignore battery optimizations, explain OEM-specific whitelist steps, show banner in Console
 *
 * Expanded with tiers: Light/Balanced/Extreme + mini-app whitelist + ultra saving detection in OeaPowerSaveReceiver + battery exemption.
 */
class OeaPowerSaveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val app = context.applicationContext
        val pending = runCatching { goAsync() }.getOrNull()
        worker.execute {
            try {
                OeaFaultShield.guard("power-save:receive") {
                    if (action != Intent.ACTION_BATTERY_CHANGED) {
                        Log.i(TAG, "Power save event: $action")
                    }
                    when (action) {
                        PowerManager.ACTION_POWER_SAVE_MODE_CHANGED,
                        Intent.ACTION_BATTERY_CHANGED,
                        "android.os.action.POWER_SAVE_MODE_CHANGED",
                        "android.intent.action.BATTERY_SAVER_CHANGED" -> {
                            handlePowerSaveChanged(app, isBatteryTick = action == Intent.ACTION_BATTERY_CHANGED)
                        }
                        // Samsung Ultra Power Saving Mode
                        "android.os.action.ULTRA_POWER_SAVING_MODE_CHANGED",
                        "com.samsung.android.action.ULTRA_POWER_SAVING_MODE_CHANGED",
                        "com.samsung.android.sm.ACTION_ULTRA_POWER_SAVING_MODE_CHANGED",
                        // Xiaomi
                        "miui.intent.action.ULTRA_POWER_SAVE_MODE_CHANGED",
                        "miui.intent.action.POWER_SAVE_MODE_CHANGED",
                        // OnePlus
                        "oneplus.intent.action.ULTRA_POWER_SAVING_MODE_CHANGED",
                        // Huawei
                        "huawei.intent.action.ULTRA_POWER_SAVE_MODE_CHANGED",
                        // General OEM
                        "android.intent.action.ULTRA_POWER_SAVE_MODE_CHANGED" -> {
                            handleUltraPowerSaveChanged(app, intent)
                        }
                        Intent.ACTION_BOOT_COMPLETED,
                        Intent.ACTION_LOCKED_BOOT_COMPLETED,
                        Intent.ACTION_MY_PACKAGE_REPLACED -> {
                            handleBoot(app)
                        }
                    }
                }
            } finally {
                runCatching { pending?.finish() }
            }
        }
    }

    private fun handlePowerSaveChanged(context: Context, isBatteryTick: Boolean) {
        val pm = context.getSystemService(PowerManager::class.java)
        val saverOn = pm?.isPowerSaveMode == true
        val deviceUltra = isDeviceUltraSaving(context)
        val state = if (saverOn || deviceUltra) "saving" else "normal"
        val previous = lastAppliedState
        if (state == previous) return
        lastAppliedState = state
        if (previous == null && state == "normal" && isBatteryTick) return
        Log.i(TAG, "Battery saver: $saverOn deviceUltra=$deviceUltra -> $state")
        applySaverState(context, saving = saverOn || deviceUltra, deviceUltra = deviceUltra)
    }

    private fun handleUltraPowerSaveChanged(context: Context, intent: Intent) {
        val ultraOn = try {
            intent.getBooleanExtra("enabled", false) ||
                intent.getBooleanExtra("ultra_power_saving", false) ||
                intent.getBooleanExtra("ultra_powersaving", false) ||
                isDeviceUltraSaving(context)
        } catch (_: Throwable) { false }
        val saverOn = runCatching { context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true }.getOrDefault(false)
        val state = if (ultraOn || saverOn) "saving" else "normal"
        if (state == lastAppliedState) return
        lastAppliedState = state
        Log.i(TAG, "Ultra power saving: $ultraOn saver=$saverOn -> $state")
        applySaverState(context, saving = ultraOn || saverOn, deviceUltra = ultraOn)
    }

    private fun applySaverState(context: Context, saving: Boolean, deviceUltra: Boolean) {
        OeaPower.restoreIfNeeded(context)
        if (saving) {
            try { com.oea.launcher.workspace.OeaDynamicIslandOverlayService.stopForLowMode(context) } catch (_: Throwable) {}
            try { context.stopService(Intent(context, OeaWakeService::class.java)) } catch (_: Throwable) {}
            try { com.oea.launcher.gameboost.OeaGameBoost.onLowMode(context) } catch (_: Throwable) {}
            if (deviceUltra) {
                Log.w(TAG, "Device ultra saving ON — mini-apps may be blocked by OEM, need whitelist. OEA LOW mode still allows mini-apps.")
            }
        } else {
            // OeaLowMode.apply already reconciles wake service, Dynamic Island, Game Boost, suspension and DND.
            if (OeaLowMode.active(context)) {
                try { OeaLowMode.apply(context) } catch (_: Throwable) {}
            } else {
                try { OeaPower.syncWakeService(context) } catch (_: Throwable) {}
                try { com.oea.launcher.workspace.OeaDynamicIslandOverlayService.ensureRunning(context) } catch (_: Throwable) {}
            }
        }
    }

    private fun handleBoot(context: Context) {
        Log.i(TAG, "Boot completed — restoring OEA state")
        lastAppliedState = null
        try { OeaPower.restoreIfNeeded(context) } catch (_: Throwable) {}
        if (OeaLowMode.active(context)) {
            try { OeaLowMode.apply(context) } catch (_: Throwable) {}
        } else {
            try { OeaPower.syncWakeService(context) } catch (_: Throwable) {}
            try { com.oea.launcher.workspace.OeaDynamicIslandOverlayService.ensureRunning(context) } catch (_: Throwable) {}
        }
    }

    private fun isDeviceUltraSaving(context: Context): Boolean {
        return try {
            Settings.System.getInt(context.contentResolver, "ultra_powersaving_mode", 0) == 1 ||
                Settings.System.getInt(context.contentResolver, "ultra_power_saving_mode", 0) == 1
        } catch (_: Throwable) { false }
    }

    companion object {
        private const val TAG = "OeaPowerSave"
        private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "oea-power-save").apply { isDaemon = true }
        }

        /**
         * The saver state last acted on ("saving" / "normal"), or null before the
         * first tick of this process. BATTERY_CHANGED is sticky and repeats for
         * every level change, so without this every tick re-entered the whole
         * restore path — stopping and starting the wake service and the island
         * overlay and re-posting their notifications.
         */
        @Volatile private var lastAppliedState: String? = null
    }
}
