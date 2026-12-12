package com.oea.launcher.hns

import android.content.Context
import android.content.SharedPreferences
import com.oea.launcher.pocket.PocketIdentities
import com.oea.launcher.pocket.PocketSession
import com.oea.launcher.runtime.OeaRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persistent store for **H&S** (Identity & Secret):
 *  - Cloned apps inside OEA's own runtime environment (so they can float and
 *    split-screen on devices whose OEM disabled Android freeform and split-screen,
 *    using only OEA's own window system / Display over other apps).
 *  - Visibility controls per clone (keep private inside H&S, or show a dual-app
 *    entry in OEA's app drawer / Home).
 *  - Multitask target linkage: when OEA Multitask is the selected mode in Settings,
 *    pressing Float or Split on a normal Home app resolves directly to its H&S
 *    clone (or auto-provisions one seamlessly) with zero Android freeform warnings.
 */
object OeaHnsStore {

    private const val PREFS = "oea_hns_store"
    private const val KEY_CLONES = "clones_v1"
    private const val KEY_LOCK_CLONES_TOO = "lock_clones_behind_pin"
    private const val KEY_BADGE_CLONES = "badge_clone_icons"
    private const val CLONE_ROOT_DIR = "hns_clones"

    /** Virtual class prefix recognised by OeaAppModel, OeaIconController and OeaWorkspace. */
    const val VIRTUAL_CLASS_PREFIX = "com.oea.launcher.hns.CloneEntry."

    /** The two areas of H&S. See [CloneRecord.section]. */
    enum class Section {
        /** Created by multitasking, because the user floated or split the app. */
        POCKET,
        /** Created deliberately, for a second account or a separate identity. */
        GENERAL;

        val key: String get() = name.lowercase()

        companion object {
            fun from(raw: String?): Section = when (raw?.lowercase()) {
                "pocket" -> POCKET
                else -> GENERAL
            }
        }
    }

    /**
     * How a record's app runs — the engine field of the pocket plan.
     *
     * [INSTALL] is every record that exists today: a clone is a real package
     * OEA patches, signs and installs (`com.oea.hns.<slug>`), and every door —
     * float, split, the H&S host — works through that package.
     *
     * [VIRTUAL] is a pocket instance: the original APK runs inside OEA's own
     * process from [PocketIdentities]' instance data, with nothing installed on
     * the phone. It must never reach an install path — there is no package to
     * build, and offering to install one is the same lie as the browser that
     * once stood in for WhatsApp.
     */
    enum class Engine {
        INSTALL,
        VIRTUAL;

        companion object {
            fun from(raw: String?): Engine = when (raw?.lowercase()) {
                "virtual" -> VIRTUAL
                else -> INSTALL
            }
        }
    }

    data class CloneRecord(
        val id: String,
        val sourcePackage: String,
        val sourceClass: String,
        val label: String,
        val customLabel: String = "",
        /**
         * The package name of the installed clone (`com.oea.hns.<slug>`). Blank
         * until [OeaApkCloner] has patched, signed and installed the APK.
         *
         * This is the whole point of the record: a clone is a *real* installed
         * app with its own package, process and Linux uid, which is what lets
         * Android place it on a display OEA owns. Nothing in OEA can substitute
         * for it — not a WebView, not a URL, not a search results page.
         */
        val installedPackage: String = "",
        /** When true, appears as a separate launchable dual-app in OEA's drawer/Home (unless secret). */
        val showInLauncher: Boolean = false,
        /** When true, kept strictly inside the PIN-locked Secret Vault and never shown in Clones or Home. */
        val secret: Boolean = false,
        /** Optional local APK file copied into H&S storage (for uninstalled/standalone APKs). */
        val importedApkPath: String = "",
        /**
         * Which area of H&S this clone lives in.
         *
         * [Section.POCKET] holds the clones multitasking made on its own — the ones
         * that appeared because the user floated or split an app, not because they
         * set out to clone it. [Section.GENERAL] is the unlimited shelf for clones
         * the user asked for by name, one per account.
         *
         * The point of separating them is that the pocket fills up silently. Without
         * a line between the two, an app the user floated once looks exactly like a
         * second WhatsApp they deliberately set up.
         */
        val section: Section = Section.GENERAL,
        /**
         * Which shelf line this clone sits on in the Clones tab, or -1 for
         * "auto": the next line its app is not on yet (its rank among the
         * app's auto-placed clones, in creation order). An explicit line is
         * what a line's own "+" writes — the clone joins the line the user
         * pressed, and the same app never appears twice on one line.
         */
        val shelfLine: Int = -1,
        /**
         * True for OEA's own mini-apps.
         *
         * They need no install: their Views are OEA's, so they are drawable the
         * moment OEA is. Without this flag they were listed in H&S as "not installed
         * yet" — true of the record, meaningless of the app, and it sent the user to
         * install something that was already there.
         */
        val ownApp: Boolean = false,
        val createdAt: Long = System.currentTimeMillis(),
        val lastOpenedAt: Long = 0L,
        /**
         * Which engine runs this record's app — [Engine.INSTALL] (a real
         * clone package, the default and every record that exists today) or
         * [Engine.VIRTUAL] (a pocket instance inside OEA, nothing installed).
         * Decisions keyed on this field route virtual records away from every
         * install path; [virtual] is the shorthand those routes read.
         */
        val engine: Engine = Engine.INSTALL
    ) {
        /**
         * True once the clone is really on the device — or when there is
         * nothing to install because the record IS OEA itself.
         *
         * OEA's own apps never get an `installedPackage` (reconcile leaves
         * them untouched: "OEA's own apps need no install"), so reading this
         * flag literally sent every gate to the clone installer: H&S offered
         * "Install Notes" for an app already running inside OEA, and Float
         * on an own-app row opened the install screen instead of the window.
         */
        val installed: Boolean
            get() = when {
                // Nothing is installed for a Pocket, even if an older build
                // accidentally copied a real clone's package onto this record.
                virtual -> false
                ownApp -> true
                else -> installedPackage.isNotBlank()
            }

        /** True for a pocket-engine record: runs inside OEA, never installed. */
        val virtual: Boolean get() = engine == Engine.VIRTUAL

        val displayLabel: String
            get() = customLabel.trim().ifEmpty {
                if (showInLauncher && !secret) "$label (H&S)" else label
            }

        val visibleOnLauncher: Boolean
            get() = showInLauncher && !secret && !virtual

        val virtualClassName: String
            get() = VIRTUAL_CLASS_PREFIX + id
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun cloneDataRoot(context: Context, cloneId: String): File =
        File(File(context.applicationContext.filesDir, CLONE_ROOT_DIR), cloneId).apply { mkdirs() }

    /** Optional switch to require the Secret PIN before opening Clones tab inside H&S too. */
    fun lockClonesTab(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LOCK_CLONES_TOO, false)

    fun setLockClonesTab(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LOCK_CLONES_TOO, enabled).apply()
    }

    /**
     * When true (default), every clone icon carries the corner two-square mark,
     * so a clone is tellable from the original on OEA Home, in search and in
     * all-apps. The mark is baked into the rendered icon, so flipping this
     * invalidates the icon cache through [com.oea.launcher.icons.OeaIconController].
     */
    fun badgeClones(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BADGE_CLONES, true)

    fun setBadgeClones(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BADGE_CLONES, enabled).apply()
    }

    // ------------------------------------------------- Pocket (virtual) entries

    /**
     * Enforces the Pocket invariants at every persistence and routing boundary.
     * In particular, a real clone's deterministic package must never be copied
     * onto the virtual record for the same source app: doing that made Float
     * choose the old VirtualDisplay projection path.
     */
    internal fun normaliseRecord(record: CloneRecord): CloneRecord {
        if (!record.virtual) {
            // Older multitask builds filed real INSTALL records under Pocket.
            // The areas are distinct engines now; keep those real apps visible
            // and manageable in Clones instead of hiding them from both tabs.
            return if (record.section == Section.POCKET) {
                record.copy(section = Section.GENERAL)
            } else record
        }
        return record.copy(
            installedPackage = "",
            showInLauncher = false,
            section = Section.POCKET
        )
    }

    /** The pocket entry for [sourcePackage], if there is one — one per platform. */
    internal fun findVirtual(records: List<CloneRecord>, sourcePackage: String): CloneRecord? =
        records.firstOrNull { it.virtual && it.sourcePackage == sourcePackage }

    /**
     * Pure lookup rule: an original or any real clone resolves to the one
     * Pocket of its source platform. A Pocket and an OEA mini-app are already
     * their own targets. Null means the caller must provision the Pocket.
     */
    internal fun pocketFloatTarget(
        records: List<CloneRecord>,
        of: CloneRecord
    ): CloneRecord? {
        if (of.virtual || of.ownApp) return null
        return findVirtual(records, of.sourcePackage)
    }

    /**
     * The one target every Float door uses. Unlike the old opt-in resolver,
     * this also auto-provisions on first use and repairs a blank component on
     * an existing package-only Pocket. It never returns a real clone for a
     * third-party phone app, so VirtualDisplay cannot be selected by accident.
     */
    fun floatTarget(context: Context, of: CloneRecord): CloneRecord {
        if (of.virtual || of.ownApp || of.sourcePackage == context.packageName) return of
        return ensurePocket(context, of.sourcePackage, of.sourceClass, of.label)
    }

    /** Package lookup used by package-only doors such as voice/saved pairs. */
    internal fun pocketForFloat(
        records: List<CloneRecord>,
        sourcePackage: String
    ): CloneRecord? = findVirtual(records, sourcePackage)

    /**
     * Returns the platform's single Pocket, filling in a launcher component
     * when known or creating it on the first Float/Split.
     */
    @Synchronized
    fun ensurePocket(
        context: Context,
        packageName: String,
        className: String = "",
        label: String = packageName
    ): CloneRecord {
        pocketEntryFor(context, packageName)?.let { existing ->
            if (existing.sourceClass.isBlank() && className.isNotBlank()) {
                return existing.copy(sourceClass = className).also { update(context, it) }
            }
            return existing
        }
        var resolvedClass = className
        var resolvedLabel = label
        if (resolvedClass.isBlank() || resolvedLabel.isBlank() || resolvedLabel == packageName) {
            runCatching {
                val pm = context.packageManager
                val launch = pm.getLaunchIntentForPackage(packageName)
                if (resolvedClass.isBlank()) resolvedClass = launch?.component?.className.orEmpty()
                if (resolvedLabel.isBlank() || resolvedLabel == packageName) {
                    resolvedLabel = pm.getApplicationInfo(packageName, 0).loadLabel(pm).toString()
                }
            }
        }
        return createVirtual(context, packageName, resolvedClass, resolvedLabel)
    }

    fun pocketForFloat(context: Context, sourcePackage: String): CloneRecord? =
        if (sourcePackage.isBlank() || sourcePackage == context.packageName) null
        else ensurePocket(context, sourcePackage)

    /**
     * The record shape for a pocket entry: virtual engine, the Pocket area,
     * and never launcher-visible — a pocket lives in H&S only, so it is
     * absent from Home, search and the drawer by construction, not by
     * remembering to hide it later. No `#N` suffix either: numbering belongs
     * to the Clones shelf, and there is only ever one pocket per platform.
     */
    internal fun virtualRecord(
        id: String,
        packageName: String,
        className: String,
        label: String,
        now: Long
    ): CloneRecord = CloneRecord(
        id = id,
        sourcePackage = packageName,
        sourceClass = className,
        label = label.ifBlank { packageName },
        customLabel = "",
        showInLauncher = false,
        secret = false,
        section = Section.POCKET,
        shelfLine = -1,
        ownApp = false,
        createdAt = now,
        lastOpenedAt = 0L,
        engine = Engine.VIRTUAL
    )

    /** The platform's pocket entry as it stands on this phone. */
    fun pocketEntryFor(context: Context, sourcePackage: String): CloneRecord? =
        findVirtual(list(context), sourcePackage)

    /**
     * Creates the pocket entry for [packageName], or returns the one that
     * already exists — one pocket per platform is the rule, and a second
     * record for the same app would split the account the model promises is
     * singular. Callers that want to *tell* the user it already exists check
     * [pocketEntryFor] first; this never makes a duplicate either way.
     */
    @Synchronized
    fun createVirtual(
        context: Context,
        packageName: String,
        className: String,
        label: String
    ): CloneRecord {
        findVirtual(list(context), packageName)?.let { return normaliseRecord(it) }
        val record = virtualRecord(
            id = "v" + System.currentTimeMillis().toString(36) + "_" + (100..999).random(),
            packageName = packageName,
            className = className,
            label = label,
            now = System.currentTimeMillis()
        )
        PocketIdentities.ensureDirs(context.applicationContext.filesDir, record.id)
        val current = list(context).toMutableList()
        current.add(0, record)
        saveAll(context, current)
        // Never visibleOnLauncher: no catalogue notification, by construction.
        return record
    }

    fun isVirtualCloneClass(className: String?): Boolean =
        className != null && className.startsWith(VIRTUAL_CLASS_PREFIX)

    /**
     * The line a clone renders on in the Clones tab: its explicit
     * [CloneRecord.shelfLine] when it has one, otherwise its rank among the
     * same app's auto-placed clones — the first line that app is missing
     * from, in creation order.
     */
    fun effectiveShelfLine(context: Context, record: CloneRecord): Int =
        shelfLinesOf(list(context))[record.id] ?: 0

    /** [effectiveShelfLine] for a whole shelf in one pass. */
    fun shelfLinesOf(records: List<CloneRecord>): Map<String, Int> {
        val out = HashMap<String, Int>(records.size)
        records.filter { !it.virtual && it.shelfLine < 0 }
            .groupBy { it.sourcePackage }
            .forEach { (_, siblings) ->
                siblings.sortedBy { it.createdAt }.forEachIndexed { i, r -> out[r.id] = i }
            }
        records.forEach { r ->
            if (!r.virtual && r.shelfLine >= 0) out[r.id] = r.shelfLine
        }
        return out
    }

    fun cloneIdFromClass(className: String?): String? =
        if (isVirtualCloneClass(className)) className!!.removePrefix(VIRTUAL_CLASS_PREFIX).takeIf { it.isNotBlank() }
        else null

    @Synchronized
    fun list(context: Context): List<CloneRecord> {
        val raw = prefs(context).getString(KEY_CLONES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val pkg = o.optString("pkg").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                normaliseRecord(
                    CloneRecord(
                        id = id,
                        sourcePackage = pkg,
                        sourceClass = o.optString("cls", ""),
                        label = o.optString("label", pkg),
                        customLabel = o.optString("customLabel", ""),
                        installedPackage = o.optString("clonePkg", ""),
                        showInLauncher = o.optBoolean("showInLauncher", false),
                        secret = o.optBoolean("secret", false),
                        importedApkPath = o.optString("apkPath", ""),
                        section = Section.from(o.optString("section", "general")),
                        shelfLine = o.optInt("shelfLine", -1),
                        ownApp = o.optBoolean("ownApp", false),
                        engine = Engine.from(o.optString("engine", "install")),
                        createdAt = o.optLong("createdAt", 0L),
                        lastOpenedAt = o.optLong("lastOpenedAt", 0L)
                    )
                )
            }
        }.getOrDefault(emptyList())
    }

    fun byId(context: Context, id: String?): CloneRecord? {
        if (id.isNullOrBlank()) return null
        return list(context).firstOrNull { it.id == id }
    }

    /** Returns the primary H&S clone linked to [packageName] (and optional [className]). */
    fun findForApp(context: Context, packageName: String, className: String? = null): CloneRecord? {
        if (packageName.isBlank()) return null
        cloneIdFromClass(className)?.let { explicit ->
            byId(context, explicit)?.let { return it }
        }
        // This lookup is for REAL clone/workspace records. Pocket has its own
        // [findVirtual] lookup; mixing the two made a virtual row at the front
        // of the list hide every real clone of the same app.
        val all = list(context).filterNot { it.secret || it.virtual }
        if (!className.isNullOrBlank()) {
            all.firstOrNull { it.sourcePackage == packageName && it.sourceClass == className }?.let { return it }
            // A clone made from a standalone .apk has no component name, so it
            // still stands for its package. But a clone that names a *different*
            // component must never be substituted for the one that was asked
            // for: every OEA mini-app shares this package, so a package-only
            // match here made Notes, Chess and the rest all open whichever OEA
            // app happened to be cloned first.
            all.firstOrNull { it.sourcePackage == packageName && it.sourceClass.isBlank() }?.let { return it }
            return null
        }
        return all.firstOrNull { it.sourcePackage == packageName }
    }

    /**
     * The record whose installed clone IS [packageName].
     *
     * Tapping an installed clone on Home arrives here as an ordinary app
     * request naming the clone's own package. Without this lookup that request
     * found nothing (records store the *source* package) and auto-provisioned a
     * clone of the clone — the replica loop that kept minting new records every
     * time the same app was floated again.
     */
    fun findByInstalledPackage(context: Context, packageName: String): CloneRecord? {
        if (packageName.isBlank()) return null
        return list(context).firstOrNull {
            !it.virtual && (
                it.installedPackage == packageName ||
                    (it.installedPackage.isBlank() &&
                        runCatching { OeaHnsCloneInstall.clonePackageOf(it) }.getOrNull() == packageName)
                )
        }
    }

    /** Creates or returns an existing clone for [packageName]. */
    @Synchronized
    fun ensureClone(
        context: Context,
        packageName: String,
        className: String,
        label: String,
        showInLauncher: Boolean = false,
        section: Section = Section.GENERAL
    ): CloneRecord {
        findForApp(context, packageName, className)?.let { return it }
        return createClone(
            context = context,
            packageName = packageName,
            className = className,
            label = label,
            showInLauncher = showInLauncher,
            section = section
        )
    }

    /** Always creates a new isolated clone slot (supports multiple clones of the same app!). */
    @Synchronized
    fun createClone(
        context: Context,
        packageName: String,
        className: String,
        label: String,
        customLabel: String = "",
        showInLauncher: Boolean = false,
        secret: Boolean = false,
        importedApkPath: String = "",
        section: Section = Section.GENERAL,
        shelfLine: Int = -1
    ): CloneRecord {
        val current = list(context).toMutableList()
        val cleanId = "c" + System.currentTimeMillis().toString(36) + "_" + (100..999).random()
        // Numbering belongs to real Clones and starts at #1. Pocket records
        // (one per platform, never on this shelf) do not consume a number.
        val existingGeneral = current.count {
            !it.virtual && it.sourcePackage == packageName &&
                it.section == Section.GENERAL && !it.secret
        }
        val effectiveCustom = when {
            customLabel.isNotBlank() -> customLabel.trim()
            section == Section.GENERAL && !secret -> "$label #${existingGeneral + 1}"
            else -> ""
        }
        val own = packageName == context.packageName
        val effectiveSection = if (section == Section.POCKET) Section.GENERAL else section
        val record = CloneRecord(
            id = cleanId,
            sourcePackage = packageName,
            ownApp = own,
            sourceClass = className,
            label = label.ifBlank { packageName },
            customLabel = effectiveCustom,
            showInLauncher = if (secret) false else showInLauncher,
            secret = secret,
            importedApkPath = importedApkPath,
            section = effectiveSection,
            shelfLine = shelfLine,
            createdAt = System.currentTimeMillis()
        )
        cloneDataRoot(context, record.id)
        current.add(0, record)
        saveAll(context, current)
        if (record.visibleOnLauncher) notifyLauncherCatalogue(context)
        return record
    }

    @Synchronized
    fun update(context: Context, updated: CloneRecord) {
        val previous = byId(context, updated.id)
        val safe = normaliseRecord(updated)
        val normalised = if (safe.secret) safe.copy(showInLauncher = false) else safe
        val next = list(context).map { if (it.id == normalised.id) normalised else it }
        saveAll(context, next)
        if (previous?.visibleOnLauncher != normalised.visibleOnLauncher || previous.customLabel != normalised.customLabel) {
            notifyLauncherCatalogue(context)
        }
    }

    @Synchronized
    fun touchOpened(context: Context, cloneId: String) {
        val next = list(context).map {
            if (it.id == cloneId) it.copy(lastOpenedAt = System.currentTimeMillis()) else it
        }
        saveAll(context, next)
    }

    @Synchronized
    fun delete(context: Context, cloneId: String) {
        val removed = byId(context, cloneId)
        if (removed?.virtual == true) PocketSession.reset(cloneId)
        val next = list(context).filterNot { it.id == cloneId }
        saveAll(context, next)
        runCatching {
            File(File(context.applicationContext.filesDir, CLONE_ROOT_DIR), cloneId).deleteRecursively()
            PocketIdentities.clear(context.applicationContext.filesDir, cloneId)
            PocketIdentities.clearDeviceProtectedPreferences(context.applicationContext, cloneId)
        }
        // Only a REAL clone has a package to remove. Uninstalling the
        // deterministic clone name for a Pocket record could delete the user's
        // separate real clone of the same source app.
        removed?.takeIf { !it.virtual && !it.ownApp }?.let {
            OeaHnsCloneInstall.uninstall(context, OeaHnsCloneInstall.clonePackageOf(it))
        }
        if (removed?.visibleOnLauncher == true) notifyLauncherCatalogue(context)
    }

    /** Clears cookies/files/prefs of one clone without deleting the clone entry itself. */
    @Synchronized
    fun resetCloneData(context: Context, cloneId: String) {
        runCatching {
            val record = byId(context, cloneId)
            if (record?.virtual == true) PocketSession.reset(cloneId)
            val dir = File(File(context.applicationContext.filesDir, CLONE_ROOT_DIR), cloneId)
            val keepApk = record?.importedApkPath.orEmpty()
            dir.listFiles()?.forEach { child ->
                if (keepApk.isBlank() || child.absolutePath != keepApk) {
                    child.deleteRecursively()
                }
            }
            dir.mkdirs()
            if (record?.virtual == true) {
                PocketIdentities.clear(context.applicationContext.filesDir, cloneId)
                PocketIdentities.clearDeviceProtectedPreferences(context.applicationContext, cloneId)
                PocketIdentities.ensureDirs(context.applicationContext.filesDir, cloneId)
            }
        }
    }

    @Synchronized
    private fun saveAll(context: Context, records: List<CloneRecord>) {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(JSONObject().apply {
                put("section", r.section.key)
                put("shelfLine", r.shelfLine)
                put("ownApp", r.ownApp)
                put("engine", r.engine.name.lowercase())
                put("id", r.id)
                put("pkg", r.sourcePackage)
                put("cls", r.sourceClass)
                put("label", r.label)
                put("customLabel", r.customLabel)
                put("clonePkg", r.installedPackage)
                put("showInLauncher", r.showInLauncher)
                put("secret", r.secret)
                put("apkPath", r.importedApkPath)
                put("createdAt", r.createdAt)
                put("lastOpenedAt", r.lastOpenedAt)
            })
        }
        prefs(context).edit().putString(KEY_CLONES, arr.toString()).apply()
    }

    private fun notifyLauncherCatalogue(context: Context) {
        runCatching {
            OeaRuntime.engine(context.applicationContext).reloadAsync()
        }
    }
}
