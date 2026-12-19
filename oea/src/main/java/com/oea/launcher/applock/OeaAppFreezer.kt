package com.oea.launcher.applock

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import com.oea.launcher.privilege.OeaAdbAuthority
import com.oea.launcher.privilege.OeaAuthorityEngine
import java.util.concurrent.TimeUnit

/**
 * Uses only authority Android actually grants OEA. Ordinary Device Admin is
 * detected separately because it cannot suspend arbitrary packages.
 *
 * Three freezing modes exist:
 *  - System freeze (Device Owner, root or the OEA Authority wireless bridge):
 *    Android suspends the package.
 *  - OEA Freeze (every other device, no root/ADB/PC): OEA hibernates the app.
 *    OEA Assistant force-stops it through Android's App info page, which puts
 *    the app in Android's "stopped" state (no background work, alarms or
 *    broadcasts until it is opened again), and OEA blocks launching it from
 *    Home and the drawer until it is unfrozen.
 */
object OeaAppFreezer {
    enum class Backend { DEVICE_OWNER, ROOT, ADB, DEVICE_ADMIN, NONE }
    enum class Mode { SYSTEM, OEA }

    @Volatile private var rootAvailableCache: Boolean? = null

    data class Result(val success: Boolean, val message: String, val backend: Backend = Backend.NONE)

    fun backend(context: Context): Backend {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (dpm?.isDeviceOwnerApp(context.packageName) == true) return Backend.DEVICE_OWNER
        if (hasRoot()) return Backend.ROOT
        if (OeaAdbAuthority.isSessionReady()) return Backend.ADB
        val admin = ComponentName(context, OeaDeviceAdminReceiver::class.java)
        if (dpm?.isAdminActive(admin) == true) return Backend.DEVICE_ADMIN
        return Backend.NONE
    }

    fun setFrozen(context: Context, packageName: String, frozen: Boolean): Result {
        if (packageName.isBlank()) return Result(false, "No app selected")
        if (packageName == context.packageName) return Result(false, "OEA cannot freeze itself")
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (dpm?.isDeviceOwnerApp(context.packageName) == true) {
            return runCatching {
                val failed = dpm.setPackagesSuspended(
                    ComponentName(context, OeaDeviceAdminReceiver::class.java),
                    arrayOf(packageName), frozen
                )
                if (failed.contains(packageName)) {
                    return@runCatching Result(false, "Android refused to change this app's frozen state", Backend.DEVICE_OWNER)
                }
                val actual = runCatching { context.packageManager.isPackageSuspended(packageName) }.getOrNull()
                if (actual == null || actual != frozen) {
                    return@runCatching Result(false, "Android did not confirm the requested frozen state. Nothing was saved.", Backend.DEVICE_OWNER)
                }
                persist(context, packageName, frozen)
                Result(true, if (frozen) "App frozen and verified" else "App restored and verified", Backend.DEVICE_OWNER)
            }.getOrElse { Result(false, it.message ?: "Could not change frozen state", Backend.DEVICE_OWNER) }
        }

        if (hasRoot()) {
            if (!SAFE_PACKAGE.matches(packageName)) return Result(false, "Invalid package name", Backend.ROOT)
            val command = if (frozen) "cmd package suspend --user 0 $packageName"
                else "cmd package unsuspend --user 0 $packageName"
            val (success, output) = runShell(command)
            if (!success) return Result(false, output.ifBlank { "Root package-suspension command failed" }, Backend.ROOT)
            val actual = rootSuspensionState(packageName)
            if (actual == null || actual != frozen) {
                return Result(false, "Android did not confirm the requested state; nothing was saved.", Backend.ROOT)
            }
            persist(context, packageName, frozen)
            return Result(true, if (frozen) "App frozen and verified" else "App restored and verified", Backend.ROOT)
        }

        if (OeaAdbAuthority.isSessionReady()) {
            val result = OeaAuthorityEngine.suspendPackageNow(context, packageName, frozen)
            if (!result.success) {
                return Result(false, result.output.ifBlank { "OEA Authority could not verify the requested package state." }, Backend.ADB)
            }
            persist(context, packageName, frozen)
            return Result(
                true,
                if (frozen) "App frozen and verified through OEA Authority" else "App restored and verified through OEA Authority",
                Backend.ADB
            )
        }

        val admin = ComponentName(context, OeaDeviceAdminReceiver::class.java)
        return if (dpm?.isAdminActive(admin) == true) {
            Result(false, "Device Admin is active, but Android does not let ordinary Device Admin freeze apps. Use Device Owner, root, or pair OEA Authority through Wireless Debugging.", Backend.DEVICE_ADMIN)
        } else {
            Result(false, "App freezing needs Device Owner, root or OEA Authority on this Android device.", Backend.NONE)
        }
    }

