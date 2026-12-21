package com.oea.launcher.miniapps

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.oea.launcher.R
import com.oea.launcher.miniapps.OeaMediaLibrary.Item
import com.oea.launcher.miniapps.OeaMediaLibrary.Kind
import com.oea.launcher.ui.OeaAppKit
import com.oea.launcher.ui.OeaInsets
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaThumbnails
import com.oea.launcher.ui.OeaType
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

private val VIP_CAPTION_PLANNER = Executors.newSingleThreadExecutor { task ->
    Thread(task, "OeaVipCaptionPlanner").apply { isDaemon = true }
}

/**
 * VIP — the library half of "Video Instant Player".
 *
 * It reads the whole video and audio collection through [OeaMediaLibrary] (the
 * same index EMAGE uses, so one scan serves both apps), and it hands the player a
 * **queue**: tapping any clip starts that clip with the list around it, so next
 * and previous, auto-advance and repeat-all are real instead of decorative.
 *
 * What the old screen did not have and this does:
 *  * every folder Android reports, including other apps' (WhatsApp Video, Screen
 *    recordings, Downloads), with exact counts and covers;
 *  * a Continue watching row that resumes where you stopped, per clip;
 *  * playlists you can create, fill, reorder, rename and delete;
 *  * an audio tab that lists music and recordings with their album, duration and
 *    size, played by the same player;
 *  * selection with share, favourite, delete and "add to playlist";
 *  * long-press on a tile, real details from the file's own track table, and
 *    multi-language subtitles: the player is handed the path of every clip, so it
 *    finds each one's `.srt`/`.vtt`/`.ass`/`.ssa` files and the language their names
 *    announce.
 */
object OeaVideoApp {

    private var active: WeakReference<VipScreen>? = null

        /**
         * A video or audio URI handed over by Console's file browser, as a string.
         *
         * It exists as well as `data` because the router sets both: `data` is what
         * Android's own "open with" delivers and what a share sheet expects, and the
         * extra survives a task that was already alive and received the intent
         * through `onNewIntent`, where `data` is not always what a reader picks up
         * first. Both are read, and neither alone is trusted.
         */
    const val EXTRA_OPEN_URI = "oea.vip.open_uri"

    fun build(host: Activity, palette: OeaPalette): View {
        val screen = VipScreen(host, palette)
        active = WeakReference(screen)
        screen.attach()
        return screen.root
    }
}

/** VIP's library screen. */
internal class VipScreen(val host: Activity, val palette: OeaPalette) {

