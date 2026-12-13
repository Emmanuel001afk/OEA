package com.oea.launcher

import android.app.Application
import com.oea.engine.OeaEngine
import com.oea.games.OeaGames
import com.oea.launcher.data.OeaDataStore
import com.oea.launcher.fault.OeaFaultLog
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.games.OeaLauncherIslandHost
import com.oea.launcher.perf.OeaLowMode
import com.oea.launcher.privilege.OeaPrivileges
import com.oea.launcher.runtime.OeaRuntime

/**
 * OEA application owner.
 *
 * Startup order is a stability decision: the fault shield goes first, so every
 * step below it (and every other thread in the process) is contained even when
 * its own initialization fails. Each step is then guarded individually, so a
 * broken game registration, an unreadable preference or a missing icon can
 * never stop Home from starting.
 */
class OeaApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val process = currentProcessName()
        // Clone builders and Pocket UI guests share OEA's UID/storage, but never
        // initialise Home preferences, its stall watchdog, engines or receivers.
        // Build errors and guest surface/fault events return over explicit IPC.
        if (isCloneBuildProcess(process) || isPocketGuestProcess(process)) {
            OeaFaultLog.persistence = false
            OeaFaultShield.installIsolatedWorker()
            return
        }
        val store = runCatching { OeaDataStore.get(this) }.getOrNull()
        OeaFaultShield.install(this)
        OeaFaultLog.persistence = store?.faultLogEnabled() ?: true
        // Registering the Application is cheap; Home's engine and view tree are
        // built lazily by OeaRuntime, so the standalone OEA apps (Games, Phone,
        // Game Boost, Call Blocker, Freezer, Settings) never pay for Home and
        // never inherit a Home initialization problem.
        OeaFaultShield.guard("app:runtime") { OeaRuntime.initialize(this) }
        // Capabilities are read lazily from Android (snapshot() caches for 500 ms),
        // so they never sit in front of Home's first frame on a cold start.
        // OEA Game Engine: register the built-in games and let games publish live
        // activities to the launcher's Dynamic Island. Cheap: no GPU, no network
        // and no game objects are created here.
        // Low mode: watch the battery so the mode can switch itself on at the
        // user's threshold, and restore the saved state right away (Home has to
        // know before its first frame whether it should animate).
        OeaFaultShield.guard("app:low-mode") {
            OeaLowMode.observe(this)
            if (OeaLowMode.active(this)) OeaLowMode.apply(this)
        }
        OeaFaultShield.guard("app:engine") {
            OeaEngine.init(this)
            OeaEngine.islandHost = OeaLauncherIslandHost(this)
            OeaGames.registerBuiltIns(this)
        }
    }

    private fun currentProcessName(): String? {
        if (android.os.Build.VERSION.SDK_INT >= 28) return Application.getProcessName()
        return runCatching {
            java.io.File("/proc/self/cmdline").inputStream().use { input ->
                val bytes = ByteArray(256)
                val count = input.read(bytes)
                if (count <= 0) null else String(bytes, 0, count, Charsets.UTF_8).substringBefore('\u0000')
            }
        }.getOrNull()
    }

    companion object {
        internal fun isCloneBuildProcess(processName: String?): Boolean =
            processName?.substringAfter(':', missingDelimiterValue = "") == "clone"

        internal fun isPocketGuestProcess(processName: String?): Boolean =
            com.oea.launcher.pocket.PocketGuestSlots.isGuestProcess(processName)
    }
}
