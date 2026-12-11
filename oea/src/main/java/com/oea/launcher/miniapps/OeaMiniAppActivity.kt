package com.oea.launcher.miniapps

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import com.oea.launcher.R
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.ui.OeaInsets
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType

/**
 * Hosts one OEA mini-app, or the index of them.
 *
 * The activity exists for one reason: a mini-app must have a surface that can
 * fault on its own without taking Home with it. Everything a mini-app needs is
 * passed in (a palette and the kit), so a mini-app cannot reach into the
 * launcher's workspace — and a mini-app that throws is caught here.
 *
 * Each mini-app also has its own concrete subclass (see [OeaMiniAppActivities])
 * with its own manifest entry, icon, label and task, so Android and the user
 * see twelve real applications instead of one shared window whose contents had
 * to be guessed from launch extras (which is what made the wrong screen — or a
 * black one — appear on some devices).
 */
open class OeaMiniAppActivity : Activity() {
    private lateinit var palette: OeaPalette
    private lateinit var kit: OeaKit
    private var screenId: String? = null

    /**
     * Concrete mini-app activities hard-code their app here, so the screen a
     * mini-app shows can never depend on intent extras surviving task
     * recreation, or on activity-alias metadata being readable on a given
     * Android build — the two failure modes behind "the app opens to the wrong
     * screen / to nothing".
     */
    open val appId: String? get() = null

    /** True for the plain index host (opened from Settings, not the launcher). */
    private val isIndexHost get() = appId == null && intent.getStringExtra(EXTRA_APP) == null && resolveAliasId() == null

    /**
     * A full-bleed mini-app (EMAGE, VIP, Camera) owns its window, so it keeps its
     * own state across a system dialog instead of being rebuilt. It installs this
     * hook to receive `onActivityResult` — Android's delete confirmation, the
     * document picker for subtitles, the SAF tree grant — and the host hands the
     * result to nothing else.
     */
    var resultHook: ((requestCode: Int, resultCode: Int, data: android.content.Intent?) -> Boolean)? = null

    /**
     * The Console tab currently on screen, kept here rather than in the Console closure
     * so a background result can ask which tab it is drawing for. See [miniTab].
     */
    var consoleTab: String = ""

    /** Called only after Android returns a runtime-permission result. */
    var permissionHook: (() -> Unit)? = null

    /**
     * The gentle refresh path: a full-bleed app reloads its data in place when the
     * permission or the media set changed, instead of the whole screen being
     * rebuilt from scratch (which is what made a gallery jump back to the top).
     */
    var resumeHook: (() -> Unit)? = null

    /** Called before [resumeHook] so an app can save what it has open. */
    var pauseHook: (() -> Unit)? = null

    /** Releases app-owned listeners, players and callbacks when this Activity is destroyed. */
    var destroyHook: (() -> Unit)? = null

    /** Handles in-app back navigation (selection, album, search, thread) before closing the window. */
    var backHook: (() -> Boolean)? = null

