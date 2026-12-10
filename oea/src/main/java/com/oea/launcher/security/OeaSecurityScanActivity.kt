package com.oea.launcher.security

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.AtomicFile
import android.view.View
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.oea.launcher.R
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.ui.OeaAppKit
import com.oea.launcher.ui.OeaInsets
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InterruptedIOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * The security scan screen: two kinds of check, both on the phone.
 *
 *  * [OeaSignatureEngine] matches a file against a SHA-256 list the user imports.
 *    Exact and only as good as the list: it knows named files and nothing newer.
 *  * [OeaMalwareEngine] reads the app itself -- permissions, DEX string table,
 *    certificate, structure -- and needs no list at all, so it works on a fresh
 *    install and on an app nobody has seen before.
 *
 * They are shown together because they fail in opposite directions. No file or hash
 * ever leaves the device, and neither check ever writes "safe".
 */
class OeaSecurityScanActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "OeaSecurityScan").apply { isDaemon = true } }
    private lateinit var palette: OeaPalette
    private lateinit var kit: OeaAppKit
    private lateinit var content: LinearLayout
    private lateinit var reportCard: LinearLayout
    private lateinit var reportTitle: TextView
    private lateinit var reportBody: TextView
    private var lastReportTitle = ""
    private var lastReportBody = ""
    private val databaseFile get() = File(filesDir, "security/signatures.txt")
    private val prefs by lazy { getSharedPreferences("security_scan", MODE_PRIVATE) }
    @Volatile private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        OeaFaultShield.guard("security-scan:create") {
            super.onCreate(savedInstanceState)
            // The instance state only survives a rotation. The report is what a person
            // comes back to the screen for, so it is on disk: closing the screen used to
            // throw it away and the next visit looked like a phone never checked.
            val restored = OeaScanHistory.lastReport(this)
            lastReportTitle = savedInstanceState?.getString("report_title").orEmpty()
                .ifBlank { restored.first }
            lastReportBody = savedInstanceState?.getString("report_body").orEmpty()
                .ifBlank { restored.second }
            buildShell()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("report_title", lastReportTitle)
        outState.putString("report_body", lastReportBody)
        super.onSaveInstanceState(outState)
    }

    private fun buildShell() {
        palette = OeaTheme.resolve(this)
        kit = OeaAppKit(this, palette)
        OeaInsets.edgeToEdge(window, lightBars = !palette.dark)

        val shell = kit.appShell(
            title = "Security Scan",
            subtitle = "Code, permissions and hashes · nothing leaves the phone",
            onBack = { finish() }
        )
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        shell.body.addView(content, LinearLayout.LayoutParams(-1, -2))
        setContentView(shell.root)
        render()
    }

    private fun render() {
        content.removeAllViews()
        val count = prefs.getInt("count", 0)
        val imported = prefs.getLong("imported", 0L)
        val monitorOn = prefs.getBoolean("monitor", false)

        // No banner nagging for a list. The code scan is complete on its own; a list
        // is an optional extra that answers a different question, and treating it as
        // required was the thing that made this screen look unfinished.


        // ---- status -------------------------------------------------------------
        // The question a person opens this screen to answer is "when did I last
        // check, and what did it find" — not "how many rules are compiled in". AVG
        // leads with exactly that. This card is read from disk, so it survives the
        // screen being closed, and it never presents an old result as a current one.
        val last = OeaScanHistory.mostRecent(this)
        val statusCard = kit.card(paddingDp = 16)
        val headline = kit.text(
            when {
                last == null -> "Not checked yet"
                last.findings > 0 -> "${last.findings} ${if (last.findings == 1) "finding" else "findings"} last time"
                else -> "No findings last time"
            },
            20f,
            if (last == null) palette.text else if (last.findings > 0) palette.warning else palette.success,
            OeaType.medium
        )
        // The shield, beside the headline rather than on its own line: an ImageView
        // added to a LinearLayout with no LayoutParams gets zero height and simply
        // does not appear, which is what happened to the icon this card carried.
        val headlineRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val shield = android.widget.ImageView(this).apply {
            setImageResource(
                if (last != null && last.findings > 0) R.drawable.oic_warning_fill
                else R.drawable.oic_shield_fill
            )
            setColorFilter(if (last == null) palette.textSecondary else if (last.findings > 0) palette.warning else palette.success)
            setPadding(0, 0, kit.dp(10), 0)
        }
        headlineRow.addView(shield, LinearLayout.LayoutParams(kit.dp(26), kit.dp(26)))
        headlineRow.addView(headline, LinearLayout.LayoutParams(0, -2, 1f))
        statusCard.addView(headlineRow)
        statusCard.addView(
            kit.text(
                when {
                    last == null ->
                        "Nothing on this phone has been read yet. \"Read app code\" below needs no " +
                            "list and no network, and takes a few seconds per app."
                    else -> buildString {
                        append(OeaScanHistory.age(last.at))
                        append(" · ")
                        append(last.label)
                        if (last.examined > 0) append(" · ").append(last.examined).append(" read")
                        if (last.worst.isNotBlank()) append("\n").append(last.worst)
                    }
                },
                13f,
                palette.textSecondary
            ).apply { setPadding(0, kit.dp(4), 0, 0) }
        )
        if (last != null) {
            val all = OeaScanHistory.runs(this)
            statusCard.addView(
                kit.row(
                    statusCard, R.drawable.oic_history, "Scan history",
                    "${all.size} ${if (all.size == 1) "run" else "runs"} kept",
                    chevron = true
                ) { showHistory() },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(6) }
            )
        }
        content.addView(statusCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(10) })

        // ---- the one thing to press ---------------------------------------------
        // AVG's home screen is a single large scan button with the last-scan time
        // printed underneath it; everything else is a card below. OEA offered four
        // equally-weighted buttons in two rows, so there was no obvious action and the
        // screen read as a menu rather than as protection. The dominant button scans
        // everything OEA can read; the narrower scans are rows underneath.
        val scanButton = kit.primaryButton(
            if (busy) "Scanning…" else "Scan now",
            R.drawable.oic_shield_fill
        ) { scanEverything() }
        scanButton.alpha = if (busy) 0.55f else 1f
        content.addView(scanButton, LinearLayout.LayoutParams(-1, kit.dp(54)).apply { bottomMargin = kit.dp(6) })
        content.addView(
            kit.text(
                if (last == null) "Has not run yet — reads every app you installed"
                else "Last scan " + OeaScanHistory.age(last.at) + " · reads every app you installed",
                12.5f, palette.textSecondary
            ).apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, 0, 0, kit.dp(12)) },
            LinearLayout.LayoutParams(-1, -2)
        )

        val stats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // The first tile is the engine that needs nothing. Putting the imported
        // count first made the screen read as "useless until you find a list",
        // which was never true of the code scan and is now not true of the screen.
        stats.addView(
            kit.statTile("Code rules", OeaMalwareEngine.ruleCount().toString(), palette.success),
            LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = kit.dp(8) }
        )
        stats.addView(
            kit.statTile("Hash list", if (count == 0) "None" else count.toString(), if (count > 0) palette.accent else palette.textSecondary),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        content.addView(stats, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(10) })

        // What is left is the narrower work, as rows: each one answers a question the
        // full scan does not, and each one says which question that is.
        kit.sectionTitle(content, "Scans")
        val scanGroup = kit.group(content)
        kit.row(
            scanGroup, R.drawable.oic_search, "Read app code only",
            "What each installed app can do, with no hash list", chevron = true
        ) { if (!busy) deepScanApps() }
        kit.row(
            scanGroup, R.drawable.oic_file_download, "Check apps against a hash list",
            "Exact-file matching against a list you import", chevron = true
        ) { if (!busy) scanApps() }
        kit.row(
            scanGroup, R.drawable.oic_folder, "Read one file",
            "Pick an APK and OEA reads its code, not its name", chevron = true
        ) { if (!busy) pick(DEEP_FILE_REQUEST) }
        kit.row(
            scanGroup, R.drawable.oic_text_fields, "Check one file's SHA-256",
            "Against the list, when you already have a signature", chevron = true
        ) { if (!busy) pick(FILE_REQUEST) }

        // ---- automatic scan -----------------------------------------------------
        // AVG states this as a sentence — "We'll check your device daily at 14:45." —
        // with a chevron to the picker, so the schedule is readable without opening
        // anything. OEA had none of this: the only way a phone got checked was somebody
        // remembering to press a button, which is the same as not having protection.
        kit.sectionTitle(content, "Automatic protection")
        val scheduleGroup = kit.group(content)
        kit.row(
            scheduleGroup, R.drawable.oic_schedule, "Automatic scan",
            automaticSummary(),
            chevron = true
        ) { showSchedulePicker() }
        kit.note(
            content,
            OeaMalwareEngine.methodSentence() + " It reads what an app asks for and what its " +
                "code can reach; it does not run the app, so code fetched later is invisible to it."
        )

        // Report card
        reportCard = kit.card(paddingDp = 16).apply {
            visibility = if (lastReportBody.isBlank()) View.GONE else View.VISIBLE
        }
        val reportHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        reportTitle = kit.text(lastReportTitle.ifBlank { "Scan output" }, 15f, palette.text, OeaType.medium)
        reportHeader.addView(reportTitle, LinearLayout.LayoutParams(0, -2, 1f))
        reportHeader.addView(kit.text("Copy", 13f, palette.accent, OeaType.medium).apply {
            isClickable = true
            setOnClickListener {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Security scan", lastReportBody))
                Toast.makeText(this@OeaSecurityScanActivity, "Report copied", Toast.LENGTH_SHORT).show()
            }
        })
        reportCard.addView(reportHeader, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(6) })
        reportBody = kit.text(lastReportBody, 13f, palette.textSecondary).apply {
            setLineSpacing(kit.dpf(2.5f), 1f)
            setTextIsSelectable(true)
        }
        reportCard.addView(reportBody, LinearLayout.LayoutParams(-1, -2))
        content.addView(reportCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(4); bottomMargin = kit.dp(6) })

        kit.sectionTitle(content, "Protection")
        val protectGroup = kit.group(content)
        kit.switchRow(
            protectGroup,
            R.drawable.oic_shield,
            "Check new & updated apps",
            "Reads each new install's code after Android installs it; needs notifications for alerts",
            monitorOn
        ) { checked ->
            prefs.edit().putBoolean("monitor", checked).apply()
            if (checked && Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7213)
            }
            if (checked) {
                showReport(
                    "Install checks enabled",
                    "OEA's own rules run after install when Android schedules them, so a new " +
                        "app is read even with no hash list imported and no network. Alerts " +
                        "need notification permission. This is not real-time or pre-install " +
                        "protection: the app is checked after Android has installed it."
                )
            } else {
                render()
            }
        }

        kit.sectionTitle(content, "Optional: hash list")
        kit.note(
            content,
            "Not required - the code scan above needs no list. A hash list is a plain-text " +
                "file of SHA-256 fingerprints published by a threat-intelligence provider; " +
                "importing it lets OEA match exact files against it. Without one, \"Hash list\" " +
                "reads None and the hash scan has nothing to compare against."
        )
        val dbGroup = kit.group(content)
        val importedSub = if (count > 0 && imported > 0L) {
            "Imported " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(imported))
        } else {
            "Optional. Matches exact files somebody has already named (max 20 MB)"
        }
        kit.row(dbGroup, R.drawable.oic_add, "Import SHA-256 signature list", importedSub, chevron = true) {
            pick(DATABASE_REQUEST)
        }
        kit.row(dbGroup, R.drawable.oic_open_in_new, "Where to get signatures", "Download plain-text SHA-256 exports (e.g. MalwareBazaar)", chevron = true) {
            showReport(
                "Obtaining signature lists",
                "Download a plain-text SHA-256 hash export from a trusted threat-intelligence provider (for example MalwareBazaar after obtaining an Auth-Key). Never download malware samples themselves. OEA does not verify or auto-update imported lists."
            )
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://bazaar.abuse.ch/export/"))) }
        }
        if (count > 0 || databaseFile.exists()) {
            kit.row(dbGroup, R.drawable.oic_delete, "Remove imported signatures", "Keeps only the harmless EICAR test signature", value = "Clear") {
                if (busy) return@row
                kit.confirm("Remove imported signatures?", "Clears all $count imported SHA-256 hashes from local storage.", "Remove", destructive = true) {
                    AtomicFile(databaseFile).delete()
                    prefs.edit().clear().apply()
                    showReport("Signatures removed", "Imported signatures removed. The harmless EICAR test signature remains.")
                }
            }
        }

        kit.note(
            content,
            "All SHA-256 comparisons run locally on your phone with zero uploads. Exact hash matching cannot catch modified, repacked or unknown threats — a clean scan does not guarantee safety."
        )
    }

    // ------------------------------------------------------------- resolving a finding

    /**
     * A finding the user can act on.
     *
     * AVG's result screen does not stop at "2 threats found": each row carries the
     * action that resolves it. OEA's report was one long string, so a user who read it
     * still had to work out what to do. This turns the packages named in a report into
     * rows with the two actions Android actually offers — open the app's own settings,
     * or uninstall through the system installer — and one for OEA's own detail.
     *
     * Nothing here removes anything itself. Uninstalling goes through the platform's
     * dialog, because OEA does not get to delete an app on its own authority.
     */
    private fun showFindings(title: String, body: String) {
        val packages = PACKAGE_PATTERN.findAll(body).map { it.groupValues[1] }.distinct().toList()
        if (packages.isEmpty()) {
            showReport(title, body)
            return
        }
        content.removeAllViews()
        content.addView(
            kit.chip("‹ Back", false) { render() },
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { bottomMargin = kit.dp(8) }
        )
        kit.sectionTitle(content, title)
        kit.note(content, "${packages.size} app(s) worth looking at. Each row opens the app's own settings, where Android offers uninstall.")

        val group = kit.group(content)
        packages.forEach { pkg ->
            val info = runCatching { packageManager.getApplicationInfo(pkg, 0) }.getOrNull()
            val label = info?.let {
                runCatching { packageManager.getApplicationLabel(it).toString() }.getOrNull()
            } ?: pkg
            val installed = info != null
            kit.row(
                group,
                R.drawable.oic_phone_android,
                label,
                if (installed) "$pkg · tap for settings and uninstall" else "$pkg · no longer installed",
                chevron = installed
            ) {
                if (installed) openAppSettings(pkg)
            }
        }

        // The installed state is checked now, not remembered: an app that was
        // uninstalled since the scan should not show as still installed.
        val missing = packages.count { runCatching { packageManager.getApplicationInfo(it, 0) }.isFailure }
        if (missing > 0) {
            kit.note(content, "$missing of these are no longer installed — the finding is history, not a current state.")
        }
        val detail = kit.group(content)
        kit.row(detail, R.drawable.oic_text_fields, "Full report", "What was read and what matched", chevron = true) {
            showReport(title, body)
        }
    }

    /** Opens the system's own per-app screen, which is where uninstall lives. */
    private fun openAppSettings(packageName: String) {
        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", packageName, null))
        runCatching { startActivity(intent) }.onFailure {
            toast("Android did not open the app's settings")
        }
    }

    private fun showReport(title: String, body: String) {
        lastReportTitle = title
        lastReportBody = body
        // "Working…" is not a result. Only a finished report is written, so the screen
        // never reopens showing a message that says a scan is running when none is.
        if (!busy) OeaScanHistory.rememberReport(this, title, body)
        render()
    }

    /**
     * The one button.
     *
     * AVG's home screen is a single scan; everything else is narrower work behind it.
     * This runs both of OEA's engines — the hash pass, which needs an imported list,
     * and the code read, which needs nothing — and reports them together the way a
     * full scan is reported: how many apps, how many readable, how many findings, how
     * long it took. A list that was never imported contributes nothing rather than
     * blocking the scan, because the code read is the half that always works.
     */
    private fun scanEverything() {
        if (busy) return
        val started = System.currentTimeMillis()
        runTask("Full scan", "Reading every app you installed… this can take a minute") {
            val db = readDatabase()
            val apps = packageManager.getInstalledApplications(0)
                .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            var read = 0
            var hashed = 0
            var unread = 0
            val flagged = ArrayList<String>()
            val matched = ArrayList<String>()

            apps.forEach { app ->
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Scan cancelled")
                val apk = app.sourceDir?.let(::File)
                if (apk == null || !apk.isFile) {
                    unread++
                    return@forEach
                }
                val label = runCatching { packageManager.getApplicationLabel(app).toString() }
                    .getOrDefault(app.packageName)

                // The code read: what the app can do. Never needs a list.
                val report = OeaMalwareScanner.scan(apk)
                if (report.verdict == OeaMalwareEngine.Verdict.UNSCANNED) {
                    unread++
                    return@forEach
                }
                read++
                if (report.detections.isNotEmpty()) {
                    flagged += buildString {
                        append("• ").append(label).append(" (").append(app.packageName).append(")\n")
                        append("  ").append(OeaMalwareEngine.verdictLabel(report.verdict))
                        append(" — ").append(report.detections.size)
                        append(if (report.detections.size == 1) " finding\n" else " findings\n")
                        report.detections.forEach { detection ->
                            append("    ◦ ").append(detection.title)
                            append(" [").append(detection.weight.label).append("]\n")
                        }
                        append("  ").append(OeaMalwareEngine.verdictSentence(report)).append('\n')
                    }
                }

                // The hash pass: only when a list exists. Silence here would read as
                // "checked and clean", so the count of files actually hashed is shown.
                if (db.hashes.isNotEmpty()) {
                    runCatching {
                        var hit: OeaSignatureEngine.Result? = null
                        apk.inputStream().use { hit = OeaSignatureEngine.scan(it, db.hashes) }
                        hashed++
                        val result = hit
                        if (result != null && (result.testFile || result.matched)) {
                            matched += "• $label (${app.packageName})\n  ${result.sha256}"
                        }
                    }
                }
            }

            // Installers sitting in storage are not running and hold no permission, but
            // installing one later is how a phone gets something nobody checked. A full
            // scan that ignored them answered a narrower question than its own name.
            val looseApks = runCatching { OeaAppAudit.pendingApks(applicationContext, 40) }
                .getOrDefault(emptyList())

            val seconds = ((System.currentTimeMillis() - started) / 1000).coerceAtLeast(1)
            val body = buildString {
                append("Scan complete\n")
                append("Apps read: ").append(read).append(" of ").append(apps.size).append('\n')
                append("Installers found: ").append(looseApks.size).append('\n')
                append("Files hashed: ").append(if (db.hashes.isEmpty()) "not checked (no list imported)" else hashed.toString()).append('\n')
                append("Findings: ").append(flagged.size + matched.size).append('\n')
                append("Duration: ").append(seconds).append("s\n")
                if (unread > 0) append("Unreadable: ").append(unread).append(" (not judged)\n")
                append('\n')
                if (flagged.isEmpty() && matched.isEmpty()) {
                    append("No rule matched and no signature matched.\n\n")
                    append(OeaMalwareEngine.verdictSentence(OeaMalwareEngine.Report(OeaMalwareEngine.Facts(), emptyList())))
                } else {
                    if (flagged.isNotEmpty()) {
                        append(flagged.size).append(if (flagged.size == 1) " app" else " apps")
                        append(" worth reading:\n\n").append(flagged.joinToString("\n"))
                    }
                    if (matched.isNotEmpty()) {
                        append('\n').append(matched.size).append(" signature match(es):\n\n")
                        append(matched.joinToString("\n"))
                    }
                }
                if (looseApks.isNotEmpty()) {
                    append("\n\nInstallers nothing has installed yet:\n")
                    looseApks.forEach { apk ->
                        append("• ").append(apk.name).append(" · ").append(OeaAppAudit.sizeText(apk.bytes)).append('\n')
                    }
                    append("These are not running and hold no access. They are listed because ")
                    append("installing one later would put an unchecked app on this phone.")
                }
                append("\n\n").append(OeaMalwareEngine.methodSentence())
            }
            record("full", "Full scan", read, body)
        }
    }

    // ------------------------------------------------------------ automatic scan

    private val schedulePrefs by lazy { getSharedPreferences("oea_security_schedule", MODE_PRIVATE) }

    /**
     * What the automatic scan is set to, in one sentence.
     *
     * The wording is the point. "Automatic scan — On" does not tell anyone when it
     * happens, and a schedule you cannot see is a schedule you cannot trust. AVG writes
     * the hour out; so does this.
     */
    private fun automaticSummary(): String {
        if (!schedulePrefs.getBoolean("on", false)) {
            return "Off — tap to choose a time"
        }
        val hour = schedulePrefs.getInt("hour", 3)
        val minute = schedulePrefs.getInt("minute", 0)
        val stamp = String.format(java.util.Locale.US, "%02d:%02d", hour, minute)
        val next = nextRun(hour, minute)
        return "Daily at $stamp · next " + OeaScanHistory.age(next).replace("ago", "from now")
    }

    /** The next wall-clock time [hour]:[minute] falls, today or tomorrow. */
    private fun nextRun(hour: Int, minute: Int): Long {
        val calendar = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, hour)
            set(java.util.Calendar.MINUTE, minute)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return calendar.timeInMillis
    }

    /**
     * The schedule sheet.
     *
     * A day row and a time, because that is the decision being made. It writes the
     * preference and arms (or cancels) the alarm in [OeaScanScheduler] on the way out,
     * so the setting and the thing that actually wakes up can never disagree.
     */
    private fun showSchedulePicker() {
        val on = schedulePrefs.getBoolean("on", false)
        val hour = schedulePrefs.getInt("hour", 3)
        val minute = schedulePrefs.getInt("minute", 0)

        fun commit(enabled: Boolean, h: Int, m: Int) {
            schedulePrefs.edit().putBoolean("on", enabled).putInt("hour", h).putInt("minute", m).apply()
            if (enabled) OeaScanScheduler.arm(this, h, m) else OeaScanScheduler.cancel(this)
            render()
        }

        content.removeAllViews()
        content.addView(
            kit.chip("‹ Back", false) { render() },
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { bottomMargin = kit.dp(8) }
        )
        kit.sectionTitle(content, "Automatic scan")
        kit.note(
            content,
            if (on) "OEA checks your installed apps once a day and records the result in Scan history."
            else "Automatic scanning is off. Nothing is checked unless you press Scan now."
        )

        val group = kit.group(content)
        kit.row(
            group, R.drawable.oic_schedule, "Daily scan",
            if (on) "On" else "Off", chevron = false
        ) {
            commit(!on, hour, minute)
            showSchedulePicker()
        }

        // The time. A wheel of 24 buttons is unusable on a phone; the system's own
        // picker is the control people already know how to work, and it is one line of
        // code instead of a hand-built scroller that would be worse in every way.
        kit.row(
            group, R.drawable.oic_history, "Time",
            String.format(java.util.Locale.US, "%02d:%02d", hour, minute), chevron = true
        ) {
            android.app.TimePickerDialog(
                this,
                { _, h, m -> commit(true, h, m); showSchedulePicker() },
                hour,
                minute,
                true
            ).show()
        }

        // What it does. No promises about background guarantees the OS does not make.
        kit.note(
            content,
            "Android decides when a background check runs, so the time is when OEA asks " +
                "for it rather than a guarantee. The result appears in Scan history either way, " +
                "and the last completed scan is always shown on the main screen."
        )
    }

    /**
     * Records a finished scan, and returns [body] unchanged.
     *
     * Wrapped around a scan's result rather than threaded through it: the report text
     * is what the user reads, and the count and the worst finding are read back out of
     * it, so the stored summary cannot disagree with the report beside it.
     */
    private fun record(kind: String, label: String, examined: Int, body: String): String {
        val (findings, worst) = OeaScanHistory.analyse(body)
        OeaScanHistory.record(
            this,
            OeaScanHistory.Run(
                kind = kind,
                label = label,
                at = System.currentTimeMillis(),
                examined = examined,
                findings = findings,
                worst = worst.ifBlank { if (findings > 0) "See the report" else "" },
            )
        )
        // runTask takes () -> String, so the body is handed back unchanged and the
        // caller keeps it as the lambda's last expression. Recording must not change
        // what the user sees.
        return body
    }

    /**
     * Every kept run, newest first, with what it found.
     *
     * AVG puts this behind the scan button and it is the part people actually use:
     * not the scan itself, but the answer to "was this here yesterday". A stored run
     * is shown with its age, never as a live result.
     */
    private fun showHistory() {
        val all = OeaScanHistory.runs(this)
        kit.sheet("Scan history", if (all.isEmpty()) "Nothing has been run yet" else "${all.size} kept, newest first") { panel, _ ->
            if (all.isEmpty()) {
                kit.note(panel, "Run a scan and its result is kept here, with the time it finished.")
                return@sheet
            }
            val group = kit.group(panel)
            all.forEach { run ->
                val detail = buildString {
                    append(OeaScanHistory.age(run.at))
                    append(" · ")
                    append(if (run.clean) "nothing found" else "${run.findings} ${if (run.findings == 1) "finding" else "findings"}")
                    if (run.worst.isNotBlank()) append(" · ").append(run.worst)
                }
                kit.row(
                    group,
                    if (run.clean) R.drawable.oic_shield_fill else R.drawable.oic_warning_fill,
                    run.label,
                    detail,
                    chevron = false,
                    iconBg = if (run.clean) palette.accentSoft else OeaTheme.alpha(palette.warning, 0x22),
                    iconTint = if (run.clean) palette.onAccentSoft else palette.warning
                )
            }
        }
    }

    private fun pick(request: Int) {
        if (busy) return
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }, request)
        } catch (_: Exception) {
            showReport("Picker unavailable", "No document picker is available on this device.")
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            DATABASE_REQUEST -> importDatabase(uri)
            FILE_REQUEST -> scanFile(uri)
            DEEP_FILE_REQUEST -> deepScanFile(uri)
        }
    }

    private fun runTask(title: String, workingMessage: String, task: () -> String) {
        if (busy) return
        busy = true
        showReport(title, workingMessage)
        worker.execute {
            val result = try {
                task()
            } catch (e: Exception) {
                "Could not complete: ${e.message ?: e.javaClass.simpleName}"
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    busy = false
                    // A finished scan goes to the findings screen, where each app it
                    // names is a row with the action that resolves it. Everything else
                    // (imports, errors, a single file's signature) stays as text.
                    if (result.contains("Scan complete") || result.contains("worth reading") ||
                        result.contains("match(es) detected")
                    ) {
                        showFindings(title, result)
                    } else {
                        showReport(title, result)
                    }
                }
            }
        }
    }

    private fun readDatabase(): OeaSignatureEngine.Database =
        if (databaseFile.exists()) OeaSignatureEngine.parse(databaseFile.readText()) else OeaSignatureEngine.Database(emptySet(), 0)

    private fun importDatabase(uri: Uri) = runTask("Signature import", "Importing SHA-256 signatures…") {
        val bytes = contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                if (buffer.size() + n > OeaSignatureEngine.MAX_DATABASE_BYTES) error("Signature list exceeds 20 MB")
                buffer.write(chunk, 0, n)
            }
            buffer.toByteArray()
        } ?: error("Cannot open signature list")
        val database = OeaSignatureEngine.parse(bytes.toString(Charsets.UTF_8))
        require(database.hashes.isNotEmpty()) { "No valid SHA-256 signatures found; existing list retained" }
        databaseFile.parentFile?.mkdirs()
        val atomic = AtomicFile(databaseFile)
        val stream = atomic.startWrite()
        try {
            stream.write(database.hashes.joinToString("\n").toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (e: Exception) {
            atomic.failWrite(stream)
            throw e
        }
        prefs.edit().putInt("count", database.hashes.size).putLong("imported", System.currentTimeMillis()).apply()
        // The runTask caller re-renders, so the "Hash list" tile and the import row's
        // subtitle both pick up the new count. Before this the import wrote the file
        // and reported it, but the screen above still said "None", which reads exactly
        // like an import that did nothing.
        "Imported ${database.hashes.size} SHA-256 hashes " +
            "(${database.ignored} invalid lines skipped).\n\n" +
            "The list is now stored on this phone and the Hash list tile above shows the " +
            "new count. Check apps against it with \"Check apps against a hash list\", or " +
            "check a single file with \"Check one file's SHA-256\"."
    }

    private fun scanFile(uri: Uri) = runTask("File scan", "Computing SHA-256 and checking signatures…") {
        val db = readDatabase()
        val result = contentResolver.openInputStream(uri)?.use { OeaSignatureEngine.scan(it, db.hashes) }
            ?: error("Cannot open selected file")
        describe(result) + "\nSHA-256: ${result.sha256}\n\n" + limitation(db.hashes.size)
    }

    private fun scanApps() = runTask("Installed apps scan", "Scanning installed APK packages — this may take a minute…") {
        val db = readDatabase()
        val apps = packageManager.getInstalledApplications(0).filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
        var files = 0
        var failed = 0
        val matches = mutableListOf<String>()
        apps.forEach { app ->
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Scan cancelled")
            val paths = listOfNotNull(app.sourceDir) + (app.splitSourceDirs?.toList() ?: emptyList())
            if (paths.isEmpty()) failed++
            paths.forEach { path ->
                try {
                    val result = File(path).inputStream().use { OeaSignatureEngine.scan(it, db.hashes) }
                    files++
                    if (result.testFile || result.matched) {
                        val label = runCatching { packageManager.getApplicationLabel(app).toString() }.getOrDefault(app.packageName)
                        matches.add("• $label (${app.packageName})\n  ${describe(result)}\n  ${result.sha256}\n  Open Android Settings › Apps to inspect or uninstall.")
                    }
                } catch (_: Exception) {
                    failed++
                }
            }
        }
        val body = "Scanned $files APK files across ${apps.size} user apps" +
            (if (failed > 0) " ($failed unreadable)." else ".") +
            "\n\n" +
            (if (matches.isEmpty()) "No signature matches found." else "${matches.size} match(es) detected:\n\n" + matches.joinToString("\n\n")) +
            "\n\n" + limitation(db.hashes.size)
        record("hash-apps", "Hash scan of installed apps", apps.size, body)
    }

    // ------------------------------------------------- OEA's own code analysis

    /**
     * Reads the code of every app the user installed.
     *
     * The hash scan above answers "is this file one somebody has already named",
     * which needs a list. This answers "what can this app do", which needs nothing.
     * Both are reported because they fail in opposite directions: a hash match is
     * proof about a known file, and the code read is a judgement about any file.
     */
    private fun deepScanApps() = runTask(
        "App code scan",
        "Reading installed app code…"
    ) {
        val apps = packageManager.getInstalledApplications(0)
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
        if (apps.isEmpty()) {
            return@runTask "There are no apps installed by you to read."
        }
        var read = 0
        var unread = 0
        val flagged = ArrayList<String>()
        var worst = OeaMalwareEngine.Verdict.LIKELY_CLEAN
        apps.forEach { app ->
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Scan cancelled")
            val apk = app.sourceDir?.let(::File)
            if (apk == null || !apk.isFile) {
                unread++
                return@forEach
            }
            val report = OeaMalwareScanner.scan(apk)
            if (report.verdict == OeaMalwareEngine.Verdict.UNSCANNED) {
                unread++
                return@forEach
            }
            read++
            if (report.verdict.ordinal < worst.ordinal) worst = report.verdict
            if (report.detections.isEmpty()) return@forEach
            val label = runCatching { packageManager.getApplicationLabel(app).toString() }
                .getOrDefault(app.packageName)
            flagged += buildString {
                append("• ").append(label).append(" (").append(app.packageName).append(")\n")
                append("  ").append(OeaMalwareEngine.verdictLabel(report.verdict))
                append(" — ").append(report.detections.size)
                append(if (report.detections.size == 1) " finding\n" else " findings\n")
                report.detections.forEach { detection ->
                    append("    ◦ ").append(detection.title)
                    append(" [").append(detection.weight.label).append("]\n")
                    if (detection.evidence.isNotEmpty()) {
                        append("      ").append(detection.evidence.take(3).joinToString(", ").take(120)).append("\n")
                    }
                }
                append("  ").append(OeaMalwareEngine.verdictSentence(report)).append("\n")
            }
        }
        val body = buildString {
            append("Read the code of ").append(read)
            append(if (read == 1) " app" else " apps").append('.')
            if (unread > 0) append(" ").append(unread).append(" could not be read and were not judged.")
            append("\n\n")
            if (flagged.isEmpty()) {
                append("No rule matched.\n\n")
                append(OeaMalwareEngine.verdictSentence(OeaMalwareEngine.Report(OeaMalwareEngine.Facts(), emptyList())))
            } else {
                append(flagged.size).append(if (flagged.size == 1) " app" else " apps")
                append(" worth reading:\n\n")
                append(flagged.joinToString("\n"))
            }
            append("\n\n").append(OeaMalwareEngine.methodSentence())
        }
        record("code-apps", "App code scan", read, body)
    }

    /** The same read for one file the user picked, APK or not. */
    private fun deepScanFile(uri: Uri) = runTask(
        "File code scan",
        "Reading the file's code…"
    ) {
        // The scanner wants a File, and the picker hands back a URI that may live
        // in another app's storage. It is copied once, then read, then removed:
        // there is no way to walk a zip over a content stream.
        val name = runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "file.apk"
        if (!name.endsWith(".apk", ignoreCase = true)) {
            return@runTask(
                "$name is not an APK. OEA reads app code, which means the DEX inside an APK; " +
                    "a plain file has no permissions or classes to judge. Use the hash scan above " +
                    "for a file you already have a signature for."
            )
        }
        val copy = File(cacheDir, "scan-${System.currentTimeMillis()}.apk")
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                copy.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Android would not open the file")
            val report = OeaMalwareScanner.scan(copy)
            buildString {
                append(OeaMalwareEngine.verdictLabel(report.verdict)).append("\n\n")
                append(OeaMalwareEngine.verdictSentence(report)).append("\n\n")
                if (!report.facts.packageName.isNullOrBlank()) {
                    append("Package: ").append(report.facts.packageName).append('\n')
                }
                if (report.facts.sha256.isNotBlank()) {
                    append("SHA-256: ").append(report.facts.sha256).append('\n')
                }
                if (report.facts.permissions.isNotEmpty()) {
                    append("Permissions: ").append(report.facts.permissions.size).append('\n')
                }
                if (report.facts.dexClassCount > 0) {
                    append("Classes: ").append(report.facts.dexClassCount).append('\n')
                }
                if (report.detections.isNotEmpty()) {
                    append('\n')
                    report.detections.forEach { detection ->
                        append("◦ ").append(detection.title)
                        append(" [").append(detection.weight.label).append("]\n")
                        append("  ").append(detection.detail).append('\n')
                        if (detection.evidence.isNotEmpty()) {
                            append("  Saw: ").append(detection.evidence.joinToString(", ")).append('\n')
                        }
                        append('\n')
                    }
                }
                append(OeaMalwareEngine.methodSentence())
            }
        } finally {
            copy.delete()
        }
    }

    private fun describe(result: OeaSignatureEngine.Result) = when {
        result.testFile -> "EICAR antivirus test file detected (harmless test file)."
        result.matched -> "Exact SHA-256 match in your imported list. Verify with the list provider before acting."
        else -> "No signature match found."
    }

    private fun limitation(count: Int) = "Checked against $count imported signatures plus EICAR. System apps and private app data are not scanned."

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    /** A toast here, since this screen has no kit-level helper for one. */
    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    companion object {
        private const val FILE_REQUEST = 7211
        private const val DATABASE_REQUEST = 7212
        private const val DEEP_FILE_REQUEST = 7214

        /**
         * Finds the package names a report writes in parentheses.
         *
         * Every engine on this screen writes `Label (com.example.app)`, which makes the
         * name the one stable identifier in a human-readable report. Matching Android's
         * package grammar — at least two dot-separated segments of letters, digits and
         * underscores — keeps a file name or a version number from being mistaken for
         * an app.
         */
        private val PACKAGE_PATTERN =
            Regex("""\(([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+)\)""")
    }
}
