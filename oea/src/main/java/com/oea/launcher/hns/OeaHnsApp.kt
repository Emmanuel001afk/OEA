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
import com.oea.launcher.model.OeaAppModel
import com.oea.launcher.multitask.OeaFloatingWindows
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

/**
 * **H&S** (Hide & Secret) — OEA's unified Clone Workspace, Multitask Hub & Encrypted Secret Vault.
 *
 * Designed around three calm, discreet bottom tabs:
 *  1. **Clones**: Create and manage cloned apps inside OEA's runtime (installed phone apps,
 *     standalone `.apk` files, WhatsApp Companion / Link-a-Device, Google Sign-In multi-account
 *     apps). Toggle whether each clone stays hidden inside H&S or shows a dual-app icon on
 *     OEA Home / App Drawer, or move sensitive clones into the PIN-locked Secret Vault.
 *  2. **Multitask**: Launch any clone immediately in OEA's Floating Window (`SYSTEM_ALERT_WINDOW`)
 *     or OEA's two-pane Split Screen (`OeaHnsSplitActivity`), manage active floating windows,
 *     and jump straight to OEA Multitasking Settings.
 *  3. **Secret**: PIN/Password-protected encrypted area backed by [OeaAppLockStore] +
 *     AES-256-GCM [OeaVault] for private photos, videos, audio, documents, and secret clones.
 */
object OeaHnsApp {

    /**
     * How many Pocket clones are listed before the list asks to be opened.
     *
     * The Pocket fills up silently: every float or split files a clone there. Left
     * unbounded, H&S grew a row per app the user had ever tried to multitask, and
     * finding one clone meant scrolling past all of them. The count stays visible
     * in the section title, so nothing is hidden — only folded.
     */
    private const val POCKET_PREVIEW = 4

    /** Whether the Pocket is currently listing everything or only the preview. */
    private var pocketExpanded = false

    /**
     * A float failure, with the diagnosis that says which gate stopped it.
     *
     * "Could not float" on its own sends the user back to guessing. Appended to it is
     * what the phone actually reports: whether the clone is installed, whether the
     * assistant is running, and whether the activity carries the one attribute
     * Android demands of anything drawn on a private display.
     */
    private fun floatFailure(
        host: android.app.Activity,
        clone: OeaHnsStore.CloneRecord,
        message: String
    ): String {
        val pkg = clone.installedPackage.ifBlank { clone.sourcePackage }
        return message + "\n\n" +
            com.oea.launcher.multitask.projection.OeaLiveWindowManager.diagnose(host, pkg)
    }

    const val REQ_IMPORT_APK = 0x4841
    const val REQ_IMPORT_VAULT = 0x4842

    interface HostHooks {
        fun onResultHook(hook: (Int, Int, Intent?) -> Boolean)
        fun onResumeHook(hook: () -> Unit)
        fun onDestroyHook(hook: () -> Unit)
    }

