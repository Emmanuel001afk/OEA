package com.oea.launcher.hns

import android.content.Context
import android.content.SharedPreferences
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
    private const val KEY_AUTO_CLONE_ON_MULTITASK = "auto_clone_on_multitask"
    private const val KEY_LOCK_CLONES_TOO = "lock_clones_behind_pin"
    private const val KEY_BADGE_CLONES = "badge_clone_icons"
    private const val KEY_VIRTUAL_ENGINE = "virtual_engine"
    private const val CLONE_ROOT_DIR = "hns_clones"

    /**
     * The pocket engine flag's default: **off**. Nothing creates or runs a
     * virtual record until the user switches it on, so every existing install,
     * clone and float path keeps behaving exactly as before.
     */
    internal const val VIRTUAL_ENGINE_DEFAULT = false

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
        val installed: Boolean get() = ownApp || installedPackage.isNotBlank()

        /** True for a pocket-engine record: runs inside OEA, never installed. */
        val virtual: Boolean get() = engine == Engine.VIRTUAL

        val displayLabel: String
            get() = customLabel.trim().ifEmpty {
                if (showInLauncher && !secret) "$label (H&S)" else label
            }

        val visibleOnLauncher: Boolean
            get() = showInLauncher && !secret

        val virtualClassName: String
            get() = VIRTUAL_CLASS_PREFIX + id
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun cloneDataRoot(context: Context, cloneId: String): File =
        File(File(context.applicationContext.filesDir, CLONE_ROOT_DIR), cloneId).apply { mkdirs() }

    /**
     * When true (default), tapping Float or Split on any Home app while OEA Multitask
     * is selected automatically provisions its H&S workspace instance if one does not
     * exist yet — so floating and split-screen happen immediately with zero friction.
     */
    fun autoCloneOnMultitask(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_CLONE_ON_MULTITASK, true)

    fun setAutoCloneOnMultitask(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_CLONE_ON_MULTITASK, enabled).apply()
    }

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

    /**
     * The pocket engine switch (H&S settings, slice 5 wires the UI): when
     * false — the default — no virtual record can be created or started, and
     * a leftover one says so instead of pretending to be installable. The
     * runtime never uses this to decide install paths: a record whose engine
     * is [Engine.VIRTUAL] is virtual whether the switch is on or off.
     */
    fun virtualEngineEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VIRTUAL_ENGINE, VIRTUAL_ENGINE_DEFAULT)

    fun setVirtualEngineEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VIRTUAL_ENGINE, enabled).apply()
    }

    // ------------------------------------------------- Pocket (virtual) entries

    /** The pocket entry for [sourcePackage], if there is one — one per platform. */
    internal fun findVirtual(records: List<CloneRecord>, sourcePackage: String): CloneRecord? =
        records.firstOrNull { it.virtual && it.sourcePackage == sourcePackage }

    /**
     * Float-from-any-record targeting, the pure rule: with the pocket switch
     * on and a pocket entry for the platform, the float door shows THE pocket
     * instance — from the original, from any clone of it, from anywhere.
     *
     * Null means no swap: the switch is off (every record floats exactly as
     * it always did), the platform has no pocket yet, or the record *is* the
     * pocket (floating it opens it — no indirection through itself).
     */
    internal fun pocketFloatTarget(
        records: List<CloneRecord>,
        of: CloneRecord,
        flagOn: Boolean
    ): CloneRecord? {
        if (!flagOn || of.virtual) return null
        return findVirtual(records, of.sourcePackage)
    }

    /** The swap every float entry point applies, over the live record list. */
    fun floatTarget(context: Context, of: CloneRecord): CloneRecord =
        pocketFloatTarget(list(context), of, virtualEngineEnabled(context)) ?: of

    /**
     * The pocket a float of [sourcePackage] must open, for doors that hold
     * an app rather than a record (the OEA FLOAT workspace panel, the ball):
     * the switch decides whether the feature is on at all, and only a real
     * pocket entry — never a clone, never the original — answers. Null means
     * "float it the way it always floated".
     */
    internal fun pocketForFloat(
        records: List<CloneRecord>,
        sourcePackage: String,
        flagOn: Boolean
    ): CloneRecord? = if (flagOn) findVirtual(records, sourcePackage) else null

    /** Context-side lookup used by the workspace panel and the ball. */
    fun pocketForFloat(context: Context, sourcePackage: String): CloneRecord? =
        pocketForFloat(list(context), sourcePackage, virtualEngineEnabled(context))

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
    fun createVirtual(
        context: Context,
        packageName: String,
        className: String,
        label: String
    ): CloneRecord {
        findVirtual(list(context), packageName)?.let { return it }
        val record = virtualRecord(
            id = "v" + System.currentTimeMillis().toString(36) + "_" + (100..999).random(),
            packageName = packageName,
            className = className,
            label = label,
            now = System.currentTimeMillis()
        )
        cloneDataRoot(context, record.id)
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
        records.filter { it.shelfLine < 0 }
            .groupBy { it.sourcePackage }
            .forEach { (_, siblings) ->
                siblings.sortedBy { it.createdAt }.forEachIndexed { i, r -> out[r.id] = i }
            }
        records.forEach { r ->
            if (r.shelfLine >= 0) out[r.id] = r.shelfLine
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
        val all = list(context).filterNot { it.secret }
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
            it.installedPackage == packageName ||
                (it.installedPackage.isBlank() &&
                    runCatching { OeaHnsCloneInstall.clonePackageOf(it) }.getOrNull() == packageName)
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
        section: Section = Section.POCKET
    ): CloneRecord {
        findForApp(context, packageName, className)?.let { return it }
        // One Pocket clone per source app, whatever component asked. The Pocket
        // is multitasking's working set — one clone that float and split
        // reuse — so a component mismatch must return the clone already filed
        // instead of minting another replica of the same app.
        if (section == Section.POCKET) {
            list(context).firstOrNull {
                !it.secret && it.section == Section.POCKET && it.sourcePackage == packageName
            }?.let { return it }
        }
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
        // Numbering belongs to the Clones shelf and starts at #1: a first clone
        // that displayed under the source app's plain label looked like the
        // original sitting in the clone list, and Pocket clones (one per app,
        // hidden) never need a suffix at all.
        val existingGeneral = current.count {
            it.sourcePackage == packageName && it.section == Section.GENERAL && !it.secret
        }
        val effectiveCustom = when {
            customLabel.isNotBlank() -> customLabel.trim()
            section == Section.GENERAL && !secret -> "$label #${existingGeneral + 1}"
            else -> ""
        }
        val record = CloneRecord(
            id = cleanId,
            sourcePackage = packageName,
            ownApp = packageName == context.packageName,
            sourceClass = className,
            label = label.ifBlank { packageName },
            customLabel = effectiveCustom,
            showInLauncher = if (secret) false else showInLauncher,
            secret = secret,
            importedApkPath = importedApkPath,
            section = section,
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
        val normalised = if (updated.secret) updated.copy(showInLauncher = false) else updated
        val next = list(context).map { if (it.id == normalised.id) normalised else it }
        saveAll(context, next)
        if (previous?.visibleOnLauncher != normalised.visibleOnLauncher || previous.customLabel != normalised.customLabel) {
            notifyLauncherCatalogue(context)
        }
    }

    /**
     * Files a clone in the other area, and changes nothing else about it.
     *
     * The two areas are two ways of looking at the same clones, not two kinds of
     * clone: [Section.POCKET] is where multitasking files what it made on its own
     * when the user floated or split an app, and [Section.GENERAL] is the unlimited
     * shelf for clones asked for by name. So moving is a filing change only — the
     * installed app, its data, its signing identity and its Home icon are untouched,
     * and nothing is re-cloned or reinstalled.
     *
     * @return the record as it now stands, or null if there is no such clone.
     */
    @Synchronized
    fun moveToSection(context: Context, cloneId: String, section: Section): CloneRecord? {
        val clone = byId(context, cloneId) ?: return null
        if (clone.section == section) return clone
        return clone.copy(section = section).also { update(context, it) }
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
        val next = list(context).filterNot { it.id == cloneId }
        saveAll(context, next)
        runCatching {
            File(File(context.applicationContext.filesDir, CLONE_ROOT_DIR), cloneId).deleteRecursively()
        }
        // The clone is an installed app, not a row. Deleting the row alone left the
        // package on the phone, and the next attempt to clone the same app collided
        // with the copy OEA had just forgotten — Android refusing to install over a
        // package signed with a different key, and H&S meanwhile listing the app as
        // "Not installed yet".
        removed?.let { OeaHnsCloneInstall.uninstall(context, OeaHnsCloneInstall.clonePackageOf(it)) }
        if (removed?.visibleOnLauncher == true) notifyLauncherCatalogue(context)
    }

    /** Clears cookies/files/prefs of one clone without deleting the clone entry itself. */
    @Synchronized
    fun resetCloneData(context: Context, cloneId: String) {
        runCatching {
            val dir = File(File(context.applicationContext.filesDir, CLONE_ROOT_DIR), cloneId)
            val keepApk = byId(context, cloneId)?.importedApkPath.orEmpty()
            dir.listFiles()?.forEach { child ->
                if (keepApk.isBlank() || child.absolutePath != keepApk) {
                    child.deleteRecursively()
                }
            }
            dir.mkdirs()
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
