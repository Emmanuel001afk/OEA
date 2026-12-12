package com.oea.launcher.hns

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.oea.launcher.R
import com.oea.launcher.multitask.projection.OeaLiveWindowManager
import com.oea.launcher.miniapps.OeaMiniApps
import com.oea.launcher.pocket.PocketMounted
import com.oea.launcher.pocket.PocketSession
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType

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
 * What this runtime hosts
 * -----------------------
 *  1. **OEA's own mini-apps** — Calculator, Notes, Clock and the rest. Their code is
 *     OEA's code, so their real Views are built and mounted straight into whatever
 *     window asked for them: a floating window, a split-screen pane or the
 *     full-screen host. No projection, no accessibility service, no browser.
 *
 *  2. **Clones** — a clone is a *real installed app* (`com.oea.hns.<slug>`) with its
 *     own package, process and Linux uid. It is not a web page and it is not code
 *     loaded into OEA's process. Because it is a real app, Android will not hand its
 *     views to OEA: it is shown by putting its activity on a display OEA owns
 *     (`OeaLiveWindowManager`), which is also why a clone declares
 *     `android:allowEmbedded="true"` when it is patched.
 *
 *     Until the clone is installed there is nothing to draw. [buildNotInstalledNotice]
 *     says so and offers the one action that fixes it. It deliberately does *not*
 *     substitute a browser for the app: opening `google.com/search?q=WhatsApp` when
 *     someone pressed Float on WhatsApp is what this file used to do, and it is the
 *     single most confusing thing the feature has ever shipped.
 */
object OeaHnsRuntime {

    interface SessionController {
        val rootView: View
        val title: String
        /** Navigate back inside the hosted app. Returns true if consumed. */
        fun goBack(): Boolean
        /** Releases whatever the hosted view is holding when the window closes. */
        fun destroy()
    }

    /**
     * How a record can actually be shown, decided in one place.
     *
     * The three answers are genuinely different, and conflating them is what made an
     * installed clone announce that it was not installed: [mountInternal] returned the
     * install notice for anything that was not an OEA mini-app, without asking whether
     * the clone existed on the phone.
     *
     *  - [Hosted.OEA_VIEW]   OEA's own app. Its Views are OEA's code, so they are built
     *                        and mounted directly.
     *  - [Hosted.LIVE_WINDOW] A real installed app. Android does not hand one app's
     *                        views to another, so it goes on a display OEA owns — in a
     *                        floating window, or inside a split pane.
     *  - [Hosted.NOT_INSTALLED] No package on the phone yet. The only honest content is
     *                        the notice and the button that installs it.
     *  - [Hosted.VIRTUAL]   A pocket-engine record ([OeaHnsStore.Engine.VIRTUAL]).
     *                        There is no package by design — the app runs inside
     *                        OEA from its instance data — so neither the install
     *                        notice nor the live-window opener is the right
     *                        answer. This branch is checked before both, which
     *                        is what keeps a virtual record off every install
     *                        path no matter what its package fields say.
     */
    enum class Hosted { OEA_VIEW, LIVE_WINDOW, NOT_INSTALLED, VIRTUAL }

    fun howToShow(record: OeaHnsStore.CloneRecord): Hosted = when {
        record.ownApp -> Hosted.OEA_VIEW
        record.virtual -> Hosted.VIRTUAL
        record.installed -> Hosted.LIVE_WINDOW
        else -> Hosted.NOT_INSTALLED
    }

    fun mount(
        baseContext: Context,
        record: OeaHnsStore.CloneRecord,
        hostActivity: Activity? = null,
        onInstallRequested: ((OeaHnsStore.CloneRecord) -> Unit)? = null
    ): SessionController {
        val appCtx = baseContext.applicationContext
        OeaHnsStore.touchOpened(appCtx, record.id)
        val themedCtx = ContextThemeWrapper(baseContext, R.style.OeaTheme)
        val palette = OeaTheme.resolve(appCtx)
        val container = FrameLayout(themedCtx).apply {
            setBackgroundColor(palette.background)
            clipChildren = true
        }

        val mounted = mountInternal(themedCtx, appCtx, record, palette, hostActivity, onInstallRequested)
        container.addView(mounted.view, FrameLayout.LayoutParams(-1, -1))

        return object : SessionController {
            override val rootView: View get() = container
            override val title: String get() = record.displayLabel
            override fun goBack(): Boolean = mounted.goBack()
            override fun destroy() {
                mounted.destroy()
                container.removeAllViews()
            }
        }
    }

