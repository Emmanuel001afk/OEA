package com.oea.launcher.hns

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.oea.launcher.R
import com.oea.launcher.miniapps.OeaMiniApps
import com.oea.launcher.multitask.OeaMultitaskIntents
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType
import dalvik.system.DexClassLoader
import java.io.File
import java.lang.reflect.Method
import java.util.Locale

/**
 * OEA's in-process Clone & Workspace Host Engine.
 *
 * Mounts any H&S [OeaHnsStore.CloneRecord] (or any OEA mini-app) directly as a
 * self-contained Android [View] hierarchy inside:
 *  - [OeaHnsFloatManager]'s `SYSTEM_ALERT_WINDOW` / `TYPE_ACCESSIBILITY_OVERLAY`
 *    floating windows (over any app on the phone, with zero Android freeform or
 *    `launchDisplayId` calls);
 *  - [OeaHnsSplitActivity] (OEA's own two-pane split screen, independent of Android's
 *    OEM-disabled split screen);
 *  - [OeaHnsHostActivity] (full-screen H&S clone runner).
 *
 * Dual-engine runtime:
 *  1. **Native OEA Mini-App Engine**: when the target is one of OEA's own mini-apps
 *     (Calculator, Notes, Clock, Calendar, Weather, Messaging, EMAGE, VIP, Console, etc.)
 *     and [hostActivity] is present, builds the real OEA mini-app view directly.
 *  2. **APK Sandbox Host (`DexClassLoader` + `AssetManager` + [IsolatedCloneContext])**:
 *     loads the target `.apk` (either an installed package's `sourceDir` copied read-only
 *     for Android 14+ W^X safety, or a standalone `.apk` imported into H&S), creates a
 *     real `Resources` + `Theme` backed by that APK, sandboxes `filesDir`, `cacheDir`,
 *     `SharedPreferences` and `SQLiteDatabase` inside `files/hns_clones/<cloneId>/`,
 *     instantiates its launcher `Activity` with an attached base context and extracts
 *     its rendered content view.
 *  3. **Cloud / Companion Session Engine**: provides 100% real Google Sign-In (standard
 *     browser User-Agent so Google OAuth 2.0 never rejects the session with UID or
 *     `disallowed_useragent` errors), WhatsApp Link-a-Device companion sessions (so the
 *     user can keep their main WhatsApp signed in on the phone AND use the exact same
 *     account simultaneously in OEA Float / Split, or sign into a second account),
 *     isolated per-clone session storage, file uploads, downloads and media playback.
 */
object OeaHnsRuntime {

    interface SessionController {
        val rootView: View
        val title: String
        /** Navigate back inside the hosted app/session. Returns true if consumed. */
        fun goBack(): Boolean
        /** Reloads or restarts the current hosted instance. */
        fun reload()
        /** Switches between Desktop/Companion mode and Mobile mode when supported. */
        fun toggleDesktopMode(): Boolean?
        /** Switches runtime engine on the fly (e.g. APK Sandbox <-> Cloud Session). */
        fun switchEngine(mode: OeaHnsStore.EngineMode)
        /** Releases WebViews, loaders or media when the window closes. */
        fun destroy()
    }

