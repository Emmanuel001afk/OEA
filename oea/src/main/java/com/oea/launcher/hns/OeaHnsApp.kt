package com.oea.launcher.hns

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.VideoView
import com.oea.launcher.OeaSystemToolsActivity
import com.oea.launcher.R
import com.oea.launcher.applock.OeaAppLockPin
import com.oea.launcher.applock.OeaAppLockStore
import com.oea.launcher.applock.OeaVault
import com.oea.launcher.icons.OeaIconController
import com.oea.launcher.miniapps.OeaApk
import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.multitask.OeaFloatingWindows
import com.oea.launcher.multitask.OeaMultitaskTarget
import com.oea.launcher.pocket.PocketStore
import com.oea.launcher.pocket.supportsIsolatedPocketSurface
import com.oea.launcher.runtime.OeaRuntime
import com.oea.launcher.split.OeaSplitLauncher
import com.oea.launcher.ui.OeaAppKit
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaType
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipFile

/** H&S: genuine app Clones, a separate Pocket workspace, Multitask and Secret Vault. */
object OeaHnsApp {
    const val REQ_IMPORT_APK = 0x4841
    const val REQ_IMPORT_VAULT = 0x4842

    interface HostHooks {
        fun onResultHook(hook: (Int, Int, Intent?) -> Boolean)
        fun onResumeHook(hook: () -> Unit)
        fun onDestroyHook(hook: () -> Unit)
    }

