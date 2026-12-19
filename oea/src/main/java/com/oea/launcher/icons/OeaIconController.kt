package com.oea.launcher.icons

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import com.oea.launcher.R
import com.oea.launcher.data.OeaDataStore
import com.oea.launcher.hns.OeaHnsStore
import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.ui.OeaTheme
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin

/**
 * OEA icon engine.
 *
 * - Resolves icons from installed ADW/Nova-style icon packs, falling back to the
 *   app's real launcher icon.
 * - Reshapes adaptive icons with the chosen OEA icon shape (circle, squircle,
 *   rounded square, square, teardrop) by masking their real layers, the same way
 *   native launchers do, with anti-aliased edges.
 * - Android 13+ themed icons: tints the app's monochrome layer with OEA colours.
 * - Caches rendered bitmaps process-wide so Home, the drawer and OEA Settings
 *   share one warm cache, and can preload icons off the main thread.
 */
class OeaIconController(private val context: Context) {
    data class IconPack(val packageName: String, val label: String)

    private val packageManager = context.packageManager
    private val store = OeaDataStore.get(context)

    /** Returns the cached icon-pack list without triggering PackageManager IPC, or null if not scanned yet. */
    fun peekInstalledPacks(): List<IconPack>? = packsCache

    fun installedPacks(): List<IconPack> {
        // Scanning every installed app for an appfilter.xml costs hundreds of
        // milliseconds on a phone with many apps, and Settings asks for the
        // list on every render. The answer only changes when a pack is
        // installed or updated, so it is cached process-wide and dropped by
        // invalidatePackage() when a package changes.
        packsCache?.let { return it }
        val candidates = linkedMapOf<String, String>()
        val actions = listOf(
            "org.adw.launcher.THEMES",
            "com.novalauncher.THEME",
            "com.anddoes.launcher.THEME",
            "com.teslacoilsw.launcher.THEME",
            "com.dlto.atom.launcher.THEME"
)
        actions.forEach { action ->
            runCatching {
                packageManager.queryIntentActivities(Intent(action), PackageManager.MATCH_ALL)
                    .forEach { info ->
                        val app = info.activityInfo.applicationInfo
                        if (app.packageName != context.packageName) {
                            candidates[app.packageName] = app.loadLabel(packageManager).toString()
                        }
                    }
            }
        }
        // Some packs expose appfilter.xml without advertising a theme-picker activity.
        runCatching {
            packageManager.getInstalledApplications(PackageManager.GET_META_DATA).forEach { app ->
                if (app.packageName == context.packageName || candidates.containsKey(app.packageName)) return@forEach
                val hasFilter = runCatching {
                    val res = packageManager.getResourcesForApplication(app.packageName)
                    res.getIdentifier("appfilter", "xml", app.packageName) != 0 ||
                        res.getIdentifier("app_filter", "xml", app.packageName) != 0
                }.getOrDefault(false)
                if (hasFilter) candidates[app.packageName] = app.loadLabel(packageManager).toString()
            }
        }
        val result = candidates.map { IconPack(it.key, it.value) }.sortedBy { it.label.lowercase() }
        packsCache = result
        return result
    }

    /** Styled icon for a launcher activity (shape, pack and themed treatment applied). */
    fun icon(packageName: String, className: String? = null): Drawable? {
        val bitmap = iconBitmap(packageName, className) ?: return null
        return BitmapDrawable(context.resources, bitmap)
    }

    /**
     * The icon only if it is already in memory.
     *
     * This is the call a view should make while it is binding: it cannot decode a
     * PNG, touch PackageManager or run a Canvas, so it can never cost a frame.
     * Pair it with [request] to fill the gap.
     */
    fun peek(packageName: String, className: String? = null): Drawable? {
        val key = cacheKey(styleFor(packageName, className), packageName, className)
        val bitmap = rendered.get(key) ?: return null
        return BitmapDrawable(context.resources, bitmap)
    }

