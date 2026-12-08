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
        if (record.sourcePackage == appCtx.packageName) {
            val mini = OeaMiniApps.all.firstOrNull {
                it.activity.name == record.sourceClass || it.label.equals(record.label, ignoreCase = true)
            }
            if (mini != null) {
                if (hostActivity != null) {
                    val view = OeaMiniApps.build(hostActivity, mini.id, OeaKit(hostActivity, palette))
                    return object : InnerMount {
                        override val view: View = view
                    }
                }
                return buildOverlayMiniTool(themedCtx, appCtx, mini.id, palette)
            }
        }

        // Everything else is a clone, and a clone is only drawable once it is a
        // real installed app. Never a browser. Never a search results page.
        return buildNotInstalledNotice(themedCtx, record, palette, onInstallRequested)
    }

    /**
     * What a clone looks like before it is installed: an honest notice and the one
     * action that fixes it.
     */
    private fun buildNotInstalledNotice(
        themedCtx: Context,
        record: OeaHnsStore.CloneRecord,
        palette: OeaPalette,
        onInstallRequested: ((OeaHnsStore.CloneRecord) -> Unit)?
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
