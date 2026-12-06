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

        val scanRow = kit.buttonRow(
            kit.primaryButton(if (busy) "Working…" else "Scan apps", R.drawable.oic_shield_fill) { scanApps() },
            kit.tonalButton("Scan file", R.drawable.oic_folder) { pick(FILE_REQUEST) }
        )
        scanRow.alpha = if (busy) 0.55f else 1f
        content.addView(scanRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(8) })

        // The scan that needs nothing from anyone. The rows above compare a file
        // against a list someone else has to supply; this one reads the app's own
        // code and permissions and says what it finds. It is the OEA-built half of
        // the antivirus, and it is the half that still works on a fresh install
        // with no list imported and no network.
        val deepRow = kit.buttonRow(
            kit.tonalButton("Read app code", R.drawable.oic_search) { deepScanApps() },
            kit.tonalButton("Read a file", R.drawable.oic_folder) { pick(DEEP_FILE_REQUEST) }
        )
        deepRow.alpha = if (busy) 0.55f else 1f
        content.addView(deepRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(8) })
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

    private fun showReport(title: String, body: String) {
        lastReportTitle = title
        lastReportBody = body
        // "Working…" is not a result. Only a finished report is written, so the screen
        // never reopens showing a message that says a scan is running when none is.
        if (!busy) OeaScanHistory.rememberReport(this, title, body)
        render()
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
                    showReport(title, result)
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
        "Imported ${database.hashes.size} SHA-256 hashes (${database.ignored} invalid lines skipped). Run a scan to check apps or files against them."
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

    companion object {
        private const val FILE_REQUEST = 7211
        private const val DATABASE_REQUEST = 7212
        private const val DEEP_FILE_REQUEST = 7214
    }
}