    fun frozenPackages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_FROZEN, emptySet()).orEmpty()

    /** SYSTEM when Android grants real package suspension, otherwise OEA Freeze. */
    fun mode(context: Context): Mode = when (backend(context)) {
        Backend.DEVICE_OWNER, Backend.ROOT, Backend.ADB -> Mode.SYSTEM
        Backend.DEVICE_ADMIN, Backend.NONE -> Mode.OEA
    }

    /** Apps frozen by OEA Freeze (hibernated). */
    fun hibernatedPackages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_HIBERNATED, emptySet()).orEmpty()

    fun setHibernated(context: Context, packages: Collection<String>, hibernated: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = prefs.getStringSet(KEY_HIBERNATED, emptySet()).orEmpty().toMutableSet()
        val targets = packages.filter { it.isNotBlank() && it != context.packageName }
        if (hibernated) current.addAll(targets) else current.removeAll(targets.toSet())
        prefs.edit().putStringSet(KEY_HIBERNATED, current).apply()
        // Recalculate whether the accessibility service must watch global app
        // launches. Without this signal it either misses newly hibernated apps
        // or keeps listening to every window after the last app is restored.
        com.oea.launcher.assistant.OeaAssistant.refreshEventMask()
    }

    /** True when the app is frozen by either mode. */
    fun isFrozen(context: Context, packageName: String): Boolean =
        packageName in frozenPackages(context) || packageName in hibernatedPackages(context)

    /** Every frozen package, whichever mode froze it. */
    fun allFrozen(context: Context): Set<String> = frozenPackages(context) + hibernatedPackages(context)

    fun syncActualState(context: Context, candidatePackages: Collection<String> = emptyList()) {
        val active = backend(context)
        if (active == Backend.NONE || active == Backend.DEVICE_ADMIN) return
        val candidates = (frozenPackages(context) + candidatePackages)
            .filter { it.isNotBlank() && it != context.packageName }.toSet()
        if (candidates.isEmpty()) return
        val actual: Set<String> = when (active) {
            Backend.DEVICE_OWNER -> candidates.filterTo(mutableSetOf()) { pkg ->
                runCatching { context.packageManager.isPackageSuspended(pkg) }.getOrDefault(false)
            }
            Backend.ROOT -> {
                if (candidates.size <= 16) {
                    val checked = mutableSetOf<String>()
                    var anyUnknown = false
                    for (pkg in candidates) {
                        val state = rootSuspensionState(pkg)
                        if (state == null) {
                            anyUnknown = true
                            break
                        }
                        if (state) checked.add(pkg)
                    }
                    if (!anyUnknown) checked else return
                } else {
                    val (success, dump) = runShell("dumpsys package", SHELL_DUMP_TIMEOUT_MS)
                    if (!success || !dump.contains("Package [")) return
                    val blocks = Regex("""(?ms)^Package \[([^\]]+)](.*?)(?=^Package \[|\z)""").findAll(dump).toList()
                    if (blocks.isEmpty()) return
                    blocks.filter { match ->
                        match.groupValues[1] in candidates &&
                            Regex("""(?m)^\s*User 0:.*\bsuspended=true\b""").containsMatchIn(match.groupValues[2])
                    }.mapTo(mutableSetOf()) { it.groupValues[1] }
                }
            }
            Backend.ADB -> {
                // The OEA Authority shell reads the same dumpsys output
                // the root path parses, through the paired connection.
                val (success, dump) = com.oea.launcher.privilege.OeaAdbAuthority.runShell("dumpsys package")
                if (!success || !dump.contains("Package [")) return
                val blocks = Regex("""(?ms)^Package \[([^\]]+)](.*?)(?=^Package \[|\z)""").findAll(dump).toList()
                if (blocks.isEmpty()) return
                blocks.filter { match ->
                    match.groupValues[1] in candidates &&
                        Regex("""(?m)^\s*User 0:.*\bsuspended=true\b""").containsMatchIn(match.groupValues[2])
                }.mapTo(mutableSetOf()) { it.groupValues[1] }
            }
            Backend.DEVICE_ADMIN, Backend.NONE -> return
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY_FROZEN, actual).apply()
    }

    private fun rootSuspensionState(packageName: String): Boolean? {
        if (!SAFE_PACKAGE.matches(packageName)) return null
        val (success, dump) = runShell("dumpsys package $packageName")
        if (!success || !dump.contains("Package [")) return null
        val block = Regex("""(?ms)^Package \[([^\]]+)](.*?)(?=^Package \[|\z)""")
            .findAll(dump).firstOrNull { it.groupValues[1] == packageName } ?: return null
        val state = Regex("""(?m)^\s*User 0:.*$""").find(block.groupValues[2])?.value ?: return null
        return Regex("""\bsuspended=true\b""").containsMatchIn(state)
    }

    private fun persist(context: Context, packageName: String, frozen: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val packages = prefs.getStringSet(KEY_FROZEN, emptySet()).orEmpty().toMutableSet()
        if (frozen) packages.add(packageName) else packages.remove(packageName)
        prefs.edit().putStringSet(KEY_FROZEN, packages).apply()
    }

    /**
     * Root is checked at most once per process, never on the UI thread, and
     * only when an `su` binary exists at all. Spawning `su` used to block the
     * UI for up to 700 ms whenever OEA Settings or the Freezer opened, and on
     * rooted phones it could raise a root prompt each time the process started.
     */
    private fun hasRoot(): Boolean {
        rootAvailableCache?.let { return it }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            primeRootCheck()
            return false
        }
        if (!suBinaryPresent()) {
            rootAvailableCache = false
            return false
        }
        val detected = runCatching {
            val process = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                false
            } else process.exitValue() == 0
        }.getOrDefault(false)
        rootAvailableCache = detected
        return detected
    }

    @Volatile private var rootCheckRunning = false

    /** Starts the one-time root check in the background (used when the Freezer opens). */
    fun primeRootCheck(onDone: (() -> Unit)? = null) {
        if (rootAvailableCache != null) {
            onDone?.let { android.os.Handler(android.os.Looper.getMainLooper()).post(it) }
            return
        }
        if (rootCheckRunning) return
        rootCheckRunning = true
        Thread({
            runCatching { hasRoot() }
            rootCheckRunning = false
            onDone?.let { android.os.Handler(android.os.Looper.getMainLooper()).post(it) }
        }, "OeaRootCheck").apply { isDaemon = true }.start()
    }

    private fun suBinaryPresent(): Boolean = runCatching {
        val known = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/system/sbin/su",
            "/vendor/bin/su", "/data/local/xbin/su", "/data/local/bin/su", "/debug_ramdisk/su"
)
        known.any { java.io.File(it).exists() } ||
            System.getenv("PATH").orEmpty().split(':').any { it.isNotBlank() && java.io.File(it, "su").exists() }
    }.getOrDefault(false)

    private fun runShell(command: String, timeoutMs: Long = SHELL_TIMEOUT_MS): Pair<Boolean, String> = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = java.util.concurrent.atomic.AtomicReference("")
        val reader = Thread({
            output.set(runCatching { process.inputStream.bufferedReader().use { it.readText().trim() } }.getOrDefault(""))
        }, "oea-su-read").apply {
            isDaemon = true
            start()
        }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            runCatching { reader.join(250L) }
            return@runCatching false to "Root command timed out"
        }
        runCatching { reader.join(500L) }
        (process.exitValue() == 0) to output.get()
    }.getOrElse { false to (it.message ?: "Root command failed") }

    private val SAFE_PACKAGE = Regex("[A-Za-z0-9._]+")
    private const val SHELL_TIMEOUT_MS = 4_000L
    private const val SHELL_DUMP_TIMEOUT_MS = 10_000L
    private const val PREFS = "oea_app_freezer"
    private const val KEY_FROZEN = "frozen_packages"
    private const val KEY_HIBERNATED = "hibernated_packages"
}