    private interface InnerMount {
        val view: View
        fun goBack(): Boolean = false
        fun destroy() {}
    }

    private fun mountInternal(
        themedCtx: Context,
        appCtx: Context,
        record: OeaHnsStore.CloneRecord,
        palette: OeaPalette,
        hostActivity: Activity?,
        onInstallRequested: ((OeaHnsStore.CloneRecord) -> Unit)?
    ): InnerMount {
        // OEA's own mini-apps: build the real View, in OEA's own window.
        if (howToShow(record) == Hosted.OEA_VIEW && record.sourcePackage == appCtx.packageName) {
            val mini = OeaMiniApps.all.firstOrNull {
                it.activity.name == record.sourceClass || it.label.equals(record.label, ignoreCase = true)
            }
            if (mini != null) {
                // A floating window has no Activity of its own, so the float manager
                // supplies one: a transparent host that exists only to build Views in.
                val host = hostActivity ?: OeaHnsFloatHostActivity.companionActivity()
                if (host != null) {
                    // The real app, built by its own builder — not a stand-in. A
                    // floating Calculator that is a different, smaller calculator is
                    // the same lie as a browser standing in for WhatsApp: it looks
                    // like the app and is not the app.
                    val view = OeaMiniApps.build(host, mini.id, OeaKit(host, palette))
                    return object : InnerMount {
                        override val view: View = view
                    }
                }
                return buildOverlayMiniTool(themedCtx, appCtx, mini.id, palette)
            }
        }

        // Everything else is a clone — a real installed app in its own process.
        // OEA cannot mount another app's views, so an installed one is never drawn
        // here: it is floated or split on a display OEA owns, from whichever screen
        // the user pressed Float on. This notice is only for a clone that has no
        // package on the phone yet, where there is genuinely nothing to show.
        //
        // The check used to be missing, so this returned the notice for every record
        // that reached it. A clone that the phone already had was described as "not
        // installed on the phone yet" — with an Install button — and the only thing
        // that made it look like it worked was that the install activity saw it was
        // already there, said so, and floated it instead. Anyone opening the clone
        // through the H&S host (or a second Float) got the notice and nothing else.
        // A pocket record: no package exists or should exist, so the install
        // notice (with its button) and the live-window opener below are both
        // wrong doors. This branch comes first so neither is reachable.
        if (howToShow(record) == Hosted.VIRTUAL) {
            // Switch off: the honest notice says so. Switch on: the session
            // opens the app's own Activity in-process; a contained failure
            // reports (record, stage, component) and closes that window only,
            // and the notice below says exactly that — never an install that
            // cannot exist.
            if (!OeaHnsStore.virtualEngineEnabled(appCtx)) {
                return buildVirtualNotice(themedCtx, appCtx, record, palette)
            }
            return mountPocketAsync(themedCtx, appCtx, record, palette, hostActivity)
        }
        if (howToShow(record) == Hosted.NOT_INSTALLED) {
            return buildNotInstalledNotice(themedCtx, record, palette, onInstallRequested, hostActivity)
        }
        return buildInstalledCloneNotice(themedCtx, record, palette, hostActivity)
    }

