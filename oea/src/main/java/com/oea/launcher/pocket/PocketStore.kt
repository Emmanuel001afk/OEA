package com.oea.launcher.pocket

import android.content.Context
import android.content.SharedPreferences
import com.oea.launcher.hns.OeaAxmlPatcher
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
            if (existing.sourceClass.isBlank() && className.isNotBlank()) {
                return existing.copy(sourceClass = className).also { update(context, it) }
            }
            return existing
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

    @Synchronized
    fun update(context: Context, record: PocketRecord) {
        save(context, list(context).map { if (it.id == record.id) record else it })
    }

    @Synchronized
    fun touchOpened(context: Context, id: String) {
        val now = System.currentTimeMillis()
        save(context, list(context).map { if (it.id == id) it.copy(lastOpenedAt = now) else it })
    }

    @Synchronized
    fun resetData(context: Context, id: String) {
        PocketGuestProcessRegistry.closeRecordForReset(id)
        PocketSession.reset(id)
        val app = context.applicationContext
        PocketIdentities.clear(app.filesDir, id)
        PocketIdentities.clearDeviceProtectedPreferences(app, id)
        PocketIdentities.ensureDirs(app.filesDir, id)
    }

    @Synchronized
    fun delete(context: Context, id: String) {
        PocketGuestProcessRegistry.closeRecordForReset(id)
        PocketSession.reset(id)
        save(context, list(context).filterNot { it.id == id })
        val app = context.applicationContext
        PocketIdentities.clear(app.filesDir, id)
        PocketIdentities.clearDeviceProtectedPreferences(app, id)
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