    private val kit = OeaAppKit(host, palette)
    val root: FrameLayout = kit.overlay()
    private val column = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
    private val content = FrameLayout(host).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
    private val bar = kit.appBar("VIP", "Reading library…", onBack = host.miniIndexBack())
    private val searchBox = kit.searchField("Videos, audio, folders", onQuery = { value ->
        query = value.trim()
        rebuild()
    })
    private val searchRow = FrameLayout(host).apply {
        setPadding(kit.dp(14), 0, kit.dp(14), kit.dp(8))
        addView(searchBox.root, FrameLayout.LayoutParams(-1, -2))
        visibility = View.GONE
    }
    private val tabs = kit.chipBar()
    private val nav: OeaAppKit.BottomNav = kit.bottomNav(
        listOf(
            OeaAppKit.NavItem("videos", "Videos", R.drawable.oic_play_arrow),
            OeaAppKit.NavItem("albums", "Folders", R.drawable.oic_folder),
            OeaAppKit.NavItem("audio", "Audio", R.drawable.oic_music_note),
            OeaAppKit.NavItem("playlists", "Playlists", R.drawable.oic_playlist)
        ),
        "videos"
    ) { id -> pickDestination(id) }
    private val scope = LinearLayout(host).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(kit.dp(16), kit.dp(6), kit.dp(12), kit.dp(6))
        background = kit.rounded(palette.accentSoft, 16)
        visibility = View.GONE
    }
    private val scopeTitle = kit.text("", 13.5f, palette.onAccentSoft, OeaType.medium)
    private val scopeBadge = kit.badge("0", palette.withAlpha(palette.accent, 0x33), palette.onAccentSoft)
    private val status = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(kit.dp(14), kit.dp(2), kit.dp(14), 0)
        visibility = View.GONE
    }
    private val videoGrid = kit.grid(2)
    private val albumGrid = kit.grid(2, kit.dp(8), kit.dp(10))
    private val playlistList = kit.list(kit.dp(8))
    private val audioList = kit.list(kit.dp(6))
    private val continueList = kit.grid(2, kit.dp(8), kit.dp(10))
    private var stateCard: View? = null
    private var progressRow: View? = null
    private var accessRow: View? = null
    private val snack = kit.snack(root)

    private enum class Surface { VIDEOS, ALBUMS, PLAYLISTS, AUDIO, CONTINUE }

    private var surface = Surface.VIDEOS
    private var destination = "videos"
    private var tab = "all"
    private var album: String? = null
    private var playlist: String? = null
    private var query = ""
    private var sort = OeaMediaLibrary.Sort.NEWEST
    private var selecting = false
    private val selected = LinkedHashSet<String>()
    private var snapshot: OeaMediaLibrary.Snapshot? = null
    private var subscription: OeaMediaLibrary.Subscription? = null
    private val rows = ArrayList<Item>()
    private var pendingDelete: List<Item> = emptyList()
    private var captionQueueing = false
    private val videos = VideoAdapter()
    private val albums = AlbumAdapter()
    private val playlists = PlaylistAdapter()
    private val audio = AudioAdapter()
    private val continuing = ContinueAdapter()

    init {
        root.addView(column, FrameLayout.LayoutParams(-1, -1))
        column.addView(bar.root, LinearLayout.LayoutParams(-1, -2))
        column.addView(searchRow, LinearLayout.LayoutParams(-1, -2))
        tabs.row.setPadding(kit.dp(14), kit.dp(2), kit.dp(14), kit.dp(4))
        column.addView(tabs.root, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(2) })
        scope.addView(scopeTitle, LinearLayout.LayoutParams(0, -2, 1f))
        scope.addView(scopeBadge)
        scope.addView(
            kit.circleIconButton(R.drawable.oic_close, "Leave collection", android.graphics.Color.TRANSPARENT, palette.onAccentSoft) {
                leaveCollection()
            },
            LinearLayout.LayoutParams(kit.dp(48), kit.dp(48)).apply { marginStart = kit.dp(6) }
        )
        column.addView(scope, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = kit.dp(14)
            rightMargin = kit.dp(14)
            bottomMargin = kit.dp(6)
        })
        column.addView(status, LinearLayout.LayoutParams(-1, -2))
        column.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        column.addView(nav.root, LinearLayout.LayoutParams(-1, -2))
        content.addView(videoGrid, FrameLayout.LayoutParams(-1, -1))
        content.addView(albumGrid, FrameLayout.LayoutParams(-1, -1))
        content.addView(playlistList, FrameLayout.LayoutParams(-1, -1))
        content.addView(audioList, FrameLayout.LayoutParams(-1, -1))
        content.addView(continueList, FrameLayout.LayoutParams(-1, -1))
        videoGrid.adapter = videos
        albumGrid.adapter = albums
        playlistList.adapter = playlists
        audioList.adapter = audio
        continueList.adapter = continuing
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = OeaInsets.bars(insets)
            column.setPadding(bars[0], 0, bars[2], bars[3])
            insets
        }
        with(kit) {
            bar.addAction(R.drawable.oic_search, "Search") { toggleSearch() }
            bar.addAction(R.drawable.oic_play_arrow, "Play all") { playCurrentSurface() }
            bar.addAction(R.drawable.oic_more_vert, "Player options") { showMore() }
        }
        tabs.onPick = { id ->
            tab = id
            surface = if (id == "continue") Surface.CONTINUE else Surface.VIDEOS
            exitSelection()
            showSurface()
            rebuild()
        }
        tabs.setOptions(FILTER_TABS, tab)
        showSurface()
    }

    fun attach() {
        subscription = OeaMediaLibrary.observe(
            host,
            setOf(Kind.VIDEO, Kind.AUDIO),
            onProgress = { _, label -> showProgress(label) }
        ) { built ->
            snapshot = built
            sort = OeaMediaLibrary.sortFor(host, Kind.VIDEO)
            showProgress(null)
            rebuild()
        }
        val ownedSubscription = subscription
        val resultHook: (Int, Int, Intent?) -> Boolean = { requestCode, resultCode, data ->
            handleResult(requestCode, resultCode, data)
        }
        host.miniResultHook = resultHook
        val permissionHook: () -> Unit = { OeaMediaLibrary.refresh(host, setOf(Kind.VIDEO, Kind.AUDIO)) }
        host.miniPermissionHook = permissionHook
        val backHook: () -> Boolean = { handleBack() }
        host.miniBackHook = backHook
        var disposed = false
        lateinit var cleanup: () -> Unit
        cleanup = {
            if (!disposed) {
                disposed = true
                if (subscription === ownedSubscription) {
                    ownedSubscription?.dispose()
                    subscription = null
                }
                if (host.miniResultHook === resultHook) host.miniResultHook = null
                if (host.miniPermissionHook === permissionHook) host.miniPermissionHook = null
                if (host.miniBackHook === backHook) host.miniBackHook = null
                if (host.miniDestroyHook === cleanup) host.miniDestroyHook = null
            }
        }
        host.miniDestroyHook = cleanup
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit

            override fun onViewDetachedFromWindow(v: View) {
                cleanup()
            }
        })
        openIncoming()
    }

    private fun handleResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_DELETE) return false
        val items = pendingDelete
        pendingDelete = emptyList()
        OeaMediaLibrary.deleteFinished(host, items, resultCode == Activity.RESULT_OK)
        if (resultCode == Activity.RESULT_OK) {
            snack.show(if (items.size == 1) "Clip deleted" else "${items.size} clips deleted", OeaKit.Tone.SUCCESS)
            OeaThumbnails.invalidateAll()
        }
        exitSelection()
        return true
    }

    /** "Open with → VIP" from Files or Messages starts the player, not the library. */
    private fun openIncoming() {
        val intent = host.intent ?: return
        // The browser hands an explicit URI in an extra as well as in `data`: an
        // explicit intent to this activity may arrive without a data URI at all when
        // the caller needed to keep the MIME type out of intent resolution.
        val uri = intent.data
            ?: intent.getStringExtra(OeaVideoApp.EXTRA_OPEN_URI)?.let { raw -> runCatching { android.net.Uri.parse(raw) }.getOrNull() }
            ?: return
        if (intent.action != Intent.ACTION_VIEW && intent.action != Intent.ACTION_GET_CONTENT) return
        if (intent.getBooleanExtra(EXTRA_HANDLED, false)) return
        intent.putExtra(EXTRA_HANDLED, true)
        val audioFile = (intent.type ?: "").startsWith("audio/")
        val known = (if (audioFile) snapshot?.audio else snapshot?.videos)?.firstOrNull { it.uri == uri }
        val item = known ?: Item(
            id = 0L,
            uri = uri,
            name = uri.lastPathSegment?.substringAfterLast('/') ?: "Media",
            takenAt = System.currentTimeMillis(),
            size = 0L,
            width = 0,
            height = 0,
            bucketId = 0L,
            album = "Opened",
            relativePath = "",
            durationMs = 0L,
            kind = if (audioFile) Kind.AUDIO else Kind.VIDEO,
            systemFavorite = false
        )
        play(listOf(item), 0)
    }

    // -------------------------------------------------------------------- views

    private fun toggleSearch() {
        if (searchRow.visibility == View.VISIBLE) {
            searchRow.visibility = View.GONE
            searchBox.close()
            if (query.isNotEmpty()) {
                query = ""
                searchBox.setText("")
                rebuild()
            }
            return
        }
        searchRow.visibility = View.VISIBLE
        searchBox.focus()
    }

    private fun pickDestination(id: String) {
        destination = id
        album = null
        playlist = null
        surface = when (id) {
            "albums" -> Surface.ALBUMS
            "playlists" -> Surface.PLAYLISTS
            "audio" -> Surface.AUDIO
            else -> {
                destination = "videos"
                if (tab == "continue") Surface.CONTINUE else Surface.VIDEOS
            }
        }
        nav.select(destination, notify = false)
        exitSelection()
        showSurface()
        rebuild()
    }

    private fun openAlbum(name: String) {
        album = name
        playlist = null
        destination = "albums"
        surface = Surface.VIDEOS
        nav.select("albums", notify = false)
        exitSelection()
        showSurface()
        rebuild()
    }

    private fun openPlaylist(name: String) {
        playlist = name
        album = null
        destination = "playlists"
        surface = Surface.VIDEOS
        nav.select("playlists", notify = false)
        exitSelection()
        showSurface()
        rebuild()
    }

    private fun leaveCollection() {
        val wasPlaylist = playlist != null
        album = null
        playlist = null
        pickDestination(if (wasPlaylist) "playlists" else "albums")
    }

    private fun handleBack(): Boolean {
        if (selecting) {
            exitSelection()
            return true
        }
        if (searchRow.visibility == View.VISIBLE) {
            toggleSearch()
            return true
        }
        if (album != null || playlist != null) {
            leaveCollection()
            return true
        }
        return false
    }

    private fun updateBackControl() {
        bar.setBack(
            if (album != null || playlist != null) ({ leaveCollection() })
            else host.miniIndexBack()
        )
    }

    private fun showSurface() {
        videoGrid.visibility = if (surface == Surface.VIDEOS) View.VISIBLE else View.GONE
        albumGrid.visibility = if (surface == Surface.ALBUMS) View.VISIBLE else View.GONE
        playlistList.visibility = if (surface == Surface.PLAYLISTS) View.VISIBLE else View.GONE
        audioList.visibility = if (surface == Surface.AUDIO) View.VISIBLE else View.GONE
        continueList.visibility = if (surface == Surface.CONTINUE) View.VISIBLE else View.GONE
        val showFilters = destination == "videos" && album == null && playlist == null &&
            (surface == Surface.VIDEOS || surface == Surface.CONTINUE)
        tabs.root.visibility = if (showFilters) View.VISIBLE else View.GONE
        scope.visibility = if (album != null || playlist != null) View.VISIBLE else View.GONE
        nav.root.visibility = if (selecting) View.GONE else View.VISIBLE
        updateBackControl()
    }

    private fun showProgress(label: String?) {
        if (label == null) {
            progressRow?.let { status.removeView(it) }
            progressRow = null
            return
        }
        if (progressRow == null) {
            progressRow = kit.progressRow(label)
            status.addView(progressRow)
        }
        status.visibility = View.VISIBLE
    }

    private fun clearAccessNotice() {
        accessRow?.let { status.removeView(it) }
        accessRow = null
        if (progressRow == null) status.visibility = View.GONE
    }

    private fun showAccessNotice(built: OeaMediaLibrary.Snapshot) {
        clearAccessNotice()
        val isAudioSurface = surface == Surface.AUDIO
        val access = if (isAudioSurface) built.audioAccess else built.videoAccess
        if (access == OeaMediaLibrary.Access.FULL) return
        val partial = access == OeaMediaLibrary.Access.PARTIAL
        accessRow = kit.banner(
            status,
            if (isAudioSurface) R.drawable.oic_music_note else R.drawable.oic_play_arrow,
            if (partial) "Limited ${if (isAudioSurface) "audio" else "video"} access" else "${if (isAudioSurface) "Audio" else "Video"} access is off",
            if (partial) "VIP is showing only the ${if (isAudioSurface) "audio tracks" else "videos"} you selected in Android. Expand access to see the rest."
            else "Only OEA-owned media can be shown until Android grants ${if (isAudioSurface) "audio" else "video"} access.",
            if (partial) OeaKit.Tone.INFO else OeaKit.Tone.WARNING,
            "Manage access"
        ) { askPermission() }
        status.visibility = View.VISIBLE
    }

    private fun rebuild() {
        val built = snapshot
        if (built == null) {
            bar.setSubtitle("Reading your library…")
            rows.clear()
            videos.notifyDataSetChanged()
            return
        }
        if (built.error != null) {
            clearAccessNotice()
            showState(R.drawable.oic_warning_fill, "VIP could not read the library", "Android returned an error while reading your media. Your files were not changed.", "Try again") {
                OeaMediaLibrary.refresh(host, setOf(Kind.VIDEO, Kind.AUDIO))
            }
            return
        }
        hideState()
        val requestedKinds = setOf(Kind.VIDEO, Kind.AUDIO)
        if (!built.scannedKinds.containsAll(requestedKinds)) {
            rows.clear()
            videos.notifyDataSetChanged()
            audio.notifyDataSetChanged()
            showState(
                R.drawable.oic_refresh,
                "Updating VIP",
                "EMAGE's cached picture scan is ready. VIP is reading videos and audio now, so nothing is being hidden while the index catches up."
            )
            return
        }
        showAccessNotice(built)
        when (surface) {
            Surface.VIDEOS -> {
                val list = currentList()
                rows.clear()
                rows.addAll(list)
                videos.notifyDataSetChanged()
                val scopedName = playlist ?: album
                if (scopedName != null) {
                    scopeTitle.text = scopedName
                    scopeBadge.text = list.size.toString()
                }
                bar.title.text = scopedName ?: "VIP"
                bar.setSubtitle(
                    when {
                        query.isNotBlank() -> "${list.size} matching"
                        scopedName != null -> "${list.size} ${if (list.size == 1) "clip" else "clips"} · ${OeaMediaLibrary.formatSize(list.sumOf { it.size })}"
                        else -> "${list.size} clips · ${built.videoAlbums.size} folders"
                    }
                )
                if (list.isEmpty()) emptyVideos(built)
            }

            Surface.ALBUMS -> {
                albums.notifyDataSetChanged()
                bar.title.text = "Folders"
                bar.setSubtitle("${built.videoAlbums.size} folders · ${built.videos.size} clips")
                if (built.videoAlbums.isEmpty()) {
                    showState(R.drawable.oic_folder, "No video folders yet", "Videos, recordings and downloads appear here automatically.", "Rescan") {
                        OeaMediaLibrary.refresh(host, setOf(Kind.VIDEO))
                    }
                }
            }

            Surface.PLAYLISTS -> {
                playlists.notifyDataSetChanged()
                val count = OeaVipStore.playlists(host).size
                bar.title.text = "Playlists"
                bar.setSubtitle("$count ${if (count == 1) "playlist" else "playlists"}")
                if (count == 0) {
                    showState(R.drawable.oic_playlist, "No playlists yet", "Create a playlist here or hold any clip to add it.", "New playlist") { createPlaylist() }
                }
            }

            Surface.AUDIO -> {
                val list = currentAudioList()
                audio.notifyDataSetChanged()
                bar.title.text = "Audio"
                bar.setSubtitle("${list.size} tracks · ${OeaMediaLibrary.formatSize(list.sumOf { it.size })}")
                if (list.isEmpty()) {
                    clearAccessNotice()
                    if (query.isNotBlank() && built.audio.isNotEmpty()) {
                        showState(R.drawable.oic_music_note, "No matching audio", "Clear the search to return to your music and recordings.", "Clear search") {
                            query = ""
                            searchBox.setText("")
                            rebuild()
                        }
                    } else if (built.audioAccess != OeaMediaLibrary.Access.FULL) {
                        showState(R.drawable.oic_music_note, "Audio access needed", "Allow audio access to browse and play music or recordings on this device.", "Manage access") {
                            askPermission()
                        }
                    } else {
                        showState(R.drawable.oic_music_note, "No audio tracks", "Music and voice recordings saved on this device appear here.", "Rescan") {
                            OeaMediaLibrary.refresh(host, setOf(Kind.AUDIO))
                        }
                    }
                }
            }

            Surface.CONTINUE -> {
                continuing.notifyDataSetChanged()
                bar.title.text = "VIP"
                val list = OeaVipStore.continueWatching(host, built.videos)
                bar.setSubtitle("${list.size} in progress")
                if (list.isEmpty()) {
                    showState(R.drawable.oic_history, "Nothing in progress", "Videos you pause mid-way appear here ready to resume.")
                }
            }
        }
        updateBackControl()
        if (selecting) updateSelectionBar()
    }

    private fun emptyVideos(built: OeaMediaLibrary.Snapshot) {
        clearAccessNotice()
        if (built.videoAccess == OeaMediaLibrary.Access.DENIED) {
            showState(R.drawable.oic_play_arrow, "Video access needed", "Allow video access to browse clips, recordings and downloads on this device.", "Allow access") {
                askPermission()
            }
        } else if (built.videoAccess == OeaMediaLibrary.Access.PARTIAL) {
            showState(R.drawable.oic_play_arrow, "No selected videos", "Expand video access or select more clips in Android settings.", "Manage access") {
                askPermission()
            }
        } else {
            showState(R.drawable.oic_play_arrow, "No clips in this view", "Clear the search or switch back to All to see your full video library.", "Show all") {
                tab = "all"
                album = null
                playlist = null
                query = ""
                searchBox.setText("")
                tabs.select("all")
                pickDestination("videos")
            }
        }
    }

    private fun currentAudioList(): List<Item> {
        val built = snapshot ?: return emptyList()
        if (query.isBlank()) return built.audio
        val lower = query.lowercase(Locale.getDefault())
        return built.audio.filter {
            it.name.lowercase(Locale.getDefault()).contains(lower) ||
                it.album.lowercase(Locale.getDefault()).contains(lower)
        }
    }

    private fun currentList(): List<Item> {
        val built = snapshot ?: return emptyList()
        var list = if (playlist != null) {
            OeaVipStore.itemsOf(host, playlist!!, built.videos)
        } else when (tab) {
            "favourites" -> OeaMediaLibrary.favouriteItems(built, host, Kind.VIDEO)
            "continue" -> {
                val keys = OeaVipStore.continueWatching(host, built.videos).map { it.first.key }.toSet()
                built.videos.filter { keys.contains(it.key) }
            }

            "downloads" -> built.videos.filter { it.album.contains("download", true) || it.relativePath.contains("Download", true) }
            "recordings" -> built.videos.filter {
                it.album.contains("screen", true) || it.name.contains("screen", true) ||
                    it.album.contains("recording", true) || it.relativePath.contains("Movies", true) && it.name.contains("record", true)
            }

            "large" -> built.videos.filter { it.size >= 100L shl 20 }
            else -> built.videos
        }
        if (album != null) list = list.filter { it.album.equals(album, ignoreCase = true) }
        if (query.isNotBlank()) {
            val lower = query.lowercase(Locale.getDefault())
            list = list.filter {
                it.name.lowercase(Locale.getDefault()).contains(lower) ||
                    it.album.lowercase(Locale.getDefault()).contains(lower) ||
                    it.relativePath.lowercase(Locale.getDefault()).contains(lower)
            }
        }
        return OeaMediaLibrary.order(list, sort)
    }

    private fun askPermission() {
        val permissions = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(
                android.Manifest.permission.READ_MEDIA_VIDEO,
                android.Manifest.permission.READ_MEDIA_AUDIO,
                android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            Build.VERSION.SDK_INT >= 33 -> arrayOf(
                android.Manifest.permission.READ_MEDIA_VIDEO,
                android.Manifest.permission.READ_MEDIA_AUDIO
            )
            Build.VERSION.SDK_INT >= 29 -> arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            else -> arrayOf(
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
        }
        runCatching { host.requestPermissions(permissions, 2202) }
            .onFailure { snack.show("Android would not open the permission dialog", OeaKit.Tone.WARNING) }
    }

    private fun showState(icon: Int, title: String, body: String, action: String? = null, onAction: (() -> Unit)? = null) {
        stateCard?.let { content.removeView(it) }
        val card = kit.emptyState(icon, title, body, action, onAction)
        val wrap = FrameLayout(host).apply {
            setPadding(kit.dp(16), kit.dp(24), kit.dp(16), 0)
            addView(card, FrameLayout.LayoutParams(-1, -2))
        }
        stateCard = wrap
        content.addView(wrap, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        showSurface()
        videoGrid.visibility = View.GONE
        albumGrid.visibility = View.GONE
        playlistList.visibility = View.GONE
        audioList.visibility = View.GONE
        continueList.visibility = View.GONE
    }

    private fun hideState() {
        stateCard?.let { content.removeView(it) }
        stateCard = null
        showSurface()
    }

    // ------------------------------------------------------------ playback & ops

    /** Starts the player with [list] as the queue, at [index]. */
    private fun play(list: List<Item>, index: Int) {
        if (list.isEmpty()) return
        val at = index.coerceIn(0, list.lastIndex)
        val item = list[at]
        val playableUri = OeaMediaLibrary.externalUri(host, item)
        val playableQueue = list.mapNotNull { OeaMediaLibrary.externalUri(host, it) }
        if (playableUri == null || playableQueue.size != list.size) {
            snack.show("That file is no longer available", OeaKit.Tone.WARNING)
            return
        }
        val audioOnly = item.kind == Kind.AUDIO
        OeaVipStore.rememberPosition(host, item.uri, OeaVipStore.position(host, item.uri), item.durationMs)
        runCatching {
            host.startActivity(
                Intent(host, OeaVipPlayerActivity::class.java).apply {
                    data = playableUri
                    putExtra(OeaVipPlayerActivity.EXTRA_URI, playableUri.toString())
                    putExtra(OeaVipPlayerActivity.EXTRA_TITLE, item.name)
                    putExtra(OeaVipPlayerActivity.EXTRA_SUBTITLE, item.album)
                    putExtra(OeaVipPlayerActivity.EXTRA_AUDIO, audioOnly)
                    putExtra(OeaVipPlayerActivity.EXTRA_START_AT, OeaVipStore.position(host, item.uri))
                    putExtra(OeaVipPlayerActivity.EXTRA_DURATION, item.durationMs)
                    putExtra(OeaVipPlayerActivity.EXTRA_QUEUE, ArrayList(playableQueue.map { it.toString() }))
                    putExtra(OeaVipPlayerActivity.EXTRA_QUEUE_TITLES, ArrayList(list.map { it.name }))
                    putExtra(OeaVipPlayerActivity.EXTRA_INDEX, at)
                    // Where each clip lives, so the player can find its subtitle
                    // files itself — a MediaStore row reaches it as a content URI
                    // with no folder to walk.
                    putExtra(
                        OeaVipPlayerActivity.EXTRA_QUEUE_PATHS,
                        ArrayList(list.map { entry -> entry.localPath.orEmpty() })
                    )
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            )
        }.onFailure { snack.show("The player could not start on this file", OeaKit.Tone.DANGER) }
        exitSelection()
    }

    private fun playCurrentSurface() {
        val list = when (surface) {
            Surface.AUDIO -> currentAudioList()
            Surface.CONTINUE -> snapshot?.let { OeaVipStore.continueWatching(host, it.videos).map { p -> p.first } } ?: emptyList()
            else -> currentList()
        }
        if (list.isEmpty()) {
            snack.show("Nothing in this list to play")
            return
        }
        play(list, 0)
    }

    private fun itemActions(item: Item) {
        val built = snapshot ?: return
        val isFavourite = OeaMediaLibrary.isFavourite(host, item)
        val resume = OeaVipStore.position(host, item.uri)
        kit.actions(
            item.name,
            "${item.album} • ${OeaMediaLibrary.formatDuration(item.durationMs)} • ${OeaMediaLibrary.formatSize(item.size)}",
            listOf(
                OeaAppKit.Action(R.drawable.oic_play_arrow, if (resume > 0L) "Resume at ${OeaMediaLibrary.formatDuration(resume)}" else "Play",
                    "Opens full-screen with this list as the queue") {
                    play(currentList().ifEmpty { listOf(item) }, currentList().indexOfFirst { it.key == item.key }.coerceAtLeast(0))
                },
                OeaAppKit.Action(R.drawable.oic_star_fill, if (isFavourite) "Remove from favourites" else "Add to favourites") {
                    OeaMediaLibrary.toggleFavourite(host, item)
                    rebuild()
                },
                OeaAppKit.Action(R.drawable.oic_playlist, "Add to a playlist",
                    if (OeaVipStore.playlists(host).isEmpty()) "Make your first playlist" else "${OeaVipStore.playlists(host).size} to choose from") {
                    addToPlaylist(item)
                },
                OeaAppKit.Action(
                    R.drawable.oic_schedule,
                    if (OeaCaptionQueue.queued(host, captionKeyOf(item))) "In the subtitle queue" else "Write subtitles for later",
                    if (OeaCaptionQueue.queued(host, captionKeyOf(item))) {
                        OeaCaptionQueue.job(host, captionKeyOf(item))?.let { OeaCaptionQueue.progressText(it) }
                    } else {
                        "In the background, so watching it is never delayed"
                    }
                ) {
                    queueCaptions(listOf(item))
                },
                OeaAppKit.Action(R.drawable.oic_info, "Codec and file details", "Read from the file, not guessed") {
                    OeaVipDetails.sheet(host, palette, item)
                },
                OeaAppKit.Action(R.drawable.oic_share_filled, "Share") {
                    OeaMediaLibrary.share(host, listOf(item))
                },
                OeaAppKit.Action(R.drawable.oic_open_in_new, "Open with another app") {
                    OeaMediaLibrary.openExternally(host, item)
                },
                OeaAppKit.Action(R.drawable.oic_delete, "Delete", "Android asks you to confirm it", destructive = true) {
                    kit.confirm("Delete this file?", "${item.name} • ${OeaMediaLibrary.formatSize(item.size)}. Android confirms, because another app may own it.", "Delete", destructive = true) {
                        performDelete(listOf(item))
                    }
                }
            )
        )
    }

    /** The identity a queued clip is remembered by — the path when there is one. */
    private fun captionKeyOf(item: Item): String =
        OeaCaptionQueue.key(
            OeaMediaLibrary.externalUri(host, item)?.toString() ?: item.uri.toString(),
            item.localPath
        )

    /**
     * Puts clips in the subtitle queue and starts the service.
     *
     * The queue is what makes a film "already transcribed" when it is opened: it
     * runs with the player closed, one film at a time, and leaves the transcript
     * where the player looks for it.
     */
    private fun queueCaptions(items: List<Item>) {
        if (items.isEmpty()) return
        OeaAutoCaption.blocker(host)?.let { reason ->
            snack.show(reason)
            return
        }
        if (!OeaSpeechSupport.granted(host)) {
            runCatching {
                host.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 2202)
            }.onFailure { snack.show("Android would not open the permission dialog", OeaKit.Tone.WARNING) }
            snack.show("Allow the microphone permission the recognizer asks for, then tap again — nothing is recorded from the room")
            return
        }
        if (captionQueueing) {
            snack.show("Already checking audio-language tags")
            return
        }
        val request = items.toList()
        val app = host.applicationContext
        val defaults = OeaCaptionQueue.planDefaults(app)
        captionQueueing = true
        snack.show("Checking each film's audio-track tags")
        VIP_CAPTION_PLANNER.execute {
            var added = 0
            var eligible = 0
            var needsChoice = 0
            request.forEach { item ->
                val uri = OeaMediaLibrary.externalUri(app, item) ?: item.uri
                val planned = runCatching {
                    OeaCaptionQueue.enqueuePlanned(app, uri, item.name, item.localPath, defaults)
                }.getOrNull()
                when {
                    planned == null -> needsChoice++
                    planned.needsLanguageChoice -> needsChoice++
                    else -> {
                        eligible++
                        if (planned.added) added++
                    }
                }
            }
            if (eligible > 0) OeaCaptionService.start(app)
            host.runOnUiThread {
                captionQueueing = false
                if (!root.isAttachedToWindow) return@runOnUiThread
                when {
                    added == 0 && needsChoice == 0 -> snack.show("Already in the subtitle queue")
                    added == 0 -> snack.show("No new films queued • $needsChoice need a spoken-language choice")
                    needsChoice > 0 -> snack.show(
                        "$added films queued • $needsChoice skipped: choose a spoken language for those films"
                    )
                    added == 1 -> snack.show("Writing ${request.first().name} in the background")
                    else -> snack.show("Writing $added films in the background")
                }
            }
        }
    }

    private fun addToPlaylist(item: Item) {
        val existing = OeaVipStore.playlists(host)
        if (existing.isEmpty()) {
            createPlaylist(item)
            return
        }
        kit.sheet("Add ${item.name.substringAfterLast('/')} to a playlist", null) { panel, dialog ->
            val group = kit.group(panel)
            existing.forEach { playlistData ->
                kit.row(group, R.drawable.oic_layers, playlistData.name, "${playlistData.size} clips",
                    value = if (playlistData.uris.contains(item.key)) "already in" else null, chevron = false) {
                    dialog.dismiss()
                    if (OeaVipStore.addToPlaylist(host, playlistData.name, item.uri)) {
                        snack.show("Added to ${playlistData.name}", OeaKit.Tone.SUCCESS)
                    } else {
                        snack.show("It is already in ${playlistData.name}")
                    }
                    rebuild()
                }
            }
            panel.addView(
                kit.primaryButton("New playlist", R.drawable.oic_add) {
                    dialog.dismiss()
                    createPlaylist(item)
                },
                LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(10) }
            )
        }
    }

    private fun createPlaylist(forItem: Item? = null) {
        kit.prompt("New playlist", "A name you will recognise", "Playlist name") { name ->
            if (name.isBlank()) return@prompt "Give it a name"
            if (!OeaVipStore.createPlaylist(host, name)) return@prompt "That name is taken"
            if (forItem != null) OeaVipStore.addToPlaylist(host, name.trim(), forItem.uri)
            snack.show("Playlist created", OeaKit.Tone.SUCCESS)
            pickDestination("playlists")
            null
        }
    }

    private fun playlistActions(data: OeaVipStore.Playlist) {
        kit.actions(data.name, "${data.size} clips", listOf(
            OeaAppKit.Action(R.drawable.oic_play_arrow, "Play playlist") {
                val built = snapshot ?: return@Action
                val list = OeaVipStore.itemsOf(host, data.name, built.videos)
                if (list.isEmpty()) snack.show("The clips in it are gone") else play(list, 0)
            },
            OeaAppKit.Action(R.drawable.oic_view_list, "Open playlist", "Show these clips in the grid") {
                openPlaylist(data.name)
            },
            OeaAppKit.Action(R.drawable.oic_edit, "Rename") {
                kit.prompt("Rename the playlist", data.name, "Name") { name ->
                    if (name.isBlank()) return@prompt "Give it a name"
                    OeaVipStore.renamePlaylist(host, data.name, name)
                    rebuild()
                    null
                }
            },
            OeaAppKit.Action(R.drawable.oic_delete, "Delete the playlist", "The clips themselves stay on the phone", destructive = true) {
                kit.confirm("Delete ${data.name}?", "The playlist goes away; your files do not.", "Delete", destructive = true) {
                    OeaVipStore.deletePlaylist(host, data.name)
                    rebuild()
                }
            }
        ))
    }

    private fun performDelete(items: List<Item>) {
        val sender = OeaMediaLibrary.requestDelete(host, items)
        if (sender != null) {
            pendingDelete = items
            val started = runCatching {
                @Suppress("DEPRECATION")
                host.startIntentSenderForResult(sender, REQUEST_DELETE, null, 0, 0, 0)
            }.isSuccess
            if (!started) {
                pendingDelete = emptyList()
                snack.show("Android would not show its confirm dialog", OeaKit.Tone.WARNING)
            }
            return
        }
        val removed = OeaMediaLibrary.deleteOwnedNow(host, items)
        snack.show(if (removed > 0) "$removed clip(s) removed" else "Android would not let VIP delete these",
            if (removed > 0) OeaKit.Tone.SUCCESS else OeaKit.Tone.DANGER)
        exitSelection()
        OeaMediaLibrary.refresh(host)
    }

    // -------------------------------------------------------------- interactions

    private fun refreshVideoSelection(targetKey: String? = null) {
        if (targetKey != null) {
            val idx = rows.indexOfFirst { it.key == targetKey }
            if (idx >= 0) {
                videos.notifyItemChanged(idx, "selection")
                return
            }
        }
        if (rows.isNotEmpty()) videos.notifyItemRangeChanged(0, rows.size, "selection")
    }

    private fun beginSelection(item: Item) {
        selecting = true
        selected.add(item.key)
        refreshVideoSelection()
        updateSelectionBar()
    }

    private fun toggleSelected(item: Item) {
        val wasEmpty = selected.isEmpty()
        if (!selected.remove(item.key)) selected.add(item.key)
        if (wasEmpty) refreshVideoSelection() else refreshVideoSelection(item.key)
        updateSelectionBar()
    }

    private fun exitSelection() {
        selecting = false
        selected.clear()
        selection.setCount(0, 0)
        nav.root.visibility = View.VISIBLE
        refreshVideoSelection()
    }

    private val selection: OeaAppKit.SelectionBar by lazy {
        kit.selectionBar(root, listOf(0 to "Play next", 0 to "Favourite", 0 to "Playlist", 0 to "Share", 0 to "Delete")) { exitSelection() }
    }

    private fun selectedItems(): List<Item> = rows.filter { selected.contains(it.key) }

    private fun updateSelectionBar() {
        nav.root.visibility = if (selecting) View.GONE else View.VISIBLE
        selection.setCount(selected.size, rows.size)
        selection.setAction(0, R.drawable.oic_play_arrow, "Queue") {
            val items = selectedItems()
            if (items.isNotEmpty()) play(items, 0)
        }
        selection.setAction(1, R.drawable.oic_star_fill, "Star") {
            selectedItems().forEach { OeaMediaLibrary.toggleFavourite(host, it) }
            snack.show("Favourites updated", OeaKit.Tone.SUCCESS)
            exitSelection()
            rebuild()
        }
        selection.setAction(2, R.drawable.oic_layers, "Playlist") {
            val items = selectedItems()
            if (items.isEmpty()) return@setAction
            if (items.size > 1) {
                snack.show("Pick one clip to add to a playlist")
            } else {
                addToPlaylist(items.first())
            }
            exitSelection()
        }
        selection.setAction(3, R.drawable.oic_share_filled, "Share") {
            OeaMediaLibrary.share(host, selectedItems(), "Share clips")
            exitSelection()
        }
        selection.setAction(4, R.drawable.oic_delete, "Delete") {
            val items = selectedItems()
            if (items.isEmpty()) return@setAction
            kit.confirm(if (items.size == 1) "Delete this clip?" else "Delete ${items.size} clips?",
                "Android confirms every delete, because the file may belong to another app.", "Delete", destructive = true) {
                performDelete(items)
            }
        }
        selection.selectAll {
            selected.clear()
            rows.forEach { selected.add(it.key) }
            refreshVideoSelection()
            selection.setCount(selected.size, rows.size)
        }
    }

    private fun showMore() {
        kit.sheet("Player options", "Sorting, playback and playlists") { panel, dialog ->
            val group = kit.group(panel)
            val sortNames = OeaMediaLibrary.Sort.values().map { it.label() }
            kit.row(group, R.drawable.oic_sort_by_alpha, "Sort order", sort.label(), chevron = true) {
                dialog.dismiss()
                kit.choose("Sort videos", null, sortNames, OeaMediaLibrary.Sort.values().indexOf(sort)) { index ->
                    sort = OeaMediaLibrary.Sort.values()[index]
                    OeaMediaLibrary.setSort(host, Kind.VIDEO, sort)
                    rebuild()
                }
            }
            kit.row(group, R.drawable.oic_add, "New playlist", "Create a custom video playlist", chevron = true) {
                dialog.dismiss()
                createPlaylist()
            }
            kit.switchRow(group, R.drawable.oic_play_arrow, "Autoplay next", "Play the next clip in the queue automatically",
                OeaVipStore.autoNext(host)) { value ->
                OeaVipStore.setAutoNext(host, value)
            }
            kit.switchRow(group, R.drawable.oic_music_note, "Background audio", "Keep music and recordings playing when you leave",
                OeaVipStore.backgroundAudio(host)) { value ->
                OeaVipStore.setBackgroundAudio(host, value)
            }
            kit.row(group, R.drawable.oic_refresh, "Rescan media", "Refresh videos and audio on this device") {
                dialog.dismiss()
                snack.show("Scanning media…")
                OeaMediaLibrary.refresh(host, setOf(Kind.VIDEO, Kind.AUDIO))
            }
        }
    }

    private fun OeaMediaLibrary.Sort.label(): String = when (this) {
        OeaMediaLibrary.Sort.NEWEST -> "Newest first"
        OeaMediaLibrary.Sort.OLDEST -> "Oldest first"
        OeaMediaLibrary.Sort.NAME -> "Name (A–Z)"
        OeaMediaLibrary.Sort.SIZE -> "Largest file"
        OeaMediaLibrary.Sort.DURATION -> "Longest clip"
    }

    // ----------------------------------------------------------------- adapters

    private inner class VideoAdapter : RecyclerView.Adapter<VideoAdapter.Holder>() {
        inner class Holder(val cover: OeaAppKit.CoverTile) : RecyclerView.ViewHolder(cover.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(kit.coverTile(kit.dp(102), kit.dp(12)))

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it == "selection" }) {
                val item = rows.getOrNull(position) ?: return
                val isSelected = selecting && selected.contains(item.key)
                holder.cover.markSelected(isSelected)
                holder.cover.showStar(OeaMediaLibrary.isFavourite(host, item))
                holder.cover.root.contentDescription = buildString {
                    append(item.name.substringBeforeLast('.'))
                    append(" • ${OeaMediaLibrary.formatDuration(item.durationMs)}")
                    if (item.album.isNotBlank()) append(" • ${item.album}")
                    if (isSelected) append(" • selected")
                    append(if (selecting) ". Double tap to select." else ". Double tap to play.")
                }
                return
            }
            onBindViewHolder(holder, position)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = rows.getOrNull(position) ?: return
            val cover = holder.cover
            OeaThumbnails.load(cover.image, item.uri, kit.dp(260), item.kind == Kind.VIDEO, kit.dp(12), item.key)
            cover.showBadge(if (item.durationMs > 0L) OeaMediaLibrary.formatDuration(item.durationMs) else if (item.kind == Kind.AUDIO) "audio" else "—")
            cover.showStar(OeaMediaLibrary.isFavourite(host, item))
            val at = OeaVipStore.position(host, item.uri)
            cover.showProgress(if (item.durationMs > 0L && at > 0L) at.toFloat() / item.durationMs else 0f)
            val isSelected = selecting && selected.contains(item.key)
            cover.markSelected(isSelected)
            cover.root.isFocusable = true
            cover.root.contentDescription = buildString {
                append(item.name.substringBeforeLast('.'))
                append(" • ${OeaMediaLibrary.formatDuration(item.durationMs)}")
                if (item.album.isNotBlank()) append(" • ${item.album}")
                if (isSelected) append(" • selected")
                append(if (selecting) ". Double tap to select." else ". Double tap to play.")
            }
            cover.image.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            cover.root.setOnClickListener {
                if (selecting) toggleSelected(item) else play(rows, position)
            }
            cover.root.setOnLongClickListener {
                if (!selecting) beginSelection(item) else toggleSelected(item)
                true
            }
        }

        override fun onViewRecycled(holder: Holder) {
            OeaThumbnails.cancel(holder.cover.image)
        }
    }

    private inner class AlbumAdapter : RecyclerView.Adapter<AlbumAdapter.Holder>() {
        inner class Holder(val card: OeaAppKit.AlbumCard) : RecyclerView.ViewHolder(card.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = Holder(kit.albumCard(kit.dp(108)))

        override fun getItemCount(): Int = snapshot?.videoAlbums?.size ?: 0

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val data = snapshot?.videoAlbums?.getOrNull(position) ?: return
            holder.card.name.text = data.name
            holder.card.meta.text = "${data.count} clips • ${OeaMediaLibrary.formatSize(data.size)}"
            holder.card.badge.text = SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(data.lastTakenAt))
            data.cover?.let { OeaThumbnails.load(holder.card.cover, it.uri, kit.dp(220), true, 0, it.key) } ?: run {
                OeaThumbnails.cancel(holder.card.cover)
                holder.card.cover.setImageDrawable(null)
            }
            holder.card.root.isFocusable = true
            holder.card.root.contentDescription = "Album ${data.name}, ${data.count} ${if (data.count == 1) "clip" else "clips"}. Double tap to open."
            holder.card.cover.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            holder.card.root.setOnClickListener {
                openAlbum(data.name)
            }
            holder.card.root.setOnLongClickListener {
                kit.actions(data.name, "${data.count} clips in ${data.path.ifBlank { "this folder" }}", listOf(
                    OeaAppKit.Action(R.drawable.oic_play_arrow, "Play folder") {
                        val list = snapshot?.inAlbum(data.name, Kind.VIDEO) ?: return@Action
                        if (list.isNotEmpty()) play(list, 0)
                    },
                    OeaAppKit.Action(R.drawable.oic_view_list, "Open folder") {
                        openAlbum(data.name)
                    },
                    OeaAppKit.Action(R.drawable.oic_schedule, "Write subtitles for this folder",
                        "Every film in it, in the background") {
                        val items = snapshot?.inAlbum(data.name, Kind.VIDEO).orEmpty()
                        if (items.isEmpty()) snack.show("That folder has no films in it") else queueCaptions(items)
                    }
                ))
                true
            }
        }

        override fun onViewRecycled(holder: Holder) {
            OeaThumbnails.cancel(holder.card.cover)
            holder.card.cover.setImageDrawable(null)
        }
    }

    private inner class PlaylistAdapter : RecyclerView.Adapter<PlaylistAdapter.Holder>() {
        inner class Holder(val row: LinearLayout, val title: TextView, val meta: TextView, val play: View) :
            RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(kit.dp(14), kit.dp(12), kit.dp(12), kit.dp(12))
                background = kit.rounded(palette.card, 20, palette.stroke, 1)
                isClickable = true
                isFocusable = true
                isLongClickable = true
            }
            val badge = kit.iconBadge(R.drawable.oic_layers, palette.accentSoft, palette.onAccentSoft, 42)
            row.addView(badge, LinearLayout.LayoutParams(kit.dp(42), kit.dp(42)).apply { marginEnd = kit.dp(13) })
            val texts = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
            val title = kit.text("", 15.5f, palette.text, OeaType.medium).apply { maxLines = 1 }
            val meta = kit.text("", 12f, palette.textSecondary).apply { maxLines = 1; setPadding(0, kit.dp(2), 0, 0) }
            texts.addView(title)
            texts.addView(meta)
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            val play = kit.circleIconButton(R.drawable.oic_play_arrow, "Play the playlist", palette.accentSoft, palette.onAccentSoft) {}
            row.addView(play, LinearLayout.LayoutParams(kit.dp(48), kit.dp(48)))
            return Holder(row, title, meta, play)
        }

        override fun getItemCount(): Int = OeaVipStore.playlists(host).size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val data = OeaVipStore.playlists(host).getOrNull(position) ?: return
            val built = snapshot
            val items = OeaVipStore.itemsOf(host, data.name, built?.videos ?: emptyList())
            holder.title.text = data.name
            holder.meta.text = if (items.isEmpty()) "${data.size} clips • none still on the phone"
            else "${items.size} clips • ${OeaMediaLibrary.formatSize(items.sumOf { it.size })}"
            holder.row.contentDescription = "Playlist ${data.name}, ${items.size} clips. Double tap for options."
            holder.play.contentDescription = "Play playlist ${data.name}"
            holder.row.setOnClickListener { playlistActions(data) }
            holder.play.setOnClickListener {
                if (items.isEmpty()) snack.show("The clips in it are gone") else play(items, 0)
            }
        }
    }

    private inner class AudioAdapter : RecyclerView.Adapter<AudioAdapter.Holder>() {
        inner class Holder(val cover: ImageView, val title: TextView, val meta: TextView, val duration: TextView, val row: LinearLayout) :
            RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(kit.dp(12), kit.dp(9), kit.dp(12), kit.dp(9))
                background = kit.rounded(palette.card, 18, palette.stroke, 1)
                isClickable = true
                isFocusable = true
            }
            val cover = ImageView(host).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(palette.cardHigh)
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, kit.dpf(10f))
                    }
                }
            }
            row.addView(cover, LinearLayout.LayoutParams(kit.dp(50), kit.dp(50)).apply { marginEnd = kit.dp(12) })
            val texts = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
            val title = kit.text("", 15f, palette.text, OeaType.medium).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            val meta = kit.text("", 12f, palette.textSecondary).apply { maxLines = 1; setPadding(0, kit.dp(2), 0, 0) }
            texts.addView(title)
            texts.addView(meta)
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            val duration = kit.text("", 12f, palette.accent, OeaType.medium).apply { setPadding(kit.dp(8), 0, 0, 0) }
            row.addView(duration)
            return Holder(cover, title, meta, duration, row)
        }

        override fun getItemCount(): Int = currentAudioList().size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val list = currentAudioList()
            val item = list.getOrNull(position) ?: return
            holder.title.text = item.name.substringBeforeLast('.')
            holder.meta.text = "${item.album} • ${OeaMediaLibrary.formatSize(item.size)}"
            holder.duration.text = OeaMediaLibrary.formatDuration(item.durationMs)
            holder.row.contentDescription = "Audio ${item.name.substringBeforeLast('.')}, ${OeaMediaLibrary.formatDuration(item.durationMs)}. Double tap to play."
            holder.cover.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            OeaThumbnails.cancel(holder.cover)
            holder.cover.setImageDrawable(kit.icon(R.drawable.oic_music_note, palette.accent))
            holder.row.setOnClickListener { play(list, position) }
            holder.row.setOnLongClickListener {
                itemActions(item)
                true
            }
        }

        override fun onViewRecycled(holder: Holder) {
            OeaThumbnails.cancel(holder.cover)
            holder.cover.setImageDrawable(null)
        }
    }

    private inner class ContinueAdapter : RecyclerView.Adapter<ContinueAdapter.Holder>() {
        inner class Holder(val card: OeaAppKit.AlbumCard) : RecyclerView.ViewHolder(card.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = Holder(kit.albumCard(kit.dp(84)))

        override fun getItemCount(): Int = snapshot?.let { OeaVipStore.continueWatching(host, it.videos).size } ?: 0

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val built = snapshot ?: return
            val (item, at) = OeaVipStore.continueWatching(host, built.videos).getOrNull(position) ?: return
            holder.card.name.text = item.name.substringBeforeLast('.')
            holder.card.meta.text = OeaVipStore.watchedLabel(at, item.durationMs)
            holder.card.badge.text = OeaMediaLibrary.formatDuration(item.durationMs - at)
            OeaThumbnails.load(holder.card.cover, item.uri, kit.dp(220), true, 0, item.key)
            holder.card.root.isFocusable = true
            holder.card.root.contentDescription = "Continue ${item.name.substringBeforeLast('.')}, ${OeaVipStore.watchedLabel(at, item.durationMs)}. Double tap to resume."
            holder.card.cover.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            holder.card.root.setOnClickListener {
                play(OeaVipStore.continueWatching(host, built.videos).map { it.first }, position)
            }
            holder.card.root.setOnLongClickListener {
                itemActions(item)
                true
            }
        }

        override fun onViewRecycled(holder: Holder) {
            OeaThumbnails.cancel(holder.card.cover)
            holder.card.cover.setImageDrawable(null)
        }
    }

    companion object {
        private const val REQUEST_DELETE = 4320
        const val EXTRA_HANDLED = "oea.vip.view_handled"

        private val FILTER_TABS = listOf(
            "all" to "All",
            "continue" to "Continue",
            "favourites" to "Favourites",
            "recordings" to "Recordings",
            "downloads" to "Downloads",
            "large" to "Large"
        )
    }
}
