package com.oea.launcher.hns

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.oea.launcher.R
import com.oea.launcher.icons.OeaIconController
import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.model.OeaAppModel
import com.oea.launcher.pocket.PocketStore
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaType
import java.util.Locale
import java.util.concurrent.ExecutorService

enum class OeaAppPickPurpose { CLONE, POCKET, MULTITASK }

/** Pure inclusion, de-duplication and alphabetical grouping rules for every app picker. */
object OeaOriginalAppCatalogue {
    private val HOST_SUFFIXES = setOf(
        "OeaLauncherActivity", "OeaHnsHostActivity", "OeaHnsSplitActivity",
        "OeaHnsCloneInstallActivity", "OeaHnsFloatHostActivity"
    )

    fun prepare(
        input: List<OeaAppInfo>,
        hostPackage: String,
        purpose: OeaAppPickPurpose,
        mountableOeaClasses: Set<String> = emptySet()
    ): List<OeaAppInfo> {
        val filtered = input.filter { app ->
            app.packageName.isNotBlank() && app.className.isNotBlank() &&
                !app.packageName.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT) &&
                !OeaHnsStore.isVirtualCloneClass(app.className) &&
                HOST_SUFFIXES.none { app.className.endsWith(it) } &&
                (purpose == OeaAppPickPurpose.MULTITASK || app.packageName != hostPackage) &&
                (app.packageName != hostPackage || app.className in mountableOeaClasses)
        }
        // Third-party packages are one original app even if they expose several
        // launcher aliases. OEA's mini-apps are separate native multitask targets.
        val distinct = if (purpose == OeaAppPickPurpose.MULTITASK) {
            filtered.distinctBy {
                if (it.packageName == hostPackage) it.packageName + "/" + it.className else it.packageName
            }
        } else {
            filtered.distinctBy { it.packageName }
        }
        return distinct.sortedWith(
            compareBy(String.CASE_INSENSITIVE_ORDER) { app: OeaAppInfo -> app.label }
                .thenBy { it.packageName }.thenBy { it.className }
        )
    }

    fun matches(app: OeaAppInfo, rawQuery: String): Boolean {
        val query = rawQuery.trim().lowercase(Locale.US)
        return query.isEmpty() || app.label.lowercase(Locale.US).contains(query) ||
            app.packageName.lowercase(Locale.US).contains(query)
    }

    fun section(label: String): String =
        label.trim().firstOrNull()?.uppercaseChar()?.takeIf { it in 'A'..'Z' }?.toString() ?: "#"
}

/** Complete searchable, category-filtered, A–Z original-app picker. */
object OeaOriginalAppPicker {
    private sealed interface Row {
        data class Heading(val letter: String) : Row
        data class App(val info: OeaAppInfo, val status: String) : Row
    }

    private data class Filter(val key: String, val label: String)