    /**
     * Resolves an icon without blocking the caller, then hands it back on the main
     * thread.
     *
     * Home and the drawer bind tiles on the UI thread, and [iconBitmap] does real
     * work on a miss: a PNG decode from the persistent cache or a render through
     * PackageManager, a Drawable and a Canvas. After a process restart (disk warm,
     * memory cold) that was one disk decode per tile in the first frame, and after
     * a memory trim it was a full re-render per tile. Neither belongs in a frame.
     *
     * A cached icon is delivered immediately, on the calling thread, so a warm Home
     * is unchanged. The callback is never invoked more than once, and duplicate
     * requests for the same icon while one is already running join the same load.
     * A load that fails twice still answers its waiters with the default icon:
     * a tile must never be left with a hole because one resolve lost a race.
     */
    fun request(packageName: String, className: String? = null, onReady: (Drawable) -> Unit) {
        val style = styleFor(packageName, className)
        val key = cacheKey(style, packageName, className)
        rendered.get(key)?.let { cached ->
            onReady(BitmapDrawable(context.resources, cached))
            return
        }
        // One load per icon, however many tiles ask for it: the first caller owns
        // the work and everyone else waits for the same result. Without this, a
        // launcher rebuilding Home while the drawer is open would resolve the same
        // icon once per tile, and a dropped duplicate would leave a tile blank.
        // The list is seeded with THIS caller's callback before it is published:
        // the owner of the load has to be on its own wait list, or the first tile
        // to ask for each icon — every tile on a cold Home — would never be
        // answered and would keep the placeholder while only later joiners
        // received the real icon. Seeding (rather than appending after the race)
        // registers the owner atomically with the list becoming visible.
        var immediate: Bitmap? = null
        var waiting: MutableList<(Drawable) -> Unit>? = null
        synchronized(pendingLock) {
            val cached = rendered.get(key)
            if (cached != null) {
                immediate = cached
            } else {
                val alreadyLoading = pending[key]
                if (alreadyLoading != null) {
                    alreadyLoading += onReady
                    return
                }
                val list = mutableListOf(onReady)
                pending[key] = list
                waiting = list
            }
        }
        immediate?.let { cached ->
            onReady(BitmapDrawable(context.resources, cached))
            return
        }
        val activeWaiting = waiting ?: return
        fun finishBitmap(bitmap: Bitmap) {
            val listeners = synchronized(pendingLock) {
                if (pending[key] === activeWaiting) pending.remove(key)
                activeWaiting.toList()
            }
            main.post {
                listeners.forEach { listener ->
                    runCatching { listener(BitmapDrawable(context.resources, bitmap)) }
                }
            }
        }
        fun finishFallback(factory: () -> Drawable) {
            val listeners = synchronized(pendingLock) {
                if (pending[key] === activeWaiting) pending.remove(key)
                activeWaiting.toList()
            }
            val first = runCatching(factory).getOrElse { BitmapDrawable(context.resources) }
            val state = first.constantState
            main.post {
                listeners.forEachIndexed { index, listener ->
                    val drawable = when {
                        index == 0 -> first
                        state != null -> state.newDrawable(context.resources).mutate()
                        else -> runCatching(factory).getOrElse { BitmapDrawable(context.resources) }
                    }
                    runCatching { listener(drawable) }
                }
            }
        }
        fun attempt(tries: Int) {
            runCatching {
                resolveExecutor.execute {
                    val bitmap = runCatching { load(key, packageName, className, style) }.getOrNull()
                    if (bitmap != null) {
                        finishBitmap(bitmap)
                    } else if (tries > 0) {
                        main.postDelayed({ attempt(tries - 1) }, 500L)
                    } else {
                        finishFallback { fallbackDrawable(style) }
                    }
                }
            }.onFailure {
                // The executor refused the task; this runs on the caller's
                // thread, so answer with the raw default icon, never a render.
                finishFallback {
                    runCatching { packageManager.defaultActivityIcon }.getOrNull()
                        ?: BitmapDrawable(context.resources)
                }
            }
        }
        attempt(1)
    }

    /**
     * The default icon for a tile whose real icon is still loading. Home shows
     * this immediately instead of an empty slot, then swaps in the real icon
     * when [request] answers. This runs on the UI thread during a bind, so it
     * never renders: it hands out a fresh copy of the system's default icon
     * drawable (tiles mutate bounds on the drawable they hold). A fresh
     * drawable is returned on every call.
     */
    fun placeholder(): Drawable? {
        placeholderState?.let { state -> state.newDrawable()?.mutate()?.let { return it } }
        val drawable = runCatching { packageManager.defaultActivityIcon }?.getOrNull() ?: return null
        drawable.constantState?.let { placeholderState = it }
        return drawable.mutate()
    }

    /** The default icon in the current style, for a resolve that failed twice. */
    private fun fallbackDrawable(style: Style): Drawable {
        placeholderCache[style.key]?.let { return BitmapDrawable(context.resources, it) }
        val bitmap = runCatching {
            render(packageManager.defaultActivityIcon, false, style)
        }.getOrNull()?.takeUnless { isBlank(it) }
        if (bitmap != null) {
            placeholderCache[style.key] = bitmap
            return BitmapDrawable(context.resources, bitmap)
        }
        return runCatching { packageManager.defaultActivityIcon }?.getOrNull()
            ?: BitmapDrawable(context.resources)
    }

    fun iconBitmap(packageName: String, className: String? = null): Bitmap? {
        val style = styleFor(packageName, className)
        val key = cacheKey(style, packageName, className)
        rendered.get(key)?.let { return it }
        return load(key, packageName, className, style)
    }

    /**
     * The cache key for one icon: the style, the component and whatever per-app
     * override is in force. A gallery-picture override carries the picture's
     * last-modified stamp so a changed picture cannot keep the old bitmap.
     */
    private fun cacheKey(style: Style, packageName: String, className: String?): String {
        val override = OeaIconOverrides.spec(context, packageName, className)
        val overrideKey = when {
            override == null -> ""
            override.startsWith("pack:") ->
                // Pinned to the pack it was picked from; that pack's own update
                // stamp must re-render the picked icon too.
                "|ov:$override@${stampOf(override.removePrefix("pack:").substringBefore(':', ""))}"
            override.startsWith("image:") -> "|ov:$override@${OeaIconOverrides.imageStamp(context, override)}"
            else -> "|ov:$override"
        }
        val cloneBadge = if (
            OeaHnsStore.isVirtualCloneClass(className) && OeaHnsStore.badgeClones(context)
        ) "|cb" else ""
        return style.key + "|" + packageName + "/" + className.orEmpty() + overrideKey + cloneBadge
    }

