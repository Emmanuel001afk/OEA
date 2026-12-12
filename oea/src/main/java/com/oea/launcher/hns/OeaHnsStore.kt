package com.oea.launcher.hns

import android.content.Context
import android.content.SharedPreferences
import com.oea.launcher.runtime.OeaRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Persistent store for genuine H&S app clones only.
 *
 * Every row represents an independently patched/signed package (or one waiting
 * to be installed). OEA mini-apps, Pocket sessions and multitasking targets do
 * not belong here and are migrated out of pre-separation records on first read.
 */
object OeaHnsStore {
    private const val PREFS = "oea_hns_store"
    private const val KEY_CLONES = "clones_v1"
    private const val KEY_LOCK_CLONES_TOO = "lock_clones_behind_pin"
    private const val KEY_BADGE_CLONES = "badge_clone_icons"
    private const val KEY_SHOW_IN_DRAWER = "show_clones_in_drawer"
    private const val KEY_AUTO_HOME = "auto_add_clones_home"
    private const val KEY_SORT = "clone_sort_order"
    private const val KEY_NAMING = "clone_naming_style"
    private const val CLONE_ROOT_DIR = "hns_clones"

    /** Synthetic OEA catalogue component for a REAL clone; never a Pocket entry. */
    const val VIRTUAL_CLASS_PREFIX = "com.oea.launcher.hns.CloneEntry."

    enum class CloneSort(val key: String) {
        NAME("name"), RECENT("recent"), CREATED("created");
        companion object {
            fun from(raw: String?): CloneSort = entries.firstOrNull { it.key == raw } ?: NAME
        }
    }

    enum class CloneNaming(val key: String) {
        HASH("hash"), BRACKETS("brackets");
        companion object {
            fun from(raw: String?): CloneNaming = entries.firstOrNull { it.key == raw } ?: HASH
        }
    }

    data class CloneRecord(
        val id: String,
        val sourcePackage: String,
        val sourceClass: String,
        val label: String,
        val customLabel: String = "",
        /** True when the shared naming rule, rather than a user rename, owns [customLabel]. */
        val automaticLabel: Boolean = true,
        /** Actual Android package once installed. Blank means installation is still required. */
        val installedPackage: String = "",
        /** Per-clone drawer choice; the shared drawer switch is an additional master gate. */
        val showInLauncher: Boolean = false,
        /** Actual OEA Home placement, distinct from appearing in the app drawer. */
        val homePinned: Boolean = false,
        val secret: Boolean = false,
        val importedApkPath: String = "",
        val createdAt: Long = System.currentTimeMillis(),
        val lastOpenedAt: Long = 0L,
        /** Source PackageInfo.lastUpdateTime used to offer an update/rebuild. */
        val sourceLastUpdateTime: Long = 0L
    ) {
        val installed: Boolean get() = installedPackage.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT) &&
            OeaAxmlPatcher.isValidPackageName(installedPackage)
        val displayLabel: String get() = customLabel.trim().ifEmpty { label }
        val visibleOnLauncher: Boolean get() = showInLauncher && !secret
        /** Hidden clones pinned to Home still need a catalogue entry for their tile. */
        val inOeaCatalogue: Boolean get() = !secret && (showInLauncher || homePinned)
        val virtualClassName: String get() = VIRTUAL_CLASS_PREFIX + id
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun cloneDataRoot(context: Context, cloneId: String): File =
        File(File(context.applicationContext.filesDir, CLONE_ROOT_DIR), cloneId).apply { mkdirs() }