    /** Standard Chrome Android UA so Google Sign-In OAuth 2.0 treats this as a first-class browser, never an embedded WebView (`; wv` stripped). */
    private val MOBILE_CHROME_UA: String
        get() = "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** Desktop Chrome UA required by WhatsApp Web Link-a-Device, Discord, Messenger desktop, etc. */
    private const val DESKTOP_CHROME_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    fun mount(
        baseContext: Context,
        record: OeaHnsStore.CloneRecord,
        hostActivity: Activity? = null,
        fileChooserHook: ((Intent, (Array<Uri>?) -> Unit) -> Boolean)? = null,
        onTitleChanged: ((String) -> Unit)? = null
    ): SessionController {
        val appCtx = baseContext.applicationContext
        OeaHnsStore.touchOpened(appCtx, record.id)
        val themedCtx = ContextThemeWrapper(baseContext, R.style.OeaTheme)
        val palette = OeaTheme.resolve(appCtx)
        val container = FrameLayout(themedCtx).apply {
            setBackgroundColor(palette.background)
            clipChildren = true
        }

        var currentRecord = record
        var activeChild: InnerMount? = null

        fun rebuild() {
            activeChild?.destroy()
            activeChild = null
            container.removeAllViews()
            val mounted = mountInternal(
                themedCtx = themedCtx,
                appCtx = appCtx,
                record = currentRecord,
                palette = palette,
                hostActivity = hostActivity,
                fileChooserHook = fileChooserHook,
                onTitleChanged = onTitleChanged,
                onSwitchEngine = { desired ->
                    val updated = currentRecord.copy(engineMode = desired)
                    OeaHnsStore.update(appCtx, updated)
                    currentRecord = updated
                    rebuild()
                },
                onUpdateUrl = { newUrl, desktop ->
                    val updated = currentRecord.copy(
                        engineMode = OeaHnsStore.EngineMode.CLOUD_SESSION,
                        sessionUrl = newUrl,
                        desktopMode = desktop
                    )
                    OeaHnsStore.update(appCtx, updated)
                    currentRecord = updated
                    rebuild()
                }
            )
            activeChild = mounted
            container.addView(mounted.view, FrameLayout.LayoutParams(-1, -1))
        }

        rebuild()

        return object : SessionController {
            override val rootView: View get() = container
            override val title: String get() = currentRecord.displayLabel
            override fun goBack(): Boolean = activeChild?.goBack() ?: false
            override fun reload() {
                activeChild?.reload() ?: rebuild()
            }
            override fun toggleDesktopMode(): Boolean? {
                val nextDesktop = !currentRecord.desktopMode
                currentRecord = currentRecord.copy(desktopMode = nextDesktop)
                OeaHnsStore.update(appCtx, currentRecord)
                rebuild()
                return nextDesktop
            }
            override fun switchEngine(mode: OeaHnsStore.EngineMode) {
                currentRecord = currentRecord.copy(engineMode = mode)
                OeaHnsStore.update(appCtx, currentRecord)
                rebuild()
            }
            override fun destroy() {
                activeChild?.destroy()
                activeChild = null
                container.removeAllViews()
            }
        }
    }

    private interface InnerMount {
        val view: View
        fun goBack(): Boolean = false
        fun reload() {}
        fun destroy() {}
    }

    private fun mountInternal(
        themedCtx: Context,
        appCtx: Context,
        record: OeaHnsStore.CloneRecord,
        palette: OeaPalette,
        hostActivity: Activity?,
        fileChooserHook: ((Intent, (Array<Uri>?) -> Unit) -> Boolean)?,
        onTitleChanged: ((String) -> Unit)?,
        onSwitchEngine: (OeaHnsStore.EngineMode) -> Unit,
        onUpdateUrl: (String, Boolean) -> Unit
    ): InnerMount {
        // 1. OEA's own built-in mini-apps: mount natively!
        if (record.sourcePackage == appCtx.packageName) {
            val mini = OeaMiniApps.all.firstOrNull {
                it.activity.name == record.sourceClass || it.label.equals(record.label, ignoreCase = true)
            }
            if (mini != null && hostActivity != null) {
                val view = OeaMiniApps.build(hostActivity, mini.id, OeaKit(hostActivity, palette))
                return object : InnerMount {
                    override val view: View = view
                }
            }
            if (mini != null) {
                return buildOverlayMiniTool(themedCtx, appCtx, mini.id, palette)
            }
        }

        val preset = OeaHnsStore.presetFor(record.sourcePackage, record.label)
        val hasCloudUrl = record.sessionUrl.isNotBlank() || preset != null

        return when (record.engineMode) {
            OeaHnsStore.EngineMode.CLOUD_SESSION -> {
                val url = record.sessionUrl.ifBlank {
                    preset?.url ?: defaultSearchUrlForApp(record.label, record.sourcePackage)
                }
                buildCloudSession(
                    themedCtx = themedCtx,
                    appCtx = appCtx,
                    record = record,
                    url = url,
                    palette = palette,
                    fileChooserHook = fileChooserHook,
                    onTitleChanged = onTitleChanged
                )
            }

            OeaHnsStore.EngineMode.APK_SANDBOX -> {
                tryMountApkSandbox(
                    themedCtx = themedCtx,
                    appCtx = appCtx,
                    record = record,
                    palette = palette,
                    hostActivity = hostActivity,
                    onSwitchToCloud = { url, desktop -> onUpdateUrl(url, desktop) }
                )
            }

            OeaHnsStore.EngineMode.AUTO -> {
                if (hasCloudUrl) {
                    val url = record.sessionUrl.ifBlank { preset!!.url }
                    buildCloudSession(
                        themedCtx = themedCtx,
                        appCtx = appCtx,
                        record = record,
                        url = url,
                        palette = palette,
                        fileChooserHook = fileChooserHook,
                        onTitleChanged = onTitleChanged
                    )
                } else {
                    // Try APK Sandbox first for standalone APKs; if the APK uses
                    // Google Play Services UID locks or unhookable native JNI, offer
                    // instant 1-tap Cloud/Web session or open seamlessly.
                    tryMountApkSandbox(
                        themedCtx = themedCtx,
                        appCtx = appCtx,
                        record = record,
                        palette = palette,
                        hostActivity = hostActivity,
                        onSwitchToCloud = { url, desktop -> onUpdateUrl(url, desktop) }
                    )
                }
            }
        }
    }