    /**
     * Everything a miss costs: the persistent cache first, then PackageManager and
     * a render. Safe to call from any thread, but [iconBitmap] and [request] are
     * what callers should use instead of reaching here on the UI thread.
     */
    private fun load(key: String, packageName: String, className: String?, style: Style): Bitmap? {
        // Rendered icons persist across process restarts: after Android kills
        // OEA in the background, Home comes back with its icons warm instead of
        // re-rendering every icon.
        val disk = diskName(key, packageName, style.pack)
        if (disk != null) readDisk(disk)?.let { cached ->
            // An icon is not "a bitmap that decoded". A render that produced no
            // pixels can be written by an older build (an adaptive icon with empty
            // layers, a themed tint over nothing) and then read back for ever: the
            // tile keeps a hole where its icon should be, across every restart,
            // because nothing ever looks at what is in the file.
            if (!isBlank(cached)) {
                rendered.put(key, cached)
                return cached
            }
            deleteDisk(disk)
        }
        val base = rawIcon(packageName, className, style.pack) ?: return null
        val bitmap = runCatching { render(base.drawable, base.fromPack, style) }.getOrNull() ?: return null
        if (isBlank(bitmap)) return null
        rendered.put(key, bitmap)
        if (disk != null) writeDisk(disk, bitmap)
        return bitmap
    }

    /**
     * Renders one drawable under a candidate look, for the picker's preview.
     *
     * It deliberately runs the same [render] the launcher uses, with a style built
     * from [look] instead of the stored one, so the preview cannot drift from what
     * Home will draw. Nothing is cached: a preview is one icon, once, and caching
     * half-typed choices would poison the cache every app shares.
     */
    fun previewLook(drawable: Drawable, look: OeaIconStyles.Look, sizePx: Int): Bitmap? = runCatching {
        val base = currentStyle()
        val palette = look.colourOrNull()
        val shape = OeaIconStyles.shapeFor(look, base.shape)
        val style = Style(
            key = "preview|$shape|${palette?.id ?: ""}|$sizePx",
            shape = shape,
            themed = base.themed || palette != null,
            pack = null,
            sizePx = sizePx.coerceAtLeast(48),
            themedBg = palette?.bg ?: base.themedBg,
            themedFg = palette?.fg ?: base.themedFg,
            tintBg = palette?.bg ?: 0,
            tintFg = palette?.fg ?: 0,
        )
        val copy = drawable.constantState?.newDrawable(context.resources) ?: drawable
        render(copy, false, style)
    }.getOrNull()

    /** Warms the cache for [apps]; call from a background thread. */
    fun preload(apps: List<Pair<String, String>>) {
        apps.forEach { (pkg, cls) ->
            // Skip icons already warm or already being resolved for a tile:
            // rendering them a second time here only steals CPU from the
            // loads Home is actually waiting for.
            val key = cacheKey(styleFor(pkg, cls), pkg, cls)
            if (rendered.get(key) != null || pending.containsKey(key)) return@forEach
            runCatching { iconBitmap(pkg, cls) }
        }
    }

    /**
     * Records each app's install stamp. Only stamped apps use the persistent
     * icon cache, so an icon is never reused after its app was updated.
     */
    fun updateStamps(apps: List<OeaAppInfo>) {
        apps.forEach { if (it.stamp != 0L) stamps[it.packageName] = it.stamp }
    }

    /** Drops rendered icons (e.g. after a shape, size, pack or theme change). */
    /**
     * Under memory pressure Home trades a little icon warmth for headroom: half
     * the bitmap cache and the packed raw states go, and the LruCache limit is
     * lowered until the next full invalidate.
     */
    fun trimMemory(aggressive: Boolean) {
        runCatching {
            if (aggressive) {
                rendered.evictAll()
                rawStates.clear()
                rawFromPack.clear()
                packMappings.clear()
                packIconNamesCache.clear()
                placeholderCache.clear()
                shapePaths.clear()
            } else {
                rendered.trimToSize(rendered.maxSize() / 2)
            }
        }
    }

    fun invalidate() {
        rendered.evictAll()
        placeholderCache.clear()
    }

    fun invalidatePackage(packageName: String) {
        rawStates.keys.filter { it.contains("|$packageName/") || it.contains("|ov:pack:$packageName:") }.forEach { rawStates.remove(it) }
        rawFromPack.keys.filter { it.contains("|$packageName/") || it.contains("|ov:pack:$packageName:") }.forEach { rawFromPack.remove(it) }
        rendered.snapshot().keys.filter { it.contains("|$packageName/") || it.contains("|ov:pack:$packageName:") }.forEach { rendered.remove(it) }
        stamps.remove(packageName)
        // The installed-pack list may have gained or lost this package.
        packsCache = null
        // An updated icon pack changes every icon it themes.
        if (packageName == store.iconPackPackage()) {
            packMappings.remove(packageName)
            rawStates.clear()
            rendered.evictAll()
        }
        val dir = diskDir()
        diskExecutor.execute {
            runCatching { dir.listFiles { file -> file.name.startsWith(packageName + "_") }?.forEach { it.delete() } }
        }
    }

    // ------------------------------------------------------------ disk cache

    private fun diskDir(): File = File(context.cacheDir, DISK_DIR)