    /**
     * What a pocket-engine record shows when asked to draw inside an OEA host.
     *
     * The honest state, and nothing else: the app runs inside OEA from its own
     * instance data with no package on the phone, so this screen offers no
     * install button (there is nothing to install) and no live-window opener
     * (there is no package to open). The pocket switch being off is said
     * plainly rather than hidden — a record the user cannot open should say
     * why in one sentence.
     *
     * With the pocket switch on, [PocketSession] replaces this with the real
     * session; with it off — the default — this is the door that tells the
     * truth, which is the same standard the not-installed notice is held to.
     */
    private fun buildVirtualNotice(
        themedCtx: Context,
        appCtx: Context,
        record: OeaHnsStore.CloneRecord,
        palette: OeaPalette
    ): InnerMount {
        val kit = OeaKit(themedCtx, palette)
        val box = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val p = kit.dp(20)
            setPadding(p, p, p, p)
            setBackgroundColor(palette.background)
        }
        box.addView(kit.text(record.displayLabel, 18f, palette.text, OeaType.medium))
        val enabled = OeaHnsStore.virtualEngineEnabled(appCtx)
        val body = if (enabled) {
            "${record.displayLabel} runs inside OEA from its own data — nothing is " +
                "installed on the phone, and nothing needs to be. It is ready to " +
                "open as a pocket window."
        } else {
            "${record.displayLabel} runs inside OEA from its own data — nothing is " +
                "installed on the phone. Pocket apps are switched off right now; " +
                "turn them on in H&S Settings to open it."
        }
        box.addView(
            kit.text(body, 13f, palette.textSecondary).apply {
                setPadding(0, kit.dp(8), 0, kit.dp(16))
            }
        )
        return object : InnerMount {
            override val view: View = box
        }
    }

    /**
     * Opens a pocket session OFF the main thread and fills [container] when
     * it is ready.
     *
     * The mount contract every door relies on is synchronous — float, split
     * and the H&S host all expect a view back now — so this returns a
     * container with an honest "starting" line immediately, then swaps in
     * the app's real view (or the contained-failure notice) when
     * [PocketSession.open] finishes on [PocketSession.openExecutor]. Opening
     * parses dex and resource tables; doing that on the tap thread is how a
     * float becomes an ANR, and the launcher's main thread is exactly what
     * containment must protect.
     *
     * Closing before the open finishes is handled: the session is destroyed
     * the moment it arrives, never attached to a dead window.
     */
    private fun mountPocketAsync(
        themedCtx: Context,
        appCtx: Context,
        record: OeaHnsStore.CloneRecord,
        palette: OeaPalette,
        hostActivity: Activity?
    ): InnerMount {
        val kit = OeaKit(themedCtx, palette)
        val container = FrameLayout(themedCtx).apply {
            setBackgroundColor(palette.background)
            clipChildren = true
        }
        container.addView(
            kit.text("Starting ${record.displayLabel} inside OEA…", 13f, palette.textSecondary).apply {
                gravity = Gravity.CENTER
                setPadding(kit.dp(20), kit.dp(20), kit.dp(20), kit.dp(20))
            },
            FrameLayout.LayoutParams(-1, -1)
        )

        var mounted: PocketMounted? = null
        var closed = false
        val main = Handler(Looper.getMainLooper())
        PocketSession.openExecutor.execute {
            val outcome = PocketSession.open(themedCtx, appCtx, record, hostActivity)
            main.post {
                if (closed) {
                    (outcome as? PocketSession.Outcome.Ready)?.mounted?.destroy()
                    return@post
                }
                when (outcome) {
                    is PocketSession.Outcome.Ready -> {
                        mounted = outcome.mounted
                        container.removeAllViews()
                        container.addView(
                            outcome.mounted.view,
                            FrameLayout.LayoutParams(-1, -1)
                        )
                    }
                    is PocketSession.Outcome.Failed -> {
                        container.removeAllViews()
                        container.addView(
                            buildVirtualClosedNotice(themedCtx, record, palette).view,
                            FrameLayout.LayoutParams(-1, -1)
                        )
                    }
                }
            }
        }

        return object : InnerMount {
            override val view: View get() = container
            override fun goBack(): Boolean = mounted?.goBack() ?: false
            override fun destroy() {
                closed = true
                mounted?.destroy()
            }
        }
    }

    /**
     * What a pocket window shows when the session could not open: it failed
     * contained — logged with record, stage and component, closed by the
     * barrier, and the launcher running this screen is proof the blast radius
     * held. No install button (there is nothing to install), no retry loop
     * (the same input would fail the same way); the stability screen is where
     * the details live.
     */
    private fun buildVirtualClosedNotice(
        themedCtx: Context,
        record: OeaHnsStore.CloneRecord,
        palette: OeaPalette
    ): InnerMount {
        val kit = OeaKit(themedCtx, palette)
        val box = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val p = kit.dp(20)
            setPadding(p, p, p, p)
            setBackgroundColor(palette.background)
        }
        box.addView(kit.text(record.displayLabel, 18f, palette.text, OeaType.medium))
        box.addView(
            kit.text(
                "${record.displayLabel} hit a problem and was closed. The fault was " +
                    "logged with the part that failed — Stability has the details — " +
                    "and OEA itself is running normally.",
                13f,
                palette.textSecondary
            ).apply { setPadding(0, kit.dp(8), 0, kit.dp(16)) }
        )
        return object : InnerMount {
            override val view: View = box
        }
    }

    /**
     * What a clone looks like before it is installed: an honest notice and the one
     * action that fixes it.
     */
    private fun buildNotInstalledNotice(
        themedCtx: Context,
        record: OeaHnsStore.CloneRecord,
        palette: OeaPalette,
        onInstallRequested: ((OeaHnsStore.CloneRecord) -> Unit)?,
        hostActivity: Activity? = null
    ): InnerMount {
        val kit = OeaKit(themedCtx, palette)
        val box = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val p = kit.dp(20)
            setPadding(p, p, p, p)
            setBackgroundColor(palette.background)
        }
        box.addView(kit.text(record.displayLabel, 18f, palette.text, OeaType.medium))
        box.addView(
            kit.text(
                "This clone is not installed on the phone yet.\n\n" +
                    "A clone is a real app with its own package and its own account — " +
                    "that is what lets OEA float it and split-screen it. Installing " +
                    "takes a moment, and Android will ask you to confirm it once.",
                13f,
                palette.textSecondary
            ).apply { setPadding(0, kit.dp(8), 0, kit.dp(16)) }
        )
        if (onInstallRequested != null) {
            box.addView(
                kit.primaryButton("Install ${record.displayLabel}", R.drawable.oic_check_circle_fill) {
                    onInstallRequested(record)
                },
                LinearLayout.LayoutParams(-1, kit.dp(46))
            )
        }
        return object : InnerMount {
            override val view: View = box
        }
    }

    /**
     * What an installed clone shows when it is asked to draw *inside* an OEA host.
     *
     * It cannot, and this says why instead of pretending otherwise: the clone is a
     * separate app with its own process, and Android does not hand one app's views to
     * another. The action it offers is the real thing — open the clone in a display
     * OEA owns — so this pane is a door, not a dead end.
     *
     * Detecting the installed state is not enough on its own: without an action here
     * the screen was a correct sentence followed by nothing, which is the same
     * unsatisfying result as the wrong sentence it replaced.
     */
    private fun buildInstalledCloneNotice(
        themedCtx: Context,
        record: OeaHnsStore.CloneRecord,
        palette: OeaPalette,
        hostActivity: Activity?
    ): InnerMount {
        val kit = OeaKit(themedCtx, palette)
        val box = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val p = kit.dp(20)
            setPadding(p, p, p, p)
            setBackgroundColor(palette.background)
        }
        box.addView(kit.text(record.displayLabel, 18f, palette.text, OeaType.medium))
        box.addView(
            kit.text(
                "${record.displayLabel} is installed and ready.\n\n" +
                    "It is a separate app with its own account, so it opens in its own " +
                    "window or its own half of the screen rather than inside this one.",
                13f,
                palette.textSecondary
            ).apply { setPadding(0, kit.dp(8), 0, kit.dp(16)) }
        )
        val opener = hostActivity ?: themedCtx as? Activity
        box.addView(
            kit.primaryButton("Open ${record.displayLabel}", R.drawable.oic_open_in_new) {
                val context = opener ?: themedCtx
                OeaLiveWindowManager.start(context, record.installedPackage, record.displayLabel)
            },
            LinearLayout.LayoutParams(-1, kit.dp(46))
        )
        return object : InnerMount {
            override val view: View = box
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
