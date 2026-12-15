package com.oea.launcher.pocket

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.oea.launcher.hns.OeaAxmlPatcher
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistence for Pocket's embedded apps.
 *
 * Pocket entries are deliberately not clone records: they have no installed
 * package, launcher icon, Home placement, shelf line or APK installer state.
 * One original phone package has one Pocket account and one isolated data set.
 */
object PocketStore {
    data class PocketRecord(
        val id: String,
        val sourcePackage: String,
        val sourceClass: String,
        val label: String,
        val customLabel: String = "",
        val createdAt: Long = System.currentTimeMillis(),
        val lastOpenedAt: Long = 0L
    ) {
        val displayLabel: String get() = customLabel.trim().ifEmpty { label }
    }

    private const val PREFS = "oea_pocket_store"
    private const val KEY_POCKETS = "pockets_v1"
    private const val REAP_TIMEOUT_MS = 2_500L
    private val main = Handler(Looper.getMainLooper())
    private val mutationLock = Any()
    private val mutating = HashSet<String>()
    private val wipeExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "pocket-storage-reaper").apply { isDaemon = true }
    }
    private val launcherReconcileExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pocket-launcher-reconcile").apply { isDaemon = true }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun list(context: Context): List<PocketRecord> {
        val raw = prefs(context).getString(KEY_POCKETS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val seenPackages = HashSet<String>()
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val pkg = item.optString("pkg").takeIf(::validSourcePackage) ?: return@mapNotNull null
                if (!seenPackages.add(pkg)) return@mapNotNull null
                PocketRecord(
                    id = id,
                    sourcePackage = pkg,
                    sourceClass = item.optString("cls"),
                    label = item.optString("label").ifBlank { pkg },
                    customLabel = item.optString("customLabel"),
                    createdAt = item.optLong("createdAt"),
                    lastOpenedAt = item.optLong("lastOpenedAt")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun byId(context: Context, id: String?): PocketRecord? =
        id?.takeIf { it.isNotBlank() }?.let { wanted -> list(context).firstOrNull { it.id == wanted } }

    fun forPackage(context: Context, packageName: String): PocketRecord? =
        list(context).firstOrNull { it.sourcePackage == packageName }

    /** Imports a pre-separation virtual row once, preserving its Pocket data directory id. */
    @Synchronized
    internal fun importLegacy(
        context: Context,
        id: String,
        packageName: String,
        className: String,
        label: String,
        customLabel: String,
        createdAt: Long,
        lastOpenedAt: Long
    ) {
        if (packageName == context.packageName || !validSourcePackage(packageName)) return
        val current = list(context)
        if (current.any { it.id == id || it.sourcePackage == packageName }) return
        val record = PocketRecord(
            id = id,
            sourcePackage = packageName,
            sourceClass = className,
            label = label.ifBlank { packageName },
            customLabel = customLabel,
            createdAt = createdAt,
            lastOpenedAt = lastOpenedAt
        )
        PocketIdentities.ensureDirs(context.applicationContext.filesDir, record.id)
        save(context, listOf(record) + current)
    }

    @Synchronized
    fun ensure(
        context: Context,
        packageName: String,
        className: String = "",
        label: String = packageName
    ): PocketRecord {
        require(packageName != context.packageName) { "OEA cannot run a Pocket of itself" }
        require(validSourcePackage(packageName)) { "Generated clones cannot be added to Pocket" }
        forPackage(context, packageName)?.let { existing ->
            val resolved = if (existing.sourceClass.isBlank() && className.isNotBlank()) {
                existing.copy(sourceClass = className).also { update(context, it) }
            } else existing
            reconcileLauncherAsync(context, resolved)
            return resolved
        }
        var resolvedClass = className
        var resolvedLabel = label
        runCatching {
            val pm = context.packageManager
            if (resolvedClass.isBlank()) {
                resolvedClass = pm.getLaunchIntentForPackage(packageName)?.component?.className.orEmpty()
            }
            if (resolvedLabel.isBlank() || resolvedLabel == packageName) {
                resolvedLabel = pm.getApplicationInfo(packageName, 0).loadLabel(pm).toString()
            }
        }
        val now = System.currentTimeMillis()
        val record = PocketRecord(
            id = "p" + now.toString(36) + "_" + (100..999).random(),
            sourcePackage = packageName,
            sourceClass = resolvedClass,
            label = resolvedLabel.ifBlank { packageName },
            createdAt = now
        )
        PocketIdentities.ensureDirs(context.applicationContext.filesDir, record.id)
        save(context, listOf(record) + list(context))
        return record
    }

    /**
     * PM/disk work never joins Float's first-frame critical path. One FIFO
     * worker preserves request order; reconcileLauncher re-reads under the same
     * monitor as every edit so it cannot overwrite a newer label/open/delete.
     * The in-progress open resolves the installed launcher on Pocket's worker.
     */
    fun reconcileLauncherAsync(context: Context, record: PocketRecord) {
        val app = context.applicationContext
        launcherReconcileExecutor.execute {
            if (!isMutationPending(record.id)) {
                runCatching { reconcileLauncher(app, record) }
            }
        }
    }

    /** Home process only: guest processes never write this SharedPreferences store. */
    private fun reconcileLauncher(context: Context, record: PocketRecord): PocketRecord {
        // Never hold PocketStore's monitor across a PackageManager Binder call:
        // Float's main thread takes that same monitor in byId()/touchOpened().
        val installed = installedLauncherClass(context, record.sourcePackage) ?: return record
        val resolved = PocketComponentPolicy.reconciledClassName(
            record.sourcePackage, record.sourceClass, installed
        )
        if (resolved == record.sourceClass) return record
        return synchronized(this) {
            if (isMutationPending(record.id)) return@synchronized record
            val current = byId(context, record.id) ?: return@synchronized record
            if (current.sourcePackage != record.sourcePackage) return@synchronized record
            if (current.sourceClass == resolved) return@synchronized current
            current.copy(sourceClass = resolved).also { update(context, it) }
        }
    }

    private fun installedLauncherClass(context: Context, packageName: String): String? =
        runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName)?.component?.className
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()

    @Synchronized
    fun update(context: Context, record: PocketRecord) {
        save(context, list(context).map { if (it.id == record.id) record else it })
    }

    @Synchronized
    fun touchOpened(context: Context, id: String) {
        val now = System.currentTimeMillis()
        save(context, list(context).map { if (it.id == id) it.copy(lastOpenedAt = now) else it })
    }

    fun isMutationPending(id: String): Boolean = synchronized(mutationLock) { id in mutating }

    /**
     * Closes local/remote UI first, confirms every remote PID has reaped off
     * main, and only then erases files. Failure preserves the record and data.
     */
    fun resetData(
        context: Context,
        id: String,
        onComplete: (success: Boolean, message: String) -> Unit = { _, _ -> }
    ) = mutateData(context, id, delete = false, onComplete)

    fun delete(
        context: Context,
        id: String,
        onComplete: (success: Boolean, message: String) -> Unit = { _, _ -> }
    ) = mutateData(context, id, delete = true, onComplete)

    fun resetAll(
        context: Context,
        onComplete: (success: Boolean, message: String) -> Unit = { _, _ -> }
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { resetAll(context, onComplete) }
            return
        }
        val ids = list(context).map { it.id }
        if (ids.isEmpty()) {
            onComplete(true, "There are no Pocket accounts to reset.")
            return
        }
        val remaining = AtomicInteger(ids.size)
        val failures = java.util.Collections.synchronizedList(ArrayList<String>())
        ids.forEach { id ->
            resetData(context, id) { success, message ->
                if (!success) failures += message
                if (remaining.decrementAndGet() == 0) {
                    val error = synchronized(failures) { failures.firstOrNull() }
                    onComplete(error == null, error ?: "Every Pocket account was reset.")
                }
            }
        }
    }

    private fun mutateData(
        context: Context,
        id: String,
        delete: Boolean,
        onComplete: (Boolean, String) -> Unit
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { mutateData(context, id, delete, onComplete) }
            return
        }
        val app = context.applicationContext
        if (!synchronized(mutationLock) { mutating.add(id) }) {
            onComplete(false, "This Pocket is already closing and clearing its data.")
            return
        }
        val witnesses = try {
            PocketGuestProcessRegistry.closeRecordForReset(id).also {
                // API 26–32 owns its environment in Home. Dispose it while
                // still on main; the disk phase below remains off-main.
                PocketSession.reset(id)
            }
        } catch (error: Throwable) {
            finishMutation(id, false, error.message ?: "The live Pocket could not be closed.", onComplete)
            return
        }
        wipeExecutor.execute {
            awaitReaped(witnesses, SystemClock.elapsedRealtime() + REAP_TIMEOUT_MS) { unreaped ->
                if (unreaped != null) {
                    finishMutation(
                        id,
                        false,
                        "Android did not finish stopping ${unreaped.processName} (${unreaped.pid}). " +
                            "Pocket data was NOT erased; try again after closing the app.",
                        onComplete
                    )
                    return@awaitReaped
                }
                val result = runCatching {
                    PocketIdentities.clear(app.filesDir, id)
                    PocketIdentities.clearDeviceProtectedPreferences(app, id)
                    if (delete) {
                        synchronized(this@PocketStore) { save(app, list(app).filterNot { it.id == id }) }
                    } else {
                        PocketIdentities.ensureDirs(app.filesDir, id)
                    }
                }
                finishMutation(
                    id,
                    result.isSuccess,
                    result.exceptionOrNull()?.message?.let { "Pocket storage could not be cleared: $it" }
                        ?: if (delete) "Pocket removed and its guest process stopped." else "Pocket data cleared.",
                    onComplete
                )
            }
        }
    }

    /** Runs only on [wipeExecutor]; schedules the next probe without blocking any thread. */
    private fun awaitReaped(
        witnesses: List<PocketGuestDeathWitness>,
        deadline: Long,
        onDone: (PocketGuestDeathWitness?) -> Unit
    ) {
        val alive = witnesses.firstOrNull { witness ->
            !isPocketGuestReaped(
                witness.pid,
                witness.binder.isBinderAlive,
                witness.processName,
                readProcessCmdline(witness.pid)
            )
        }
        when {
            alive == null -> onDone(null)
            SystemClock.elapsedRealtime() >= deadline -> onDone(alive)
            else -> wipeExecutor.schedule(
                { awaitReaped(witnesses, deadline, onDone) }, 25L, TimeUnit.MILLISECONDS
            )
        }
    }

    /** Empty means gone/zombie; null means the kernel denied the read. */
    private fun readProcessCmdline(pid: Int): String? {
        val source = File("/proc/$pid/cmdline")
        if (!source.exists()) return ""
        return runCatching {
            source.inputStream().use { input ->
                val bytes = ByteArray(256)
                val count = input.read(bytes)
                if (count <= 0) "" else String(bytes, 0, count, Charsets.UTF_8)
            }
        }.getOrNull()
    }

    private fun finishMutation(
        id: String,
        success: Boolean,
        message: String,
        onComplete: (Boolean, String) -> Unit
    ) {
        synchronized(mutationLock) { mutating -= id }
        main.post { onComplete(success, message) }
    }

    private fun validSourcePackage(packageName: String): Boolean =
        packageName.isNotBlank() && !packageName.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT) &&
            !packageName.startsWith("com.oea.launcher.hns.")

    private fun save(context: Context, records: List<PocketRecord>) {
        val array = JSONArray()
        records.forEach { record ->
            array.put(JSONObject().apply {
                put("id", record.id)
                put("pkg", record.sourcePackage)
                put("cls", record.sourceClass)
                put("label", record.label)
                put("customLabel", record.customLabel)
                put("createdAt", record.createdAt)
                put("lastOpenedAt", record.lastOpenedAt)
            })
        }
        prefs(context).edit().putString(KEY_POCKETS, array.toString()).apply()
    }
}