    private fun diskName(key: String, packageName: String, pack: String?): String? {
        val stamp = stamps[packageName] ?: return null
        val packStamp = pack?.let { stamps[it] } ?: 0L
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-1").digest("$key|$stamp|$packStamp".toByteArray())
            packageName + "_" + digest.joinToString("") { "%02x".format(it) }.take(24) + ".png"
        }.getOrNull()
    }

    private fun readDisk(name: String): Bitmap? = runCatching {
        val file = File(diskDir(), name)
        if (!file.isFile) null else BitmapFactory.decodeFile(file.path)
    }.getOrNull()

    private fun writeDisk(name: String, bitmap: Bitmap) {
        val dir = diskDir()
        diskExecutor.execute {
            runCatching {
                if (!dir.isDirectory) dir.mkdirs()
                val target = File(dir, name)
                if (target.isFile) return@runCatching
                val temp = File(dir, "$name.tmp")
                FileOutputStream(temp).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
                if (!temp.renameTo(target)) temp.delete()
                if (++diskWrites % 64 == 0) pruneDisk(dir)
            }
        }
    }

    /** Keeps the persistent cache bounded (old styles and removed apps age out). */
    private fun pruneDisk(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        if (files.size <= DISK_MAX_FILES) return
        files.sortedBy { it.lastModified() }.take(files.size - DISK_KEEP_FILES).forEach { it.delete() }
    }

    // ------------------------------------------------------------------ style

    /**
     * Everything a rendered icon depends on.
     *
     * [tintBg]/[tintFg] are here because a per-app colour changes the pixels but
     * not the shape: without them in [key], the first app painted sunset would be
     * served to every later app that shares its shape. The look is already folded
     * into [shape] by the caller, so the key names it once.
     */
    private data class Style(
        val key: String,
        val shape: String,
        val themed: Boolean,
        val pack: String?,
        val sizePx: Int,
        val themedBg: Int,
        val themedFg: Int,
        val tintBg: Int = 0,
        val tintFg: Int = 0,
    )

    private fun currentStyle(): Style {
        val shape = store.iconShape()
        val themed = store.themedIcons() && Build.VERSION.SDK_INT >= 33
        val pack = store.iconPackPackage()
        val sizePx = (maxOf(store.iconSizeDp(), 48) * context.resources.displayMetrics.density).toInt().coerceAtLeast(48)
        var bg = 0
        var fg = 0
        if (themed) {
            val palette = OeaTheme.resolve(context)
            bg = if (palette.dark) OeaTheme.blend(palette.background, palette.accent, 0.20f) else palette.accentSoft
            fg = if (palette.dark) OeaTheme.blend(Color.WHITE, palette.accent, 0.35f) else palette.onAccentSoft
        }
        return Style("$shape|$themed|$pack|$sizePx|$bg|$fg", shape, themed, pack, sizePx, bg, fg)
    }

    /**
     * The global style with one component's chosen form and colour folded in.
     *
     * Per-app settings are stored against the component, not the package, because
     * a package can expose several launcher entries (OEA's own apps do). Only the
     * parts that affect pixels reach the cache key: colour changes the key even
     * where the shape does not, which is the whole point of a per-app palette.
     */
    private fun styleFor(packageName: String, className: String?): Style {
        val look = OeaIconOverrides.look(context, packageName, className)
        val base = currentStyle()
        if (look.isDefault) return base
        val shape = OeaIconStyles.shapeFor(look, base.shape)
        val palette = look.colourOrNull()
        val tintBg = palette?.bg ?: 0
        val tintFg = palette?.fg ?: 0
        // Themed tinting already means "flat field plus silhouette"; a per-app
        // colour is the same operation with this app's palette instead of the
        // theme's, so it is expressed the same way rather than as a second path.
        val themed = base.themed || palette != null
        val bg = if (palette != null) tintBg else base.themedBg
        val fg = if (palette != null) tintFg else base.themedFg
        return Style(
            key = "$shape|$themed|${base.pack}|${base.sizePx}|$bg|$fg|look:${palette?.id ?: ""}",
            shape = shape,
            themed = themed,
            pack = base.pack,
            sizePx = base.sizePx,
            themedBg = bg,
            themedFg = fg,
            tintBg = tintBg,
            tintFg = tintFg,
        )
    }

    private class Raw(val drawable: Drawable, val fromPack: Boolean)

    private fun rawIcon(packageName: String, className: String?, pack: String?): Raw? {
        OeaHnsStore.cloneIdFromClass(className)?.let { cloneId ->
            val clone = OeaHnsStore.byId(context, cloneId) ?: return null
            val baseRaw = if (clone.importedApkPath.isNotBlank() && File(clone.importedApkPath).isFile) {
                runCatching {
                    val info = packageManager.getPackageArchiveInfo(clone.importedApkPath, 0)?.applicationInfo
                    if (info != null) {
                        info.sourceDir = clone.importedApkPath
                        info.publicSourceDir = clone.importedApkPath
                        info.loadIcon(packageManager)?.let { Raw(it, false) }
                    } else null
                }.getOrNull()
            } else {
                rawIcon(clone.sourcePackage, clone.sourceClass.ifBlank { null }, pack)
            }
            val src = baseRaw?.drawable
                ?: context.getDrawable(R.drawable.ic_oea_hns)
                ?: return null
            // The corner mark is what tells a clone apart from the original on
            // Home, search and all-apps — unless the user has turned it off in
            // H&S Settings, in which case the icon is the plain source icon.
            return Raw(
                if (OeaHnsStore.badgeClones(context)) badgeCloneIcon(src) else src,
                baseRaw?.fromPack == true
            )
        }

        val override = OeaIconOverrides.spec(context, packageName, className)
        val key = "${pack.orEmpty()}|$packageName/${className.orEmpty()}|${override.orEmpty()}"
        rawStates[key]?.let { state ->
            val d = state.newDrawable()?.mutate() ?: return@let
            return Raw(d, rawFromPack[key] == true)
        }
        // A hand-picked per-app icon wins over both the pack and the system
        // icon; when its source is gone (pack uninstalled, picture deleted)
        // we deliberately fall through to the normal resolution below.
        if (override != null) {
            val picked = overrideRaw(packageName, className, override)
            if (picked != null) {
                picked.drawable.constantState?.let {
                    rawStates[key] = it
                    rawFromPack[key] = picked.fromPack
                }
                return Raw(picked.drawable.mutate(), picked.fromPack)
            }
        }
        val packDrawable = loadPackIcon(pack, packageName, className)
        val drawable = packDrawable
            ?: runCatching {
                if (!className.isNullOrBlank()) packageManager.getActivityIcon(ComponentName(packageName, className))
                else packageManager.getApplicationIcon(packageName)
            }.getOrNull()
            ?: runCatching { packageManager.getApplicationIcon(packageName) }.getOrNull()
            ?: return null
        drawable.constantState?.let {
            rawStates[key] = it
            rawFromPack[key] = packDrawable != null
        }
        return Raw(drawable.mutate(), packDrawable != null)
    }

    /** Resolves a per-app override spec to a drawable, or null when unavailable. */
    private fun overrideRaw(packageName: String, className: String?, spec: String): Raw? = when {
        spec == OeaIconOverrides.SYSTEM -> runCatching {
            if (!className.isNullOrBlank()) packageManager.getActivityIcon(ComponentName(packageName, className))
            else packageManager.getApplicationIcon(packageName)
        }.getOrNull()?.let { Raw(it, false) }

        spec.startsWith("pack:") -> {
            // "pack:<pack package>:<drawable name>" — pinned to the pack it was
            // picked from, so switching the global pack does not silently move
            // a hand-picked icon to a different pack's drawable of the same name.
            val rest = spec.removePrefix("pack:")
            val packPkg = rest.substringBefore(':', "")
            val drawableName = rest.substringAfter(':', "")
            if (packPkg.isBlank() || drawableName.isBlank()) null
            else {
                val resources = runCatching { packageManager.getResourcesForApplication(packPkg) }.getOrNull()
                val id = resources?.let { res ->
                    res.getIdentifier(drawableName, "drawable", packPkg).takeIf { it != 0 }
                        ?: res.getIdentifier(drawableName, "mipmap", packPkg)
                } ?: 0
                if (id == 0) null
                else runCatching { resources!!.getDrawable(id, null) }.getOrNull()?.let { Raw(it, true) }
            }
        }

        spec.startsWith("image:") -> {
            val file = OeaIconOverrides.imageFile(context, spec)
            if (file == null) null
            else runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull()?.let { Raw(BitmapDrawable(context.resources, it), false) }
        }

        else -> null
    }

    /**
     * Drops every cached rendering of one component (after its override
     * changed). Disk entries are per package, which also covers the rare case
     * of one app exposing several launcher activities.
     */
    fun invalidateComponent(packageName: String, className: String?) {
        val marker = "|$packageName/${className.orEmpty()}"
        rawStates.keys.filter { it.contains(marker) }.forEach { rawStates.remove(it) }
        rawFromPack.keys.filter { it.contains(marker) }.forEach { rawFromPack.remove(it) }
        rendered.snapshot().keys.filter { it.contains(marker) }.forEach { rendered.remove(it) }
        val dir = diskDir()
        diskExecutor.execute {
            runCatching { dir.listFiles { file -> file.name.startsWith(packageName + "_") }?.forEach { it.delete() } }
        }
    }

    /**
     * The names of every icon an installed pack offers (its `drawable.xml`
     * catalog plus every drawable actually mapped in `appfilter.xml`), in pack
     * order. Used by the per-app icon picker; empty when the pack lists none.
     */
    fun packIconNames(packPackage: String?): List<String> {
        if (packPackage.isNullOrBlank()) return emptyList()
        packIconNamesCache[packPackage]?.let { return it }
        val resources = runCatching { packageManager.getResourcesForApplication(packPackage) }.getOrNull()
        val result = linkedSetOf<String>()
        if (resources != null) {
            val catalogId = resources.getIdentifier("drawable", "xml", packPackage)
            if (catalogId != 0) {
                runCatching {
                    resources.getXml(catalogId).use { parser ->
                        var event = parser.eventType
                        while (event != XmlPullParser.END_DOCUMENT) {
                            if (event == XmlPullParser.START_TAG && parser.name == "item") {
                                parser.getAttributeValue(null, "drawable")?.takeIf { it.isNotBlank() }?.let(result::add)
                            }
                            event = parser.next()
                        }
                    }
                }
            }
            result += mappings(packPackage, resources).values
        }
        val listed = result.toList()
        packIconNamesCache[packPackage] = listed
        return listed
    }

    private fun render(drawable: Drawable, fromPack: Boolean, style: Style): Bitmap {
        val s = style.sizePx
        val out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val adaptive = drawable as? AdaptiveIconDrawable
        if (fromPack && style.tintBg == 0) {
            // A pack icon is already the picture the user chose, so it is drawn as
            // is - unless they also gave this app a colour, in which case the
            // colour is the newer, more specific instruction and wins below.
            drawFitted(canvas, drawable, s)
            return out
        }
        if (adaptive != null) {
            adaptive.setBounds(0, 0, s, s)
            val mask = shapePath(style.shape, s) ?: adaptive.iconMask
            val mono = if (style.themed && Build.VERSION.SDK_INT >= 33) adaptive.monochrome else null
            val layers = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
            val layerCanvas = Canvas(layers)
            val extra = s / 4
            if (mono != null) {
                layerCanvas.drawColor(style.themedBg)
                mono.mutate()
                mono.setBounds(-extra, -extra, s + extra, s + extra)
                mono.setTint(style.themedFg)
                mono.draw(layerCanvas)
            } else {
                adaptive.background?.let { bg ->
                    bg.setBounds(-extra, -extra, s + extra, s + extra)
                    bg.draw(layerCanvas)
                }
                adaptive.foreground?.let { fg ->
                    fg.setBounds(-extra, -extra, s + extra, s + extra)
                    fg.draw(layerCanvas)
                }
            }
            if (isBlank(layers)) {
                // Some preinstalled apps ship an adaptive icon whose background and
                // foreground are both empty. Masking nothing gives nothing; draw the
                // icon as it is instead of caching a hole.
                layers.recycle()
                if (style.themed) canvas.drawColor(style.themedBg)
                drawFitted(canvas, drawable, s)
                if (isBlank(out)) drawDefault(canvas, s)
                return out
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                shader = BitmapShader(layers, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            if (style.tintBg != 0 && mono == null) {
                // Per-app colour on an adaptive icon. With a monochrome layer
                // (Android 13+) the flattened palette above already is the icon.
                // Without one the app's own artwork is the only glyph available, so
                // the field is painted first and the artwork laid over it as a
                // single-colour silhouette - the same treatment legacy icons get,
                // so one app's palette looks the same whichever era its icon is.
                canvas.drawPath(mask, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = style.tintBg })
                canvas.save()
                canvas.clipPath(mask)
                canvas.drawBitmap(
                    layers,
                    0f,
                    0f,
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                        alpha = TINT_ALPHA
                        colorFilter = PorterDuffColorFilter(style.tintFg, PorterDuff.Mode.SRC_IN)
                    }
                )
                canvas.restore()
                layers.recycle()
                return out
            }
            canvas.drawPath(mask, paint)
            layers.recycle()
            return out
        }
        // Legacy (non-adaptive) icon.
        val shape = shapePath(style.shape, s)
        if (shape == null) {
            drawFitted(canvas, drawable, s)
            return out
        }
        val probe = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        drawFitted(Canvas(probe), drawable, s)
        if (isBlank(probe)) {
            // Nothing was drawn, so wrapping it in a shape would just produce a plate
            // with no icon on it. Android's own default icon is the honest answer.
            probe.recycle()
            drawDefault(canvas, s)
            return out
        }
        val inset = (s * 0.06f).toInt().coerceAtLeast(2)
        val fullBleed = listOf(
            probe.getPixel(inset, inset), probe.getPixel(s - 1 - inset, inset),
            probe.getPixel(inset, s - 1 - inset), probe.getPixel(s - 1 - inset, s - 1 - inset)
).all { Color.alpha(it) > 230 }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (fullBleed && style.tintBg == 0) {
            paint.shader = BitmapShader(probe, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            canvas.drawPath(shape, paint)
        } else {
            // Wrap the legacy icon in the shape so every icon on Home matches.
            paint.color = when {
                style.tintBg != 0 -> style.tintBg
                style.themed -> style.themedBg
                else -> Color.WHITE
            }
            canvas.drawPath(shape, paint)
            val scaled = if (style.tintBg != 0) s else (s * 0.72f).toInt()
            val offset = (s - scaled) / 2
            canvas.save()
            canvas.translate(offset.toFloat(), offset.toFloat())
            canvas.scale(scaled / s.toFloat(), scaled / s.toFloat())
            val glyph = Paint(Paint.FILTER_BITMAP_FLAG)
            if (style.tintBg != 0) {
                // Flat palette: the app's own artwork is reduced to a silhouette and
                // drawn in the palette's foreground colour, which is the only way a
                // multi-coloured icon reads as "the sunset version" of itself.
                glyph.colorFilter = PorterDuffColorFilter(style.tintFg, PorterDuff.Mode.SRC_IN)
            }
            canvas.drawBitmap(probe, 0f, 0f, glyph)
            canvas.restore()
        }
        probe.recycle()
        return out
    }

    /**
     * True when a bitmap has no pixel at all. Sampling a 16x16 grid is enough: a
     * real icon always has something near the middle or the edges, and this runs off
     * the main thread, once per resolve.
     */
    private fun isBlank(bitmap: Bitmap): Boolean {
        val stepX = (bitmap.width / 16).coerceAtLeast(1)
        val stepY = (bitmap.height / 16).coerceAtLeast(1)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                if (Color.alpha(bitmap.getPixel(x, y)) != 0) return false
                x += stepX
            }
            y += stepY
        }
        return true
    }

    /** Android's own "some icon" — the last thing between a tile and a hole. */
    private fun drawDefault(canvas: Canvas, s: Int) {
        runCatching { drawFitted(canvas, packageManager.defaultActivityIcon, s) }
    }

    private fun deleteDisk(name: String) {
        runCatching { File(diskDir(), name).delete() }
    }

    private fun drawFitted(canvas: Canvas, drawable: Drawable, s: Int) {
        val w = drawable.intrinsicWidth
        val h = drawable.intrinsicHeight
        if (w <= 0 || h <= 0 || w == h) {
            drawable.setBounds(0, 0, s, s)
        } else {
            val scale = s / maxOf(w, h).toFloat()
            val dw = (w * scale).toInt()
            val dh = (h * scale).toInt()
            drawable.setBounds((s - dw) / 2, (s - dh) / 2, (s - dw) / 2 + dw, (s - dh) / 2 + dh)
        }
        drawable.draw(canvas)
    }

    private fun loadPackIcon(packPackage: String?, packageName: String, className: String?): Drawable? {
        if (packPackage.isNullOrBlank()) return null
        val resources = runCatching { packageManager.getResourcesForApplication(packPackage) }.getOrNull() ?: return null
        val mapping = mappings(packPackage, resources)
        val component = className?.let { ComponentName(packageName, it).flattenToString() }
        val drawableName = (component?.let(mapping::get))
            ?: mapping.entries.firstOrNull { it.key.startsWith("$packageName/") }?.value
            ?: return null
        val id = resources.getIdentifier(drawableName, "drawable", packPackage)
            .takeIf { it != 0 }
            ?: resources.getIdentifier(drawableName, "mipmap", packPackage)
        if (id == 0) return null
        return runCatching { resources.getDrawable(id, null) }.getOrNull()
    }

    private fun mappings(packPackage: String, resources: Resources): Map<String, String> {
        packMappings[packPackage]?.let { return it }
        val xmlId = resources.getIdentifier("appfilter", "xml", packPackage)
            .takeIf { it != 0 }
            ?: resources.getIdentifier("app_filter", "xml", packPackage)
        if (xmlId == 0) {
            packMappings[packPackage] = emptyMap()
            return emptyMap()
        }
        val result = linkedMapOf<String, String>()
        runCatching {
            resources.getXml(xmlId).use { parser ->
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.name == "item") {
                        val rawComponent = parser.getAttributeValue(null, "component")
                        val drawable = parser.getAttributeValue(null, "drawable")
                        if (!rawComponent.isNullOrBlank() && !drawable.isNullOrBlank()) {
                            val flattened = rawComponent.removePrefix("ComponentInfo{").removeSuffix("}")
                            val canonical = ComponentName.unflattenFromString(flattened)?.flattenToString() ?: flattened
                            result[canonical] = drawable
                        }
                    }
                    event = parser.next()
                }
            }
        }
        packMappings[packPackage] = result
        return result
    }

    /** Renders [source] with a crisp corner H&S dual-app badge so Home clones stand apart cleanly. */
    private fun badgeCloneIcon(source: Drawable): Drawable {
        val px = 192
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        source.setBounds(0, 0, px, px)
        source.draw(canvas)

        val badgeRadius = px * 0.19f
        val cx = px * 0.77f
        val cy = px * 0.77f
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0F1729.toInt()
            style = Paint.Style.FILL
        }
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF5BA8FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = px * 0.025f
        }
        canvas.drawCircle(cx, cy, badgeRadius, bgPaint)
        canvas.drawCircle(cx, cy, badgeRadius, ringPaint)

        // Two overlapping mini-squares inside badge = discreet clone mark
        val sq = badgeRadius * 0.62f
        val sqPaintBack = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x995BA8FF.toInt()
            style = Paint.Style.FILL
        }
        val sqPaintFront = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(
            RectF(cx - sq * 0.85f, cy - sq * 0.85f, cx + sq * 0.25f, cy + sq * 0.25f),
            sq * 0.22f,
            sq * 0.22f,
            sqPaintBack
        )
        canvas.drawRoundRect(
            RectF(cx - sq * 0.25f, cy - sq * 0.25f, cx + sq * 0.85f, cy + sq * 0.85f),
            sq * 0.22f,
            sq * 0.22f,
            sqPaintFront
        )
        return BitmapDrawable(context.resources, bmp)
    }

    companion object {
        /** How much of an app's own artwork survives a per-app palette. */
        private const val TINT_ALPHA = 150

        @Volatile private var sharedInstance: OeaIconController? = null

        fun shared(context: Context): OeaIconController = sharedInstance ?: synchronized(this) {
            sharedInstance ?: OeaIconController(context.applicationContext).also { sharedInstance = it }
        }

        /** Install/update stamp of a package as last seen, 0 when unknown. */
        fun stampOf(packageName: String): Long = stamps[packageName] ?: 0L

        private const val DISK_DIR = "oea_icons"
        private const val DISK_MAX_FILES = 2400
        private const val DISK_KEEP_FILES = 1600
        private val stamps = ConcurrentHashMap<String, Long>()
        private val pendingLock = Any()
        /** Icons being resolved off the UI thread, with the callbacks waiting on each. */
        private val pending = ConcurrentHashMap<String, MutableList<(Drawable) -> Unit>>()
        private val main = android.os.Handler(android.os.Looper.getMainLooper())
        // A small pool, not one thread: Home binds a screenful of tiles at
        // once, and a single worker delivered their icons one by one while
        // the rest of the screen sat blank. Three workers fill a cold Home
        // in parallel without the memory churn of an unbounded pool.
        private val resolveExecutor = Executors.newFixedThreadPool(
            Runtime.getRuntime().availableProcessors().coerceIn(3, 4)
        ) { task ->
            Thread(task, "OeaIconResolve").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }
        /** Installed icon packs, or null when the scan has not run yet. */
        @Volatile private var packsCache: List<IconPack>? = null
        /** One shaped default icon per style, for resolve fallbacks. */
        private val placeholderCache = ConcurrentHashMap<String, Bitmap>()
        /** The system's default icon, cached so binds never touch PackageManager twice. */
        @Volatile private var placeholderState: Drawable.ConstantState? = null
        @Volatile private var diskWrites = 0
        private val diskExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "OeaIconDisk").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
        private val rawStates = ConcurrentHashMap<String, Drawable.ConstantState>()
        private val rawFromPack = ConcurrentHashMap<String, Boolean>()
        private val packMappings = ConcurrentHashMap<String, Map<String, String>>()
        private val packIconNamesCache = ConcurrentHashMap<String, List<String>>()
        private val shapePaths = ConcurrentHashMap<String, Path>()
        private val rendered = object : LruCache<String, Bitmap>(
            (Runtime.getRuntime().maxMemory() / 7).coerceAtMost(56L * 1024 * 1024).toInt()
) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }

        /** Shape outline used by icons and folder tiles; null means the device's own mask. */
        fun shapePath(shape: String, size: Int): Path? {
            // The squircle and dotted outlines cost real trigonometry and a
            // path union per icon; every icon on a screen shares one shape
            // and size, so the outline is built once and copied per caller.
            shapePaths["$shape|$size"]?.let { return Path(it) }
            val built = buildShapePath(shape, size) ?: return null
            shapePaths["$shape|$size"] = built
            return Path(built)
        }

        private fun buildShapePath(shape: String, size: Int): Path? {
            val s = size.toFloat()
            return when (shape) {
                "circle" -> Path().apply { addCircle(s / 2f, s / 2f, s / 2f, Path.Direction.CW) }
                "rounded" -> Path().apply { addRoundRect(RectF(0f, 0f, s, s), s * 0.24f, s * 0.24f, Path.Direction.CW) }
                "square" -> Path().apply { addRoundRect(RectF(0f, 0f, s, s), s * 0.08f, s * 0.08f, Path.Direction.CW) }
                "teardrop" -> Path().apply {
                    val r = s / 2f
                    val small = s * 0.12f
                    addRoundRect(RectF(0f, 0f, s, s), floatArrayOf(r, r, r, r, small, small, r, r), Path.Direction.CW)
                }
                "dotted" -> Path().apply {
                    // A circle whose outline is carried by a ring of small
                    // discs, the classic "dotted" icon shape. Built as a union
                    // so the mask stays one filled region for shader drawing.
                    val r = s / 2f
                    val bumps = 14
                    val bumpR = r * 0.13f
                    val base = r - bumpR
                    addCircle(r, r, base, Path.Direction.CW)
                    val ring = Path()
                    for (i in 0 until bumps) {
                        val a = 2.0 * Math.PI * i / bumps
                        ring.addCircle(
                            r + base * cos(a).toFloat(),
                            r + base * sin(a).toFloat(),
                            bumpR,
                            Path.Direction.CW
                        )
                    }
                    op(ring, Path.Op.UNION)
                }
                "squircle" -> Path().apply {
                    val half = s / 2f
                    val steps = 96
                    for (i in 0..steps) {
                        val t = 2.0 * Math.PI * i / steps
                        val c = cos(t)
                        val n = sin(t)
                        val x = half + half * sign(c) * abs(c).pow(0.5)
                        val y = half + half * sign(n) * abs(n).pow(0.5)
                        if (i == 0) moveTo(x.toFloat(), y.toFloat()) else lineTo(x.toFloat(), y.toFloat())
                    }
                    close()
                }
                "barrel" -> Path().apply {
                    // Rounded corners on top only, like a barrel or tank top.
                    val r = s / 2f
                    addRoundRect(RectF(0f, 0f, s, s * 0.6f), r * 0.5f, r * 0.5f, Path.Direction.CW)
                    lineTo(s.toFloat(), s.toFloat())
                    lineTo(0f, s.toFloat())
                    close()
                }
                "hexagon" -> Path().apply {
                    // Six flat-topped-ish sides inset by 4% so the corners are not
                    // clipped by an icon's own bounds. Per-app forms offer this, so
                    // it lives here with the other outlines rather than in the picker.
                    val c = s / 2f
                    val r = s * 0.48f
                    for (i in 0 until 6) {
                        val a = Math.PI / 3.0 * i - Math.PI / 2.0
                        val x = c + r * cos(a).toFloat()
                        val y = c + r * sin(a).toFloat()
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                    close()
                }
                "leaf" -> Path().apply {
                    // Leaf shape: two teardrop curves meeting at top and bottom.
                    val r = s / 2f
                    val c = s * 0.5f
                    moveTo(r.toFloat(), 0f)
                    cubicTo(c.toFloat(), 0f, s.toFloat(), r.toFloat(), r.toFloat(), s.toFloat())
                    cubicTo(0f, r.toFloat(), 0f, 0f, r.toFloat(), 0f)
                    close()
                }
                else -> null
            }
        }

        /** The device's own adaptive-icon mask, used when OEA's shape is "system". */
        fun systemMask(size: Int): Path = AdaptiveIconDrawable(ColorDrawable(Color.WHITE), ColorDrawable(Color.TRANSPARENT)).run {
            setBounds(0, 0, size, size)
            Path(iconMask)
        }
    }
}