    fun build(
        host: Activity,
        palette: OeaPalette,
        hooks: HostHooks,
        onBack: (() -> Unit)? = null
    ): View {
        val kit = OeaAppKit(host, palette)
        val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "oea-hns-ui").apply { isDaemon = true }
        }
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
            activeMediaTempFile?.let { f -> runCatching { f.delete() } }
            activeMediaTempFile = null
        }

        fun toast(msg: String) {
            android.widget.Toast.makeText(host, msg, android.widget.Toast.LENGTH_LONG).show()
        }

        lateinit var activeShell: OeaAppKit.AppShell
        lateinit var renderActive: () -> Unit
        renderActive = {
            cleanupTempMedia()
            val body = activeShell.body
            body.removeAllViews()
            when (activeShell.nav?.selected ?: "clones") {
                "pocket" -> {
                    activeShell.bar.setSubtitle("Apps for floating & split screen")
                    // Pocket sits behind the same PIN as Clones: it holds the apps
                    // multitasking reached for, and it lives only inside H&S.
                    if (OeaHnsStore.lockClonesTab(host) && OeaAppLockStore.hasPin(host) && !clonesGateUnlocked) {
                        renderPinPromptCard(
                            host = host,
                            kit = kit,
                            body = body,
                            heading = "Pocket Locked",
                            caption = "Enter your H&S PIN to open Pocket.",
                            onSuccess = { typed ->
                                clonesGateUnlocked = true
                                unlockedPin = typed
                                renderActive()
                            },
                            onSetupDone = { typed ->
                                clonesGateUnlocked = true
                                unlockedPin = typed
                                renderActive()
                            }
                        )
                    } else {
                        renderPocketTab(host, kit, body, worker, ::toast, renderActive)
                    }
                }
                "multitask" -> {
                    activeShell.bar.setSubtitle("OEA Floating Windows & Split Screen")
                    renderMultitaskTab(host, kit, body, ::toast, renderActive)
                }
                "secret" -> {
                    activeShell.bar.setSubtitle(
                        if (unlockedPin != null) "Encrypted vault unlocked" else "PIN-locked private area"
                    )
                    renderSecretTab(
                        host = host,
                        kit = kit,
                        body = body,
                        worker = worker,
                        unlockedPin = unlockedPin,
                        vaultFilter = vaultFilter,
                        onChangeFilter = { f ->
                            vaultFilter = f
                            renderActive()
                        },
                        onUnlocked = { pin ->
                            unlockedPin = pin
                            clonesGateUnlocked = true
                            renderActive()
                        },
                        onLockNow = {
                            unlockedPin = null
                            renderActive()
                        },
                        onTempMediaCreated = { file, player ->
                            activeMediaTempFile = file
                            activeAudioPlayer = player
                        },
                        onAddSecretClone = {
                            pendingApkSecret = true
                            showAddClonePicker(
                                host = host,
                                kit = kit,
                                worker = worker,
                                secret = true,
                                onPickApk = {
                                    pendingApkSecret = true
                                    launchApkDocumentPicker(host, ::toast)
                                },
                                onDone = renderActive,
                                onToast = ::toast
                            )
                        },
                        onToast = ::toast,
                        onReload = renderActive
                    )
                }
                else -> {
                    activeShell.bar.setSubtitle("Isolated apps inside OEA")
                    if (OeaHnsStore.lockClonesTab(host) && OeaAppLockStore.hasPin(host) && !clonesGateUnlocked) {
                        renderPinPromptCard(
                            host = host,
                            kit = kit,
                            body = body,
                            heading = "H&S Workspace Locked",
                            caption = "Enter your H&S PIN to open your cloned apps.",
                            onSuccess = { typed ->
                                clonesGateUnlocked = true
                                unlockedPin = typed
                                renderActive()
                            },
                            onSetupDone = { typed ->
                                clonesGateUnlocked = true
                                unlockedPin = typed
                                renderActive()
                            }
                        )
                    } else {
                        renderClonesTab(
                            host = host,
                            kit = kit,
                            body = body,
                            worker = worker,
                            onAddClone = {
                                pendingApkSecret = false
                                showAddClonePicker(
                                    host = host,
                                    kit = kit,
                                    worker = worker,
                                    secret = false,
                                    onPickApk = {
                                        pendingApkSecret = false
                                        launchApkDocumentPicker(host, ::toast)
                                    },
                                    onDone = renderActive,
                                    onToast = ::toast
                                )
                            },
                            onToast = ::toast,
                            onReload = renderActive
                        )
                    }
                }
            }
        }

        activeShell = kit.appShell(
            title = "H&S",
            subtitle = "Isolated apps inside OEA",
            navItems = listOf(
                OeaAppKit.NavItem("clones", "Clones", R.drawable.oic_layers),
                OeaAppKit.NavItem("pocket", "Pocket", R.drawable.oic_grid_view),
                OeaAppKit.NavItem("multitask", "Multitask", R.drawable.oic_select_window),
                OeaAppKit.NavItem("secret", "Secret", R.drawable.oic_lock)
            ),
            initialNav = "clones",
            onBack = onBack,
            onNav = { renderActive() }
        )

        activeShell.bar.actions.addView(
            kit.circleIconButton(R.drawable.oic_tune, "H&S Settings", palette.card, palette.text) {
                kit.sheet("H&S Settings", "Privacy, auto-clone & multitasking") { panel, dialog ->
                    val g = kit.group(panel)
                    kit.switchRow(
                        g,
                        R.drawable.oic_lock,
                        "Lock Clones & Pocket tabs with PIN",
                        "Require your PIN immediately when opening H&S",
                        OeaHnsStore.lockClonesTab(host)
                    ) { checked ->
                        if (checked && !OeaAppLockStore.hasPin(host)) {
                            dialog.dismiss()
                            promptCreateNewPin(host, kit) { newPin ->
                                OeaHnsStore.setLockClonesTab(host, true)
                                unlockedPin = newPin
                                clonesGateUnlocked = true
                                renderActive()
                            }
                        } else {
                            OeaHnsStore.setLockClonesTab(host, checked)
                            if (checked) clonesGateUnlocked = true
                        }
                    }
                    kit.switchRow(
                        g,
                        R.drawable.oic_apps,
                        "Badge cloned app icons",
                        "Two-square corner mark on clone icons across OEA Home, search and all-apps",
                        OeaHnsStore.badgeClones(host)
                    ) { checked ->
                        OeaHnsStore.setBadgeClones(host, checked)
                        OeaIconController.shared(host.applicationContext).invalidate()
                    }
                    kit.switchRow(
                        g,
                        R.drawable.oic_grid_view,
                        "Pocket apps (virtual)",
                        "Run apps inside OEA from their own data — nothing installed, nothing " +
                            "re-signed. JVM faults are logged and closed per window; a crash in " +
                            "native code inside OEA cannot be contained.",
                        OeaHnsStore.virtualEngineEnabled(host)
                    ) { checked ->
                        OeaHnsStore.setVirtualEngineEnabled(host, checked)
                    }
                    kit.switchRow(
                        g,
                        R.drawable.oic_bolt_fill,
                        "Auto-prepare on Home Float / Split",
                        "Automatically bind an H&S workspace instance when floating or splitting from Home in OEA Multitask mode",
                        OeaHnsStore.autoCloneOnMultitask(host)
                    ) { checked ->
                        OeaHnsStore.setAutoCloneOnMultitask(host, checked)
                    }
                    kit.row(
                        g,
                        R.drawable.oic_shield,
                        if (OeaAppLockStore.hasPin(host)) "Manage PIN & App Lock" else "Create H&S / Vault PIN",
                        "Protects Secret Vault files and secret clones"
                    ) {
                        dialog.dismiss()
                        if (!OeaAppLockStore.hasPin(host)) {
                            promptCreateNewPin(host, kit) { newPin ->
                                unlockedPin = newPin
                                toast("H&S PIN created.")
                                renderActive()
                            }
                        } else {
                            OeaSystemToolsActivity.openSection(host, OeaSystemToolsActivity.SECTION_PRIVACY)
                        }
                    }
                    kit.row(
                        g,
                        R.drawable.oic_select_window,
                        "Multitasking Mode Settings",
                        "Configure OEA Multitask vs. Android Multitask"
                    ) {
                        dialog.dismiss()
                        OeaSystemToolsActivity.openSection(host, OeaSystemToolsActivity.SECTION_MULTITASKING)
                    }
                }
            },
            LinearLayout.LayoutParams(kit.dp(42), kit.dp(42))
        )

        hooks.onResultHook { req, res, data ->
            when (req) {
                REQ_IMPORT_APK -> {
                    val uri = data?.data
                    if (res == Activity.RESULT_OK && uri != null) {
                        importApkFileIntoClone(host, worker, uri, pendingApkSecret, ::toast, renderActive)
                    }
                    true
                }
                REQ_IMPORT_VAULT -> {
                    val pin = unlockedPin
                    if (res == Activity.RESULT_OK && data != null && pin != null) {
                        val uris = extractPickedUris(data)
                        if (uris.isNotEmpty()) {
                            importFilesIntoVault(host, worker, uris, pin, ::toast, renderActive)
                        }
                    }
                    true
                }
                else -> false
            }
        }
        hooks.onResumeHook { renderActive() }
        hooks.onDestroyHook {
            cleanupTempMedia()
            runCatching { worker.shutdownNow() }
        }

        renderActive()
        return activeShell.root
    }

    // =========================================================================
    // TAB 1: CLONES WORKSPACE
    // =========================================================================

    private fun renderClonesTab(
        host: Activity,
        kit: OeaAppKit,
        body: LinearLayout,
        worker: java.util.concurrent.ExecutorService,
        onAddClone: () -> Unit,
        onToast: (String) -> Unit,
        onReload: () -> Unit
    ) {
        // The Clones shelf holds user-made clones only. Pocket entries — the
        // originals multitasking reached for — have their own tab; showing them
        // here made the original look like it was sitting in the clone list.
        val general = OeaHnsStore.list(host)
            .filterNot { it.secret }
            .filter { it.section == OeaHnsStore.Section.GENERAL }
        val homeShown = general.count { it.showInLauncher }

        kit.banner(
            body,
            R.drawable.oic_layers,
            "Isolated Apps Inside OEA",
            "Each clone is a real installed app with its own package, process and Linux identity. " +
                "It can stay private inside H&S, appear as a second dual-app on OEA Home, and open in " +
                "OEA Floating Windows or OEA Split Screen.",
            OeaKit.Tone.INFO
        )

        // Action row: Clone App + Import APK
        val btnRow = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(
            kit.primaryButton("+ Clone App", R.drawable.oic_add) { onAddClone() },
            LinearLayout.LayoutParams(0, kit.dp(48), 1f).apply { marginEnd = kit.dp(8) }
        )
        btnRow.addView(
            kit.tonalButton("Import .APK") {
                launchApkDocumentPicker(host, onToast)
            },
            LinearLayout.LayoutParams(0, kit.dp(48), 1f)
        )
        body.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(10) })

        if (general.isEmpty()) {
            kit.note(
                body,
                "No cloned apps yet. Tap \"+ Clone App\" to clone any installed phone app — WhatsApp " +
                    "Companion, a second Google or Instagram account, Telegram, or an OEA tool — or " +
                    "import a standalone .apk file. This shelf is unlimited: clone the same app " +
                    "again for a second account and it gets its own name and its own data."
            )
            return
        }

        kit.sectionTitle(
            body,
            "Clones (${general.size} · $homeShown on Home)"
        )

        // The shelf is drawn as lines, not one long list: line 1 holds every
        // app's first clone, line 2 every app's second, and so on — the same
        // app never appears twice on one line, which is what keeps four
        // WhatsApp accounts four lines instead of one crowded row. Each line
        // ends in its own "+", offering exactly the apps that would join it.
        val lineOf = OeaHnsStore.shelfLinesOf(general)
        val lines = ArrayList<MutableList<OeaHnsStore.CloneRecord>>()
        general.sortedBy { it.createdAt }.forEach { clone ->
            val line = lineOf[clone.id] ?: 0
            while (lines.size <= line) lines.add(ArrayList())
            lines[line].add(clone)
        }
        lines.forEachIndexed { index, records ->
            val scroll = android.widget.HorizontalScrollView(host).apply {
                isHorizontalScrollBarEnabled = false
            }
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, kit.dp(4), 0, kit.dp(4))
            }
            records
                .sortedBy { it.displayLabel.lowercase(Locale.US) }
                .forEach { clone -> row.addView(cloneTile(host, kit, clone, onToast, onReload)) }
            row.addView(shelfAddTile(host, kit) {
                showAddClonePicker(
                    host = host,
                    kit = kit,
                    worker = worker,
                    secret = false,
                    shelfLine = index,
                    onDone = onReload,
                    onToast = onToast
                )
            })
            scroll.addView(row)
            body.addView(scroll, LinearLayout.LayoutParams(-1, -2))
        }
    }

    /** One tile in a shelf line: tap opens the clone, hold opens its options. */
    private fun cloneTile(
        host: Activity,
        kit: OeaAppKit,
        record: OeaHnsStore.CloneRecord,
        onToast: (String) -> Unit,
        onReload: () -> Unit
    ): View {
        // Ask the phone before showing the tile, same as the rows do elsewhere:
        // a stale record must not look like an installed app.
        val clone = OeaHnsCloneInstall.reconcile(host, record)
        val palette = kit.palette
        val cell = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(kit.dp(6), kit.dp(6), kit.dp(6), kit.dp(6))
            isClickable = true
            isFocusable = true
            background = kit.ripple(null, 12)
            setOnClickListener { OeaHnsCloneLauncher.open(host, clone) }
            setOnLongClickListener {
                showCloneOptionsSheet(host, kit, clone, onToast, onReload)
                true
            }
        }
        cell.addView(
            ImageView(host).apply {
                val icons = OeaIconController.shared(host.applicationContext)
                val d = icons.peek(clone.sourcePackage, clone.sourceClass.ifBlank { null })
                if (d != null) setImageDrawable(d) else {
                    setImageDrawable(icons.placeholder())
                    icons.request(clone.sourcePackage, clone.sourceClass.ifBlank { null }) { ready ->
                        post { setImageDrawable(ready) }
                    }
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
            },
            LinearLayout.LayoutParams(kit.dp(46), kit.dp(46))
        )
        cell.addView(
            kit.text(clone.displayLabel, 11f, palette.text).apply {
                maxLines = 1
                gravity = Gravity.CENTER
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(kit.dp(74), -2)
        )
        return cell
    }

    /** The trailing "+" of a shelf line: adds an app to exactly this line. */
    private fun shelfAddTile(host: Activity, kit: OeaAppKit, onPick: () -> Unit): View {
        val palette = kit.palette
        val cell = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(kit.dp(6), kit.dp(6), kit.dp(6), kit.dp(6))
            isClickable = true
            isFocusable = true
            background = kit.ripple(null, 12)
            setOnClickListener { onPick() }
        }
        cell.addView(
            ImageView(host).apply {
                setImageResource(R.drawable.oic_add)
                setColorFilter(palette.textSecondary)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            },
            LinearLayout.LayoutParams(kit.dp(46), kit.dp(46))
        )
        cell.addView(
            kit.text("Add", 11f, palette.textSecondary).apply {
                maxLines = 1
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(kit.dp(74), -2)
        )
        return cell
    }

    /**
     * TAB 1B: POCKET — the apps floating and split screen reach for.
     *
     * Pocket lives only inside H&S (records are never `visibleOnLauncher`, and
     * `OeaAppModel.query()` keeps clone packages off Home), so a floating
     * window or a split pane is its front door. One entry per app, whatever
     * created it; sign-in and full-screen management happen here.
     */
    private fun renderPocketTab(
        host: Activity,
        kit: OeaAppKit,
        body: LinearLayout,
        worker: java.util.concurrent.ExecutorService,
        onToast: (String) -> Unit,
        onReload: () -> Unit
    ) {
        val pocket = OeaHnsStore.list(host)
            .filterNot { it.secret }
            .filter { it.section == OeaHnsStore.Section.POCKET }

        kit.banner(
            body,
            R.drawable.oic_grid_view,
            "Pocket · apps you float and split",
            "One entry per app that multitasking reached for. Pocket stays inside H&S — never on " +
                "OEA Home, search or the drawer — and a floating window or split screen is how it " +
                "opens. Interact with an entry here to sign in or manage it.",
            OeaKit.Tone.INFO
        )

        // Add a Pocket app directly: pick any app on the phone and it runs
        // inside OEA — nothing installed, nothing re-signed. The picker keeps
        // the one-entry-per-app rule by offering only platforms without one.
        body.addView(
            kit.tonalButton("+ Add Pocket App") {
                showAddClonePicker(
                    host = host,
                    kit = kit,
                    worker = worker,
                    secret = false,
                    virtual = true,
                    onDone = onReload,
                    onToast = onToast
                )
            },
            LinearLayout.LayoutParams(-1, kit.dp(44)).apply { bottomMargin = kit.dp(8) }
        )

        if (pocket.isEmpty()) {
            kit.note(
                body,
                "Nothing in Pocket yet. Tap + to add any app on this phone — it runs inside " +
                    "OEA with nothing installed — or float or split an app and its Pocket " +
                    "entry appears here automatically."
            )
            return
        }

        kit.sectionTitle(body, "Pocket (${pocket.size})")
        // Most recently used first, so the app being reached for is never the
        // one at the bottom of the list.
        val ordered = pocket.sortedByDescending { it.lastOpenedAt }
        val listed = if (pocketExpanded) ordered else ordered.take(POCKET_PREVIEW)
        val group = kit.group(body)
        listed.forEach { clone -> group.addView(cloneRow(host, kit, clone, onToast, onReload)) }
        if (ordered.size > POCKET_PREVIEW) {
            group.addView(
                kit.quietButton(
                    if (pocketExpanded) "Show less" else "Show all ${ordered.size}",
                    0
                ) {
                    pocketExpanded = !pocketExpanded
                    onReload()
                }
            )
        }
    }

    /** One clone row: open it, float it, or change what it is. */
    private fun cloneRow(
        host: Activity,
        kit: OeaAppKit,
        record: OeaHnsStore.CloneRecord,
        onToast: (String) -> Unit,
        onReload: () -> Unit
    ): View {
        // Ask the phone before describing the clone. The record alone used to say
        // "Not installed yet" for an app Android did have installed, which sent the
        // user to install something that was already there — and made the install
        // refusal that followed look like Android contradicting itself.
        val clone = OeaHnsCloneInstall.reconcile(host, record)
        val modeBadge = when {
            clone.secret -> "Hidden in the Secret Vault"
            clone.showInLauncher -> "Visible on OEA Home"
            else -> "Hidden inside H&S"
        }
        val engineLabel = when {
            // OEA's own apps are drawable the moment OEA is; there is nothing to
            // install, and saying otherwise sent people to install what was there.
            clone.ownApp -> "OEA app"
            clone.virtual -> "Pocket app — runs inside OEA"
            clone.installed -> "Real installed app"
            else -> "Not installed yet"
        }
        return buildCloneRow(
            host = host,
            kit = kit,
            clone = clone,
            subtitle = "$modeBadge · $engineLabel",
            onPrimaryTap = { OeaHnsCloneLauncher.open(host, clone) },
            onFloatTap = {
                // Float-from-any-record targeting decides what "float" means
                // here: a pocketed platform floats its pocket, so the install
                // gate must judge the target, not the tapped record.
                val target = OeaHnsStore.floatTarget(host, clone)
                if (!target.installed && !target.virtual) {
                    OeaHnsCloneInstall.request(host, target)
                    onToast("${target.displayLabel} is being cloned. Android will ask you to confirm.")
                } else {
                    val out = OeaHnsFloatManager.openFloating(host, target)
                    if (out.needsOverlayPermission) {
                        kit.confirm(
                            "Allow Display over other apps",
                            "Grant OEA permission once so ${target.displayLabel} can float over any app on your phone.",
                            "Grant"
                        ) { OeaHnsFloatManager.openOverlayPermissionSetup(host) }
                    } else if (!out.success) {
                        // A float that cannot happen stays on screen. A toast was the
                        // wrong shape for it: gone in two seconds, with the one sentence
                        // that named the blocker.
                        kit.confirm("Could not float ${target.displayLabel}", floatFailure(host, target, out.message), "OK") { }
                    } else {
                        onToast(out.message)
                    }
                }
            },
            onMoreTap = {
                showCloneOptionsSheet(host, kit, clone, onToast, onReload)
            }
        )
    }

    // =========================================================================
    // TAB 2: OEA MULTITASK HUB (FLOATING + SPLIT)
    // =========================================================================

    private fun renderMultitaskTab(
        host: Activity,
        kit: OeaAppKit,
        body: LinearLayout,
        onToast: (String) -> Unit,
        onReload: () -> Unit
    ) {
        // The two controls are read separately, and each surface that names one
        // reads that one: the "Display over other apps" row below answers about
        // Android's switch via overlayGranted — never through the combined
        // capability check, which is also true whenever the OEA Floating Window
        // service alone is on, and used to make the screen claim "Granted" with
        // the switch off.
        val overlayOk = OeaHnsFloatManager.overlayGranted(host)
        val floatServiceOn = OeaHnsFloatManager.floatServiceBound()
        val oeaModeSelected = OeaFloatingWindows.defaultMode(host) == OeaFloatingWindows.MODE_OEA
        val activeFloats = OeaHnsFloatManager.activeSessions()
        val clones = OeaHnsStore.list(host).filterNot { it.secret }

        val modeDesc = if (oeaModeSelected) "OEA Multitask is active for Home Float & Split."
        else "Android Multitask is currently selected in Settings — switch to OEA Multitask below to use OEA windows from Home."
        kit.banner(
            body,
            if (floatServiceOn) R.drawable.oic_check_circle_fill else R.drawable.oic_warning_fill,
            when {
                floatServiceOn -> "OEA Multitasking Ready"
                overlayOk -> "OEA Floating Window Needed for Real Apps"
                else -> "One-Time Setup: Overlay + OEA Floating Window"
            },
            when {
                floatServiceOn ->
                    "Floating Windows (${activeFloats.size}/${OeaHnsFloatManager.MAX_WINDOWS} active) and OEA Split Screen run through OEA Floating Window. $modeDesc"
                overlayOk ->
                    "\"Display over other apps\" is granted, so OEA's own tools already float. " +
                        "Turn on OEA Floating Window to float or split installed apps — Android does not " +
                        "let OEA reach into an app it does not own without it."
                else ->
                    "Grant \"Display over other apps\" for OEA's own floating windows, then turn on " +
                        "OEA Floating Window — floats and splits of installed apps go through it. " +
                        "Both are one-time switches."
            },
            if (floatServiceOn) OeaKit.Tone.SUCCESS else OeaKit.Tone.WARNING
        )

        val setupGroup = kit.group(body)
        if (!overlayOk) {
            kit.row(
                setupGroup,
                R.drawable.oic_layers,
                "Grant Display over other apps",
                "Android's own switch, read live — required once so OEA's floating windows stay above other apps"
            ) {
                OeaHnsFloatManager.openOverlayPermissionSetup(host)
            }
        }
        if (!floatServiceOn) {
            kit.row(
                setupGroup,
                R.drawable.oic_accessibility_new,
                "Turn on OEA Floating Window",
                "The Accessibility switch of that name — needed to float or split installed apps"
            ) {
                OeaFloatingWindows.openSetup(host)
            }
        }
        kit.switchRow(
            setupGroup,
            R.drawable.oic_select_window,
            "Use OEA Multitask on Home",
            "When ON, long-pressing any app on Home -> Floating Window or Split Screen uses OEA's own engine directly",
            oeaModeSelected
        ) { checked ->
            OeaFloatingWindows.setDefaultMode(
                host,
                if (checked) OeaFloatingWindows.MODE_OEA else OeaFloatingWindows.MODE_ANDROID
            )
            if (checked) OeaFloatingWindows.setEnabled(host, true)
            onReload()
        }

        // Active floating windows section
        if (activeFloats.isNotEmpty()) {
            kit.sectionTitle(body, "Active Floating Windows (${activeFloats.size})")
            val activeGroup = kit.group(body)
            activeFloats.forEach { session ->
                kit.row(
                    activeGroup,
                    R.drawable.oic_select_window,
                    session.clone.displayLabel,
                    if (session.minimised) "Minimised bubble · Tap to restore" else "Floating on screen · Tap to close"
                ) {
                    if (session.minimised) {
                        OeaHnsFloatManager.restoreSession(session)
                    } else {
                        OeaHnsFloatManager.closeSession(host, session)
                    }
                    onReload()
                }
            }
            body.addView(
                kit.tonalButton("Close all floating windows") {
                    OeaHnsFloatManager.closeAll(host)
                    onReload()
                },
                LinearLayout.LayoutParams(-1, kit.dp(44)).apply { topMargin = kit.dp(8) }
            )
        }

        // Launch OEA Split Screen pair
        kit.sectionTitle(body, "Launch OEA Split Screen")
        body.addView(
            kit.primaryButton("Start Two-App Split Screen", R.drawable.oic_splitscreen) {
                if (clones.isEmpty()) {
                    onToast("Clone at least one app in the Clones tab first, or long-press any app on Home -> Split screen.")
                    return@primaryButton
                }
                kit.choose(
                    "Top / First App",
                    "Choose the first app for OEA Split Screen",
                    clones.map { it.displayLabel },
                    0
                ) { firstIdx ->
                    val first = clones[firstIdx]
                    kit.choose(
                        "Bottom / Second App",
                        "Choose the second app to run alongside ${first.displayLabel}",
                        clones.map { it.displayLabel },
                        (if (clones.size > 1 && firstIdx == 0) 1 else 0)
                    ) { secondIdx ->
                        val second = clones[secondIdx]
                        val secondActual = if (second.id == first.id) {
                            // Create a temporary or second clone slot if user picked the exact same instance!
                            OeaHnsStore.createClone(
                                context = host,
                                packageName = first.sourcePackage,
                                className = first.sourceClass,
                                label = first.label
                            )
                        } else second
                        OeaHnsSplitActivity.open(host, first.id, secondActual.id)
                    }
                }
            },
            LinearLayout.LayoutParams(-1, kit.dp(48))
        )

        if (clones.isNotEmpty()) {
            kit.sectionTitle(body, "Quick Float Any Cloned App")
            val floatGroup = kit.group(body)
            clones.forEach { clone ->
                kit.row(
                    floatGroup,
                    R.drawable.oic_open_in_new,
                    clone.displayLabel,
                    "Tap to pop out in an OEA floating window"
                ) {
                    val res = OeaHnsFloatManager.openFloating(host, clone)
                    if (res.needsOverlayPermission) {
                        OeaHnsFloatManager.openOverlayPermissionSetup(host)
                    } else if (!res.success) {
                        kit.confirm("Could not float ${clone.displayLabel}", floatFailure(host, clone, res.message), "OK") { }
                        onReload()
                    } else {
                        onToast(res.message)
                        onReload()
                    }
                }
            }
        }
    }

    // =========================================================================
    // TAB 3: SECRET VAULT (PIN LOCKED: PHOTOS, VIDEOS, DOCS, AUDIO, SECRET CLONES)
    // =========================================================================

    private fun renderSecretTab(
        host: Activity,
        kit: OeaAppKit,
        body: LinearLayout,
        worker: java.util.concurrent.ExecutorService,
        unlockedPin: String?,
        vaultFilter: String,
        onChangeFilter: (String) -> Unit,
        onUnlocked: (String) -> Unit,
        onLockNow: () -> Unit,
        onTempMediaCreated: (File?, MediaPlayer?) -> Unit,
        onAddSecretClone: () -> Unit,
        onToast: (String) -> Unit,
        onReload: () -> Unit
    ) {
        if (unlockedPin == null) {
            renderPinPromptCard(
                host = host,
                kit = kit,
                body = body,
                heading = "Secret Vault",
                caption = "Photos, videos, audio, documents, and secret cloned apps here are AES-256-GCM encrypted behind your PIN and invisible to Gallery and Files.",
                onSuccess = onUnlocked,
                onSetupDone = onUnlocked
            )
            return
        }

        val allFiles = OeaVault.items(host)
        val secretClones = OeaHnsStore.list(host).filter { it.secret }

        // Header bar with Lock Now button + Import buttons
        val topActions = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        topActions.addView(
            kit.primaryButton("+ Hide Files / Media", R.drawable.oic_folder) {
                launchVaultPicker(host, onToast)
            },
            LinearLayout.LayoutParams(0, kit.dp(46), 1f).apply { marginEnd = kit.dp(8) }
        )
        topActions.addView(
            kit.tonalButton("Lock Now") { onLockNow() },
            LinearLayout.LayoutParams(-2, kit.dp(46))
        )
        body.addView(topActions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(4) })

        // Filter chips: All | Photos | Videos | Docs & Audio | Secret Apps
        val chipRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, kit.dp(10), 0, kit.dp(6))
        }
        val filters = listOf(
            "all" to "All (${allFiles.size + secretClones.size})",
            "photos" to "Photos (${allFiles.count { it.image }})",
            "videos" to "Videos (${allFiles.count { it.video }})",
            "docs" to "Docs (${allFiles.count { !it.image && !it.video }})",
            "clones" to "Apps (${secretClones.size})"
        )
        val chipScroll = android.widget.HorizontalScrollView(host).apply {
            isHorizontalScrollBarEnabled = false
        }
        filters.forEachIndexed { i, (key, label) ->
            chipRow.addView(
                kit.chip(label, vaultFilter == key) { onChangeFilter(key) },
                LinearLayout.LayoutParams(-2, kit.dp(36)).apply { if (i > 0) marginStart = kit.dp(6) }
            )
        }
        chipScroll.addView(chipRow)
        body.addView(chipScroll, LinearLayout.LayoutParams(-1, -2))

        // Secret Clones section (shown on "all" or "clones")
        if (vaultFilter == "all" || vaultFilter == "clones") {
            kit.sectionTitle(body, "Secret Cloned Apps (${secretClones.size})")
            if (secretClones.isEmpty()) {
                kit.note(body, "No secret apps yet. Secret clones never appear on Home or in the main Clones tab.")
            } else {
                val scGroup = kit.group(body)
                secretClones.forEach { clone ->
                    scGroup.addView(
                        buildCloneRow(
                            host = host,
                            kit = kit,
                            clone = clone,
                            subtitle = "Secret Clone · Hidden behind PIN",
                            onPrimaryTap = { OeaHnsCloneLauncher.open(host, clone) },
                            onFloatTap = {
                                val out = OeaHnsFloatManager.openFloating(host, clone)
                                if (out.needsOverlayPermission) OeaHnsFloatManager.openOverlayPermissionSetup(host)
                                else if (!out.success) kit.confirm(
                                    "Could not float ${clone.displayLabel}",
                                    floatFailure(host, clone, out.message), "OK"
                                ) { }
                                else onToast(out.message)
                            },
                            onMoreTap = { showCloneOptionsSheet(host, kit, clone, onToast, onReload) }
                        )
                    )
                }
            }
            body.addView(
                kit.tonalButton("+ Add Secret Clone App") { onAddSecretClone() },
                LinearLayout.LayoutParams(-1, kit.dp(44)).apply { topMargin = kit.dp(8) }
            )
        }

        // Encrypted Vault Files section
        if (vaultFilter != "clones") {
            val filteredFiles = when (vaultFilter) {
                "photos" -> allFiles.filter { it.image }
                "videos" -> allFiles.filter { it.video }
                "docs" -> allFiles.filter { !it.image && !it.video }
                else -> allFiles
            }
            kit.sectionTitle(
                body,
                "Encrypted Vault Files (${filteredFiles.size} · ${formatSize(OeaVault.totalBytes(host))})"
            )
            if (filteredFiles.isEmpty()) {
                kit.note(
                    body,
                    "No encrypted files in this category. Tap \"+ Hide Files / Media\" above to encrypt and move photos, videos, audio, PDFs, or documents out of your phone's Gallery and Files."
                )
            } else {
                val fileGroup = kit.group(body)
                filteredFiles.forEach { item ->
                    val iconRes = when {
                        item.image -> R.drawable.oic_photo_library
                        item.video -> R.drawable.oic_play_arrow
                        item.audio -> R.drawable.oic_music_note
                        else -> R.drawable.oic_folder
                    }
                    val typeTag = when {
                        item.image -> "Photo"
                        item.video -> "Video"
                        item.audio -> "Audio"
                        else -> "Document"
                    }
                    kit.row(
                        fileGroup,
                        iconRes,
                        item.name,
                        "$typeTag · ${formatSize(item.originalBytes)} · ${formatDate(item.addedAt)}"
                    ) {
                        showVaultItemSheet(
                            host = host,
                            kit = kit,
                            body = body,
                            worker = worker,
                            item = item,
                            pin = unlockedPin,
                            onTempMediaCreated = onTempMediaCreated,
                            onToast = onToast,
                            onReload = onReload
                        )
                    }
                }
            }
        }
    }

    // =========================================================================
    // CLONE PICKER, APK IMPORT & OPTIONS
    // =========================================================================

    private fun buildCloneRow(
        host: Activity,
        kit: OeaAppKit,
        clone: OeaHnsStore.CloneRecord,
        subtitle: String,
        onPrimaryTap: () -> Unit,
        onFloatTap: () -> Unit,
        onMoreTap: () -> Unit
    ): View {
        val palette = kit.palette
        val row = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(14), kit.dp(12), kit.dp(10), kit.dp(12))
            isClickable = true
            isFocusable = true
            background = kit.ripple(null, 14)
            setOnClickListener { onPrimaryTap() }
        }
        val icon = ImageView(host).apply {
            val icons = OeaIconController.shared(host.applicationContext)
            val d = icons.peek(clone.sourcePackage, clone.sourceClass.ifBlank { null })
            if (d != null) setImageDrawable(d) else {
                setImageDrawable(icons.placeholder())
                icons.request(clone.sourcePackage, clone.sourceClass.ifBlank { null }) { ready ->
                    post { setImageDrawable(ready) }
                }
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        row.addView(icon, LinearLayout.LayoutParams(kit.dp(40), kit.dp(40)).apply { marginEnd = kit.dp(12) })

        val col = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            addView(kit.text(clone.displayLabel, 14.5f, palette.text, OeaType.medium).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(kit.text(subtitle, 12f, palette.textSecondary).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, kit.dp(2), 0, 0)
            })
        }
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

        row.addView(
            kit.circleIconButton(R.drawable.oic_select_window, "Open ${clone.displayLabel} floating", palette.cardHigh, palette.text) {
                onFloatTap()
            },
            LinearLayout.LayoutParams(kit.dp(36), kit.dp(36)).apply { marginEnd = kit.dp(6) }
        )
        row.addView(
            kit.circleIconButton(R.drawable.oic_more_vert, "Options for ${clone.displayLabel}", palette.cardHigh, palette.text) {
                onMoreTap()
            },
            LinearLayout.LayoutParams(kit.dp(36), kit.dp(36))
        )
        return row
    }

    private fun showCloneOptionsSheet(
        host: Activity,
        kit: OeaAppKit,
        clone: OeaHnsStore.CloneRecord,
        onToast: (String) -> Unit,
        onReload: () -> Unit
    ) {
        kit.sheet(clone.displayLabel, clone.sourcePackage) { panel, dialog ->
            val g = kit.group(panel)
            kit.row(
                g,
                R.drawable.oic_open_in_full,
                when {
                    clone.ownApp -> "Open the app"
                    clone.virtual -> "Open the pocket app"
                    clone.installed -> "Open the clone"
                    else -> "Open inside H&S"
                },
                when {
                    clone.ownApp -> "OEA's own app — opens directly"
                    clone.virtual -> "Runs inside OEA — nothing to install"
                    clone.installed -> "Launches the installed app in its own task"
                    else -> "Not installed yet — shows the install button"
                }
            ) {
                dialog.dismiss()
                OeaHnsCloneLauncher.open(host, clone)
            }
            // Companion apps have one setup step, and it is the app's own.
            OeaHnsCloneLauncher.companionHint(clone.sourcePackage)?.let { hint ->
                kit.note(panel, hint)
            }
            OeaHnsCloneLauncher.signInNote(clone.sourcePackage)?.let { note ->
                kit.note(panel, note)
            }
            kit.row(g, R.drawable.oic_select_window, "Open in OEA Floating Window", "Draggable resizable window above apps") {
                dialog.dismiss()
                val res = OeaHnsFloatManager.openFloating(host, clone)
                if (res.needsOverlayPermission) OeaHnsFloatManager.openOverlayPermissionSetup(host)
                else if (!res.success) kit.confirm(
                    "Could not float ${clone.displayLabel}",
                    floatFailure(host, clone, res.message), "OK"
                ) { }
                else onToast(res.message)
            }
            if (!clone.secret) {
                // Where the clone lives is the user's call, and both answers are
                // legitimate: a Home icon behaves like any other app, while
                // H&S-only keeps it out of the drawer entirely.
                kit.row(
                    g,
                    R.drawable.oic_home,
                    "Where this clone appears",
                    if (clone.showInLauncher) "On OEA Home, like any other app"
                    else "Only inside H&S"
                ) {
                    dialog.dismiss()
                    kit.choose(
                        "Where should ${clone.displayLabel} appear?",
                        "Both are fine. A Home icon behaves like any other app; H&S-only keeps it out of the drawer.",
                        options = listOf("On OEA Home", "Only inside H&S"),
                        selected = if (clone.showInLauncher) 0 else 1,
                        descriptions = listOf(
                            "An icon in the OEA drawer and on Home, like a second installation of the app.",
                            "Reachable only from H&S. Nothing about it shows on Home."
                        )
                    ) { choice ->
                        val onHome = choice == 0
                        OeaHnsStore.update(host, clone.copy(showInLauncher = onHome))
                        // The record is only OEA's memory; the installed clone's
                        // component state is what the launcher reads.
                        OeaHnsCloneInstall.applyLauncherVisibility(
                            host, clone.copy(showInLauncher = onHome)
                        )
                        onToast(
                            if (onHome) "${clone.displayLabel} now has an icon on OEA Home."
                            else "${clone.displayLabel} is only reachable from H&S."
                        )
                        onReload()
                    }
                }
            }
            // The two areas are one set of clones seen two ways, so this row files
            // the clone in the other one and leaves everything else alone: no
            // reinstall, no new identity, no change to its data or its Home icon.
            val inPocket = clone.section == OeaHnsStore.Section.POCKET
            kit.row(
                g,
                R.drawable.oic_drive_file_move,
                if (inPocket) "Move to Clones" else "Move to Pocket",
                if (inPocket) {
                    "File it with the clones you asked for by name. Nothing else about it changes."
                } else {
                    "File it with the clones multitasking made. Nothing else about it changes."
                }
            ) {
                dialog.dismiss()
                val target = if (inPocket) OeaHnsStore.Section.GENERAL else OeaHnsStore.Section.POCKET
                OeaHnsStore.moveToSection(host, clone.id, target)
                onToast(
                    if (target == OeaHnsStore.Section.POCKET) {
                        "${clone.displayLabel} is now in the Pocket."
                    } else {
                        "${clone.displayLabel} is now in Clones."
                    }
                )
                onReload()
            }
            kit.switchRow(
                g,
                R.drawable.oic_lock,
                "Keep in PIN-Locked Secret Vault",
                "Hides this clone from both Home and the Clones tab unless unlocked",
                clone.secret
            ) { checked ->
                if (checked && !OeaAppLockStore.hasPin(host)) {
                    dialog.dismiss()
                    promptCreateNewPin(host, kit) {
                        OeaHnsStore.update(host, clone.copy(secret = true, showInLauncher = false))
                        onReload()
                    }
                } else {
                    OeaHnsStore.update(host, clone.copy(secret = checked))
                    dialog.dismiss()
                    onReload()
                }
            }
            kit.row(g, R.drawable.oic_edit, "Rename clone", "Give this account or workspace a custom label") {
                dialog.dismiss()
                kit.prompt("Rename Clone", "Shown in H&S and on OEA Home", "Custom name", initial = clone.customLabel.ifBlank { clone.label }) { typed ->
                    OeaHnsStore.update(host, clone.copy(customLabel = typed.trim()))
                    onReload()
                    null
                }
            }
            if (!clone.installed && !clone.virtual) {
                kit.row(
                    g,
                    R.drawable.oic_check_circle_fill,
                    "Install ${clone.displayLabel}",
                    "Patch, sign and install the real clone so OEA can float and split it"
                ) {
                    dialog.dismiss()
                    OeaHnsCloneInstall.request(host, clone)
                }
            }
            kit.row(g, R.drawable.oic_add, "Create another clone of ${clone.label}", "Run a 2nd or 3rd separate account") {
                dialog.dismiss()
                val extra = OeaHnsStore.createClone(
                    context = host,
                    packageName = clone.sourcePackage,
                    className = clone.sourceClass,
                    label = clone.label,
                    secret = clone.secret,
                    importedApkPath = clone.importedApkPath
                )
                onToast("Created ${extra.displayLabel}")
                onReload()
            }
            kit.row(g, R.drawable.oic_refresh, "Wipe this clone's data", "Clears isolated storage without touching your main phone app") {
                dialog.dismiss()
                kit.confirm(
                    "Reset ${clone.displayLabel}?",
                    "This wipes only this H&S clone's cookies, files, and preferences. Your main phone app is untouched.",
                    "Wipe Clone",
                    destructive = true
                ) {
                    OeaHnsStore.resetCloneData(host, clone.id)
                    onToast("Cleared data for ${clone.displayLabel}.")
                }
            }
            kit.row(g, R.drawable.oic_delete, "Delete clone", "Remove ${clone.displayLabel} from H&S") {
                dialog.dismiss()
                kit.confirm(
                    "Delete ${clone.displayLabel}?",
                    "Removes this H&S clone, the installed copy of the app, and its " +
                        "isolated workspace data.",
                    "Delete",
                    destructive = true
                ) {
                    OeaHnsStore.delete(host, clone.id)
                    onReload()
                }
            }
        }
    }

    private fun showAddClonePicker(
        host: Activity,
        kit: OeaAppKit,
        worker: java.util.concurrent.ExecutorService,
        secret: Boolean,
        shelfLine: Int = -1,
        onPickApk: (() -> Unit)? = null,
        virtual: Boolean = false,
        onDone: () -> Unit,
        onToast: (String) -> Unit
    ) {
        worker.execute {
            val installed: List<OeaAppInfo> = runCatching {
                OeaAppModel(host.applicationContext).query()
                    .filterNot { OeaHnsStore.isVirtualCloneClass(it.className) }
                    .filterNot { it.className.endsWith("OeaVoiceActivity") }
                    // A pocket entry for OEA itself would be OEA running inside
                    // OEA — offered nowhere, so it cannot be created by accident.
                    .filterNot { app -> virtual && app.packageName == host.packageName }
            }.getOrDefault(emptyList())
            // A line's own "+" offers exactly the apps that would join that
            // line: everything on the phone except a source already sitting
            // on it — the same app never appears twice on one line.
            val alreadyOnLine = if (!virtual && shelfLine >= 0) {
                val all = OeaHnsStore.list(host).filter {
                    it.section == OeaHnsStore.Section.GENERAL && !it.secret
                }
                val lineOf = OeaHnsStore.shelfLinesOf(all)
                all.filter { (lineOf[it.id] ?: 0) == shelfLine }
                    .map { it.sourcePackage }
                    .toSet()
            } else emptySet()
            // One Pocket entry per app is the rule: a platform that already
            // has one is not offered again — a second record would split the
            // singular account the model promises.
            val alreadyPocketed = if (virtual) {
                OeaHnsStore.list(host).filter { it.virtual }.map { it.sourcePackage }.toSet()
            } else emptySet()

            host.runOnUiThread {
                if (host.isDestroyed) return@runOnUiThread
                kit.sheet(
                    when {
                        virtual -> "Add a Pocket App"
                        secret -> "Add Secret Clone"
                        else -> "Clone an App into H&S"
                    },
                    when {
                        virtual -> "Runs inside OEA from its own data — nothing installed, " +
                            "nothing re-signed. One Pocket entry per app."
                        else -> "Select any installed app, companion preset, or standalone .apk"
                    }
                ) { panel, dialog ->
                    if (onPickApk != null) {
                        panel.addView(
                            kit.tonalButton("Import standalone .APK file from storage") {
                                dialog.dismiss()
                                onPickApk()
                            },
                            LinearLayout.LayoutParams(-1, kit.dp(44)).apply { bottomMargin = kit.dp(8) }
                        )
                    }

                    val searchField = kit.field("Search installed apps…", "")
                    panel.addView(searchField, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(8) })

                    val listBox = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
                    panel.addView(listBox, LinearLayout.LayoutParams(-1, -2))

                    fun populate(query: String) {
                        listBox.removeAllViews()
                        val q = query.trim().lowercase(Locale.US)
                        val matches = installed.filter {
                            (q.isEmpty() || it.label.lowercase(Locale.US).contains(q) || it.packageName.lowercase(Locale.US).contains(q)) &&
                                it.packageName !in alreadyOnLine &&
                                it.packageName !in alreadyPocketed
                        }.take(45)

                        if (matches.isEmpty()) {
                            kit.note(
                                listBox,
                                when {
                                    alreadyPocketed.isNotEmpty() && q.isEmpty() ->
                                        "Every candidate app here already has a Pocket entry — " +
                                            "one Pocket per app is the rule."
                                    alreadyOnLine.isNotEmpty() && q.isEmpty() ->
                                        "Every app on this phone is already on this line. " +
                                            "Use \"+ Clone App\" above to start the next line."
                                    else -> "No matching apps found."
                                }
                            )
                            return
                        }
                        val grp = kit.group(listBox)
                        matches.forEach { app ->
                            val sub = app.packageName
                            kit.row(grp, R.drawable.oic_apps, app.label, sub) {
                                dialog.dismiss()
                                if (virtual) {
                                    val existing = OeaHnsStore.pocketEntryFor(host, app.packageName)
                                    if (existing != null) {
                                        onToast("${app.label} already has a Pocket entry.")
                                    } else {
                                        OeaHnsStore.createVirtual(
                                            context = host,
                                            packageName = app.packageName,
                                            className = app.className,
                                            label = app.label
                                        )
                                        onToast(
                                            "${app.label} added to Pocket — open it here to " +
                                                "sign in, float it, or split it."
                                        )
                                    }
                                    onDone()
                                } else {
                                    val created = OeaHnsStore.createClone(
                                        context = host,
                                        packageName = app.packageName,
                                        className = app.className,
                                        label = app.label,
                                        secret = secret,
                                        shelfLine = shelfLine
                                    )
                                    onToast("Cloned ${created.displayLabel} into H&S.")
                                    onDone()
                                }
                            }
                        }
                    }

                    populate("")
                    searchField.addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            populate(s?.toString().orEmpty())
                        }
                        override fun afterTextChanged(s: android.text.Editable?) {}
                    })
                }
            }
        }
    }

    private fun launchApkDocumentPicker(host: Activity, onToast: (String) -> Unit) {
        runCatching {
            host.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/vnd.android.package-archive"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*"))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                REQ_IMPORT_APK
            )
        }.onFailure { onToast("Document picker is unavailable on this device.") }
    }

    private fun importApkFileIntoClone(
        host: Activity,
        worker: java.util.concurrent.ExecutorService,
        uri: Uri,
        secret: Boolean,
        onToast: (String) -> Unit,
        onReload: () -> Unit
    ) {
        worker.execute {
            val outcome = runCatching {
                val apksDir = File(host.applicationContext.filesDir, "hns_imported_apks").apply { mkdirs() }
                val dest = File(apksDir, "imp_${System.currentTimeMillis()}.apk")
                host.contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { out -> input.copyTo(out) }
                } ?: error("Could not read APK file")

                var pkg = ""
                var label = queryDisplayName(host, uri)?.removeSuffix(".apk").orEmpty()
                runCatching {
                    ZipFile(dest).use { zip ->
                        val entry = zip.getEntry("AndroidManifest.xml")
                        if (entry != null) {
                            val bytes = zip.getInputStream(entry).use { it.readBytes() }
                            val sum = OeaApk.summary(bytes)
                            pkg = sum.packageName
                            val clean = OeaApk.readableLabel(sum.label, pkg)
                            if (clean.isNotBlank() && clean != pkg) label = clean
                        }
                    }
                }
                if (pkg.isBlank()) {
                    @Suppress("DEPRECATION")
                    val info = host.packageManager.getPackageArchiveInfo(dest.absolutePath, 0)
                    pkg = info?.packageName.orEmpty()
                    val appInfo = info?.applicationInfo
                    if (label.isBlank() && appInfo != null) {
                        appInfo.sourceDir = dest.absolutePath
                        appInfo.publicSourceDir = dest.absolutePath
                        label = runCatching { appInfo.loadLabel(host.packageManager).toString() }.getOrDefault("")
                    }
                }
                if (pkg.isBlank()) pkg = "apk.imported.${System.currentTimeMillis()}"
                if (label.isBlank()) label = pkg.substringAfterLast('.')

                OeaHnsStore.createClone(
                    context = host,
                    packageName = pkg,
                    className = "",
                    label = label,
                    secret = secret,
                    importedApkPath = dest.absolutePath
                )
            }
            host.runOnUiThread {
                if (host.isDestroyed) return@runOnUiThread
                outcome.onSuccess { rec ->
                    onToast("Imported ${rec.displayLabel} into H&S.")
                    onReload()
                }.onFailure { err ->
                    onToast("APK import failed: ${err.message ?: "invalid file"}")
                }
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