    fun show(
        host: Activity,
        kit: OeaKit,
        worker: ExecutorService,
        purpose: OeaAppPickPurpose,
        onPickApk: (() -> Unit)? = null,
        onPick: (OeaAppInfo) -> Unit
    ) {
        worker.execute {
            val apps = runCatching {
                OeaOriginalAppCatalogue.prepare(
                    OeaAppModel(host.applicationContext).query(), host.packageName, purpose,
                    com.oea.launcher.miniapps.OeaMiniApps.all.mapTo(HashSet()) { it.activity.name }
                )
            }.getOrDefault(emptyList())
            val cloneCounts = if (purpose == OeaAppPickPurpose.CLONE) {
                OeaHnsStore.list(host).groupingBy { it.sourcePackage }.eachCount()
            } else emptyMap()
            val pocketPackages = if (purpose == OeaAppPickPurpose.POCKET) {
                PocketStore.list(host).mapTo(HashSet()) { it.sourcePackage }
            } else emptySet()

            host.runOnUiThread {
                if (host.isDestroyed) return@runOnUiThread
                val title = when (purpose) {
                    OeaAppPickPurpose.CLONE -> "Clone an original app"
                    OeaAppPickPurpose.POCKET -> "Add an app to Pocket"
                    OeaAppPickPurpose.MULTITASK -> "Choose an original app"
                }
                val subtitle = when (purpose) {
                    OeaAppPickPurpose.CLONE -> "${apps.size} original apps · each selection creates an independent installed clone"
                    OeaAppPickPurpose.POCKET -> "${apps.size} original apps · runs inside OEA without re-signing or installing"
                    OeaAppPickPurpose.MULTITASK -> "${apps.size} apps · phone apps use Pocket; OEA tools mount natively"
                }
                kit.sheet(title, subtitle) { panel, dialog ->
                    if (onPickApk != null) {
                        panel.addView(
                            kit.tonalButton("Import standalone .APK file") { dialog.dismiss(); onPickApk() },
                            LinearLayout.LayoutParams(-1, kit.dp(44)).apply { bottomMargin = kit.dp(8) }
                        )
                    }
                    val search = kit.field("Search every app or package (for example WhatsApp)…", "")
                    panel.addView(search, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(6) })

                    val filters = listOf(
                        Filter("all", "All"), Filter("social", "Social"),
                        Filter("media", "Media"), Filter("productivity", "Tools"),
                        Filter("system", "Preinstalled")
                    ) + if (purpose == OeaAppPickPurpose.MULTITASK) listOf(Filter("oea", "OEA")) else emptyList()
                    var selectedFilter = "all"
                    val chipBar = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
                    val chipScroll = HorizontalScrollView(host).apply { isHorizontalScrollBarEnabled = false }
                    chipScroll.addView(chipBar)
                    panel.addView(chipScroll, LinearLayout.LayoutParams(-1, kit.dp(42)))

                    val height = (host.resources.displayMetrics.heightPixels * 0.56f).toInt()
                        .coerceIn(kit.dp(280), kit.dp(560))
                    val list = RecyclerView(host).apply {
                        layoutManager = LinearLayoutManager(host)
                        setHasFixedSize(false)
                    }
                    panel.addView(list, LinearLayout.LayoutParams(-1, height))
                    val count = kit.text("", 11.5f, kit.palette.textSecondary)
                    panel.addView(count, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(6) })

                    lateinit var refresh: () -> Unit
                    val adapter = Adapter(host, kit) { app ->
                        dialog.dismiss()
                        onPick(app)
                    }
                    list.adapter = adapter
                    refresh = {
                        val query = search.text?.toString().orEmpty()
                        val matching = apps.filter { app ->
                            OeaOriginalAppCatalogue.matches(app, query) && inCategory(host, app, selectedFilter)
                        }.map { app ->
                            val status = when (purpose) {
                                OeaAppPickPurpose.CLONE -> {
                                    val count = cloneCounts[app.packageName] ?: 0
                                    app.packageName + if (count == 0) "" else " · $count existing clone" + (if (count == 1) "" else "s")
                                }
                                OeaAppPickPurpose.POCKET -> app.packageName + if (app.packageName in pocketPackages) " · Already in Pocket" else ""
                                OeaAppPickPurpose.MULTITASK -> if (app.packageName == host.packageName) "OEA · native window" else app.packageName + " · Pocket"
                            }
                            Row.App(app, status)
                        }
                        val grouped = ArrayList<Row>(matching.size + 26)
                        var previous = ""
                        matching.forEach { row ->
                            val letter = OeaOriginalAppCatalogue.section(row.info.label)
                            if (letter != previous) {
                                grouped += Row.Heading(letter)
                                previous = letter
                            }
                            grouped += row
                        }
                        adapter.rows = grouped
                        adapter.notifyDataSetChanged()
                        count.text = if (matching.isEmpty()) "No original apps match this search."
                        else "Showing all ${matching.size} matching apps · nothing is capped at 45"
                    }
                    filters.forEachIndexed { index, filter ->
                        chipBar.addView(
                            kit.chip(filter.label, index == 0) {
                                selectedFilter = filter.key
                                for (i in 0 until chipBar.childCount) {
                                    chipBar.getChildAt(i).isSelected = i == filters.indexOf(filter)
                                }
                                refresh()
                            }.apply { id = View.generateViewId() },
                            LinearLayout.LayoutParams(-2, kit.dp(34)).apply { if (index > 0) marginStart = kit.dp(6) }
                        )
                    }
                    search.addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refresh()
                        override fun afterTextChanged(s: android.text.Editable?) = Unit
                    })
                    refresh()
                }
            }
        }
    }

    private fun inCategory(host: Activity, app: OeaAppInfo, filter: String): Boolean = when (filter) {
        "all" -> true
        "oea" -> app.packageName == host.packageName
        "system" -> app.system
        "social" -> app.category == ApplicationInfo.CATEGORY_SOCIAL ||
            app.packageName.contains("whatsapp") || app.packageName.contains("telegram") ||
            app.packageName.contains("instagram") || app.packageName.contains("facebook")
        "media" -> app.category in setOf(ApplicationInfo.CATEGORY_AUDIO, ApplicationInfo.CATEGORY_VIDEO, ApplicationInfo.CATEGORY_IMAGE)
        "productivity" -> app.category == ApplicationInfo.CATEGORY_PRODUCTIVITY || app.category == ApplicationInfo.CATEGORY_MAPS
        else -> true
    }

    private class Adapter(
        private val host: Activity,
        private val kit: OeaKit,
        private val onPick: (OeaAppInfo) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var rows: List<Row> = emptyList()

        private class Holder(val root: LinearLayout) : RecyclerView.ViewHolder(root)

        override fun getItemViewType(position: Int): Int = if (rows[position] is Row.Heading) 0 else 1
        override fun getItemCount(): Int = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            Holder(LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            })

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val box = (holder as Holder).root
            box.removeAllViews()
            when (val row = rows[position]) {
                is Row.Heading -> box.addView(
                    kit.text(row.letter, 12f, kit.palette.accent, OeaType.bold).apply {
                        setPadding(kit.dp(14), kit.dp(10), kit.dp(10), kit.dp(4))
                    }
                )
                is Row.App -> bindApp(box, row)
            }
        }

        private fun bindApp(box: LinearLayout, row: Row.App) {
            val app = row.info
            val line = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(kit.dp(12), kit.dp(8), kit.dp(12), kit.dp(8))
                background = kit.ripple(null, 10)
                isClickable = true
                isFocusable = true
                setOnClickListener { onPick(app) }
            }
            val key = app.packageName + "/" + app.className
            val icon = ImageView(host).apply {
                tag = key
                scaleType = ImageView.ScaleType.FIT_CENTER
                val icons = OeaIconController.shared(host.applicationContext)
                val cached = icons.peek(app.packageName, app.className)
                if (cached != null) setImageDrawable(cached) else {
                    setImageDrawable(icons.placeholder())
                    icons.request(app.packageName, app.className) { ready ->
                        post { if (tag == key) setImageDrawable(ready) }
                    }
                }
            }
            line.addView(icon, LinearLayout.LayoutParams(kit.dp(38), kit.dp(38)).apply { marginEnd = kit.dp(12) })
            val labels = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
            labels.addView(kit.text(app.label, 14f, kit.palette.text, OeaType.medium).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            })
            labels.addView(kit.text(row.status, 11.5f, kit.palette.textSecondary).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            })
            line.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            line.addView(TextView(host).apply {
                text = "›"; textSize = 22f; setTextColor(kit.palette.textSecondary)
            }, LinearLayout.LayoutParams(-2, -2))
            box.addView(line)
        }
    }
}