    fun lockClonesTab(context: Context): Boolean = prefs(context).getBoolean(KEY_LOCK_CLONES_TOO, false)
    fun setLockClonesTab(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LOCK_CLONES_TOO, enabled).apply()
    }

    fun badgeClones(context: Context): Boolean = prefs(context).getBoolean(KEY_BADGE_CLONES, true)
    fun setBadgeClones(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BADGE_CLONES, enabled).apply()
    }

    fun showClonesInDrawer(context: Context): Boolean = prefs(context).getBoolean(KEY_SHOW_IN_DRAWER, true)
    fun setShowClonesInDrawer(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_IN_DRAWER, enabled).apply()
        notifyLauncherCatalogue(context)
    }

    fun visibleInDrawer(context: Context, record: CloneRecord): Boolean =
        record.visibleOnLauncher && showClonesInDrawer(context)

    fun autoAddToHome(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_HOME, false)
    fun setAutoAddToHome(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_HOME, enabled).apply()
    }

    fun cloneSort(context: Context): CloneSort = CloneSort.from(prefs(context).getString(KEY_SORT, null))
    fun setCloneSort(context: Context, sort: CloneSort) {
        prefs(context).edit().putString(KEY_SORT, sort.key).apply()
    }

    fun sorted(context: Context, records: List<CloneRecord>): List<CloneRecord> = when (cloneSort(context)) {
        CloneSort.NAME -> records.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayLabel })
        CloneSort.RECENT -> records.sortedWith(compareByDescending<CloneRecord> { it.lastOpenedAt }.thenBy { it.displayLabel.lowercase(Locale.US) })
        CloneSort.CREATED -> records.sortedByDescending { it.createdAt }
    }

    fun cloneNaming(context: Context): CloneNaming = CloneNaming.from(prefs(context).getString(KEY_NAMING, null))

    internal fun automaticLabel(label: String, number: Int, style: CloneNaming): String = when (style) {
        CloneNaming.HASH -> "$label #$number"
        CloneNaming.BRACKETS -> "$label (Clone $number)"
    }

    /** Applies a shared naming style to every auto-labelled clone; user renames survive. */
    @Synchronized
    fun setCloneNaming(context: Context, style: CloneNaming) {
        prefs(context).edit().putString(KEY_NAMING, style.key).apply()
        val renumbered = ArrayList<CloneRecord>()
        list(context).groupBy { it.sourcePackage }.forEach { (_, siblings) ->
            siblings.sortedBy { it.createdAt }.forEachIndexed { index, record ->
                renumbered += if (record.automaticLabel) {
                    record.copy(customLabel = automaticLabel(record.label, index + 1, style))
                } else record
            }
        }
        writeAll(context, renumbered)
        notifyLauncherCatalogue(context)
    }

    fun isVirtualCloneClass(className: String?): Boolean =
        className?.startsWith(VIRTUAL_CLASS_PREFIX) == true

    fun cloneIdFromClass(className: String?): String? =
        if (isVirtualCloneClass(className)) className!!.removePrefix(VIRTUAL_CLASS_PREFIX).takeIf { it.isNotBlank() } else null

    internal fun normaliseRecord(record: CloneRecord): CloneRecord {
        val validPackage = record.installedPackage.takeIf {
            it.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT) && OeaAxmlPatcher.isValidPackageName(it)
        }.orEmpty()
        return record.copy(
            installedPackage = validPackage,
            showInLauncher = record.showInLauncher && !record.secret,
            homePinned = record.homePinned && !record.secret
        )
    }

    /**
     * Reads only real clones and performs a one-way migration of old mixed rows:
     * virtual rows move to PocketStore; OEA's own components cease to be clones;
     * duplicate legacy package ownership is retained by only the oldest row.
     */
    @Synchronized
    fun list(context: Context): List<CloneRecord> {
        val raw = prefs(context).getString(KEY_CLONES, null) ?: return emptyList()
        var migrated = false
        val seenIds = HashSet<String>()
        val packageOwners = HashMap<String, String>()
        val parsed = runCatching {
            val array = JSONArray(raw)
            val candidates = ArrayList<CloneRecord>()
            (0 until array.length()).forEach { index ->
                val item = array.optJSONObject(index) ?: return@forEach
                val id = item.optString("id").takeIf { it.isNotBlank() } ?: return@forEach
                val pkg = item.optString("pkg").takeIf { it.isNotBlank() } ?: return@forEach
                val engine = item.optString("engine", "install")
                if (engine.equals("virtual", ignoreCase = true)) {
                    PocketStoreMigration.import(
                        context, item, id, pkg
                    )
                    migrated = true
                    return@forEach
                }
                if (item.optBoolean("ownApp", false) || pkg == context.packageName ||
                    pkg.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT) || !seenIds.add(id)
                ) {
                    migrated = true
                    return@forEach
                }
                val label = item.optString("label", pkg)
                val custom = item.optString("customLabel")
                val show = item.optBoolean("showInLauncher", false) && !item.optBoolean("secret", false)
                candidates += normaliseRecord(
                    CloneRecord(
                        id = id,
                        sourcePackage = pkg,
                        sourceClass = item.optString("cls"),
                        label = label,
                        customLabel = custom,
                        automaticLabel = item.optBoolean(
                            "automaticLabel",
                            custom.isBlank() || Regex("^${Regex.escape(label)} (?:#[0-9]+|\\(Clone [0-9]+\\))$").matches(custom)
                        ),
                        installedPackage = item.optString("clonePkg"),
                        showInLauncher = show,
                        // Older builds labelled this switch "On OEA Home" but only
                        // added a drawer entry. Honour the promise on migration.
                        homePinned = item.optBoolean("homePinned", show),
                        secret = item.optBoolean("secret", false),
                        importedApkPath = item.optString("apkPath"),
                        createdAt = item.optLong("createdAt"),
                        lastOpenedAt = item.optLong("lastOpenedAt"),
                        sourceLastUpdateTime = item.optLong("sourceUpdatedAt", 0L)
                    )
                )
            }
            candidates.sortedBy { it.createdAt }.map { record ->
                val installed = record.installedPackage
                if (installed.isNotBlank()) {
                    val owner = packageOwners[installed]
                    if (owner != null && owner != record.id) {
                        migrated = true
                        return@map record.copy(installedPackage = "")
                    }
                    packageOwners[installed] = record.id
                }
                record
            }
        }.getOrDefault(emptyList())
        if (migrated) writeAll(context, parsed)
        return parsed
    }

    /** Indirection keeps the legacy JSON migration readable and unit-testable. */
    private object PocketStoreMigration {
        fun import(context: Context, item: JSONObject, id: String, pkg: String) {
            com.oea.launcher.pocket.PocketStore.importLegacy(
                context = context,
                id = id,
                packageName = pkg,
                className = item.optString("cls"),
                label = item.optString("label", pkg),
                customLabel = item.optString("customLabel"),
                createdAt = item.optLong("createdAt"),
                lastOpenedAt = item.optLong("lastOpenedAt")
            )
        }
    }

    fun byId(context: Context, id: String?): CloneRecord? =
        id?.takeIf { it.isNotBlank() }?.let { wanted -> list(context).firstOrNull { it.id == wanted } }

    fun findByInstalledPackage(context: Context, packageName: String): CloneRecord? =
        list(context).firstOrNull { record ->
            record.installedPackage == packageName ||
                (record.installedPackage.isBlank() && OeaHnsCloneInstall.clonePackageOf(record) == packageName)
        }

    /** Creates a new independent clone slot. Rebuilding an existing slot uses [update]. */
    @Synchronized
    fun createClone(
        context: Context,
        packageName: String,
        className: String,
        label: String,
        customLabel: String = "",
        showInLauncher: Boolean = showClonesInDrawer(context),
        homePinned: Boolean = autoAddToHome(context),
        secret: Boolean = false,
        importedApkPath: String = ""
    ): CloneRecord {
        require(packageName.isNotBlank() && packageName != context.packageName) {
            "OEA's built-in apps are originals, not clonable packages"
        }
        require(!packageName.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)) {
            "A generated clone cannot be cloned again"
        }
        val current = list(context).toMutableList()
        val number = current.count { it.sourcePackage == packageName } + 1
        val automatic = customLabel.isBlank()
        val now = System.currentTimeMillis()
        val record = CloneRecord(
            id = "c" + now.toString(36) + "_" + (100..999).random() + "_" + (1000..9999).random(),
            sourcePackage = packageName,
            sourceClass = className,
            label = label.ifBlank { packageName },
            customLabel = if (automatic) automaticLabel(label.ifBlank { packageName }, number, cloneNaming(context)) else customLabel.trim(),
            automaticLabel = automatic,
            showInLauncher = showInLauncher && !secret,
            homePinned = homePinned && !secret,
            secret = secret,
            importedApkPath = importedApkPath,
            createdAt = now
        )
        cloneDataRoot(context, record.id)
        current.add(0, record)
        writeAll(context, current)
        if (record.inOeaCatalogue) notifyLauncherCatalogue(context)
        return record
    }

    @Synchronized
    fun update(context: Context, updated: CloneRecord) {
        val previous = byId(context, updated.id)
        val normalised = normaliseRecord(updated)
        writeAll(context, list(context).map { if (it.id == normalised.id) normalised else it })
        if (previous?.inOeaCatalogue != normalised.inOeaCatalogue ||
            previous?.displayLabel != normalised.displayLabel || previous?.homePinned != normalised.homePinned
        ) {
            notifyLauncherCatalogue(context)
        }
    }

    @Synchronized
    internal fun setHomePinnedSilently(context: Context, id: String, pinned: Boolean) {
        writeAll(context, list(context).map { if (it.id == id) it.copy(homePinned = pinned && !it.secret) else it })
    }

    @Synchronized
    fun touchOpened(context: Context, cloneId: String) {
        val now = System.currentTimeMillis()
        writeAll(context, list(context).map { if (it.id == cloneId) it.copy(lastOpenedAt = now) else it })
    }

    @Synchronized
    fun delete(context: Context, cloneId: String) {
        val removed = byId(context, cloneId) ?: return
        writeAll(context, list(context).filterNot { it.id == cloneId })
        runCatching {
            File(File(context.applicationContext.filesDir, CLONE_ROOT_DIR), cloneId).deleteRecursively()
            if (removed.importedApkPath.isNotBlank()) File(removed.importedApkPath).delete()
        }
        OeaHnsCloneInstall.uninstall(context, OeaHnsCloneInstall.clonePackageOf(removed))
        if (removed.inOeaCatalogue) notifyLauncherCatalogue(context)
    }

    private fun writeAll(context: Context, records: List<CloneRecord>) {
        val array = JSONArray()
        records.forEach { record ->
            array.put(JSONObject().apply {
                put("id", record.id)
                put("pkg", record.sourcePackage)
                put("cls", record.sourceClass)
                put("label", record.label)
                put("customLabel", record.customLabel)
                put("automaticLabel", record.automaticLabel)
                put("clonePkg", record.installedPackage)
                put("showInLauncher", record.showInLauncher)
                put("homePinned", record.homePinned)
                put("secret", record.secret)
                put("apkPath", record.importedApkPath)
                put("createdAt", record.createdAt)
                put("lastOpenedAt", record.lastOpenedAt)
                put("sourceUpdatedAt", record.sourceLastUpdateTime)
            })
        }
        prefs(context).edit().putString(KEY_CLONES, array.toString()).apply()
    }

    internal fun notifyLauncherCatalogue(context: Context) {
        runCatching { OeaRuntime.engine(context.applicationContext).reloadAsync() }
    }
}
