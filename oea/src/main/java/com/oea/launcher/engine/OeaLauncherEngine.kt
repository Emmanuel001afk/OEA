package com.oea.launcher.engine

import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.util.Log
import android.view.ContextThemeWrapper
import com.oea.launcher.R
import com.oea.launcher.hns.OeaHnsCloneLauncher
import com.oea.launcher.workspace.OeaWorkspaceStore
import com.oea.launcher.hns.OeaHnsStore
import com.oea.launcher.icons.OeaIconController
import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.model.OeaAppModel
import com.oea.launcher.workspace.OeaWorkspace
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * OEA's process-scoped launcher engine. It owns catalogue refresh, package
 * invalidation and the persistent workspace, while activities remain thin
 * hosts. The view tree is created lazily, and package enumeration never blocks
 * Home's main thread.
 */
class OeaLauncherEngine(context: Context) {
    data class EngineState(
        val loadingApps: Boolean = false,
        val appCount: Int = 0,
        val lastSuccessfulLoadMillis: Long? = null,
        val lastError: String? = null
)

    private val appContext = context.applicationContext
    val model = OeaAppModel(appContext)

    /** Do not allocate the Home view tree when Game Boost, Phone, or Settings opens. */
    val workspace: OeaWorkspace by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OeaWorkspace(ContextThemeWrapper(appContext, R.style.OeaHomeTheme))
    }

    private val main = Handler(Looper.getMainLooper())
    internal val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "OeaLauncherEngine").apply { isDaemon = true }
    }
    private val preloadExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "OeaLauncherPreload").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private val debouncedPackageReload = Runnable {
        if (started) reloadAsync()
    }
    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state.asStateFlow()

    @Volatile private var dirty = true
    @Volatile private var started = false
    @Volatile private var lastBoundApps: List<OeaAppInfo> = emptyList()
    private var loading = false
    private var reloadPending = false
    private var hasSuccessfulLoad = false

    private val packageCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String, user: UserHandle) = packagesChanged(arrayOf(packageName))
        override fun onPackageAdded(packageName: String, user: UserHandle) = packagesChanged(arrayOf(packageName))
        override fun onPackageChanged(packageName: String, user: UserHandle) = packagesChanged(arrayOf(packageName))
        override fun onPackagesAvailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = packagesChanged(packageNames)
        override fun onPackagesUnavailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = packagesChanged(packageNames)
    }

    init {
        runCatching { appContext.getSystemService(LauncherApps::class.java)?.registerCallback(packageCallback, main) }
            .onFailure { Log.w(TAG, "Could not register package-change callback", it) }
    }

    /** Called on Home creation/resume; normally a no-op after the first load. */
    fun start() {
        started = true
        if (!hasSuccessfulLoad && lastBoundApps.isEmpty()) bindCachedCatalogue()
        if (!loading && (!hasSuccessfulLoad || dirty)) reloadAsync()
    }

    private var cacheTried = false
    @Volatile private var savedCatalogue: List<OeaAppInfo> = emptyList()

    /**
     * Cold start after Android stopped OEA in the background: show the last
     * known catalogue immediately (with persisted icons) rather than an empty
     * Home. It is *not* authoritative, so nothing is ever removed from the
     * user's layout based on it; the live refresh right after replaces it.
     */
    private fun bindCachedCatalogue() {
        if (cacheTried) return
        cacheTried = true
        val cached = model.loadCached()
        if (cached.isEmpty()) return
        savedCatalogue = cached
        runCatching { OeaIconController.shared(appContext).updateStamps(cached) }
        model.setApps(cached)
        val bound = runCatching {
            workspace.bind(cached, authoritative = false)
            true
        }.onFailure { Log.w(TAG, "Cached catalogue could not be bound; waiting for the live refresh", it) }
            .getOrDefault(false)
        if (bound) lastBoundApps = cached
    }

    /** Safe from any thread; results and workspace updates are marshalled to main. */
    fun reloadAsync() {
        if (Looper.myLooper() != main.looper) {
            main.post { reloadAsync() }
            return
        }
        if (loading) {
            reloadPending = true
            return
        }
        loading = true
        // Keep an already usable Home completely quiet during background refreshes.
        // Only a cold start without a bound catalogue gets a neutral loading hint;
        // genuine initial failures receive the concise retry affordance below.
        workspace.setAppLoadStatus(if (hasUsableWorkspace) null else "Loading apps…")
        _state.value = _state.value.copy(loadingApps = true, lastError = null)

        try {
            executor.execute {
                val result = runCatching { model.query() }
                main.post { finishReload(result) }
            }
        } catch (error: RuntimeException) {
            finishReload(Result.failure(error))
        }
    }

    /**
     * A recoverable refresh problem must never look like a broken launcher.
     *
     * Home only shows its blocking retry affordance when there is genuinely
     * nothing to show — i.e. no app catalogue has ever been bound successfully.
     * When a previous good workspace is on screen, a transient PackageManager or
     * bind failure keeps that workspace visible and is logged instead. This is
     * what made the old build claim Home had failed while the user could see a
     * fully working launcher behind the message.
     */
    private val hasUsableWorkspace: Boolean get() = lastBoundApps.isNotEmpty()

    private fun finishReload(result: Result<List<OeaAppInfo>>) {
        loading = false
        result.fold(
            onSuccess = { apps ->
                hasSuccessfulLoad = true
                dirty = false
                if (apps.isNotEmpty()) {
                    model.setApps(apps)
                    runCatching { OeaIconController.shared(appContext).updateStamps(apps) }
                    val unchanged = apps == lastBoundApps
                    if (unchanged) runCatching { workspace.markCatalogueAuthoritative() }
                    val bound = unchanged || bind(apps)
                    if (!bound) {
                        dirty = true
                        val error = IllegalStateException("Workspace rejected the refreshed app catalogue")
                        Log.e(TAG, "Could not bind app catalogue; keeping the last good workspace", error)
                        _state.value = _state.value.copy(loadingApps = false, lastError = error.message)
                        if (hasUsableWorkspace) {
                            workspace.setAppLoadStatus(null)
                        } else {
                            workspace.setAppLoadStatus("Apps unavailable · tap to retry") { reloadAsync() }
                        }
                        return@fold
                    }
                    _state.value = EngineState(
                        loadingApps = false,
                        appCount = lastBoundApps.size,
                        lastSuccessfulLoadMillis = System.currentTimeMillis()
)
                    syncCloneHomePins()
                    workspace.setAppLoadStatus(null)
                    preloadIcons(apps)
                    persistCatalogue(apps)
                } else {
                    _state.value = EngineState(
                        loadingApps = false,
                        appCount = lastBoundApps.size,
                        lastSuccessfulLoadMillis = System.currentTimeMillis()
)
                    if (hasUsableWorkspace) {
                        // An empty reply is transient on many devices (profile
                        // switch, package install, direct-boot window). Keep the
                        // workspace the user can already see and retry quietly.
                        dirty = true
                        Log.w(TAG, "App catalogue came back empty; keeping the last good workspace")
                        workspace.setAppLoadStatus(null)
                    } else {
                        workspace.setAppLoadStatus("No apps available · tap to retry") { reloadAsync() }
                    }
                }
            },
            onFailure = { error ->
                dirty = true
                val message = error.message ?: error.javaClass.simpleName
                Log.e(TAG, "App catalogue refresh failed; keeping the last good workspace", error)
                _state.value = EngineState(
                    loadingApps = false,
                    appCount = lastBoundApps.size,
                    lastSuccessfulLoadMillis = _state.value.lastSuccessfulLoadMillis,
                    lastError = message
)
                if (hasUsableWorkspace) workspace.setAppLoadStatus(null)
                else workspace.setAppLoadStatus("Apps unavailable · tap to retry") { reloadAsync() }
            }
)

        if (reloadPending) {
            reloadPending = false
            reloadAsync()
        }
    }

    private fun persistCatalogue(apps: List<OeaAppInfo>) {
        if (apps == savedCatalogue) return
        savedCatalogue = apps
        val snapshot = apps.toList()
        runCatching { executor.execute { model.saveCache(snapshot) } }
            .onFailure { Log.w(TAG, "Could not queue catalogue persistence", it) }
    }

    private fun bind(apps: List<OeaAppInfo>): Boolean = runCatching {
        workspace.bind(apps, authoritative = true)
        lastBoundApps = apps.toList()
        true
    }.onFailure { Log.e(TAG, "Workspace bind failed for ${apps.size} apps", it) }
        .getOrDefault(false)

    private fun packagesChanged(packages: Array<out String>) {
        runCatching {
            val icons = OeaIconController.shared(appContext)
            packages.forEach { icons.invalidatePackage(it) }
        }.onFailure { Log.w(TAG, "Could not invalidate changed app icons", it) }
        // A newly installed game is recognised by Game Boost on its first launch.
        runCatching { com.oea.launcher.gameboost.OeaGameBoostStore.invalidateDetectedGames() }
        dirty = true
        if (started) {
            main.removeCallbacks(debouncedPackageReload)
            main.postDelayed(debouncedPackageReload, 250L)
        }
    }

    private fun preloadIcons(apps: List<OeaAppInfo>) {
        val targets = apps.map { it.packageName to it.className }
        runCatching { preloadExecutor.execute { OeaIconController.shared(appContext).preload(targets) } }
            .onFailure { Log.w(TAG, "Could not queue launcher icon preload", it) }
    }

    /** Adds/removes the real Home tile for an installed clone and persists that choice. */
    fun setCloneHomePinned(cloneId: String, pinned: Boolean): Boolean {
        check(Looper.myLooper() == main.looper) { "Home edits must run on the main thread" }
        val record = OeaHnsStore.byId(appContext, cloneId) ?: return false
        if (pinned && (!record.installed || record.secret)) return false
        val previous = record.homePinned
        OeaHnsStore.setHomePinnedSilently(appContext, cloneId, pinned)
        val applied = runCatching {
            workspace.applyCloneHomePin(record.copy(homePinned = pinned), pinned)
        }.getOrDefault(false)
        if (!applied) OeaHnsStore.setHomePinnedSilently(appContext, cloneId, previous)
        reloadAsync()
        return applied
    }

    /** Places every installed, non-secret clone that is not already somewhere on Home. */
    fun addAllClonesToHome(): Int {
        check(Looper.myLooper() == main.looper) { "Home edits must run on the main thread" }
        var added = 0
        OeaHnsStore.list(appContext).filter { it.installed && !it.secret && !it.homePinned }.forEach { record ->
            OeaHnsStore.setHomePinnedSilently(appContext, record.id, true)
            if (workspace.applyCloneHomePin(record.copy(homePinned = true), true)) added++
            else OeaHnsStore.setHomePinnedSilently(appContext, record.id, false)
        }
        reloadAsync()
        return added
    }

    private var syncingCloneHomes = false
    private fun syncCloneHomePins() {
        if (syncingCloneHomes) return
        val records = OeaHnsStore.list(appContext).filter { it.installed && !it.secret }
        syncingCloneHomes = true
        try {
            records.forEach { record ->
                val key = OeaWorkspaceStore.key(appContext.packageName, record.virtualClassName)
                val actuallyOnHome = workspace.isOnHome(key)
                if (actuallyOnHome && !record.homePinned) {
                    // Drag/drop from the drawer is also a real Home pin.
                    OeaHnsStore.setHomePinnedSilently(appContext, record.id, true)
                } else if (!actuallyOnHome && record.homePinned) {
                    val ok = workspace.applyCloneHomePin(record, true)
                    if (!ok) OeaHnsStore.setHomePinnedSilently(appContext, record.id, false)
                }
            }
        } finally {
            syncingCloneHomes = false
        }
    }

    fun launchApp(packageName: String, className: String) {
        OeaHnsStore.cloneIdFromClass(className)?.let { cloneId ->
            OeaHnsStore.byId(appContext, cloneId)?.let { OeaHnsCloneLauncher.open(appContext, it) }
            return
        }
        // Central freeze guard: block any OEA-initiated launch of frozen apps.
        if (com.oea.launcher.applock.OeaAppFreezer.isFrozen(appContext, packageName)) {
            Log.w(TAG, "Launch blocked for frozen $packageName")
            return
        }
        runCatching {
            appContext.startActivity(Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setClassName(packageName, className)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            com.oea.launcher.gameboost.OeaGameBoost.onAppLaunched(appContext, packageName)
        }.onFailure { Log.w(TAG, "Could not launch $packageName/$className", it) }
    }

    private companion object {
        const val TAG = "OeaLauncherEngine"
    }
}
