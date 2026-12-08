set -e
set -euo pipefail
CAL=oea/src/main/java/com/oea/launcher/miniapps/OeaCalculatorApp.kt
ENG=oea/src/main/java/com/oea/launcher/miniapps/OeaCalcEngine.kt
UNT=oea/src/main/java/com/oea/launcher/miniapps/OeaUnits.kt
WID=oea/src/main/java/com/oea/launcher/widgets/OeaMiniAppWidgets.kt
KIT=oea/src/main/java/com/oea/launcher/ui/OeaKit.kt
SRC=oea/src/main/java/com/oea/launcher/search/OeaSearchController.kt
LAY=oea/src/main/res/layout/oea_widget_calculator.xml
# One evaluator, one formatter: the screen and the launcher's search both ask
# the engine, and the app's private copies are gone.
grep -Fq 'internal object OeaCalcEngine' "$ENG"
grep -Fq 'fun format(value: Double): String' "$ENG"
grep -Fq 'fun evaluate(raw: String, isDeg: Boolean = true): Double?' "$ENG"
grep -Fq 'fun programmer(raw: String): Long?' "$ENG"
grep -Fq 'fun bases(value: Long): List<Base>' "$ENG"
grep -Fq 'fun backspace(text: String): String' "$ENG"
grep -Fq 'fun tapeLines(' "$ENG"
! grep -Fq 'internal object Evaluator' "$CAL"
! grep -Fq 'internal object ProgrammerEvaluator' "$CAL"
grep -Fq 'private fun format(value: Double): String = OeaCalcEngine.format(value)' "$CAL"
grep -Fq 'val value = OeaCalcEngine.evaluate(expr) ?: return null' "$SRC"
! grep -Fq 'private class Parser(private val s: String)' "$SRC"
# Numbers are locale independent and never printed as an exponent, and a
# formatted result can always be read back as the next expression.
grep -Fq 'MathContext(12, RoundingMode.HALF_UP)' "$ENG"
grep -Fq 'BigDecimal(value).round(SIGNIFICANT).stripTrailingZeros()' "$ENG"
grep -Fq 'fun reusable(text: String): Boolean' "$ENG"
! grep -Fq '%.8f".format(' "$CAL"
! grep -Fq '%.6f".format(' "$UNT"
grep -Fq 'return OeaCalcEngine.format(value)' "$UNT"
# The precedence rules the old parser got wrong.
grep -Fq 'private fun power(): Double? {' "$ENG"
grep -Fq 'val operand = if (barePercent) value * right else right' "$ENG"
grep -Fq 'if (factors > 1) barePercent = false' "$ENG"
grep -Fq 'if (abs(cos(angle)) < OeaCalcEngine.DUST) null else tan(angle)' "$ENG"
grep -Fq 'if (!parser.atEnd()) return null' "$ENG"
# Programmer mode is integers, in four bases, and it says so on screen.
grep -Fq 'fun programmerBases(): String' "$CAL"
grep -Fq 'OeaCalcEngine.bases(value)' "$CAL"
grep -Fq 'fun nibbles(bits: String): String' "$ENG"
! grep -Fq 'listOf("0", ".", "+", "−", "%", "=")' "$CAL"
# The tape is searchable and shareable, and the widget shows the answer.
grep -Fq 'kit.field("Search history", "")' "$CAL"
grep -Fq 'fun shareTape(' "$CAL"
grep -Fq 'OeaCalcEngine.tapeLines(stored, "", TAPE_LIMIT)' "$CAL"
! grep -Fq 'lines.take(30)' "$CAL"
grep -Fq 'putString(KEY_LAST_RESULT, formatted)' "$CAL"
grep -Fq 'refreshWidgets(host, "calculator")' "$CAL"
grep -Fq 'getSharedPreferences("oea_calc_v2", Context.MODE_PRIVATE)' "$WID"
! grep -Fq 'getSharedPreferences("oea_calculator"' "$WID"
grep -Fq '@+id/widget_root' "$LAY"
# A number field that can hold a fraction; a graph that plots radians and
# can be pinched.
grep -Fq 'InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL' "$KIT"
grep -Fq 'kit.field("Enter value", "1", numeric = true, decimal = true)' "$CAL"
# The plot is sampled through the engine, one sample per pixel, and the
# engine -- not the view -- decides where the curve breaks. The variable
# name is no longer hard-coded to x: the graph can swap the axes.
grep -Fq 'OeaCalcEngine.plot(' "$CAL"
grep -Fq 'variable = if (vertical) "y" else "x"' "$CAL"
# Both axes are labelled from the one nice-number step; the y axis used to
# have gridlines with no numbers on them at all.
grep -Fq 'OeaCalcEngine.gridStep(scale)' "$CAL"
grep -Fq 'private fun labelY(' "$CAL"
grep -Fq 'OeaCalcEngine.axisLabel(' "$CAL"
# Panning away from the origin has a way back that keeps the zoom.
grep -Fq 'fun recentre()' "$CAL"
grep -Fq 'Find the origin' "$CAL"
grep -Fq 'fun originOnScreen(): Boolean' "$CAL"
# The scientific keypad can reach every function the evaluator implements.
# The keypad tables moved to OeaCalculatorKeys.kt so that a test can hold
# every label to the parser's own vocabulary; the guards follow them, and
# they are now stronger than a substring: each label that looks like a
# function must have an insert mapping, and the mapping must name a call.
KEYS=oea/src/main/java/com/oea/launcher/miniapps/OeaCalculatorKeys.kt
grep -Fq 'listOf("sec(", "cosec(", "cot(", "π", "e", "^")' "$KEYS"
grep -Fq 'listOf("Σ", "Π", "nCr", "nPr", "gcd", "fib")' "$KEYS"
grep -Fq '"x³" to "cube("' "$KEYS"
grep -Fq '"log₂" to "log2("' "$KEYS"
grep -Fq '"log_b" to "logb("' "$KEYS"
grep -Fq '"10^(" to "pow10("' "$KEYS"
grep -Fq '"e^(" to "exp("' "$KEYS"
grep -Fq '"Σ" to "sum(k,1,10,"' "$KEYS"
grep -Fq '"Π" to "prod(k,1,10,"' "$KEYS"
grep -Fq '"fib" to "fib("' "$KEYS"
grep -Fq 'fun vocabulary(): Set<String>' "$ENG"
! grep -Fq 'private val KEY_INSERT = mapOf(' "$CAL"
grep -Fq 'private val KEY_INSERT = OeaCalculatorKeys.INSERT' "$CAL"
grep -Fq 'OeaCalculatorKeys.rows(CalcMode.SCIENTIFIC, second)' "$CAL"
# The programmer base prefixes survive the space strip, or `1` then `0x`
# becomes `10x` and the key does nothing.
grep -Fq 'ProgrammerParser.SEP.toString()' "$ENG"
# Copy and move browse the whole tree, not the first twenty subfolders.
DEST=oea/src/main/java/com/oea/launcher/miniapps/OeaCopyDestination.kt
grep -Fq 'OeaCopyDestination(' oea/src/main/java/com/oea/launcher/miniapps/ConsoleFiles.kt
! grep -Fq 'take(20)' oea/src/main/java/com/oea/launcher/miniapps/ConsoleFiles.kt
grep -Fq 'fun swallows(' "$DEST"
grep -Fq 'R.drawable.oic_location_on' "$CAL"
grep -Fq 'private val scaler = android.view.ScaleGestureDetector(' "$CAL"
grep -Fq 'fun onTouchEvent(event: android.view.MotionEvent): Boolean' "$CAL"
! grep -Fq 'Evaluator.evaluate(expr, true)' "$CAL"
# The engine implements the whole scientific vocabulary, and refuses the
# domain it cannot answer rather than printing dust.
grep -Fq '"sec" -> if (abs(cos(angle)) < OeaCalcEngine.DUST) null' "$ENG"
grep -Fq '"csc", "cosec" ->' "$ENG"
grep -Fq '"cot" ->' "$ENG"
grep -Fq '"asinh" -> asinh(argument)' "$ENG"
grep -Fq 'private fun parseRange(kind: String): Double?' "$ENG"
grep -Fq 'private fun applyTwo(name: String, first: Double, second: Double): Double?' "$ENG"
grep -Fq 'RANGE = setOf("sum(", "prod(", "sigma(", "product(")' "$ENG"
grep -Fq 'val step: Double = if (stepText != null)' "$ENG"
grep -Fq 'if (step == 0.0) return null' "$ENG"
grep -Fq 'private const val MAX_TERMS' "$ENG"
# Longest-first, so `cosec` is not read as `cos`.
grep -Fq 'sortedByDescending { it.length }' "$ENG"
# The graph can vary either axis.
grep -Fq 'fun sample(function: String, variable: String, value: Double): Double?' "$ENG"
grep -Fq 'fun gridStep(pixelsPerUnit: Float, minimumPixels: Float = 56f): Double' "$ENG"
grep -Fq 'fun axisLabel(value: Double, step: Double): String' "$ENG"
# The fractal mode is a real escape-time renderer, not a curve dressed up as
# one: it is its own engine, it is reachable from the mode list, and the view
# renders off the UI thread with a cancellation hook.
FRC=oea/src/main/java/com/oea/launcher/miniapps/OeaFractalEngine.kt
FTST=oea/src/test/java/com/oea/launcher/miniapps/OeaFractalEngineTest.kt
grep -Fq 'internal object OeaFractalEngine' "$FRC"
grep -Fq 'fun render(' "$FRC"
grep -Fq 'fun iterate(' "$FRC"
grep -Fq 'fun colour(code: Long, palette: Palette, maxIterations: Int): Int' "$FRC"
grep -Fq 'enum class Palette(' "$FRC"
grep -Fq 'enum class Preset(' "$FRC"
# Complex arithmetic on a pair, not on a scalar: z is a (re, im) pair and the
# modulus variants deliberately return a real.
grep -Fq 'values[0][depth] = r * r - i * i; values[1][depth] = 2 * r * i' "$FRC"
grep -Fq '"abs2" ->' "$FRC"
grep -Fq 'private fun principalAngle(' "$FRC"
# The reciprocals and the inverses are both present and are different things.
grep -Fq '"sec" ->' "$FRC"
grep -Fq '"csc", "cosec" ->' "$FRC"
grep -Fq '"cot" ->' "$FRC"
grep -Fq '"asin" ->' "$FRC"
grep -Fq '"asinh" ->' "$FRC"
# A pole is an escape, not a dead formula: Newton divides by z at z = 0.
grep -Fq 'private class Escaped' "$FRC"
grep -Fq 'if (converge)' "$FRC"
# Reachable from the screen, with zoom, pan, palettes, presets and a cap.
grep -Fq 'FRACTAL("Fractal")' "$CAL"
grep -Fq 'CalcMode.FRACTAL.name' "$CAL"
grep -Fq 'CalcMode.FRACTAL -> {' "$CAL"
grep -Fq 'private class FractalView(' "$CAL"
grep -Fq 'OeaFractalEngine.render(' "$CAL"
grep -Fq 'OeaFractalEngine.Preset.entries' "$CAL"
grep -Fq 'OeaFractalEngine.Palette.entries' "$CAL"
grep -Fq 'OeaGuard.pool("fractal", 1)' "$CAL"
grep -Fq 'cancelled = { token != generation }' "$CAL"
grep -Fq 'override fun onScale(' "$CAL"
grep -Fq 'private fun zoomAround(' "$CAL"
# --- the fractal mode, which used to render nothing at all -------------
# The formula was re-parsed inside the per-pixel loop: 168 GB of allocation
# for one card, so the first frame never arrived and the screen sat on
# "Sizing the picture". The compiled program is the fix and these pin it.
FPR=oea/src/main/java/com/oea/launcher/miniapps/OeaFractalProgram.kt
grep -Fq 'internal class OeaFractalProgram' "$FPR"
grep -Fq 'fun step(' "$FPR"
grep -Fq 'class Pole : RuntimeException()' "$FPR"
grep -Fq ").sortedByDescending { it.first.length }" "$FPR"
# The renderer must compile once and reuse the buffers.
# The renderer compiles once per image and reuses the stack buffers; the
# engine is the fractal engine ($FRC), not the calculator's ($ENG).
grep -Fq 'val program = OeaFractalProgram.compile(formula) ?: return null' "$FRC"
grep -Fq 'fun iterateCompiled(' "$FRC"
grep -Fq 'iterateCompiled(program, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 4, 4.0, false, scratch, out)' "$FRC"
grep -Fq 'val scratch = DoubleArray(program.maxDepth.coerceAtLeast(2) + 2)' "$FRC"
# The per-pixel loop must call the compiled form, not re-parse.
! grep -Fq 'iterate(formula, real, imaginary' "$FRC"
# Rendering below device density, and a progress line instead of a silent card.
grep -Fq 'private val RENDER_SCALE = 0.65' "$CAL"
grep -Fq '"Drawing… ' "$CAL"
grep -Fq 'progressRows = to + 1' "$CAL"
grep -Fq 'private var viewWidth = 0' "$CAL"
grep -Fq 'private var viewHeight = 0' "$CAL"
# The security screen remembers what it found (AVG shows "last scan" first).
SCH=oea/src/main/java/com/oea/launcher/security/OeaScanHistory.kt
grep -Fq 'internal object OeaScanHistory' "$SCH"
grep -Fq 'fun analyse(body: String): Pair<Int, String>' "$SCH"
grep -Fq 'apps?\\s+worth\\s+reading' "$SCH"
grep -Fq 'private fun showHistory()' oea/src/main/java/com/oea/launcher/security/OeaSecurityScanActivity.kt
grep -Fq 'OeaScanHistory.mostRecent(this)' oea/src/main/java/com/oea/launcher/security/OeaSecurityScanActivity.kt
# The file manager measures folders and shows storage (Files by Google does).
grep -Fq 'private fun measure(' oea/src/main/java/com/oea/launcher/miniapps/ConsoleFiles.kt
grep -Fq 'private fun storageCard(' oea/src/main/java/com/oea/launcher/miniapps/ConsoleFiles.kt
grep -Fq 'private fun showRecent()' oea/src/main/java/com/oea/launcher/miniapps/ConsoleFiles.kt
# Files opens on a categories grid with real sizes, like both reference apps.
CFI=oea/src/main/java/com/oea/launcher/miniapps/ConsoleFiles.kt
FBR=oea/src/main/java/com/oea/launcher/miniapps/OeaFilesBrowse.kt
IDX=oea/src/main/java/com/oea/launcher/miniapps/OeaFileIndex.kt
CAT=oea/src/main/java/com/oea/launcher/miniapps/OeaFileCategory.kt
grep -Fq 'internal enum class OeaFileCategory' "$CAT"
grep -Fq 'fun of(name: String, mime: String?, path: String = "")' "$CAT"
grep -Fq 'fun looksLikeDownloadFolder(path: String): Boolean' "$CAT"
grep -Fq 'internal object OeaFileIndex' "$IDX"
grep -Fq 'fun volumes(context: Context): List<Volume>' "$IDX"
grep -Fq 'fun scan(' "$IDX"
grep -Fq 'fun save(context: Context, snapshot: Snapshot)' "$IDX"
grep -Fq 'internal class OeaFilesBrowse(' "$FBR"
# The tile grid, the storage bar, and a search box — the three things both
# reference apps lead with.
grep -Fq 'kit.sectionTitle(content, "Categories")' "$FBR"
grep -Fq 'kit.field("Search files and folders", query)' "$FBR"
grep -Fq 'used of ' "$FBR"
# Recents sit above the folders, with thumbnails, as both reference apps do.
grep -Fq 'kit.sectionTitle(content, "Recent")' "$FBR"
grep -Fq 'private fun recentItems(): List<OeaFileIndex.Item>' "$FBR"
grep -Fq 'private fun recentTile(item: OeaFileIndex.Item): View' "$FBR"
grep -Fq 'OeaThumbnails.load(' "$FBR"
grep -Fq 'private const val RECENT_COUNT = 12' "$FBR"
# The tab must open on the browse page, not on the grant wall.
grep -Fq 'if (label == null) {' "$CFI"
grep -Fq 'showBrowse()' "$CFI"
! grep -Fq 'if (label == null) showRoots() else showFolder()' "$CFI"
# The media index answers Images/Videos/Audio with no grant at all.
grep -Fq 'mediaSubscription = OeaMediaLibrary.observe(' "$CFI"
# Antivirus: one dominant scan, a schedule that is armed, and per-finding rows.
SEC=oea/src/main/java/com/oea/launcher/security/OeaSecurityScanActivity.kt
SDS=oea/src/main/java/com/oea/launcher/security/OeaScanScheduler.kt
SCS=oea/src/main/java/com/oea/launcher/security/OeaScheduledScan.kt
grep -Fq 'private fun scanEverything()' "$SEC"
grep -Fq 'private fun showFindings(title: String, body: String)' "$SEC"
grep -Fq 'private fun showSchedulePicker()' "$SEC"
grep -Fq '"Daily scan"' "$SEC"
grep -Fq 'fun automaticSummary(): String' "$SEC" || grep -Fq 'private fun automaticSummary(): String' "$SEC"
grep -Fq 'internal object OeaScanScheduler' "$SDS"
grep -Fq 'fun arm(context: Context, hour: Int, minute: Int)' "$SDS"
grep -Fq 'fun restore(context: Context)' "$SDS"
grep -Fq 'internal object OeaScheduledScan' "$SCS"
# The receiver is declared, and the boot restore is wired to it.
grep -Fq 'com.oea.launcher.security.ScheduledScanReceiver' oea/src/main/AndroidManifest.xml
grep -Fq 'ScanScheduleRestoreReceiver' oea/src/main/AndroidManifest.xml
# The keypad can now spell the inverse hyperbolics as well as the inverses.
grep -Fq '"sinh⁻¹(" to "asinh("' "$KEYS"
grep -Fq '"tanh⁻¹(" to "atanh("' "$KEYS"
# And the arithmetic itself is pinned by tests that use known answers.
grep -Fq 'fun theMandelbrotSetContainsWhatItContains()' "$FTST"
# Console is a file manager, and it routes files to the app that owns them.
FLC=oea/src/main/java/com/oea/launcher/miniapps/OeaFileKinds.kt
STO=oea/src/main/java/com/oea/launcher/miniapps/OeaStorage.kt
CST=oea/src/main/java/com/oea/launcher/miniapps/OeaConsoleStorageStore.kt
CFI=oea/src/main/java/com/oea/launcher/miniapps/ConsoleFiles.kt
FKT=oea/src/test/java/com/oea/launcher/miniapps/OeaFileKindsTest.kt
CSL=oea/src/main/java/com/oea/launcher/miniapps/OeaConsoleApp.kt
grep -Fq 'class ScanScheduleRestoreReceiver : BroadcastReceiver()' "$SDS"
# The security tab leads with a stored status card, not a menu of rows, and
# both automatic checks are first-class settings.
PSA=oea/src/main/java/com/oea/launcher/security/OeaProtectionState.kt
RCH=oea/src/main/java/com/oea/launcher/security/OeaRulesCheck.kt
grep -Fq 'internal object OeaProtectionState' "$PSA"
grep -Fq 'fun headline(): String' "$PSA"
! grep -Fq 'is safe' "$PSA"
# App Lock: a stretched PIN, refusal of guessable ones, and a lockout that
# every entry point shares.
ALP=oea/src/main/java/com/oea/launcher/applock/OeaAppLockPin.kt
ALA=oea/src/main/java/com/oea/launcher/applock/OeaAppLockAttempts.kt
ALS=oea/src/main/java/com/oea/launcher/applock/OeaAppLockStore.kt
grep -Fq 'internal object OeaAppLockPin' "$ALP"
grep -Fq 'PBKDF2WithHmacSHA256' "$ALP"
grep -Fq 'fun validate(pin: String): String?' "$ALP"
grep -Fq 'fun waitAfter(failures: Int): Long' "$ALP"
grep -Fq 'MAX_WAIT_MS' "$ALP"
grep -Fq 'internal object OeaAppLockAttempts' "$ALA"
grep -Fq 'fun upgradePin(context: Context, pin: String)' "$ALS"
grep -Fq 'fun waitRemaining(context: Context' "$ALS"
grep -Fq 'fun unprotectedRisky(' "$ALS"
# One unlock path, so the counter cannot be side-stepped by another door.
grep -Fq 'private fun askForPin(title: String, subtitle: String, onSuccess: () -> Unit)' \
  oea/src/main/java/com/oea/launcher/OeaSystemToolsActivity.kt