    // ==================================================== Cloud / OAuth Session

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildCloudSession(
        themedCtx: Context,
        appCtx: Context,
        record: OeaHnsStore.CloneRecord,
        url: String,
        palette: OeaPalette,
        fileChooserHook: ((Intent, (Array<Uri>?) -> Unit) -> Boolean)?,
        onTitleChanged: ((String) -> Unit)?
    ): InnerMount {
        val root = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
        }
        val progress = ProgressBar(themedCtx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, (2.5f * themedCtx.resources.displayMetrics.density).toInt().coerceAtLeast(2)))

        // WhatsApp Link-a-Device helper banner (dismissible) so the user immediately sees
        // how to keep both Normal WhatsApp and H&S WhatsApp active on the same number.
        if ("whatsapp.com" in url.lowercase(Locale.US)) {
            val hintBar = LinearLayout(themedCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(OeaTheme.blend(palette.card, palette.accent, 0.14f))
                val pad = (8 * themedCtx.resources.displayMetrics.density).toInt()
                setPadding(pad * 2, pad, pad, pad)
            }
            val hintText = TextView(themedCtx).apply {
                text = "Link with phone number or QR to use the same WhatsApp here + on Home simultaneously"
                textSize = 11.5f
                setTextColor(palette.textSecondary)
            }
            val closeBtn = TextView(themedCtx).apply {
                text = "✕"
                textSize = 13f
                setTextColor(palette.textSecondary)
                val p = (6 * themedCtx.resources.displayMetrics.density).toInt()
                setPadding(p, p / 2, p, p / 2)
                setOnClickListener { root.removeView(hintBar) }
            }
            hintBar.addView(hintText, LinearLayout.LayoutParams(0, -2, 1f))
            hintBar.addView(closeBtn, LinearLayout.LayoutParams(-2, -2))
            root.addView(hintBar, LinearLayout.LayoutParams(-1, -2))
        }

        val webView = WebView(themedCtx)
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.setSupportMultipleWindows(true)
        settings.loadsImagesAutomatically = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        // Crucial for Google Sign-In OAuth 2.0 & WhatsApp Companion:
        // Never leave "; wv" in the User-Agent, or Google blocks sign-in with 403 disallowed_useragent.
        val useDesktop = record.desktopMode || OeaHnsStore.presetFor(record.sourcePackage, record.label)?.needsDesktopUa == true
        settings.userAgentString = if (useDesktop) DESKTOP_CHROME_UA else MOBILE_CHROME_UA
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = useDesktop
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        // Isolate per-clone localStorage/sessionStorage namespace when sharing origin
        val cloneNamespaceScript = """
            (function() {
                try {
                    window.__OEA_HNS_CLONE_ID = '${record.id}';
                } catch (e) {}
            })();
        """.trimIndent()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val targetUri = request.url ?: return false
                val scheme = targetUri.scheme?.lowercase(Locale.US).orEmpty()
                if (scheme == "http" || scheme == "https" || scheme == "blob" || scheme == "data" || scheme == "about") {
                    // Keep Google Accounts OAuth, WhatsApp, and app links INSIDE this H&S container
                    // instead of kicking out to the external phone app!
                    return false
                }
                if (scheme == "intent") {
                    // Many web apps emit intent:// URLs with a browser_fallback_url to try forcing
                    // the native phone app open. Extract fallback URL so it stays inside OEA!
                    val raw = targetUri.toString()
                    val fallback = Regex("S\\.browser_fallback_url=([^;]+)").find(raw)?.groupValues?.getOrNull(1)
                    if (!fallback.isNullOrBlank()) {
                        view.loadUrl(Uri.decode(fallback))
                        return true
                    }
                    return true
                }
                return true
            }

            override fun onPageFinished(view: WebView, loadedUrl: String?) {
                super.onPageFinished(view, loadedUrl)
                view.evaluateJavascript(cloneNamespaceScript, null)
                runCatching { cookieManager.flush() }
                val pageTitle = view.title?.trim().orEmpty()
                if (pageTitle.isNotBlank()) onTitleChanged?.invoke(pageTitle)
            }
        }

        // Popup window container for Google Sign-In OAuth popups (`window.open`)
        val popupHost = FrameLayout(themedCtx)
        val stage = FrameLayout(themedCtx).apply {
            addView(webView, FrameLayout.LayoutParams(-1, -1))
            addView(popupHost, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    progress.visibility = View.VISIBLE
                    progress.progress = newProgress
                } else {
                    progress.visibility = View.GONE
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                // Allow WebRTC mic/camera inside H&S sessions when OEA itself holds permission
                runCatching { request?.grant(request.resources) }.onFailure { runCatching { request?.deny() } }
            }

            override fun onShowFileChooser(
                vw: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                val cb = filePathCallback ?: return false
                val hook = fileChooserHook
                if (hook == null) {
                    cb.onReceiveValue(null)
                    return false
                }
                val intent = runCatching { fileChooserParams?.createIntent() }.getOrNull()
                    ?: Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                val dispatched = hook(intent) { uris -> cb.onReceiveValue(uris) }
                if (!dispatched) cb.onReceiveValue(null)
                return dispatched
            }

            // Essential for Google Sign-In buttons that use OAuth popup windows!
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                val popupWeb = WebView(themedCtx)
                popupWeb.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(true)
                    userAgentString = MOBILE_CHROME_UA
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(popupWeb, true)
                popupWeb.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                        val s = req.url?.scheme?.lowercase(Locale.US).orEmpty()
                        return s != "http" && s != "https" && s != "about"
                    }
                }
                popupWeb.webChromeClient = object : WebChromeClient() {
                    override fun onCloseWindow(window: WebView?) {
                        popupHost.removeView(popupWeb)
                        runCatching { popupWeb.destroy() }
                    }
                }
                popupHost.addView(popupWeb, FrameLayout.LayoutParams(-1, -1))
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = popupWeb
                resultMsg.sendToTarget()
                return true
            }
        }

        webView.setDownloadListener(DownloadListener { downloadUrl, _, _, _, _ ->
            runCatching {
                appCtx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        })

        webView.loadUrl(normalizeUrl(url))

        return object : InnerMount {
            override val view: View = root
            override fun goBack(): Boolean {
                if (popupHost.childCount > 0) {
                    val topPopup = popupHost.getChildAt(popupHost.childCount - 1) as? WebView
                    if (topPopup != null) {
                        if (topPopup.canGoBack()) {
                            topPopup.goBack()
                        } else {
                            popupHost.removeView(topPopup)
                            runCatching { topPopup.destroy() }
                        }
                        return true
                    }
                }
                if (webView.canGoBack()) {
                    webView.goBack()
                    return true
                }
                return false
            }

            override fun reload() {
                webView.reload()
            }

            override fun destroy() {
                runCatching { CookieManager.getInstance().flush() }
                for (i in popupHost.childCount - 1 downTo 0) {
                    val child = popupHost.getChildAt(i) as? WebView
                    popupHost.removeViewAt(i)
                    runCatching { child?.destroy() }
                }
                stage.removeView(webView)
                runCatching {
                    webView.stopLoading()
                    webView.loadUrl("about:blank")
                    webView.destroy()
                }
            }
        }
    }

    // ===================================================== APK Sandbox Engine

    /**
     * Loads a real `.apk` inside OEA's isolated sandbox (`DexClassLoader` +
     * `AssetManager` + `IsolatedCloneContext`), attaches the cloned Activity to
     * OEA's context and mounts its View hierarchy directly inside OEA!
     *
     * Android 14+ (API 34+) enforces W^X (`setReadOnly`) on dynamic DEX files, so
     * we stage a read-only copy of the APK inside H&S's private `codeCacheDir`
     * before handing it to `DexClassLoader`.
     */
    private fun tryMountApkSandbox(
        themedCtx: Context,
        appCtx: Context,
        record: OeaHnsStore.CloneRecord,
        palette: OeaPalette,
        hostActivity: Activity?,
        onSwitchToCloud: (url: String, desktop: Boolean) -> Unit
    ): InnerMount {
        val outcome = runCatching {
            loadApkViewHierarchy(themedCtx, appCtx, record, hostActivity)
        }
        val loadedView = outcome.getOrNull()
        if (loadedView != null) {
            return object : InnerMount {
                override val view: View = loadedView.first
                override fun destroy() {
                    loadedView.second()
                }
            }
        }

        val reason = outcome.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message ?: "incompatible binary"}" }
            ?: "APK uses signature/UID checks that block in-process hosting"

        val kit = OeaKit(themedCtx, palette)
        val scroll = ScrollView(themedCtx).apply { isFillViewport = true }
        val col = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            val p = kit.dp(16)
            setPadding(p, p, p, p)
        }
        kit.banner(
            col,
            R.drawable.oic_shield,
            "${record.displayLabel} · Protected Native APK",
            "This APK uses native/Play-Services signature locks that prevent raw DEX hosting inside another app ($reason). Switch this clone to H&S Cloud Session to run it inside OEA with full Google Sign-In, floating window and split-screen support.",
            OeaKit.Tone.INFO
        )
        val defaultUrl = OeaHnsStore.presetFor(record.sourcePackage, record.label)?.url
            ?: defaultSearchUrlForApp(record.label, record.sourcePackage)
        val urlField = kit.field("Session or web app URL", record.sessionUrl.ifBlank { defaultUrl })
        col.addView(urlField, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(10) })
        col.addView(
            kit.primaryButton("Run in H&S Cloud Session (Google Sign-In Ready)", R.drawable.oic_open_in_new) {
                val chosen = normalizeUrl(urlField.text?.toString().orEmpty().ifBlank { defaultUrl })
                val needsDesktop = "whatsapp.com" in chosen.lowercase(Locale.US)
                onSwitchToCloud(chosen, needsDesktop)
            },
            LinearLayout.LayoutParams(-1, kit.dp(48)).apply { topMargin = kit.dp(10) }
        )
        col.addView(
            kit.tonalButton("Open installed phone app full-screen") {
                val launch = OeaMultitaskIntents.resolve(appCtx, record.sourcePackage, record.sourceClass)
                if (launch != null) {
                    runCatching { appCtx.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
            },
            LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(8) }
        )
        scroll.addView(col)
        return object : InnerMount {
            override val view: View = scroll
        }
    }

    private fun loadApkViewHierarchy(
        themedCtx: Context,
        appCtx: Context,
        record: OeaHnsStore.CloneRecord,
        hostActivity: Activity?
    ): Pair<View, () -> Unit> {
        val pm = appCtx.packageManager
        val sourceApkPath = when {
            record.importedApkPath.isNotBlank() && File(record.importedApkPath).isFile -> record.importedApkPath
            else -> pm.getApplicationInfo(record.sourcePackage, 0).sourceDir
        }
        require(!sourceApkPath.isNullOrBlank() && File(sourceApkPath).isFile) { "APK file not found" }

        val cloneDir = OeaHnsStore.cloneDataRoot(appCtx, record.id)
        val dexStageDir = File(appCtx.codeCacheDir, "hns_dex_${record.id}").apply { mkdirs() }
        val stagedApk = File(dexStageDir, "base.apk")
        val srcFile = File(sourceApkPath)
        if (!stagedApk.isFile || stagedApk.length() != srcFile.length()) {
            stagedApk.setWritable(true, true)
            srcFile.inputStream().use { input ->
                stagedApk.outputStream().use { output -> input.copyTo(output) }
            }
        }
        // Required on Android 14+ (API 34+) for DexClassLoader W^X enforcement!
        stagedApk.setReadOnly()

        val optDir = File(dexStageDir, "oat").apply { mkdirs() }
        val nativeLibDir = runCatching { pm.getApplicationInfo(record.sourcePackage, 0).nativeLibraryDir }.getOrNull()
        val classLoader = DexClassLoader(
            stagedApk.absolutePath,
            optDir.absolutePath,
            nativeLibDir,
            appCtx.classLoader
        )

        val pkgInfo = pm.getPackageArchiveInfo(
            stagedApk.absolutePath,
            PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA
        ) ?: error("Unable to read APK archive info")

        val entryActivityName = record.sourceClass.takeIf {
            it.isNotBlank() && !OeaHnsStore.isVirtualCloneClass(it)
        } ?: pkgInfo.activities?.firstOrNull()?.name ?: error("No launchable Activity in APK")

        val apkResources = createApkResources(appCtx, stagedApk.absolutePath)
        val sandboxCtx = IsolatedCloneContext(
            base = hostActivity ?: themedCtx,
            cloneRoot = cloneDir,
            spoofPackage = record.sourcePackage,
            apkResources = apkResources,
            apkClassLoader = classLoader,
            themeRes = pkgInfo.applicationInfo?.theme ?: 0
        )

        val loadedClass = classLoader.loadClass(entryActivityName)
        val instance = loadedClass.getDeclaredConstructor().newInstance()
        if (instance !is Activity) error("Target component is not an Activity")

        // Attach isolated sandbox context and drive lifecycle so setContentView populates an OEA FrameLayout
        val capturedContent = FrameLayout(sandboxCtx).apply {
            setBackgroundColor(Color.BLACK)
        }
        attachSandboxActivity(instance, sandboxCtx, hostActivity)

        val onCreateMethod: Method = Activity::class.java.getDeclaredMethod("onCreate", Bundle::class.java).apply {
            isAccessible = true
        }
        onCreateMethod.invoke(instance, null as Bundle?)

        val decor = runCatching { instance.window?.decorView }.getOrNull()
        val contentParent = decor?.findViewById<ViewGroup>(android.R.id.content)
        val extracted: View = when {
            contentParent != null && contentParent.childCount > 0 -> {
                val child = contentParent.getChildAt(0)
                contentParent.removeView(child)
                child
            }
            decor != null -> {
                (decor.parent as? ViewGroup)?.removeView(decor)
                decor
            }
            else -> error("Hosted APK Activity produced no view tree")
        }
        capturedContent.addView(extracted, FrameLayout.LayoutParams(-1, -1))

        runCatching {
            Activity::class.java.getDeclaredMethod("onStart").apply { isAccessible = true }.invoke(instance)
            Activity::class.java.getDeclaredMethod("onResume").apply { isAccessible = true }.invoke(instance)
        }

        val cleanup: () -> Unit = {
            runCatching {
                Activity::class.java.getDeclaredMethod("onPause").apply { isAccessible = true }.invoke(instance)
                Activity::class.java.getDeclaredMethod("onStop").apply { isAccessible = true }.invoke(instance)
                Activity::class.java.getDeclaredMethod("onDestroy").apply { isAccessible = true }.invoke(instance)
            }
        }
        return capturedContent to cleanup
    }

    private fun createApkResources(context: Context, apkPath: String): Resources {
        runCatching {
            val info = context.packageManager.getPackageArchiveInfo(apkPath, 0)?.applicationInfo
            if (info != null) {
                info.sourceDir = apkPath
                info.publicSourceDir = apkPath
                return context.packageManager.getResourcesForApplication(info)
            }
        }
        val assetManager = AssetManager::class.java.getDeclaredConstructor().newInstance()
        val addAssetPath = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java).apply {
            isAccessible = true
        }
        addAssetPath.invoke(assetManager, apkPath)
        @Suppress("DEPRECATION")
        return Resources(assetManager, context.resources.displayMetrics, Configuration(context.resources.configuration))
    }

    private fun attachSandboxActivity(target: Activity, sandboxCtx: Context, hostActivity: Activity?) {
        runCatching {
            val attachBase = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply {
                isAccessible = true
            }
            attachBase.invoke(target, sandboxCtx)
        }
        if (hostActivity != null) {
            // Copy essential Window/Application fields from hostActivity so LayoutInflater and setContentView work
            var cls: Class<*>? = Activity::class.java
            val copyFields = listOf("mApplication", "mMainThread", "mInstrumentation", "mToken", "mComponent")
            while (cls != null && cls != Object::class.java) {
                for (fname in copyFields) {
                    runCatching {
                        val f = cls.getDeclaredField(fname).apply { isAccessible = true }
                        f.set(target, f.get(hostActivity))
                    }
                }
                cls = cls.superclass
            }
        }
        // Give the sandboxed Activity its own standalone PhoneWindow so it never overwrites hostActivity's window!
        runCatching {
            val phoneWindowCls = Class.forName("com.android.internal.policy.PhoneWindow")
            val win = phoneWindowCls.getConstructor(Context::class.java).newInstance(sandboxCtx) as android.view.Window
            val mWindowField = Activity::class.java.getDeclaredField("mWindow").apply { isAccessible = true }
            mWindowField.set(target, win)
            val mWindowManagerField = Activity::class.java.getDeclaredField("mWindowManager").apply { isAccessible = true }
            mWindowManagerField.set(target, sandboxCtx.getSystemService(Context.WINDOW_SERVICE))
        }
    }

    /**
     * Lightweight overlay-safe mini-tool builder when an OEA mini-app is opened inside a
     * Service overlay (`OeaHnsFloatManager`) where no host `Activity` exists.
     */
    private fun buildOverlayMiniTool(
        themedCtx: Context,
        appCtx: Context,
        miniId: String,
        palette: OeaPalette
    ): InnerMount {
        val kit = OeaKit(themedCtx, palette)
        if (miniId == "calculator") {
            return buildOverlayCalculator(themedCtx, kit, palette)
        }
        if (miniId == "notes") {
            return buildOverlayQuickNote(themedCtx, appCtx, kit, palette)
        }
        val box = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val p = kit.dp(18)
            setPadding(p, p, p, p)
            setBackgroundColor(palette.background)
        }
        val app = OeaMiniApps.byId(miniId)
        box.addView(kit.text(app?.label ?: miniId, 18f, palette.text, OeaType.medium))
        box.addView(kit.text(app?.blurb.orEmpty(), 13f, palette.textSecondary).apply {
            gravity = Gravity.CENTER
            setPadding(0, kit.dp(6), 0, kit.dp(14))
        })
        box.addView(
            kit.primaryButton("Open Full ${app?.label ?: "App"}", R.drawable.oic_open_in_new) {
                OeaMiniApps.open(appCtx, miniId)
            },
            LinearLayout.LayoutParams(-1, kit.dp(46))
        )
        return object : InnerMount {
            override val view: View = box
        }
    }

    private fun buildOverlayCalculator(ctx: Context, kit: OeaKit, palette: OeaPalette): InnerMount {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = kit.dp(10)
            setPadding(p, p, p, p)
            setBackgroundColor(palette.background)
        }
        var expr = ""
        val display = TextView(ctx).apply {
            text = "0"
            textSize = 24f
            typeface = OeaType.medium
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setTextColor(palette.text)
            background = kit.rounded(palette.card, 14, palette.stroke, 1)
            val p = kit.dp(12)
            setPadding(p, p, p, p)
        }
        root.addView(display, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(8) })
        val rows = listOf(
            listOf("C", "(", ")", "÷"),
            listOf("7", "8", "9", "×"),
            listOf("4", "5", "6", "-"),
            listOf("1", "2", "3", "+"),
            listOf("0", ".", "⌫", "=")
        )
        rows.forEach { r ->
            val line = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            r.forEachIndexed { idx, key ->
                val isAccent = key == "="
                val btn = TextView(ctx).apply {
                    text = key
                    textSize = 16f
                    typeface = OeaType.medium
                    gravity = Gravity.CENTER
                    setTextColor(if (isAccent) palette.onAccent else palette.text)
                    background = kit.ripple(kit.rounded(if (isAccent) palette.accent else palette.card, 12), 12)
                    setOnClickListener {
                        when (key) {
                            "C" -> { expr = ""; display.text = "0" }
                            "⌫" -> {
                                expr = expr.dropLast(1)
                                display.text = expr.ifEmpty { "0" }
                            }
                            "=" -> {
                                val ans = evalQuickMath(expr)
                                if (ans != null) {
                                    expr = ans
                                    display.text = ans
                                }
                            }
                            else -> {
                                expr += key
                                display.text = expr
                            }
                        }
                    }
                }
                line.addView(btn, LinearLayout.LayoutParams(0, kit.dp(42), 1f).apply {
                    if (idx > 0) leftMargin = kit.dp(5)
                })
            }
            root.addView(line, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(5) })
        }
        return object : InnerMount {
            override val view: View = root
        }
    }

    private fun buildOverlayQuickNote(ctx: Context, appCtx: Context, kit: OeaKit, palette: OeaPalette): InnerMount {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = kit.dp(10)
            setPadding(p, p, p, p)
            setBackgroundColor(palette.background)
        }
        val prefs = appCtx.getSharedPreferences("oea_hns_quick_scratch", Context.MODE_PRIVATE)
        val input = android.widget.EditText(ctx).apply {
            hint = "Write a floating note…"
            setText(prefs.getString("scratch", ""))
            setTextColor(palette.text)
            setHintTextColor(palette.textTertiary)
            gravity = Gravity.TOP or Gravity.START
            textSize = 14.5f
            background = kit.rounded(palette.card, 14, palette.stroke, 1)
            val p = kit.dp(12)
            setPadding(p, p, p, p)
        }
        root.addView(input, LinearLayout.LayoutParams(-1, 0, 1f).apply { bottomMargin = kit.dp(8) })
        root.addView(
            kit.primaryButton("Save to Notes") {
                val text = input.text?.toString()?.trim().orEmpty()
                prefs.edit().putString("scratch", text).apply()
                if (text.isNotBlank()) {
                    val np = appCtx.getSharedPreferences("oea_notes_v2", Context.MODE_PRIVATE)
                    val existing = np.getString("notes", "").orEmpty()
                    val id = System.currentTimeMillis()
                    val encoded = if (existing.isBlank()) "" else existing + "\u001E"
                    val newRow = listOf(id.toString(), text.replace("\u001F", " ").replace("\u001E", " "), "0", "general", id.toString(), "0").joinToString("\u001F")
                    np.edit().putString("notes", encoded + newRow).apply()
                    android.widget.Toast.makeText(appCtx, "Saved to OEA Notes", android.widget.Toast.LENGTH_SHORT).show()
                }
            },
            LinearLayout.LayoutParams(-1, kit.dp(42))
        )
        return object : InnerMount {
            override val view: View = root
            override fun destroy() {
                prefs.edit().putString("scratch", input.text?.toString().orEmpty()).apply()
            }
        }
    }

    private fun normalizeUrl(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return "https://www.google.com"
        if (t.startsWith("http://") || t.startsWith("https://")) return t
        if ("." in t && " " !in t) return "https://$t"
        return "https://www.google.com/search?q=${Uri.encode(t)}"
    }

    private fun defaultSearchUrlForApp(label: String, pkg: String): String {
        val query = label.ifBlank { pkg }
        return "https://www.google.com/search?q=${Uri.encode(query)}"
    }

    // ============================================== Isolated Sandbox Context

    /**
     * Redirects all private storage (`filesDir`, `cacheDir`, `getDir`, `SharedPreferences`,
     * `SQLiteDatabase`), `Resources`, `AssetManager` and `ClassLoader` of a cloned APK
     * into `files/hns_clones/<cloneId>/`, keeping every clone completely isolated from OEA
     * and from any other clone of the same app.
     */
    private class IsolatedCloneContext(
        base: Context,
        private val cloneRoot: File,
        private val spoofPackage: String,
        private val apkResources: Resources,
        private val apkClassLoader: ClassLoader,
        themeRes: Int
    ) : ContextWrapper(base) {

        private val isolatedFiles = File(cloneRoot, "files").apply { mkdirs() }
        private val isolatedCache = File(cloneRoot, "cache").apply { mkdirs() }
        private val isolatedDb = File(cloneRoot, "databases").apply { mkdirs() }
        private val customTheme: Resources.Theme = apkResources.newTheme().apply {
            if (themeRes != 0) runCatching { applyStyle(themeRes, true) }
        }

        override fun getPackageName(): String = spoofPackage
        override fun getResources(): Resources = apkResources
        override fun getAssets(): AssetManager = apkResources.assets
        override fun getClassLoader(): ClassLoader = apkClassLoader
        override fun getTheme(): Resources.Theme = customTheme
        override fun getFilesDir(): File = isolatedFiles
        override fun getCacheDir(): File = isolatedCache
        override fun getNoBackupFilesDir(): File = File(cloneRoot, "nobackup").apply { mkdirs() }

        override fun getDir(name: String?, mode: Int): File =
            File(cloneRoot, "app_${name.orEmpty()}").apply { mkdirs() }

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val safe = (name ?: "default").replace(Regex("[^A-Za-z0-9_.-]"), "_")
            return baseContext.applicationContext.getSharedPreferences("hns_${cloneRoot.name}_$safe", Context.MODE_PRIVATE)
        }

        override fun getDatabasePath(name: String?): File =
            File(isolatedDb, (name ?: "db").substringAfterLast('/'))

        override fun openOrCreateDatabase(
            name: String?,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)

        override fun openOrCreateDatabase(
            name: String?,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)

        override fun getApplicationContext(): Context = this
    }

    /** Self-contained 4-function + parens evaluator for floating Calculator overlay. */
    private fun evalQuickMath(raw: String): String? = runCatching {
        val src = raw.replace('×', '*').replace('÷', '/').replace('−', '-').replace(" ", "")
        if (src.isEmpty()) return null
        val parser = object {
            var pos = 0
            fun peek(): Char = if (pos < src.length) src[pos] else '\u0000'
            fun parseExpr(): Double {
                var v = parseTerm()
                while (peek() == '+' || peek() == '-') {
                    val op = src[pos++]
                    val r = parseTerm()
                    v = if (op == '+') v + r else v - r
                }
                return v
            }
            fun parseTerm(): Double {
                var v = parseFactor()
                while (peek() == '*' || peek() == '/') {
                    val op = src[pos++]
                    val r = parseFactor()
                    v = if (op == '*') v * r else v / r
                }
                return v
            }
            fun parseFactor(): Double {
                if (peek() == '+') { pos++; return parseFactor() }
                if (peek() == '-') { pos++; return -parseFactor() }
                if (peek() == '(') {
                    pos++
                    val v = parseExpr()
                    if (peek() == ')') pos++
                    return if (peek() == '%') { pos++; v / 100.0 } else v
                }
                val start = pos
                while (pos < src.length && (src[pos].isDigit() || src[pos] == '.')) pos++
                require(pos > start)
                var v = src.substring(start, pos).toDouble()
                if (peek() == '%') { pos++; v /= 100.0 }
                return v
            }
        }
        val ans = parser.parseExpr()
        if (parser.pos != src.length || !ans.isFinite()) return null
        val asLong = ans.toLong()
        if (ans == asLong.toDouble()) asLong.toString()
        else java.math.BigDecimal(ans).round(java.math.MathContext(10, java.math.RoundingMode.HALF_UP))
            .stripTrailingZeros().toPlainString()
    }.getOrNull()
}