    fun build(host: Activity, palette: OeaPalette, hooks: HostHooks, onBack: (() -> Unit)? = null): View {
        val kit = OeaAppKit(host, palette)
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "oea-hns-ui").apply { isDaemon = true } }
        var unlockedPin: String? = null
        var clonesGateUnlocked = false
        var activeMediaTempFile: File? = null
        var activeAudioPlayer: MediaPlayer? = null
        var vaultFilter = "all"
        var pendingApkSecret = false

        fun cleanupTempMedia() {
            runCatching { activeAudioPlayer?.stop() }
            runCatching { activeAudioPlayer?.release() }
            activeAudioPlayer = null
            activeMediaTempFile?.let { file -> runCatching { file.delete() } }
            activeMediaTempFile = null
        }
        fun toast(message: String) {
            android.widget.Toast.makeText(host, message, android.widget.Toast.LENGTH_LONG).show()
        }

        lateinit var activeShell: OeaAppKit.AppShell
        lateinit var renderActive: () -> Unit
        renderActive = {
            cleanupTempMedia()
            val body = activeShell.body
            body.removeAllViews()
            when (activeShell.nav?.selected ?: "clones") {
                "pocket" -> {
                    activeShell.bar.setSubtitle(
                        if (supportsIsolatedPocketSurface()) "Isolated Pocket apps for Float & Split"
                        else "Compatibility Pocket apps · Android 8–12L"
                    )
                    if (OeaHnsStore.lockClonesTab(host) && OeaAppLockStore.hasPin(host) && !clonesGateUnlocked) {
                        renderPinPromptCard(host, kit, body, "Pocket Locked", "Enter your H&S PIN to open Pocket.",
                            onSuccess = { typed -> clonesGateUnlocked = true; unlockedPin = typed; renderActive() },
                            onSetupDone = { typed -> clonesGateUnlocked = true; unlockedPin = typed; renderActive() })
                    } else renderPocketTab(host, kit, body, worker, ::toast, renderActive)
                }
                "multitask" -> {
                    activeShell.bar.setSubtitle("Original apps in Pocket Float & Split")
                    renderMultitaskTab(host, kit, body, worker, ::toast, renderActive)
                }
                "secret" -> {
                    activeShell.bar.setSubtitle(if (unlockedPin != null) "Encrypted vault unlocked" else "PIN-locked private area")
                    renderSecretTab(host, kit, body, worker, unlockedPin, vaultFilter,
                        onChangeFilter = { vaultFilter = it; renderActive() },
                        onUnlocked = { pin -> unlockedPin = pin; clonesGateUnlocked = true; renderActive() },
                        onLockNow = { unlockedPin = null; renderActive() },
                        onTempMediaCreated = { file, player -> activeMediaTempFile = file; activeAudioPlayer = player },
                        onAddSecretClone = {
                            pendingApkSecret = true
                            OeaOriginalAppPicker.show(host, kit, worker, OeaAppPickPurpose.CLONE,
                                onPickApk = { pendingApkSecret = true; launchApkDocumentPicker(host, ::toast) }
                            ) { app -> createAndInstallClone(host, kit, app, secret = true, onDone = renderActive, onToast = ::toast) }
                        }, onToast = ::toast, onReload = renderActive)
                }
                else -> {
                    activeShell.bar.setSubtitle("Independent installed app copies")
                    if (OeaHnsStore.lockClonesTab(host) && OeaAppLockStore.hasPin(host) && !clonesGateUnlocked) {
                        renderPinPromptCard(host, kit, body, "Clones Locked", "Enter your H&S PIN to manage real clones.",
                            onSuccess = { typed -> clonesGateUnlocked = true; unlockedPin = typed; renderActive() },
                            onSetupDone = { typed -> clonesGateUnlocked = true; unlockedPin = typed; renderActive() })
                    } else renderClonesTab(host, kit, body, worker,
                        onAddClone = {
                            pendingApkSecret = false
                            OeaOriginalAppPicker.show(host, kit, worker, OeaAppPickPurpose.CLONE,
                                onPickApk = { pendingApkSecret = false; launchApkDocumentPicker(host, ::toast) }
                            ) { app -> createAndInstallClone(host, kit, app, secret = false, onDone = renderActive, onToast = ::toast) }
                        }, onToast = ::toast, onReload = renderActive)
                }
            }
        }

        activeShell = kit.appShell(
            title = "H&S", subtitle = "Independent installed app copies",
            navItems = listOf(
                OeaAppKit.NavItem("clones", "Clones", R.drawable.oic_layers),
                OeaAppKit.NavItem("pocket", "Pocket", R.drawable.oic_grid_view),
                OeaAppKit.NavItem("multitask", "Multitask", R.drawable.oic_select_window),
                OeaAppKit.NavItem("secret", "Secret", R.drawable.oic_lock)
            ), initialNav = "clones", onBack = onBack, onNav = { renderActive() }
        )
        activeShell.bar.actions.addView(
            kit.circleIconButton(R.drawable.oic_tune, "Settings for this H&S tab", palette.card, palette.text) {
                showTabSettings(host, kit, activeShell.nav?.selected ?: "clones", ::toast, renderActive)
            }, LinearLayout.LayoutParams(kit.dp(42), kit.dp(42))
        )

        hooks.onResultHook { request, result, data ->
            when (request) {
                REQ_IMPORT_APK -> {
                    val uri = data?.data
                    if (result == Activity.RESULT_OK && uri != null) {
                        importApkFileIntoClone(host, worker, uri, pendingApkSecret, ::toast, renderActive)
                    }
                    true
                }
                REQ_IMPORT_VAULT -> {
                    val pin = unlockedPin
                    if (result == Activity.RESULT_OK && data != null && pin != null) {
                        val uris = extractPickedUris(data)
                        if (uris.isNotEmpty()) importFilesIntoVault(host, worker, uris, pin, ::toast, renderActive)
                    }
                    true
                }
                else -> false
            }
        }
        hooks.onResumeHook { renderActive() }
        hooks.onDestroyHook { cleanupTempMedia(); runCatching { worker.shutdownNow() } }
        renderActive()
        return activeShell.root
    }

    /**
     * One clone, from a row to an installed package.
     *
     * The trial runs first because the remaining question about a clone is not
     * whether OEA can build it — it can — but whether the app will keep running
     * under a re-signed identity, and that is the app's decision. The trial
     * answers the launch half of it in about a second of real work; the user
     * confirms, and only then is anything built or installed. Skipping it is one
     * tap, so nothing is taken away.
     */
    private fun createAndInstallClone(
        host: Activity, kit: OeaAppKit, app: OeaAppInfo, secret: Boolean,
        onDone: () -> Unit, onToast: (String) -> Unit
    ) {
        val hint = OeaCloneSelfTest.label(app.packageName)
        fun build() {
            val created = OeaHnsStore.createClone(host, app.packageName, app.className, app.label, secret = secret)
            onToast("Preparing ${created.displayLabel} as its own Android package…")
            onDone()
            OeaHnsCloneInstall.request(host, created)
        }
        if (hint.isNotBlank()) {
            // Some apps refuse a re-signed package outright. Saying so with the
            // trial's own evidence is better than an install that closes.
            kit.confirm(
                "Before cloning ${app.label}",
                "$hint\n\nDo you want the launch trial first? It starts the original app in Pocket " +
                    "with its real signature and installs nothing.",
                "Run the trial"
            ) {
                OeaCloneSelfTest.show(host, kit, app.packageName, app.label)
            }
            return
        }
        build()
    }

    // ==================================================================== Clones

    private fun renderClonesTab(
        host: Activity, kit: OeaAppKit, body: LinearLayout, worker: java.util.concurrent.ExecutorService,
        onAddClone: () -> Unit, onToast: (String) -> Unit, onReload: () -> Unit
    ) {
        val clones = OeaHnsStore.sorted(host, OeaHnsStore.list(host).filterNot { it.secret })
            .map { OeaHnsCloneInstall.reconcile(host, it) }
        kit.banner(body, R.drawable.oic_layers, "Real App Clones",
            "Every installed clone has its own Android package, signature, process and app data. " +
                "Clones open directly as standalone apps. Pocket, Float and Split are managed separately.",
            OeaKit.Tone.INFO)
        val actions = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(kit.primaryButton("+ Clone App", R.drawable.oic_add) { onAddClone() },
            LinearLayout.LayoutParams(0, kit.dp(48), 1f).apply { marginEnd = kit.dp(8) })
        actions.addView(kit.tonalButton("Import .APK") { launchApkDocumentPicker(host, onToast) },
            LinearLayout.LayoutParams(0, kit.dp(48), 1f))
        body.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(10) })

        if (clones.isEmpty()) {
            kit.note(body, "No real clones yet. Choose + Clone App and pick from every original launchable app " +
                "on this phone—including WhatsApp. Selecting the same app again creates another independent package.")
            return
        }
        kit.sectionTitle(body, "Installed & pending clones (${clones.size} · ${clones.count { it.homePinned }} on Home)")
        val group = kit.group(body)
        clones.forEach { clone -> group.addView(realCloneRow(host, kit, clone, onToast, onReload)) }
    }

    private fun realCloneRow(
        host: Activity, kit: OeaAppKit, clone: OeaHnsStore.CloneRecord,
        onToast: (String) -> Unit, onReload: () -> Unit
    ): View {
        val location = when {
            clone.secret -> "Secret Vault"
            clone.homePinned && OeaHnsStore.visibleInDrawer(host, clone) -> "Home + OEA drawer"
            clone.homePinned -> "OEA Home"
            OeaHnsStore.visibleInDrawer(host, clone) -> "OEA drawer"
            else -> "H&S only"
        }
        val state = if (clone.installed) "Installed · $location" else "Installation required · tap to continue"
        val row = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(12), kit.dp(10), kit.dp(8), kit.dp(10))
            background = kit.ripple(null, 12)
            isClickable = true
            setOnClickListener { OeaHnsCloneLauncher.open(host, clone) }
        }
        row.addView(appIcon(host, kit, clone.sourcePackage, clone.sourceClass, 42),
            LinearLayout.LayoutParams(kit.dp(42), kit.dp(42)).apply { marginEnd = kit.dp(11) })
        val labels = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(kit.text(clone.displayLabel, 14.5f, kit.palette.text, OeaType.medium).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        })
        labels.addView(kit.text(state, 11.5f, kit.palette.textSecondary).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        })
        labels.addView(kit.text(clone.installedPackage.ifBlank { "Package assigned during build" }, 10.5f, kit.palette.textSecondary).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(kit.circleIconButton(
            if (clone.installed) R.drawable.oic_open_in_new else R.drawable.oic_file_download,
            if (clone.installed) "Open ${clone.displayLabel}" else "Install ${clone.displayLabel}",
            kit.palette.cardHigh, kit.palette.text
        ) { OeaHnsCloneLauncher.open(host, clone) }, LinearLayout.LayoutParams(kit.dp(36), kit.dp(36)).apply { marginEnd = kit.dp(5) })
        row.addView(kit.circleIconButton(R.drawable.oic_more_vert, "Clone settings", kit.palette.cardHigh, kit.palette.text) {
            showCloneOptionsSheet(host, kit, clone, onToast, onReload)
        }, LinearLayout.LayoutParams(kit.dp(36), kit.dp(36)))
        return row
    }

    private fun showCloneOptionsSheet(
        host: Activity, kit: OeaAppKit, original: OeaHnsStore.CloneRecord,
        onToast: (String) -> Unit, onReload: () -> Unit
    ) {
        val clone = OeaHnsCloneInstall.reconcile(host, original)
        kit.sheet(clone.displayLabel, "Real clone · " + clone.installedPackage.ifBlank { "not installed yet" }) { panel, dialog ->
            val group = kit.group(panel)
            kit.row(group, if (clone.installed) R.drawable.oic_open_in_new else R.drawable.oic_check_circle_fill,
                if (clone.installed) "Open installed clone" else "Finish installing this clone",
                if (clone.installed) "Launches ${clone.installedPackage} directly in its own task"
                else "Patch, sign and install its independent Android package") {
                dialog.dismiss(); OeaHnsCloneLauncher.open(host, clone)
            }
            OeaHnsCloneLauncher.companionHint(clone.sourcePackage)?.let { kit.note(panel, it) }
            OeaHnsCloneLauncher.signInNote(clone.sourcePackage)?.let { kit.note(panel, it) }

            if (clone.installed && !clone.secret) {
                kit.row(group, R.drawable.oic_home,
                    if (clone.homePinned) "Remove from OEA Home" else "Add to OEA Home",
                    if (clone.homePinned) "Removes the actual Home tile; keeps the clone installed"
                    else "Places a working shortcut in the first free OEA Home cell") {
                    val next = !clone.homePinned
                    val changed = OeaRuntime.engine(host).setCloneHomePinned(clone.id, next)
                    onToast(if (changed) {
                        if (next) "Added ${clone.displayLabel} to OEA Home." else "Removed ${clone.displayLabel} from OEA Home."
                    } else "OEA Home is full. Free a space and try again.")
                    dialog.dismiss(); onReload()
                }
                kit.switchRow(group, R.drawable.oic_apps, "Show in OEA app drawer",
                    if (OeaHnsStore.showClonesInDrawer(host)) "Per-clone choice within the shared Clone drawer setting"
                    else "The shared ‘Show clones in drawer’ switch is currently off",
                    clone.showInLauncher) { checked ->
                    OeaHnsStore.update(host, clone.copy(showInLauncher = checked))
                    onReload()
                }
            }
            kit.row(group, R.drawable.oic_shield, "Will this app work as a clone?",
                "Starts the original APK in Pocket with its real signature; nothing is installed") {
                dialog.dismiss()
                OeaCloneSelfTest.show(host, kit, clone.sourcePackage, clone.label)
            }
            kit.row(group, R.drawable.oic_edit, "Rename clone", "Custom names are kept when shared numbering changes") {
                dialog.dismiss()
                kit.prompt("Rename Clone", "Shown in H&S, OEA Home and the drawer", "Clone name",
                    initial = clone.displayLabel) { typed ->
                    val clean = typed.trim()
                    if (clean.isEmpty()) return@prompt "Enter a name."
                    OeaHnsStore.update(host, clone.copy(customLabel = clean, automaticLabel = false))
                    onReload(); null
                }
            }
            kit.row(group, R.drawable.oic_add, "Create another clone of ${clone.label}",
                "A different record ID and Android package—never an overwrite of this clone") {
                dialog.dismiss()
                val extra = OeaHnsStore.createClone(host, clone.sourcePackage, clone.sourceClass, clone.label,
                    secret = clone.secret, importedApkPath = clone.importedApkPath)
                onReload(); OeaHnsCloneInstall.request(host, extra)
            }
            if (clone.installed) {
                kit.row(group, R.drawable.oic_refresh, "Update / repair from ${clone.label}",
                    "Rebuilds all current source splits into this same package; app data survives when the signing key matches") {
                    dialog.dismiss(); OeaHnsCloneInstall.request(host, clone, forceRebuild = true)
                }
            }
            kit.row(group, R.drawable.oic_lock,
                if (clone.secret) "Move out of Secret Vault" else "Move into Secret Vault",
                if (clone.secret) "Restores normal Clone management and launcher category"
                else "Hides behind the H&S PIN and rebuilds with an OEA-only launch category") {
                dialog.dismiss()
                val movingIn = !clone.secret
                if (movingIn && !OeaAppLockStore.hasPin(host)) {
                    promptCreateNewPin(host, kit) { moveCloneSecret(host, clone, true, onToast, onReload) }
                } else moveCloneSecret(host, clone, movingIn, onToast, onReload)
            }
            kit.row(group, R.drawable.oic_delete, "Delete clone & uninstall its package",
                "Removes only ${clone.installedPackage.ifBlank { "this pending clone" }}; the original app and other clones stay") {
                dialog.dismiss()
                kit.confirm("Delete ${clone.displayLabel}?", "This uninstalls this clone's Android package and its app data. " +
                    "Your original app, Pocket accounts and other clones are not changed.", "Delete clone", destructive = true) {
                    OeaHnsStore.delete(host, clone.id); onReload()
                }
            }
        }
    }

    private fun moveCloneSecret(
        host: Activity, clone: OeaHnsStore.CloneRecord, secret: Boolean,
        onToast: (String) -> Unit, onReload: () -> Unit
    ) {
        if (secret && clone.homePinned) OeaRuntime.engine(host).setCloneHomePinned(clone.id, false)
        val updated = clone.copy(secret = secret, homePinned = false,
            showInLauncher = if (secret) false else OeaHnsStore.showClonesInDrawer(host))
        OeaHnsStore.update(host, updated)
        onReload()
        if (updated.installed) {
            onToast(if (secret) "Rebuilding with a Secret-only launcher category…" else "Restoring the normal launcher category…")
            OeaHnsCloneInstall.request(host, updated, forceRebuild = true)
        }
    }

    // ==================================================================== Pocket

    private fun renderPocketTab(
        host: Activity, kit: OeaAppKit, body: LinearLayout, worker: java.util.concurrent.ExecutorService,
        onToast: (String) -> Unit, onReload: () -> Unit
    ) {
        val all = PocketStore.list(host).sortedByDescending { it.lastOpenedAt }
        val rendererNote = if (supportsIsolatedPocketSurface()) {
            " On this Android version, each Pocket UI runs in its own disposable process."
        } else {
            " Compatibility mode on Android 8–12L shares OEA's UI process: account data is separate, " +
                "but native crashes are not process-isolated."
        }
        kit.banner(body, R.drawable.oic_grid_view, "Pocket · Virtual Apps Inside OEA",
            "Pocket runs original signed APKs inside OEA with isolated account data. Nothing here is a patched " +
                "clone or an Android-installed copy. One Pocket per original app." + rendererNote,
            OeaKit.Tone.INFO)
        body.addView(kit.primaryButton("+ Add Original App to Pocket", R.drawable.oic_add) {
            OeaOriginalAppPicker.show(host, kit, worker, OeaAppPickPurpose.POCKET) { app ->
                val existing = PocketStore.forPackage(host, app.packageName)
                val record = existing ?: PocketStore.ensure(host, app.packageName, app.className, app.label)
                onToast(if (existing != null) "${app.label} is already in Pocket." else "${app.label} added to Pocket.")
                onReload()
                OeaHnsHostActivity.open(host, OeaMultitaskTarget.fromPocket(record).id)
            }
        }, LinearLayout.LayoutParams(-1, kit.dp(46)).apply { bottomMargin = kit.dp(8) })
        if (all.isEmpty()) {
            kit.note(body, "Pocket is empty. Add any original phone app here, or choose Float/Split from an original app.")
            return
        }
        val search = kit.field("Search Pocket apps…", "")
        body.addView(search, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(6) })
        val grid = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        body.addView(grid, LinearLayout.LayoutParams(-1, -2))
        fun draw(query: String) {
            grid.removeAllViews()
            val matches = all.filter {
                val q = query.trim()
                q.isEmpty() || it.displayLabel.contains(q, true) || it.sourcePackage.contains(q, true)
            }
            matches.chunked(2).forEach { pair ->
                val line = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEachIndexed { index, record ->
                    line.addView(pocketCard(host, kit, record, onToast, onReload),
                        LinearLayout.LayoutParams(0, -2, 1f).apply {
                            if (index == 0 && pair.size == 2) marginEnd = kit.dp(5)
                            if (index == 1) marginStart = kit.dp(5)
                            bottomMargin = kit.dp(10)
                        })
                }
                if (pair.size == 1) line.addView(View(host), LinearLayout.LayoutParams(0, 1, 1f))
                grid.addView(line)
            }
            if (matches.isEmpty()) kit.note(grid, "No Pocket apps match this search.")
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = draw(s?.toString().orEmpty())
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        draw("")
    }

    private fun pocketCard(
        host: Activity, kit: OeaAppKit, record: PocketStore.PocketRecord,
        onToast: (String) -> Unit, onReload: () -> Unit
    ): View {
        val target = OeaMultitaskTarget.fromPocket(record)
        val card = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(kit.dp(12), kit.dp(14), kit.dp(12), kit.dp(10))
            background = kit.rounded(kit.palette.card, 18, kit.palette.stroke, 1)
            setOnClickListener { OeaHnsHostActivity.open(host, target.id) }
        }
        card.addView(appIcon(host, kit, record.sourcePackage, record.sourceClass, 50),
            LinearLayout.LayoutParams(kit.dp(50), kit.dp(50)).apply { bottomMargin = kit.dp(8) })
        card.addView(kit.text(record.displayLabel, 14f, kit.palette.text, OeaType.medium).apply {
            gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        })
        val engineBadge = if (supportsIsolatedPocketSurface()) "Isolated UI Pocket" else "Compatibility Pocket"
        card.addView(kit.text(engineBadge, 11f, kit.palette.textSecondary).apply {
            gravity = Gravity.CENTER; setPadding(0, kit.dp(2), 0, kit.dp(8))
        })
        card.addView(kit.primaryButton("Open Pocket") { OeaHnsHostActivity.open(host, target.id) },
            LinearLayout.LayoutParams(-1, kit.dp(40)))
        val actions = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, kit.dp(8), 0, 0)
        }
        actions.addView(kit.circleIconButton(R.drawable.oic_select_window, "Float ${record.displayLabel}", kit.palette.cardHigh, kit.palette.text) {
            launchPocketFloat(host, kit, target, onToast, onReload)
        }, LinearLayout.LayoutParams(kit.dp(40), kit.dp(40)).apply { marginEnd = kit.dp(8) })
        actions.addView(kit.circleIconButton(R.drawable.oic_more_vert, "Pocket options", kit.palette.cardHigh, kit.palette.text) {
            showPocketOptions(host, kit, record, onToast, onReload)
        }, LinearLayout.LayoutParams(kit.dp(40), kit.dp(40)))
        card.addView(actions)
        return card
    }

    private fun showPocketOptions(
        host: Activity, kit: OeaAppKit, record: PocketStore.PocketRecord,
        onToast: (String) -> Unit, onReload: () -> Unit
    ) {
        val target = OeaMultitaskTarget.fromPocket(record)
        kit.sheet(record.displayLabel, "Pocket · ${record.sourcePackage}") { panel, dialog ->
            val group = kit.group(panel)
            kit.row(group, R.drawable.oic_open_in_full, "Open Pocket full screen", "Runs the original signed APK inside OEA") {
                dialog.dismiss(); OeaHnsHostActivity.open(host, target.id)
            }
            kit.row(group, R.drawable.oic_select_window, "Float this Pocket", "Draggable window above other apps") {
                dialog.dismiss(); launchPocketFloat(host, kit, target, onToast, onReload)
            }
            kit.row(group, R.drawable.oic_edit, "Rename Pocket entry", "A display name inside Pocket only") {
                dialog.dismiss()
                kit.prompt("Rename Pocket entry", record.sourcePackage, "Pocket name", initial = record.displayLabel) { typed ->
                    if (typed.isBlank()) return@prompt "Enter a name."
                    PocketStore.update(host, record.copy(customLabel = typed.trim())); onReload(); null
                }
            }
            kit.row(group, R.drawable.oic_refresh, "Reset Pocket data & sign out", "Clears this Pocket account only; original and real clones stay untouched") {
                dialog.dismiss()
                kit.confirm("Reset ${record.displayLabel}?", "Erase this Pocket's isolated account, preferences and files?", "Reset Pocket", destructive = true) {
                    onToast("Closing ${record.displayLabel} and clearing its Pocket data…")
                    PocketStore.resetData(host, record.id) { _, message -> onToast(message); onReload() }
                }
            }
            kit.row(group, R.drawable.oic_delete, "Remove from Pocket", "Deletes this Pocket account; never uninstalls an app") {
                dialog.dismiss()
                kit.confirm("Remove ${record.displayLabel}?", "Remove this Pocket entry and its isolated data?", "Remove", destructive = true) {
                    onToast("Closing and removing ${record.displayLabel}…")
                    PocketStore.delete(host, record.id) { _, message -> onToast(message); onReload() }
                }
            }
        }
    }

    private fun launchPocketFloat(
        host: Activity, kit: OeaAppKit, target: OeaMultitaskTarget,
        onToast: (String) -> Unit, onReload: () -> Unit
    ) {
        val result = OeaFloatingWindows.launchTarget(host, target)
        if (!result.success && !OeaHnsFloatManager.canDrawFloating(host)) {
            kit.confirm("Allow Display over other apps", "Grant this once so Pocket windows can stay above other apps.", "Grant") {
                OeaHnsFloatManager.openOverlayPermissionSetup(host)
            }
        } else if (!result.success) kit.confirm("Could not float ${target.displayLabel}", result.message, "OK") { }
        else onToast(result.message)
        onReload()
    }

    // ==================================================================== Multitask

    private fun renderMultitaskTab(
        host: Activity, kit: OeaAppKit, body: LinearLayout, worker: java.util.concurrent.ExecutorService,
        onToast: (String) -> Unit, onReload: () -> Unit
    ) {
        val canFloat = OeaHnsFloatManager.canDrawFloating(host)
        val active = OeaHnsFloatManager.activeSessions()
        kit.banner(body, if (canFloat) R.drawable.oic_check_circle_fill else R.drawable.oic_warning_fill,
            if (canFloat) "Pocket Multitasking Ready" else "One-Time Floating Window Setup",
            "Choose from every original launchable app. Phone apps run as Pocket instances; OEA tools use their " +
                "native Views. Real clones are standalone apps and are never substituted here.",
            if (canFloat) OeaKit.Tone.SUCCESS else OeaKit.Tone.WARNING)
        if (!canFloat) {
            val setup = kit.group(body)
            if (!OeaHnsFloatManager.overlayGranted(host)) kit.row(setup, R.drawable.oic_layers, "Allow Display over other apps", "Needed only for floating windows") {
                OeaHnsFloatManager.openOverlayPermissionSetup(host)
            }
            if (!OeaHnsFloatManager.floatServiceBound()) kit.row(setup, R.drawable.oic_accessibility_new, "Or enable OEA Floating Window", "Accessibility overlay alternative") {
                OeaFloatingWindows.openSetup(host)
            }
        }
        val buttons = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(kit.primaryButton("Float an App", R.drawable.oic_select_window) {
            OeaOriginalAppPicker.show(host, kit, worker, OeaAppPickPurpose.MULTITASK) { app ->
                val result = OeaFloatingWindows.launchInOea(host, app)
                onToast(result.message); onReload()
            }
        }, LinearLayout.LayoutParams(0, kit.dp(48), 1f).apply { marginEnd = kit.dp(6) })
        buttons.addView(kit.tonalButton("Split Two Apps", R.drawable.oic_splitscreen) {
            OeaOriginalAppPicker.show(host, kit, worker, OeaAppPickPurpose.MULTITASK) { firstApp ->
                val first = OeaFloatingWindows.resolveTarget(host, firstApp)
                if (first == null) {
                    onToast(OeaFloatingWindows.unavailableReason(host, firstApp))
                    return@show
                }
                OeaOriginalAppPicker.show(host, kit, worker, OeaAppPickPurpose.MULTITASK) { secondApp ->
                    val second = OeaFloatingWindows.resolveTarget(host, secondApp)
                    if (second == null) {
                        onToast(OeaFloatingWindows.unavailableReason(host, secondApp))
                        return@show
                    }
                    onToast(OeaSplitLauncher.launchTargets(host, first, second).message)
                }
            }
        }, LinearLayout.LayoutParams(0, kit.dp(48), 1f).apply { marginStart = kit.dp(6) })
        body.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(10) })

        if (active.isNotEmpty()) {
            kit.sectionTitle(body, "Active floating windows (${active.size}/${OeaHnsFloatManager.MAX_WINDOWS})")
            val group = kit.group(body)
            active.forEach { session ->
                val target = session.target
                kit.row(group, R.drawable.oic_select_window, target.displayLabel,
                    (if (target.pocket) "Pocket" else "OEA native") + if (session.minimised) " · Bubble" else " · Floating") {
                    kit.choose(target.displayLabel, null,
                        listOf(if (session.minimised) "Restore window" else "Shrink to bubble", "Close window"), 0) { choice ->
                        if (choice == 0) {
                            if (session.minimised) OeaHnsFloatManager.restoreSession(session) else OeaHnsFloatManager.minimiseSession(session)
                        } else OeaHnsFloatManager.closeSession(host, session)
                        onReload()
                    }
                }
            }
            body.addView(kit.tonalButton("Close all floating windows") { OeaHnsFloatManager.closeAll(host); onReload() },
                LinearLayout.LayoutParams(-1, kit.dp(44)).apply { topMargin = kit.dp(8) })
        }
    }

    // ==================================================================== Shared settings / Secret

    private fun showTabSettings(
        host: Activity, kit: OeaAppKit, tab: String, onToast: (String) -> Unit, onReload: () -> Unit
    ) {
        if (tab == "multitask") {
            OeaSystemToolsActivity.openSection(host, OeaSystemToolsActivity.SECTION_MULTITASKING); return
        }
        if (tab == "pocket") {
            kit.sheet("Pocket Settings", "Applies only to Pocket's embedded apps") { panel, dialog ->
                val group = kit.group(panel)
                kit.row(group, R.drawable.oic_select_window, "Close all floating windows", "Pocket accounts and data remain saved") {
                    OeaHnsFloatManager.closeAll(host); dialog.dismiss(); onReload()
                }
                kit.row(group, R.drawable.oic_shield, "Pocket startup diagnostics", "Settings › Stability keeps contained Pocket incidents") {
                    dialog.dismiss(); OeaSystemToolsActivity.openSection(host, "stability")
                }
                kit.row(group, R.drawable.oic_lock, "H&S PIN & privacy", "Controls the shared PIN gate for H&S tabs and Secret Vault") {
                    dialog.dismiss(); OeaSystemToolsActivity.openSection(host, OeaSystemToolsActivity.SECTION_PRIVACY)
                }
                kit.row(group, R.drawable.oic_refresh, "Reset every Pocket account", "Signs out and clears all Pocket data; originals and real clones stay untouched") {
                    dialog.dismiss()
                    kit.confirm("Reset all Pocket apps?", "This cannot be undone. Every Pocket account will be signed out.", "Reset all", destructive = true) {
                        onToast("Closing Pocket apps and clearing every account…")
                        PocketStore.resetAll(host) { _, message -> onToast(message); onReload() }
                    }
                }
            }
            return
        }
        kit.sheet("General Clone Settings", "Shared defaults, Home, drawer, naming, order and repair") { panel, dialog ->
            val appearance = kit.group(panel)
            kit.switchRow(appearance, R.drawable.oic_apps, "Badge cloned app icons", "Two-square corner mark on every real clone icon", OeaHnsStore.badgeClones(host)) { checked ->
                OeaHnsStore.setBadgeClones(host, checked); OeaIconController.shared(host).invalidate()
            }
            kit.switchRow(appearance, R.drawable.oic_grid_view, "Show clones in OEA app drawer", "Master switch for all non-secret clones; Home tiles are independent", OeaHnsStore.showClonesInDrawer(host)) { checked ->
                OeaHnsStore.setShowClonesInDrawer(host, checked); onReload()
            }
            kit.switchRow(appearance, R.drawable.oic_home, "Auto-add new clones to OEA Home", "Places each clone after Android finishes installing it", OeaHnsStore.autoAddToHome(host)) { checked ->
                OeaHnsStore.setAutoAddToHome(host, checked)
            }
            val naming = OeaHnsStore.cloneNaming(host)
            kit.row(appearance, R.drawable.oic_edit, "Clone naming & numbering",
                if (naming == OeaHnsStore.CloneNaming.HASH) "WhatsApp #1, WhatsApp #2…" else "WhatsApp (Clone 1), WhatsApp (Clone 2)…") {
                kit.choose("Shared clone naming", "Auto-labelled clones update; custom names are preserved",
                    listOf("App name #1", "App name (Clone 1)"), if (naming == OeaHnsStore.CloneNaming.HASH) 0 else 1) { choice ->
                    OeaHnsStore.setCloneNaming(host, if (choice == 0) OeaHnsStore.CloneNaming.HASH else OeaHnsStore.CloneNaming.BRACKETS)
                    dialog.dismiss(); onReload()
                }
            }
            val sort = OeaHnsStore.cloneSort(host)
            kit.row(appearance, R.drawable.oic_sort_by_alpha, "Clone list order", when (sort) {
                OeaHnsStore.CloneSort.NAME -> "Name (A–Z)"; OeaHnsStore.CloneSort.RECENT -> "Recently opened"; OeaHnsStore.CloneSort.CREATED -> "Newest created"
            }) {
                kit.choose("Sort all clones", null, listOf("Name (A–Z)", "Recently opened", "Newest created"), sort.ordinal) { choice ->
                    OeaHnsStore.setCloneSort(host, OeaHnsStore.CloneSort.entries[choice]); dialog.dismiss(); onReload()
                }
            }
            kit.sectionTitle(panel, "Home & maintenance")
            val actions = kit.group(panel)
            kit.row(actions, R.drawable.oic_home, "Add all installed clones to Home", "Uses real free Home cells; skips Secret clones and existing tiles") {
                val count = OeaRuntime.engine(host).addAllClonesToHome()
                onToast(if (count == 0) "Every installable clone is already on Home, or Home is full." else "Added $count clone(s) to OEA Home.")
                dialog.dismiss(); onReload()
            }
            kit.row(actions, R.drawable.oic_refresh, "Update & repair all clones", "Rebuilds every clone from its current source APK/splits with one confirmation per Android install") {
                val records = OeaHnsStore.list(host)
                if (records.isEmpty()) { onToast("There are no clones to repair."); return@row }
                dialog.dismiss()
                kit.confirm("Update & repair ${records.size} clone(s)?", "OEA rebuilds each package in sequence. Android asks you to confirm each install. Existing data is kept when the signing key matches.", "Start repair") {
                    OeaHnsCloneInstall.requestAll(host, records)
                }
            }
            kit.sectionTitle(panel, "H&S privacy")
            val privacy = kit.group(panel)
            kit.switchRow(privacy, R.drawable.oic_lock, "Require H&S PIN on entry", "Applies when opening protected H&S tabs", OeaHnsStore.lockClonesTab(host)) { checked ->
                if (checked && !OeaAppLockStore.hasPin(host)) {
                    dialog.dismiss(); promptCreateNewPin(host, kit) { OeaHnsStore.setLockClonesTab(host, true); onReload() }
                } else OeaHnsStore.setLockClonesTab(host, checked)
            }
            kit.row(privacy, R.drawable.oic_shield, "Manage H&S / Vault PIN", "PIN, App Lock and Secret Vault privacy") {
                dialog.dismiss(); OeaSystemToolsActivity.openSection(host, OeaSystemToolsActivity.SECTION_PRIVACY)
            }
        }
    }

    private fun renderSecretTab(
        host: Activity, kit: OeaAppKit, body: LinearLayout, worker: java.util.concurrent.ExecutorService,
        unlockedPin: String?, vaultFilter: String, onChangeFilter: (String) -> Unit,
        onUnlocked: (String) -> Unit, onLockNow: () -> Unit,
        onTempMediaCreated: (File?, MediaPlayer?) -> Unit, onAddSecretClone: () -> Unit,
        onToast: (String) -> Unit, onReload: () -> Unit
    ) {
        if (unlockedPin == null) {
            renderPinPromptCard(host, kit, body, "Secret Vault",
                "Files and real Secret clones are protected behind your H&S PIN.", onUnlocked, onUnlocked)
            return
        }
        val allFiles = OeaVault.items(host)
        val secretClones = OeaHnsStore.sorted(host, OeaHnsStore.list(host).filter { it.secret })
            .map { OeaHnsCloneInstall.reconcile(host, it) }
        val top = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(kit.primaryButton("+ Hide Files / Media", R.drawable.oic_folder) { launchVaultPicker(host, onToast) },
            LinearLayout.LayoutParams(0, kit.dp(46), 1f).apply { marginEnd = kit.dp(8) })
        top.addView(kit.tonalButton("Lock Now") { onLockNow() }, LinearLayout.LayoutParams(-2, kit.dp(46)))
        body.addView(top, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(4) })
        val chips = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, kit.dp(10), 0, kit.dp(6)) }
        listOf("all" to "All (${allFiles.size + secretClones.size})", "photos" to "Photos", "videos" to "Videos",
            "docs" to "Documents", "clones" to "Secret Clones (${secretClones.size})").forEachIndexed { index, (key, label) ->
            chips.addView(kit.chip(label, vaultFilter == key) { onChangeFilter(key) },
                LinearLayout.LayoutParams(-2, kit.dp(36)).apply { if (index > 0) marginStart = kit.dp(6) })
        }
        body.addView(HorizontalScrollView(host).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
        if (vaultFilter == "all" || vaultFilter == "clones") {
            kit.sectionTitle(body, "Secret Real Clones (${secretClones.size})")
            if (secretClones.isEmpty()) kit.note(body, "No Secret clones yet. They use OEA-only launch categories and never appear on OEA Home.")
            else {
                val group = kit.group(body)
                secretClones.forEach { group.addView(realCloneRow(host, kit, it, onToast, onReload)) }
            }
            body.addView(kit.tonalButton("+ Add Secret Clone") { onAddSecretClone() },
                LinearLayout.LayoutParams(-1, kit.dp(44)).apply { topMargin = kit.dp(8) })
        }
        if (vaultFilter != "clones") {
            val files = when (vaultFilter) {
                "photos" -> allFiles.filter { it.image }; "videos" -> allFiles.filter { it.video }
                "docs" -> allFiles.filter { !it.image && !it.video }; else -> allFiles
            }
            kit.sectionTitle(body, "Encrypted Vault Files (${files.size} · ${formatSize(OeaVault.totalBytes(host))})")
            if (files.isEmpty()) kit.note(body, "No encrypted files in this category.")
            else {
                val group = kit.group(body)
                files.forEach { item ->
                    val icon = when { item.image -> R.drawable.oic_photo_library; item.video -> R.drawable.oic_play_arrow; item.audio -> R.drawable.oic_music_note; else -> R.drawable.oic_folder }
                    val type = when { item.image -> "Photo"; item.video -> "Video"; item.audio -> "Audio"; else -> "Document" }
                    kit.row(group, icon, item.name, "$type · ${formatSize(item.originalBytes)} · ${formatDate(item.addedAt)}") {
                        showVaultItemSheet(host, kit, body, worker, item, unlockedPin, onTempMediaCreated, onToast, onReload)
                    }
                }
            }
        }
    }

    private fun appIcon(host: Activity, kit: OeaAppKit, pkg: String, cls: String, sizeDp: Int): ImageView =
        ImageView(host).apply {
            val icons = OeaIconController.shared(host.applicationContext)
            val component = cls.ifBlank { null }
            val cached = icons.peek(pkg, component)
            if (cached != null) setImageDrawable(cached) else {
                setImageDrawable(icons.placeholder())
                icons.request(pkg, component) { ready -> post { setImageDrawable(ready) } }
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(kit.dp(sizeDp), kit.dp(sizeDp))
        }

    // ==================================================================== APK import

    private fun launchApkDocumentPicker(host: Activity, onToast: (String) -> Unit) {
        runCatching {
            host.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*"))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, REQ_IMPORT_APK)
        }.onFailure { onToast("Document picker is unavailable on this device.") }
    }

    private fun importApkFileIntoClone(
        host: Activity, worker: java.util.concurrent.ExecutorService, uri: Uri, secret: Boolean,
        onToast: (String) -> Unit, onReload: () -> Unit
    ) {
        worker.execute {
            val outcome = runCatching {
                val dir = File(host.applicationContext.filesDir, "hns_imported_apks").apply { mkdirs() }
                val dest = File(dir, "imp_${System.currentTimeMillis()}.apk")
                host.contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use(input::copyTo) }
                    ?: error("Could not read that APK file.")
                var pkg = ""
                var label = queryDisplayName(host, uri)?.removeSuffix(".apk").orEmpty()
                ZipFile(dest).use { zip ->
                    val entry = zip.getEntry("AndroidManifest.xml") ?: error("The file has no AndroidManifest.xml.")
                    val summary = OeaApk.summary(zip.getInputStream(entry).use { it.readBytes() })
                    pkg = summary.packageName
                    val clean = OeaApk.readableLabel(summary.label, pkg)
                    if (clean.isNotBlank() && clean != pkg) label = clean
                }
                require(OeaAxmlPatcher.isValidPackageName(pkg)) { "OEA could not read a valid package name from this APK." }
                require(pkg != host.packageName && !pkg.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)) {
                    "OEA itself and generated clone packages cannot be cloned."
                }
                OeaHnsStore.createClone(host, pkg, "", label.ifBlank { pkg.substringAfterLast('.') },
                    secret = secret, importedApkPath = dest.absolutePath)
            }
            host.runOnUiThread {
                if (host.isDestroyed) return@runOnUiThread
                outcome.onSuccess { record ->
                    onReload(); OeaHnsCloneInstall.request(host, record)
                }.onFailure { error -> onToast("APK import failed: ${error.message ?: "invalid APK"}") }
            }
        }
    }

    // =========================================================================
    // SECRET VAULT HELPERS (PIN + MEDIA PREVIEW + MULTI-FILE IMPORT)
    // =========================================================================

    private fun renderPinPromptCard(
        host: Activity,
        kit: OeaAppKit,
        body: LinearLayout,
        heading: String,
        caption: String,
        onSuccess: (String) -> Unit,
        onSetupDone: (String) -> Unit
    ) {
        kit.banner(body, R.drawable.oic_lock, heading, caption, OeaKit.Tone.INFO)

        val waiting = OeaAppLockStore.waitRemaining(host)
        if (waiting > 0L) {
            kit.banner(body, R.drawable.oic_warning_fill, "Temporarily Locked", OeaAppLockPin.waitMessage(waiting), OeaKit.Tone.WARNING)
            body.addView(
                kit.tonalButton("Check again") {
                    if (OeaAppLockStore.waitRemaining(host) == 0L) {
                        promptUnlockPin(host, kit, onSuccess)
                    }
                },
                LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(8) }
            )
            return
        }

        if (!OeaAppLockStore.hasPin(host)) {
            kit.note(body, "Set a 4–8 digit PIN once to enable your encrypted Secret Vault and private app locks.")
            body.addView(
                kit.primaryButton("Create Secret PIN", R.drawable.oic_lock) {
                    promptCreateNewPin(host, kit, onSetupDone)
                },
                LinearLayout.LayoutParams(-1, kit.dp(50)).apply { topMargin = kit.dp(8) }
            )
            return
        }

        body.addView(
            kit.primaryButton("Unlock with PIN", R.drawable.oic_lock) {
                promptUnlockPin(host, kit, onSuccess)
            },
            LinearLayout.LayoutParams(-1, kit.dp(50)).apply { topMargin = kit.dp(8) }
        )
    }

    private fun promptUnlockPin(host: Activity, kit: OeaAppKit, onSuccess: (String) -> Unit) {
        kit.prompt(
            "Enter H&S PIN",
            "Unlocks your encrypted Secret Vault.",
            "4–8 digit PIN",
            numeric = true,
            password = true,
            confirmLabel = "Unlock"
        ) { typed ->
            val wait = OeaAppLockStore.waitRemaining(host)
            if (wait > 0L) return@prompt OeaAppLockPin.waitMessage(wait)
            if (!OeaAppLockStore.verifyPin(host, typed)) {
                val after = OeaAppLockStore.waitRemaining(host)
                return@prompt if (after > 0L) OeaAppLockPin.waitMessage(after) else "Incorrect PIN"
            }
            runCatching { OeaAppLockStore.upgradePin(host, typed) }
            host.window.decorView.post { onSuccess(typed) }
            null
        }
    }

    private fun promptCreateNewPin(host: Activity, kit: OeaAppKit, onCreated: (String) -> Unit) {
        kit.prompt(
            "Create H&S Secret PIN",
            "Choose a 4–8 digit PIN. Remember it carefully — vault encryption keys are derived directly from this PIN.",
            "4–8 digits",
            numeric = true,
            password = true,
            confirmLabel = "Save PIN"
        ) { typed ->
            val issue = OeaAppLockPin.validate(typed)
            if (issue != null) return@prompt issue
            OeaAppLockStore.setPin(host, typed)
            host.window.decorView.post { onCreated(typed) }
            null
        }
    }

    private fun launchVaultPicker(host: Activity, onToast: (String) -> Unit) {
        runCatching {
            host.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                REQ_IMPORT_VAULT
            )
        }.onFailure { onToast("Document picker is unavailable on this device.") }
    }

    private fun extractPickedUris(data: Intent): List<Uri> {
        val out = mutableListOf<Uri>()
        data.data?.let { out += it }
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { u -> if (u !in out) out += u }
            }
        }
        return out
    }

    private fun importFilesIntoVault(
        host: Activity,
        worker: java.util.concurrent.ExecutorService,
        uris: List<Uri>,
        pin: String,
        onToast: (String) -> Unit,
        onReload: () -> Unit
    ) {
        uris.forEach { uri ->
            runCatching {
                host.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        worker.execute {
            var moved = 0
            var copied = 0
            var lastErr: String? = null
            uris.forEach { uri ->
                val name = queryDisplayName(host, uri)
                val mime = runCatching { host.contentResolver.getType(uri) }.getOrNull()
                when (val r = OeaVault.import(host.applicationContext, uri, pin, name, mime)) {
                    is OeaVault.Result.Moved -> moved++
                    is OeaVault.Result.Copied -> copied++
                    is OeaVault.Result.Failed -> lastErr = r.why
                }
            }
            host.runOnUiThread {
                if (host.isDestroyed) return@runOnUiThread
                val msg = when {
                    moved > 0 && copied == 0 -> "Encrypted & moved $moved ${if (moved == 1) "file" else "files"} into Secret Vault."
                    moved + copied > 0 -> "Encrypted ${moved + copied} files ($moved moved, $copied kept original)."
                    else -> lastErr ?: "Could not import selected file."
                }
                onToast(msg)
                onReload()
            }
        }
    }

    /** The app name Android would use for this file, or a plain description. */
    private fun viewerName(host: Activity, item: OeaVault.Item): String {
        val ext = item.name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext == "pdf") return "your PDF viewer"
        if (ext in setOf("doc", "docx", "odt", "rtf")) return "your document editor"
        if (ext in setOf("xls", "xlsx", "csv")) return "your spreadsheet app"
        if (ext in setOf("zip", "rar", "7z")) return "your archive app"
        return "the app that handles ${item.mime.ifBlank { "this kind of file" }}"
    }

    /**
     * Decrypts [item] into private cache and hands it to another app.
     *
     * The copy is registered with the caller's cleanup hook, so it is wiped when
     * the vault screen goes away rather than staying decrypted on disk.
     */
    private fun openVaultItemExternally(
        host: Activity,
        worker: java.util.concurrent.ExecutorService,
        item: OeaVault.Item,
        pin: String,
        onTempMediaCreated: (File?, MediaPlayer?) -> Unit,
        onToast: (String) -> Unit
    ) {
        worker.execute {
            // Streamed: a whole video in memory would be the difference between this
            // working and an out-of-memory toast.
            val tmp = OeaVault.decryptToCache(host.applicationContext, item, pin, "hns_open")
            host.runOnUiThread {
                if (host.isDestroyed) { tmp?.delete(); return@runOnUiThread }
                if (tmp == null) {
                    onToast("Could not decrypt ${item.name} with the current PIN.")
                    return@runOnUiThread
                }
                onTempMediaCreated(tmp, null)
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    host, "${host.packageName}.fileprovider", tmp
                )
                val open = android.content.Intent(android.content.Intent.ACTION_VIEW)
                    .setDataAndType(uri, item.mime.ifBlank { "application/octet-stream" })
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                val resolved = runCatching { host.startActivity(open) }
                if (resolved.isFailure) {
                    onToast("No app on this phone can open ${item.name}. Restore it to open it elsewhere.")
                }
            }
        }
    }

    private fun showVaultItemSheet(
        host: Activity,
        kit: OeaAppKit,
        body: LinearLayout,
        worker: java.util.concurrent.ExecutorService,
        item: OeaVault.Item,
        pin: String,
        onTempMediaCreated: (File?, MediaPlayer?) -> Unit,
        onToast: (String) -> Unit,
        onReload: () -> Unit
    ) {
        kit.sheet(item.name, "${formatSize(item.originalBytes)} · ${item.mime}") { panel, dialog ->
            val g = kit.group(panel)
            kit.row(g, R.drawable.oic_open_in_full, "Open / Preview inside H&S", "Decrypted in memory or private cache only") {
                dialog.dismiss()
                previewVaultItemInline(host, kit, body, worker, item, pin, onTempMediaCreated, onToast, onReload)
            }
            // A vault that can only hide things is a trap. This opens the item in
            // whatever app the phone already uses for it — the real app, decrypted
            // into private cache and handed over as a content URI, never a file://
            // path another process could read.
            kit.row(
                g,
                R.drawable.oic_open_in_new,
                "Open with an app",
                "Decrypts a private copy and opens it in ${viewerName(host, item)}"
            ) {
                dialog.dismiss()
                openVaultItemExternally(host, worker, item, pin, onTempMediaCreated, onToast)
            }
            kit.row(g, R.drawable.oic_file_download, "Restore back to phone", "Decrypts to Pictures, Movies, Music, or Downloads") {
                dialog.dismiss()
                worker.execute {
                    val err = OeaVault.export(host.applicationContext, item, pin)
                    host.runOnUiThread {
                        if (host.isDestroyed) return@runOnUiThread
                        onToast(err ?: "Restored ${item.name} back to your phone.")
                    }
                }
            }
            kit.row(g, R.drawable.oic_delete, "Delete permanently", "Erases encrypted bytes from Secret Vault") {
                dialog.dismiss()
                kit.confirm(
                    "Delete ${item.name}?",
                    "This permanently deletes the encrypted file from H&S Secret Vault.",
                    "Delete",
                    destructive = true
                ) {
                    OeaVault.remove(host, item)
                    onReload()
                }
            }
        }
    }

    private fun previewVaultItemInline(
        host: Activity,
        kit: OeaAppKit,
        body: LinearLayout,
        worker: java.util.concurrent.ExecutorService,
        item: OeaVault.Item,
        pin: String,
        onTempMediaCreated: (File?, MediaPlayer?) -> Unit,
        onToast: (String) -> Unit,
        onBackToVault: () -> Unit
    ) {
        body.removeAllViews()
        body.addView(
            kit.chip("‹ Back to Secret Vault", false) { onBackToVault() },
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { bottomMargin = kit.dp(10) }
        )
        val status = kit.text("Decrypting ${item.name}…", 13f, kit.palette.textSecondary)
        body.addView(status)

        worker.execute {
            // Playing a video decrypts it to cache first, so say so before spending the
            // time and space rather than failing halfway through.
            if (item.video && !OeaVault.canHoldInCache(host, item)) {
                host.runOnUiThread {
                    if (host.isDestroyed) return@runOnUiThread
                    onToast("Not enough free space to play ${item.name} here. Restore it to Movies instead.")
                    onBackToVault()
                }
                return@execute
            }
            val temp = OeaVault.decryptToCache(host.applicationContext, item, pin, "hns_preview")
            host.runOnUiThread {
                if (host.isDestroyed) { temp?.delete(); return@runOnUiThread }
                body.removeView(status)
                if (temp == null) {
                    onToast("Could not decrypt ${item.name} with current PIN.")
                    onBackToVault()
                    return@runOnUiThread
                }
                when {
                    item.image -> {
                        val bmp = temp.inputStream().use { BitmapFactory.decodeStream(it) }
                        // The bitmap holds the pixels now; the decrypted file has no
                        // reason to stay on disk.
                        temp.delete()
                        if (bmp != null) {
                            val img = ImageView(host).apply {
                                adjustViewBounds = true
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                setImageBitmap(bmp)
                            }
                            body.addView(img, LinearLayout.LayoutParams(-1, -2))
                        } else {
                            kit.note(body, "Image format could not be decoded inline.")
                        }
                    }
                    item.video -> {
                        onTempMediaCreated(temp, null)
                        val holder = FrameLayout(host).apply {
                            background = kit.rounded(0xFF000000.toInt(), 14)
                        }
                        val vv = VideoView(host).apply {
                            setVideoPath(temp.absolutePath)
                            setOnPreparedListener { mp ->
                                mp.isLooping = true
                                start()
                            }
                        }
                        holder.addView(vv, FrameLayout.LayoutParams(-1, kit.dp(280), Gravity.CENTER))
                        body.addView(holder, LinearLayout.LayoutParams(-1, kit.dp(280)))
                    }
                    item.audio -> {
                        val player = MediaPlayer()
                        runCatching {
                            player.setDataSource(temp.absolutePath)
                            player.prepare()
                            player.start()
                        }
                        onTempMediaCreated(temp, player)
                        kit.banner(body, R.drawable.oic_music_note, "Playing ${item.name}", "Decrypted in private temp cache — wiped automatically when you leave.", OeaKit.Tone.INFO)
                        body.addView(
                            kit.tonalButton("Pause / Resume") {
                                if (player.isPlaying) player.pause() else player.start()
                            },
                            LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(8) }
                        )
                    }
                    else -> {
                        // Documents are read into memory for the text preview and the
                        // copy is wiped with the screen, like every other preview.
                        onTempMediaCreated(temp, null)
                        val ext = item.name.substringAfterLast('.', "").lowercase(Locale.US)
                        if (ext == "pdf") {
                            // PDFs get their own reader rather than "restore it to
                            // open it elsewhere": the text is extracted here, page by
                            // page, and stays inside the vault.
                            val doc = com.oea.launcher.miniapps.OeaPdf.readBytes(temp.readBytes())
                            if (doc.isPdf && doc.pageCount > 0) {
                                kit.banner(
                                    body, R.drawable.oic_folder, item.name,
                                    "${doc.pageCount} page${if (doc.pageCount == 1) "" else "s"} · read inside the vault",
                                    OeaKit.Tone.INFO
                                )
                                val pages = LinearLayout(host).apply {
                                    orientation = LinearLayout.VERTICAL
                                }
                                doc.pages.forEach { page ->
                                    val card = LinearLayout(host).apply {
                                        orientation = LinearLayout.VERTICAL
                                        background = kit.rounded(kit.palette.card, 14, kit.palette.stroke, 1)
                                        setPadding(kit.dp(14), kit.dp(12), kit.dp(14), kit.dp(14))
                                    }
                                    card.addView(
                                        kit.text("Page ${page.number}", 11f, kit.palette.textSecondary).apply {
                                            setPadding(0, 0, 0, kit.dp(6))
                                        }
                                    )
                                    card.addView(
                                        TextView(host).apply {
                                            text = page.text.ifBlank { "(this page has no extractable text)" }
                                            textSize = 12.5f
                                            setTextColor(kit.palette.text)
                                            setTextIsSelectable(true)
                                            setLineSpacing(0f, 1.2f)
                                        }
                                    )
                                    pages.addView(
                                        card,
                                        LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(10) }
                                    )
                                }
                                body.addView(pages)
                            } else {
                                kit.banner(
                                    body, R.drawable.oic_folder, item.name,
                                    "This PDF's text could not be read here, but it is intact. Use \"Open with an app\" in the item menu.",
                                    OeaKit.Tone.WARNING
                                )
                            }
                            return@runOnUiThread
                        }
                        val isReadableText = item.mime.startsWith("text/") ||
                            ext in setOf("txt", "md", "json", "csv", "xml", "log", "html")
                        if (isReadableText) {
                            val snippet = temp.readBytes().toString(Charsets.UTF_8).take(24_000)
                            val card = LinearLayout(host).apply {
                                orientation = LinearLayout.VERTICAL
                                background = kit.rounded(kit.palette.card, 14, kit.palette.stroke, 1)
                                setPadding(kit.dp(14), kit.dp(14), kit.dp(14), kit.dp(14))
                                addView(TextView(host).apply {
                                    text = snippet
                                    textSize = 12.5f
                                    setTextColor(kit.palette.text)
                                    setTextIsSelectable(true)
                                })
                            }
                            body.addView(card, LinearLayout.LayoutParams(-1, -2))
                        } else {
                            kit.banner(
                                body,
                                R.drawable.oic_folder,
                                item.name,
                                "Binary document (${formatSize(item.originalBytes)}, ${item.mime}). Use \"Restore back to phone\" from the item menu whenever you want to open it in an external document viewer.",
                                OeaKit.Tone.INFO
                            )
                        }
                    }
                }
            }
        }
    }

    private fun queryDisplayName(host: Activity, uri: Uri): String? = runCatching {
        host.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    private fun formatDate(epochMs: Long): String =
        SimpleDateFormat("dd MMM", Locale.US).format(Date(epochMs))
}