# The old weak default is gone from the entry points.
! grep -Fq 'pin.length !in 4..8' oea/src/main/java/com/oea/launcher/OeaSystemToolsActivity.kt
! grep -Fq 'pin.length !in 4..8' oea/src/main/java/com/oea/launcher/workspace/OeaWorkspaceMenus.kt
# Files cannot draw over another tab. Both the tab and the page token have to
# agree, because either check alone can be weakened.
grep -Fq 'if (host.miniTab.isNotEmpty() && host.miniTab != "files") return@runOnUiThread' "$CFI"
grep -Fq 'if (token != generation) return@runOnUiThread' "$CFI"
grep -Fq 'internal var Activity.miniTab: String' oea/src/main/java/com/oea/launcher/miniapps/OeaMiniAppHooks.kt
# The scaffold is put back before drawing into it, or a page that replaced
# `content` leaves showRoots writing into detached views.
grep -Fq 'private fun ensureScaffold()' "$CFI"
# A per-app permission screen, from data the scan already collected.
APD=oea/src/main/java/com/oea/launcher/security/OeaAppPermissionDetail.kt
# The file list says what a file is, never reports a missing size as zero,
# and keeps every category reachable instead of a dead "first 300" note.
FLI=oea/src/main/java/com/oea/launcher/miniapps/OeaFileList.kt
BRW=oea/src/main/java/com/oea/launcher/miniapps/OeaFilesBrowse.kt
CAT=oea/src/main/java/com/oea/launcher/miniapps/OeaFileCategory.kt
grep -Fq 'internal object OeaFileList' "$FLI"
grep -Fq 'bytes < 0 -> "size not reported"' "$FLI"
grep -Fq 'fun kindLabel(name: String, mime: String? = null): String' "$FLI"
grep -Fq 'fun <T> page(items: List<T>, from: Int = 0, size: Int = PAGE): Page<T>' "$FLI"
# The tab remembers where it is, so a count landing mid-browse does not throw
# the user back to the categories page.
grep -Fq 'sealed interface Location' "$BRW"
grep -Fq 'fun goUp(): Boolean' "$BRW"
# Every category has a tile, and the files that fit none of them are still
# reachable from the Categories page. A bucket with no route is files hidden.
grep -Fq 'listOf(DOWNLOAD, IMAGE, VIDEO, AUDIO, DOCUMENT, APK, ARCHIVE, OTHER)' "$CAT"
grep -Fq 'val other = itemsOf(OeaFileCategory.OTHER)' "$BRW"
# One folder browser, not two: the categories screen hands off to the one with
# rename, copy, move, delete and new folder in it.
grep -Fq 'private val onOpenRoot: (OeaStorage.Root) -> Unit' "$BRW"
grep -Fq 'onOpenRoot = { chosen ->' "$CFI"
! grep -Fq 'private fun renderFolder(state: Location.Folder)' "$BRW"
# The index is seeded from the media database, so a phone with no grant still
# has categories instead of reading "0 files".
MDI=oea/src/main/java/com/oea/launcher/miniapps/OeaMediaIndex.kt
grep -Fq 'internal object OeaMediaIndex' "$MDI"
grep -Fq 'seed: List<Item> = emptyList()' oea/src/main/java/com/oea/launcher/miniapps/OeaFileIndex.kt
grep -Fq 'seed = OeaMediaIndex.seed(host)' "$CFI"
# A freeze is not a stutter. Its threshold, its exemption from the cooldown
# and its escalation are all in one tested object, because the arithmetic
# was wrong twice while it lived inside the watchdog.
SPO=oea/src/main/java/com/oea/launcher/fault/OeaStallPolicy.kt
FSH=oea/src/main/java/com/oea/launcher/fault/OeaFaultShield.kt
grep -Fq 'internal object OeaStallPolicy' "$SPO"
grep -Fq 'const val FROZEN_MS = 20_000L' "$SPO"
grep -Fq 'Verdict.FROZEN -> true' "$SPO"
grep -Fq 'home:freeze' "$FSH"
grep -Fq 'frozen -> FaultAction.REBUILD_HOME' "$FSH"
# The watchdog uses the policy rather than its own copy of the numbers.
grep -Fq 'OeaStallPolicy.verdict(unserved)' "$FSH"
! grep -Fq 'val frozen = unserved * TICK_MS >= FROZEN_MS' "$FSH"
# A fractal render from an old size must not write into a new buffer. Both
# halves are pinned: the resize cancels the render, and the flush checks its
# own bounds because the cancellation races the running loop.
FSR=oea/src/main/java/com/oea/launcher/miniapps/OeaFractalSurface.kt
CAL2=oea/src/main/java/com/oea/launcher/miniapps/OeaCalculatorApp.kt
grep -Fq 'internal object OeaFractalSurface' "$FSR"
grep -Fq 'if (sourceWidth != targetWidth) return null' "$FSR"
grep -Fq 'OeaFractalSurface.plan(' "$CAL2"
grep -Fq 'OeaFractalSurface.recolourCount(' "$CAL2"
# onSizeChanged must cancel before it replaces the buffers.
awk '/override fun onSizeChanged/,/drawnHeight = rh/' "$CAL2" | grep -Fq 'generation++'
grep -Fq 'private fun post(token: Int, body: () -> Unit)' "$CAL2"
# Diagnostics export writes a real file, then shares that same file. The
# MediaStore row is removed again if the write fails, so a failed export
# never leaves a 0-byte report the user trusts.
FEX=oea/src/main/java/com/oea/launcher/fault/OeaFaultExport.kt
grep -Fq 'internal object OeaFaultExport' "$FEX"
grep -Fq 'MediaStore.Downloads.EXTERNAL_CONTENT_URI' "$FEX"
grep -Fq 'RELATIVE_PATH, "Download/" + FOLDER' "$FEX"
grep -Fq 'FLAG_GRANT_READ_URI_PERMISSION' "$FEX"
grep -Fq 'Nothing here was sent anywhere' "$FEX"
grep -Fq 'private fun downloadLog(host: Activity, faults: List<OeaFaultRecord>)' "$CSL"
grep -Fq 'private fun shareLog(host: Activity, faults: List<OeaFaultRecord>)' "$CSL"
grep -Fq '"Download the log"' "$CSL"
# OEA's own icon: one manifest alias per identity, exactly one enabled,
# and the default kept off an alias so OEA always has an icon.
AIM=oea/src/main/java/com/oea/launcher/icons/OeaAppIconVariants.kt
AMF=oea/src/main/AndroidManifest.xml
grep -Fq 'object OeaAppIconVariants' "$AIM"
grep -Fq 'fun componentsToDisable(chosen: Variant)' "$AIM"
grep -Fq 'PackageManager.DONT_KILL_APP' "$AIM"
# Ten identities carry an alias; the default does not, because Home keeps
# its own launcher filter and two entries for OEA is a visible bug.
test "$(grep -c 'android:name=".OeaIconAlias' "$AMF")" -eq 9
! grep -Fq 'OeaIconAliasOcean' "$AMF"
test "$(grep -Fc '<category android:name="android.intent.category.LAUNCHER" />' "$AMF")" -eq 32
# Every alias ships disabled: a fresh install shows exactly one OEA icon,
# and Home's own filter is the one that shows it.
awk '/^[[:space:]]*<activity-alias>[[:space:]]*$/{f=1;next} /<\/activity-alias>/{f=0} f&&/android:enabled="true"/{print}' "$AMF" | grep -q . && { echo "an icon alias ships enabled"; exit 1; }
# Every alias must point at Home, or the launcher entry opens nothing.
test "$(grep -c 'android:targetActivity=".OeaLauncherActivity"' "$AMF")" -eq 9
# Per-app icons: the request is that ANY app - third-party or OEA's own -
# can carry its own form and colour, so the storage, the lookup and the
# cache key all have to know about it. A cache that ignored the look would
# hand one app's palette to every app that shares its shape.
IST=oea/src/main/java/com/oea/launcher/icons/OeaIconStyles.kt
IOV=oea/src/main/java/com/oea/launcher/icons/OeaIconOverrides.kt
ICT=oea/src/main/java/com/oea/launcher/icons/OeaIconController.kt
IPK=oea/src/main/java/com/oea/launcher/icons/OeaIconPickerActivity.kt
STG=oea/src/main/java/com/oea/launcher/OeaSystemToolsActivity.kt
grep -Fq 'object OeaIconStyles' "$IST"
grep -Fq 'fun decode(raw: String?): Look' "$IST"
grep -Fq 'fun shapeFor(look: Look, globalShape: String): String' "$IST"
grep -Fq 'fun look(context: Context, packageName: String, className: String?)' "$IOV"
grep -Fq 'fun setLook(context: Context, packageName: String, className: String?, look: OeaIconStyles.Look)' "$IOV"
grep -Fq 'fun applyToAll(' "$IOV"
# The look must be part of the cached style, or colours leak between apps.
grep -Fq 'private fun styleFor(packageName: String, className: String?)' "$ICT"
grep -Fq 'look:${palette?.id ?: ""}' "$ICT"
grep -Fq 'fun previewLook(' "$ICT"
grep -Fq '"hexagon" -> Path()' "$ICT"
# Per-app, in the picker, in front of the user.
grep -Fq 'kit.sectionTitle(box, "Form and colour")' "$IPK"
grep -Fq 'private fun renderLook()' "$IPK"
grep -Fq 'private fun applyLook()' "$IPK"
grep -Fq 'OeaIconOverrides.setLook(this, packageName, className, look)' "$IPK"
# Reachable for OEA's own apps too, from Appearance and from every app's
# own settings row - the two places a user looks for an icon setting.
grep -Fq 'private fun pickAppForIcon()' "$STG"
grep -Fq 'private fun applyLookToAll()' "$STG"
grep -Fq 'pickAppForIcon() }' "$STG"
# The palette list is shared: OEA's own identities draw from it, so a
# colour cannot be right in one place and wrong in the other.
grep -Fq 'fun paletteOf(variant: Variant): OeaIconStyles.Colour?' "$AIM"
# The default identity is the launcher icon that already ships.
test -f oea/src/main/res/mipmap-anydpi-v26/ic_oea_launcher.xml
for V in midnight cyan sunset sunset_drop forest ember violet paper ink; do
  test -f "oea/src/main/res/mipmap-anydpi-v26/ic_oea_ident_$V.xml"
  test -f "oea/src/main/res/drawable/ic_oea_ident_$V.xml"
  grep -Fq "@mipmap/ic_oea_ident_$V" "$AMF" || { echo "no manifest icon for $V"; exit 1; }
  # Every identity must point at a resource that resolves, or the build
  # fails at resource linking rather than anywhere readable.
  grep -Fq "@drawable/ic_oea_ident_$V" "oea/src/main/res/mipmap-anydpi-v26/ic_oea_ident_$V.xml" || { echo "identity background missing for $V"; exit 1; }
