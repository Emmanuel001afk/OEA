package com.oea.launcher.hns

import android.content.Context
import android.content.SharedPreferences
import com.oea.launcher.runtime.OeaRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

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
    private const val CLONE_ROOT_DIR = "hns_clones"

    /** Virtual class prefix recognised by OeaAppModel, OeaIconController and OeaWorkspace. */
    const val VIRTUAL_CLASS_PREFIX = "com.oea.launcher.hns.CloneEntry."

    enum class EngineMode {
        /**
         * Automatically selects the highest-compatibility runtime inside OEA:
         *  - OEA's own mini-apps run as native embedded OEA Views;
         *  - Connected/Google-Sign-In/Companion apps (WhatsApp Link Device, Google,
         *    YouTube, Instagram, X, Telegram, Gmail, TikTok, Discord, Spotify, etc.)
         *    run in an isolated multi-account Cloud/Web Session Engine where Google
         *    OAuth 2.0, cookies, IndexedDB and WhatsApp Companion linking work 100%;
         *  - Standalone native APKs load through OEA's APK Sandbox Host
         *    (`DexClassLoader` + `AssetManager` + isolated data context), falling
         *    back cleanly if native JNI / signature walls block in-process hosting.
         */
        AUTO,

        /** Force OEA's isolated APK Sandbox Host (`DexClassLoader` + `AssetManager`). */
        APK_SANDBOX,

        /** Force OEA's isolated multi-account Cloud / Companion Session container. */
        CLOUD_SESSION
    }

    data class CloneRecord(
        val id: String,
        val sourcePackage: String,
        val sourceClass: String,
        val label: String,
        val customLabel: String = "",
        val engineMode: EngineMode = EngineMode.AUTO,
        /** Custom or preset companion URL when running in CLOUD_SESSION / AUTO web mode. */
        val sessionUrl: String = "",
        /** Desktop user-agent toggle (required by WhatsApp Web Link-Device & some desktop suites). */
        val desktopMode: Boolean = false,
        /** When true, appears as a separate launchable dual-app in OEA's drawer/Home (unless secret). */
        val showInLauncher: Boolean = false,
        /** When true, kept strictly inside the PIN-locked Secret Vault and never shown in Clones or Home. */
        val secret: Boolean = false,
        /** Optional local APK file copied into H&S storage (for uninstalled/standalone APKs). */
        val importedApkPath: String = "",
        val createdAt: Long = System.currentTimeMillis(),
        val lastOpenedAt: Long = 0L
    ) {
        val displayLabel: String
            get() = customLabel.trim().ifEmpty {
                if (showInLauncher && !secret) "$label (H&S)" else label
            }

        val visibleOnLauncher: Boolean
            get() = showInLauncher && !secret

        val virtualClassName: String
            get() = VIRTUAL_CLASS_PREFIX + id
    }

    data class CloudPreset(
        val url: String,
        val needsDesktopUa: Boolean = false,
        val accountHint: String = "Isolated account & Google Sign-In ready"
    )

    /**
     * Curated presets for major apps so cloning them from an installed package (or APK)
     * immediately supports 100% real Google Sign-In, multi-account sessions, and
     * WhatsApp Link-a-Device companion mode without Google Play Services UID rejections.
     */
    private val presets: Map<String, CloudPreset> = mapOf(
        "com.whatsapp" to CloudPreset(
            "https://web.whatsapp.com",
            needsDesktopUa = true,
            accountHint = "Supports Link a Device (same number on both!) or second account"
        ),
        "com.whatsapp.w4b" to CloudPreset(
            "https://web.whatsapp.com",
            needsDesktopUa = true,
            accountHint = "WhatsApp Business Companion Link"
        ),
        "com.google.android.youtube" to CloudPreset("https://m.youtube.com"),
        "com.google.android.gm" to CloudPreset("https://mail.google.com"),
        "com.google.android.apps.docs" to CloudPreset("https://drive.google.com"),
        "com.google.android.apps.photos" to CloudPreset("https://photos.google.com"),
        "com.google.android.apps.maps" to CloudPreset("https://maps.google.com"),
        "com.android.chrome" to CloudPreset("https://www.google.com"),
        "org.mozilla.firefox" to CloudPreset("https://duckduckgo.com"),
        "com.instagram.android" to CloudPreset("https://www.instagram.com"),
        "com.facebook.katana" to CloudPreset("https://m.facebook.com"),
        "com.facebook.lite" to CloudPreset("https://m.facebook.com"),
        "com.facebook.orca" to CloudPreset("https://www.messenger.com", needsDesktopUa = true),
        "com.twitter.android" to CloudPreset("https://x.com"),
        "org.telegram.messenger" to CloudPreset("https://web.telegram.org/k/"),
        "org.telegram.messenger.web" to CloudPreset("https://web.telegram.org/k/"),
        "com.zhiliaoapp.musically" to CloudPreset("https://www.tiktok.com"),
        "com.ss.android.ugc.trill" to CloudPreset("https://www.tiktok.com"),
        "com.discord" to CloudPreset("https://discord.com/app", needsDesktopUa = true),
        "com.spotify.music" to CloudPreset("https://open.spotify.com"),
        "com.reddit.frontpage" to CloudPreset("https://www.reddit.com"),
        "com.openai.chatgpt" to CloudPreset("https://chatgpt.com"),
        "com.snapchat.android" to CloudPreset("https://web.snapchat.com", needsDesktopUa = true),
        "com.linkedin.android" to CloudPreset("https://www.linkedin.com"),
        "com.pinterest" to CloudPreset("https://www.pinterest.com"),
        "com.netflix.mediaclient" to CloudPreset("https://www.netflix.com"),
        "tv.twitch.android.app" to CloudPreset("https://m.twitch.tv"),
        "com.microsoft.office.outlook" to CloudPreset("https://outlook.live.com")
    )

    fun presetFor(packageName: String, label: String = ""): CloudPreset? {
        presets[packageName]?.let { return it }
        val lowerPkg = packageName.lowercase(Locale.US)
        val lowerLbl = label.lowercase(Locale.US)
        return when {
            "whatsapp" in lowerPkg || "whatsapp" in lowerLbl -> presets["com.whatsapp"]
            "youtube" in lowerPkg || lowerLbl == "youtube" -> presets["com.google.android.youtube"]
            "instagram" in lowerPkg -> presets["com.instagram.android"]
            "telegram" in lowerPkg -> presets["org.telegram.messenger"]
            "tiktok" in lowerPkg -> presets["com.zhiliaoapp.musically"]
            "twitter" in lowerPkg || lowerLbl == "x" -> presets["com.twitter.android"]
            "gmail" in lowerPkg -> presets["com.google.android.gm"]
            "chrome" in lowerPkg || "browser" in lowerPkg -> presets["com.android.chrome"]
            "facebook" in lowerPkg -> presets["com.facebook.katana"]
            "discord" in lowerPkg -> presets["com.discord"]
            "chatgpt" in lowerPkg -> presets["com.openai.chatgpt"]
            else -> null
        }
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

    fun isVirtualCloneClass(className: String?): Boolean =
        className != null && className.startsWith(VIRTUAL_CLASS_PREFIX)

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
                val modeName = o.optString("mode", EngineMode.AUTO.name)
                val mode = EngineMode.entries.firstOrNull { it.name == modeName } ?: EngineMode.AUTO
                CloneRecord(
                    id = id,
                    sourcePackage = pkg,
                    sourceClass = o.optString("cls", ""),
                    label = o.optString("label", pkg),
                    customLabel = o.optString("customLabel", ""),
                    engineMode = mode,
                    sessionUrl = o.optString("url", ""),
                    desktopMode = o.optBoolean("desktop", false),
                    showInLauncher = o.optBoolean("showInLauncher", false),
                    secret = o.optBoolean("secret", false),
                    importedApkPath = o.optString("apkPath", ""),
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
        }
        return all.firstOrNull { it.sourcePackage == packageName }
    }

    /** Creates or returns an existing clone for [packageName]. */
    @Synchronized
    fun ensureClone(
        context: Context,
        packageName: String,
        className: String,
        label: String,
        showInLauncher: Boolean = false
    ): CloneRecord {
        findForApp(context, packageName, className)?.let { return it }
        return createClone(
            context = context,
            packageName = packageName,
            className = className,
            label = label,
            showInLauncher = showInLauncher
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
        engineMode: EngineMode = EngineMode.AUTO,
        sessionUrl: String = "",
        showInLauncher: Boolean = false,
        secret: Boolean = false,
        importedApkPath: String = ""
    ): CloneRecord {
        val current = list(context).toMutableList()
        val existingCount = current.count { it.sourcePackage == packageName }
        val preset = presetFor(packageName, label)
        val cleanId = "c" + System.currentTimeMillis().toString(36) + "_" + (100..999).random()
        val effectiveCustom = when {
            customLabel.isNotBlank() -> customLabel.trim()
            existingCount > 0 -> "$label #${existingCount + 1}"
            else -> ""
        }
        val record = CloneRecord(
            id = cleanId,
            sourcePackage = packageName,
            sourceClass = className,
            label = label.ifBlank { packageName },
            customLabel = effectiveCustom,
            engineMode = engineMode,
            sessionUrl = sessionUrl.ifBlank { preset?.url.orEmpty() },
            desktopMode = preset?.needsDesktopUa ?: false,
            showInLauncher = if (secret) false else showInLauncher,
            secret = secret,
            importedApkPath = importedApkPath,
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
                put("id", r.id)
                put("pkg", r.sourcePackage)
                put("cls", r.sourceClass)
                put("label", r.label)
                put("customLabel", r.customLabel)
                put("mode", r.engineMode.name)
                put("url", r.sessionUrl)
                put("desktop", r.desktopMode)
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