    /** True when the current screen was opened from the Mini-apps index and should offer a Back control. */
    internal val showsIndexBack: Boolean get() = screenId != null && isIndexHost

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val created = OeaFaultShield.guard(faultOwner("create")) {
            // Before the first render, so the window is already the right shape:
            // a rotating screen that is still locked is the bug this fixes.
            if (followsDeviceRotation()) {
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            }
            palette = OeaTheme.resolve(this)
            kit = OeaKit(this, palette)
            screenId = resolveScreenId()
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
                    ) {
                        val handled = runCatching { backHook?.invoke() == true }.getOrDefault(false)
                        if (!handled) {
                            if (screenId != null && isIndexHost) show(null) else finish()
                        }
                    }
                }
            }
            renderGuarded(keepScroll = false)
        }
        if (!created) showFatalFallback()
    }

    /**
     * Whether this mini-app turns when the phone is turned.
     *
     * The camera is the only screen that answers yes. It is declared with no fixed
     * orientation precisely so this can happen: held upright it stays upright and
     * the viewfinder is straight, and held sideways the window follows and the
     * viewfinder fills it, which is what a camera is expected to do. Every other
     * mini-app keeps the portrait window its layout was written for.
     *
     * Done here rather than in the manifest because the camera's entry also serves
     * Android's IMAGE_CAPTURE / VIDEO_CAPTURE intents, where the calling app's own
     * orientation is the right answer.
     */
    protected open fun followsDeviceRotation(): Boolean = false

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // The window changed shape, so its bars have to be re-applied; a full-bleed
        // app (the camera) rebuilds itself through its own layout listeners.
        OeaFaultShield.guard(faultOwner("configuration")) {
            OeaInsets.edgeToEdge(window, lightBars = !palette.dark)
        }
    }

    private fun resolveScreenId(): String? = appId ?: intent.getStringExtra(EXTRA_APP) ?: resolveAliasId()

    private fun faultOwner(stage: String): String = "miniapp:${appId ?: screenId ?: "host"}:$stage"

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        val handled = OeaFaultShield.guard(faultOwner("intent")) {
            setIntent(intent)
            screenId = resolveScreenId()
            renderGuarded(keepScroll = false)
        }
        if (!handled) showRenderFallback()
    }

    private fun resolveAliasId(): String? {
        // Kept only so very old home-screen shortcuts that launched through the
        // removed activity aliases keep opening their mini-app instead of the index.
        return try {
            val pm = packageManager
            val info = pm.getActivityInfo(componentName, android.content.pm.PackageManager.GET_META_DATA)
            info.metaData?.getString("oea.miniapp.id")
        } catch (_: Throwable) { null }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // A permission just changed hands (camera, calendar, mic, SMS…): refresh
        // the mini-app so it picks up its new capabilities immediately instead of
        // showing the "needs permission" card until the next visit. A full-bleed
        // app reloads its own data in place; a page-style app is rebuilt.
        val handled = OeaFaultShield.guard(faultOwner("permission")) {
            permissionHook?.invoke()
            val hook = resumeHook
            if (hook != null) hook() else renderGuarded(keepScroll = true)
        }
        if (!handled) showRenderFallback()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        val handled = OeaFaultShield.guard(faultOwner("activity-result")) {
            if (resultHook?.invoke(requestCode, resultCode, data) == true) return
            if (screenId == "camera" && OeaCameraApp.handleActivityResult(this, requestCode, resultCode, data)) return
            if (requestCode == 4001 && resultCode == RESULT_OK) {
                val results = data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
                val text = results?.firstOrNull()?.trim()
                if (!text.isNullOrBlank()) {
                    try {
                        val p = getSharedPreferences("oea_notes_v2", MODE_PRIVATE)
                        val existing = p.getString("notes", "") ?: ""
                        val id = System.currentTimeMillis()
                        val encoded = if (existing.isBlank()) "" else existing + "\u001E"
                        val newRow = listOf(id.toString(), text.replace("\u001F", " ").replace("\u001E", " "), "0", "voice", System.currentTimeMillis().toString(), "0").joinToString("\u001F")
                        p.edit().putString("notes", encoded + newRow).apply()
                        android.widget.Toast.makeText(this, "Voice note saved", android.widget.Toast.LENGTH_SHORT).show()
                    } catch (error: Throwable) {
                        OeaFaultShield.note("miniapp:voice:save-result", error)
                        intent.putExtra("voice_result", text)
                    }
                    renderGuarded()
                    return
                }
            }
            super.onActivityResult(requestCode, resultCode, data)
        }
        if (!handled) showRenderFallback()
    }

    override fun onResume() {
        super.onResume()
        val handled = OeaFaultShield.guard(faultOwner("resume")) {
            if (!::palette.isInitialized) {
                palette = OeaTheme.resolve(this)
                kit = OeaKit(this, palette)
                renderGuarded(keepScroll = false)
                return@guard
            }
            val fresh = OeaTheme.resolve(this)
            if (fresh != palette) {
                palette = fresh
                kit = OeaKit(this, palette)
                renderGuarded(keepScroll = true)
                return@guard
            }
            resumeHook?.let { OeaFaultShield.guard(faultOwner("resume-data"), it) }
        }
        if (!handled) showRenderFallback()
    }

    override fun onPause() {
        OeaFaultShield.guard(faultOwner("pause")) {
            pauseHook?.invoke()
        }
        // The camera's torch is a hardware state the app owes the
        // user: leaving the mini-app puts it out, always.
        if (screenId == "camera") {
            OeaFaultShield.guard("miniapp:camera:pause") { OeaCameraApp.onHostPaused(this) }
        }
        super.onPause()
    }

    override fun onStop() {
        OeaFaultShield.guard(faultOwner("stop")) {
            currentScroll?.let { lastScrollY = it.scrollY }
            currentRoot?.animate()?.cancel()
            currentRoot?.clearAnimation()
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        OeaFaultShield.guard(faultOwner("save-state")) {
            currentScroll?.let { lastScrollY = it.scrollY }
            outState.putInt(STATE_SCROLL_Y, lastScrollY)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        OeaFaultShield.guard(faultOwner("restore-state")) {
            lastScrollY = savedInstanceState.getInt(STATE_SCROLL_Y, lastScrollY).coerceAtLeast(0)
            currentScroll?.let { scroll -> if (lastScrollY > 0) kit.restoreScroll(scroll, lastScrollY) }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        OeaFaultShield.guard(faultOwner("trim-memory")) {
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                currentScroll?.let { lastScrollY = it.scrollY }
            }
        }
    }

    override fun onDestroy() {
        OeaFaultShield.guard(faultOwner("destroy")) {
            destroyHook?.invoke()
            destroyHook = null
            resumeHook = null
            pauseHook = null
            resultHook = null
            permissionHook = null
            backHook = null
            currentScroll = null
            currentRoot?.animate()?.cancel()
            currentRoot = null
        }
        super.onDestroy()
    }

    /** Renders with a containment net: a fault shows an in-app card, never a dead window. */
    private fun renderGuarded(keepScroll: Boolean = true) {
        val ok = OeaFaultShield.guard(faultOwner("render")) { render(keepScroll) }
        if (!ok) showRenderFallback()
    }

    /**
     * Rebuilding a mini-app is how it refreshes itself, so the page must come
     * back where the reader left it. Without this, saving a note, ticking a
     * reminder or sending a message threw the list back to the top.
     */
    private var lastScrollY = 0
    private var currentScroll: android.widget.ScrollView? = null
    private var currentRoot: View? = null

    private fun render(keepScroll: Boolean) {
        if (keepScroll) currentScroll?.let { lastScrollY = kit.currentScrollY(it) } else lastScrollY = 0
        currentScroll = null
        backHook = null
        OeaInsets.edgeToEdge(window, lightBars = !palette.dark)
        val app = OeaMiniApps.byId(screenId)
        if (app != null && app.style == OeaMiniApps.Style.FullBleed) {
            // The app owns the whole window: its own app bar, its own scrolling,
            // its own insets. Wrapping a media grid in a settings page is how you
            // get a gallery that scrolls like one long screenshot.
            val fullBleedRoot = OeaMiniApps.build(this, app.id, kit)
            currentRoot = fullBleedRoot
            setContentView(fullBleedRoot)
            return
        }
        val page = kit.page(
            title = app?.label ?: "Mini-apps",
            subtitle = app?.blurb ?: "Small tools built into OEA. They open straight from the launcher and keep working offline.",
            onBack = when {
                app != null && isIndexHost -> ({ show(null) })
                app != null -> ({ finish() })
                else -> null
            },
            trailing = if (app == null) android.widget.ImageView(this).apply {
                setImageResource(R.drawable.oea_logo)
                layoutParams = LinearLayout.LayoutParams(kit.dp(40), kit.dp(40))
                contentDescription = "OEA"
            } else null
)
        if (app == null) {
            page.content.addView(OeaKitHost.sectionTitle(kit, "On this phone"))
            OeaMiniApps.grid(kit, page.content) { chosen ->
                // The index hands straight over to the app's own task; it never
                // reuses this window, so Back from a mini-app returns to Home,
                // not to a mismatched host.
                if (!OeaMiniApps.open(this, chosen.id)) show(chosen.id)
            }
            kit.note(
                page.content,
                "Each mini-app is its own application with its own icon and task: it opens straight from Home, the drawer and Recents, and a problem inside one stays inside it."
)
        } else {
            val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            body.addView(OeaMiniApps.build(this, app.id, kit), LinearLayout.LayoutParams(-1, -2))
            page.content.addView(body, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(page.root)
        currentRoot = page.root
        currentScroll = page.scroll
        if (lastScrollY > 0) kit.restoreScroll(page.scroll, lastScrollY)
        // Only animate on initial open/navigation; fading on an in-place state
        // change looks like a screen flicker and exposes the top scroll position.
        if (!keepScroll) {
            page.root.alpha = 0f
            page.root.translationY = kit.dpf(10f)
            page.root.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
                .start()
        }
    }

    /**
     * Last-resort content when even the kit cannot build a page: a plain,
     * system-styled message so the window is never blank and Back always works.
     */
    private fun showFatalFallback() {
        showRenderFallback()
    }

    private fun showRenderFallback() {
        runCatching {
            val background = if (OeaTheme.isSystemNight(this)) 0xFF14161C.toInt() else 0xFFF6F7FA.toInt()
            val textColor = if (OeaTheme.isSystemNight(this)) 0xFFF2F4F7.toInt() else 0xFF181B21.toInt()
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 96, 48, 48)
                setBackgroundColor(background)
            }
            root.addView(android.widget.TextView(this).apply {
                text = "This OEA app hit a problem it could not show."
                textSize = 17f
                setTextColor(textColor)
            })
            root.addView(android.widget.TextView(this).apply {
                text = "OEA contained it; the launcher and your other apps are unaffected. Settings › Stability keeps the details."
                textSize = 14f
                setPadding(0, 24, 0, 0)
                setTextColor(textColor)
                alpha = 0.7f
            })
            currentRoot = root
            setContentView(root)
        }.onFailure {
            // Nothing else can be done safely; Android's own window background
            // (never transparent black) remains, and the fault is on record.
            OeaFaultShield.note(faultOwner("fallback"), "even the fallback screen failed to build")
        }
    }

    override fun onBackPressed() {
        val handledByScreen = runCatching { backHook?.invoke() == true }.getOrDefault(false)
        if (handledByScreen) return
        // Inside the index host, Back from a mini-app returns to the index.
        // In a dedicated mini-app window, Back behaves like any other app's.
        if (screenId != null && isIndexHost) {
            show(null)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /** Rebuilds the page in place, which is how a mini-app refreshes itself. */
    fun refresh() = runCatching { renderGuarded() }.onFailure { OeaFaultShield.note(faultOwner("refresh"), it) }

    /** Opens another mini-app (or the index) without stacking activities. Used by the index host only. */
    fun show(id: String?) {
        screenId = id
        runCatching { renderGuarded(keepScroll = false) }.onFailure { OeaFaultShield.note(faultOwner("show"), it) }
    }

    /** A toast that never throws (a dying activity must not shadow the real error). */
    fun say(message: String) {
        runCatching { android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show() }
    }

    companion object {
        const val EXTRA_APP = "oea.miniapp.id"
        private const val STATE_SCROLL_Y = "oea.miniapp.scroll_y"
    }
}

/**
 * The two helpers a mini-app needs from the activity, in one place so a mini-app
 * never holds a reference to the activity itself.
 */
object OeaKitHost {
    /** A section heading, matching the rest of OEA. */
    fun sectionTitle(kit: OeaKit, title: String): View = LinearLayout(kit.context).apply {
        orientation = LinearLayout.VERTICAL
        addView(kit.text(title, 13f, kit.palette.textTertiary, OeaType.medium).apply {
            letterSpacing = 0.08f
            setPadding(kit.dp(6), kit.dp(10), 0, kit.dp(8))
        })
    }
}