done
grep -Fq '"Everything else"' "$BRW"
! grep -Fq 'Kind.FONT -> FONT' "$CAT"
# Paging is exact from any offset, not just the first page.
grep -Fq 'val more: Int get() = (total - (from + shown.size)).coerceAtLeast(0)' "$FLI"
# The index keeps every row it counted, so a tile's number and its list agree.
grep -Fq 'private const val MAX_SERIALISED = MAX_ENTRIES' oea/src/main/java/com/oea/launcher/miniapps/OeaFileIndex.kt
grep -Fq 'internal object OeaAppPermissionDetail' "$APD"
grep -Fq 'enum class Tier(val label: String)' "$APD"
grep -Fq 'private fun showAppPermissions(host: Activity, kit: OeaKit, packageName: String)' "$CSL"
# A real vault: AES-GCM, key from the PIN, verify before delete.
VAU=oea/src/main/java/com/oea/launcher/applock/OeaVault.kt
VSC=oea/src/main/java/com/oea/launcher/applock/OeaVaultScreen.kt
grep -Fq 'internal object OeaVault' "$VAU"
grep -Fq 'AES/GCM/NoPadding' "$VAU"
grep -Fq 'GCMParameterSpec' "$VAU"
# The original is only deleted after the copy verifies.
grep -Fq 'did not verify, so nothing was deleted' "$VAU"
grep -Fq 'internal class OeaVaultScreen(' "$VSC"
grep -Fq '"vault" -> openVault()' oea/src/main/java/com/oea/launcher/OeaSystemToolsActivity.kt
! grep -Fq 'page.onDetach' oea/src/main/java/com/oea/launcher/OeaSystemToolsActivity.kt
grep -Fq 'internal object OeaRulesCheck' "$RCH"
grep -Fq 'OeaProtectionState.record(context, report, trigger)' "$RCH"
grep -Fq 'private fun showAutomaticCheck(host: Activity, kit: OeaAppKit)' "$CSL"
grep -Fq 'OeaProtectionState.last(host)' "$CSL"
grep -Fq 'guard?.headline() ?: "Not checked yet"' "$CSL"
# A check the user did not press says so.
grep -Fq 'triggerNote(' "$PSA"
# The installed-app result feeds the card, so it cannot go stale after an install.
grep -Fq 'OeaRulesCheck.run(this, "install")' oea/src/main/java/com/oea/launcher/security/OeaSecurityMonitor.kt
grep -Fq 'OeaProtectionState.automatic(app)' "$SDS"
# A full scan also reports installers nothing has installed.
grep -Fq 'Installers found: ' "$SEC"
ZIP=oea/src/main/java/com/oea/launcher/miniapps/OeaZip.kt
UZS=oea/src/main/java/com/oea/launcher/miniapps/OeaUnzipScreen.kt
ZTS=oea/src/test/java/com/oea/launcher/miniapps/OeaZipTest.kt
PDF=oea/src/main/java/com/oea/launcher/miniapps/OeaPdf.kt
PDS=oea/src/main/java/com/oea/launcher/miniapps/OeaPdfScreen.kt
PDD=oea/src/main/java/com/oea/launcher/miniapps/OeaPdfDraw.kt
APV=oea/src/main/java/com/oea/launcher/miniapps/OeaApkSignature.kt
AMW=oea/src/main/java/com/oea/launcher/security/OeaMalwareEngine.kt
AMS=oea/src/main/java/com/oea/launcher/security/OeaMalwareScanner.kt
SSA=oea/src/main/java/com/oea/launcher/security/OeaSecurityScanActivity.kt
SUB=oea/src/main/java/com/oea/launcher/miniapps/OeaSubtitles.kt
SUT=oea/src/test/java/com/oea/launcher/miniapps/OeaSubtitlesTest.kt
STO=oea/src/main/java/com/oea/launcher/miniapps/OeaStorage.kt
SNT=oea/src/test/java/com/oea/launcher/miniapps/OeaStorageNameTest.kt
PDT=oea/src/test/java/com/oea/launcher/miniapps/OeaPdfTest.kt
APF=oea/src/main/java/com/oea/launcher/miniapps/OeaApk.kt
APS=oea/src/main/java/com/oea/launcher/miniapps/OeaApkScreen.kt
APT=oea/src/test/java/com/oea/launcher/miniapps/OeaApkTest.kt
FPV=oea/src/main/res/xml/oea_file_paths.xml
MAN=oea/src/main/AndroidManifest.xml
grep -Fq 'internal object OeaFileKinds' "$FLC"
grep -Fq 'fun sniff(head: ByteArray): Kind?' "$FLC"
grep -Fq 'fun routeFor(kind: Kind): Route' "$FLC"
grep -Fq 'Kind.IMAGE -> Route.EMAGE' "$FLC"
grep -Fq 'Kind.VIDEO, Kind.AUDIO -> Route.VIP' "$FLC"
grep -Fq 'fun intentFor(context: Context, uri: Uri, verdict: Verdict): Intent?' "$FLC"
# SAF: a real folder grant, persisted, not a legacy path.
grep -Fq 'Intent.ACTION_OPEN_DOCUMENT_TREE' "$STO"
grep -Fq 'takePersistableUriPermission' "$STO"
grep -Fq 'DocumentsContract.buildChildDocumentsUriUsingTree' "$STO"
grep -Fq 'DocumentsContract.deleteDocument' "$STO"
! grep -Fq 'MANAGE_EXTERNAL_STORAGE' "$MAN"
grep -Fq 'fun roots(context: Context): List<OeaStorage.Root>' "$CST"
grep -Fq '.sortedFor(' "$CST"
# The browser: a tab, a folder picker result, and off-thread listing.
grep -Fq 'NavItem("files", "Files"' "$CSL"
grep -Fq '"files" -> "Files"' "$CSL"
grep -Fq 'internal class ConsoleFiles(' "$CFI"
# The archive reader: a real zip parser, not a stub.
grep -Fq 'internal object OeaZip' "$ZIP"
grep -Fq 'SIG_EOCD = 0x06054B50L' "$ZIP"
grep -Fq 'SIG_EOCD64 = 0x06064B50L' "$ZIP"
grep -Fq 'Inflater(true)' "$ZIP"
grep -Fq 'fun safeRelativePath(' "$ZIP"
# The browser can change things, not just look at them: a folder made, a
# file copied or moved, and a destination that cannot escape the grant.
grep -Fq 'fun createFolder(' "$STO"
grep -Fq 'fun copy(' "$STO"
grep -Fq 'fun move(' "$STO"
grep -Fq 'fun safeName(' "$STO"
grep -Fq 'newFolderHere()' "$CFI"
grep -Fq 'copyTo(' "$CFI"
grep -Fq 'aNameThatClimbsOutIsRefused' "$SNT"
# The antivirus must not gate on an imported list.
grep -Fq 'ruleCount()' "$AMW"
! grep -Fq 'No signature list imported yet' "$SSA"
grep -Fq 'fun extract(' "$ZIP"
grep -Fq 'fun read(' "$ZIP"
# The size ceiling is gone from the streaming path and lives only on the
# in-memory one. Both halves are pinned, or a future edit could reinstate
# the old wall on extractTo without anything failing.
grep -Fq 'IN_MEMORY_LIMIT = 16L * 1024 * 1024' "$ZIP"
grep -Fq 'fun extractTo(' "$ZIP"
! grep -Fq 'MAX_BYTES' "$ZIP"
# Zip64: a size above 4 GB has to come from the extra field, or a valid
# large archive reads $FFFFFFFF as its length.
grep -Fq '0x0001' "$ZIP"
# The viewer, and that archives are claimed before the chooser sees them.
grep -Fq 'internal class OeaUnzipScreen' "$UZS"
grep -Fq 'OeaUnzipScreen(' "$CFI"
grep -Fq 'Kind.ARCHIVE ->' "$CFI"
grep -Fq 'showArchive(' "$CFI"
# The provider must be able to lend a file out of the cache and files dirs,
# or the archive viewer can unpack a picture it cannot then open.
grep -Fq 'cache-path' "$FPV"
grep -Fq 'files-path' "$FPV"
grep -Fq '.fileprovider' "$UZS"
# And the rules that decide what may be written are pinned by name.
grep -Fq 'aNameThatClimbsOutIsRefused' "$ZTS"
grep -Fq 'aSymlinkIsNeverFollowed' "$ZTS"
grep -Fq 'anEncryptedMemberSaysSoRatherThanFailingLater' "$ZTS"
# OEA's own PDF reader. The reference trick and object streams are the two
# things whose absence makes a valid PDF look empty.
grep -Fq 'internal object OeaPdf' "$PDF"
grep -Fq 'expandObjectStreams' "$PDF"
grep -Fq 'is Ref' "$PDF"
grep -Fq 'Ref(asInt)' "$PDF"
grep -Fq 'ObjStm' "$PDF"
grep -Fq 'Inflater(' "$PDF"
grep -Fq 'aReferenceIsOneValueNotThree' "$PDT"
grep -Fq 'aLargeKerningOffsetIsASpaceAndASmallOneIsNot' "$PDT"
grep -Fq 'internal class OeaPdfScreen' "$PDS"
# A page must draw, or the viewer is a text dump wearing a viewer's name.
# The renderer, and the page view that calls it, are pinned together: it
# would be easy to leave the renderer in the tree unused.
grep -Fq 'internal object OeaPdfDraw' "$PDD"
grep -Fq 'fun render(' "$PDD"
grep -Fq 'OeaPdfDraw.render' "$PDS"
grep -Fq 'showAsImage' "$PDS"
# The page's raw content stream has to reach the renderer, not its text.
grep -Fq 'fun pageContent(' "$PDF"
! grep -Fq 'does not render' "$PDF"
! grep -Fq 'does not render' "$PDS"
# OEA's APK reader: binary XML, and the permission warnings behind it.
grep -Fq 'internal object OeaApk' "$APF"
grep -Fq 'CHUNK_STRING_POOL' "$APF"
# And the signature check, which is the part that tells you whether the
# file is the one its author published.
grep -Fq 'internal object OeaApkSignature' "$APV"
grep -Fq '0x7109871A' "$APV"
grep -Fq 'APK Sig Block 42' "$APV"
grep -Fq 'OeaApkSignature.verify' "$APS"
# The wording is the contract: it must not claim the app is safe.
! grep -Fq 'This app is safe' "$APS"
! grep -Fq 'the app is safe' "$APS"
grep -Fq 'TYPE_INT_DEC' "$APF"
# Antivirus: OEA's own rules, which need no imported list. The DEX string
# table is the view of the code that survives obfuscation, and the engine
# must stay a pure function over Facts or its tests stop meaning anything.
grep -Fq 'object OeaMalwareEngine' "$AMW"
grep -Fq 'internal fun detect(facts: Facts)' "$AMW"
grep -Fq 'internal object OeaMalwareScanner' "$AMS"
grep -Fq 'readDexStrings' "$AMS"
grep -Fq 'android/telephony/SmsManager' "$AMW"
grep -Fq 'OeaMalwareScanner.scan' "$SSA"
grep -Fq 'OeaMalwareEngine.methodSentence' "$SSA"
# It must never claim a file is safe.
! grep -Fq 'is safe.' "$AMW"
grep -Fq 'not the same as safe' "$AMW"
# Subtitles: a cue that is still on screen must never read as nothing.
grep -Fq 'OVERLAP_SCAN' "$SUB"
grep -Fq 'aLongCueIsNotBlankedByAShortOneInsideIt' "$SUT"
grep -Fq 'fun warnings()' "$APF"
grep -Fq 'aPermissionOeaDoesNotKnowIsStillMentioned' "$APT"
grep -Fq 'everyPermissionThatMattersProducesAWarning' "$APT"
grep -Fq 'internal class OeaApkScreen' "$APS"
# The two viewers are reachable from the browser, and Console is a route.
grep -Fq 'showPdf(' "$CFI"
grep -Fq 'showApk(' "$CFI"
grep -Fq 'Route.CONSOLE' "$FLC"
grep -Fq 'Kind.ARCHIVE, Kind.APK -> Route.CONSOLE' "$FLC"
# The installer handoff needs the permission declared, or it fails silently.
grep -Fq 'REQUEST_INSTALL_PACKAGES' "$MAN"
# Streaming extraction is what removed the member size ceiling.
grep -Fq 'fun extractTo(' "$ZIP"
grep -Fq 'MAX_WINDOW' "$ZIP"
grep -Fq 'OeaStorage.list(' "$CFI"
grep -Fq 'OeaFileKinds.intentFor(' "$CFI"
grep -Fq 'fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean' "$CFI"
# Console answers the intents a file manager is expected to answer.
grep -Fq 'android:name="android.intent.action.OPEN_DOCUMENT_TREE"' "$MAN"
grep -Fq 'vnd.android.document/directory' "$MAN"
# The routing is pinned by tests, including the names that lie.
grep -Fq 'fun aHeaderBeatsANameThatLies()' "$FKT"
grep -Fq 'fun picturesGoToEmageAndMediaGoesToVip()' "$FKT"
grep -Fq 'OeaVideoApp.EXTRA_OPEN_URI' "$FLC"
grep -Fq 'OeaImageApp.EXTRA_OPEN_URI' "$FLC"
grep -Fq 'fun everyPresetIsAFormulaTheEngineCanRead()' "$FTST"
grep -Fq 'fun thePrincipalSquareRootOfMinusOneIsI()' "$FTST"