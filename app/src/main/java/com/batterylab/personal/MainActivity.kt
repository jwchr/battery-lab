package com.batterylab.personal

import android.Manifest
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.io.InputStream
import kotlin.math.roundToInt
import java.util.Locale
import java.util.TimeZone

/**
 * When a test start began waiting on its first reading, in [android.os.SystemClock.elapsedRealtime]
 * (0 = none), so a wall-clock change can't open the guard. Kept outside the activity so a rotation
 * mid-read still blocks a second start until the first one settles. Each start keeps its own value
 * as a token: only the start that set it may clear it.
 */
@Volatile private var testStartingSinceMs = 0L
/** Same timeout as startTest, so a start whose Bluetooth reply never came stops blocking Ring actions. */
private fun startPendingNow() = ExperimentEndpoint.startPending(testStartingSinceMs, android.os.SystemClock.elapsedRealtime())
/**
 * Call under PollScheduler.experimentLock. A start past the timeout is retired here: its token is
 * cleared and Ring monitoring goes back to how it was, so a late reply can no longer start a test
 * (its completion checks the token). Returns whether a start is still pending.
 */
private fun pendingAfterRetiringExpired(context: android.content.Context): Boolean {
    if (testStartingSinceMs != 0L && !startPendingNow()) {
        testStartingSinceMs = 0L
        PollScheduler.setRingEnabled(context, testStartingWasMonitoring)
    }
    return testStartingSinceMs != 0L
}

/** The monitoring setting from before the pending start switched it off, for a start that takes over. */
private var testStartingWasMonitoring = false
private const val NEARBY_DEVICES_REQUIRED =
    "Battery Lab needs Nearby devices permission to use your Ring. Allow it in Settings › Apps › Battery Lab › Permissions."

private fun saveProbe(store: BatteryStore, source: String, message: String) {
    try { store.logProbe(source, message) } catch (e: Exception) {
        android.util.Log.w("BatteryLabMain", "Probe save failed: ${e.javaClass.simpleName}")
    }
}

/** Finishes and closes the provider read before starting a restore from the cached copy. */
internal fun <T> withLocalRestoreFile(cacheDir: File, open: () -> InputStream, restore: (File) -> T): T {
    sweepCsvCopies(cacheDir, "battery-restore-")
    val copy = File.createTempFile("battery-restore-", ".csv", cacheDir)
    try {
        open().use { input -> copy.outputStream().use { input.copyTo(it) } }
        return restore(copy)
    } finally {
        copy.delete()
    }
}

/**
 * Writes the export to a local copy first, then copies it to the provider, so a slow provider
 * only holds up the calling thread. A failed write never opens the destination.
 */
internal fun exportViaLocalFile(cacheDir: File, write: (File) -> Unit, open: () -> java.io.OutputStream,
                                now: Long = System.currentTimeMillis()) {
    // A copy left by a killed export would otherwise sit in the cache until Android clears it.
    sweepCsvCopies(cacheDir, "battery-export-", now)
    val copy = File.createTempFile("battery-export-", ".csv", cacheDir)
    try {
        write(copy)
        open().use { out -> copy.inputStream().use { it.copyTo(out) } }
    } finally {
        copy.delete()
    }
}

class MainActivity : StyledActivity() {
    private lateinit var store: BatteryStore
    private var reader: RingReader? = null
    private var labOpen = false
    private val TAG = "BatteryLabMain"
    @Volatile private var renderGeneration = 0
    private val REQUEST_BLUETOOTH = 108
    private val EXPORT_CSV = 109
    private val BIND_WIDGET = 110
    private val RESTORE_CSV = 113
    private val CONFIGURE_WIDGET = 111
    private val PICK_BACKUP = 112
    private enum class RingAction { CHOOSE, ENABLE_MONITORING, START_MONITORED_TEST }
    private var pendingRingAction: RingAction? = null
    private var pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private var widgetSnapshot: WidgetSnapshot? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = BatteryStore.get(this)
        pendingWidgetId = savedInstanceState?.getInt("pendingWidgetId", pendingWidgetId) ?: pendingWidgetId
        pendingRingAction = savedInstanceState?.getInt("pendingRingAction", -1)?.let { RingAction.entries.getOrNull(it) }
        if (savedInstanceState == null) PhoneBattery.read(this, "app")?.let(::appendReading)
        PollScheduler.schedule(this)
        val app = applicationContext
        Background.io.execute { CloudBackupAgent.importPending(app) }

        setUpPage()
        // No render here: onResume always follows and renders with a fresh widget read. Rendering
        // in both built the whole page twice on every open (~280 + ~115 ms on the main thread).
    }

    override fun onResume() {
        super.onResume()
        if (::store.isInitialized && pageReady) {
            refreshWidget()
            render()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("pendingWidgetId", pendingWidgetId)
        pendingRingAction?.let { outState.putInt("pendingRingAction", it.ordinal) }
    }

    /** Reads Samsung's widget (no radio use) and records labeled Ring/Watch slots. */
    private fun refreshWidget() {
        val started = android.os.SystemClock.elapsedRealtime()
        try { refreshWidgetNow() } finally {
            android.util.Log.i("BatteryLabMain", "Widget refresh (main): ${android.os.SystemClock.elapsedRealtime() - started} ms")
        }
    }

    private fun refreshWidgetNow() {
        val (snapshot, error) = try {
            SamsungWidgetSource.snapshot(this) to null
        } catch (e: Exception) {
            null to e
        }
        widgetSnapshot = snapshot
        if (snapshot == null && error == null) return
        val app = applicationContext
        val store = store
        Background.io.execute {
            try {
                if (error != null) throw error
                if (snapshot != null) SamsungWidgetSource.record(app, store, snapshot, "app")
            } catch (e: Exception) {
                saveProbe(store, SamsungWidgetSource.SOURCE, "Widget read failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** Main-thread time per part of [render], logged under BatteryLabMain (audit #4 A6). */
    private val renderMarks = mutableListOf<Pair<String, Long>>()
    private var renderMarkAt = 0L
    private fun mark(name: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        renderMarks += name to (now - renderMarkAt); renderMarkAt = now
    }
    private fun logRender(loadMs: Long) {
        android.util.Log.i("BatteryLabMain", "Render: load $loadMs ms (background), views ${renderMarks.sumOf { it.second }} ms (main) · " +
            renderMarks.joinToString { "${it.first} ${it.second}" })
    }

    private data class Loaded(
        val devices: List<Pair<String, String>>, val ringAddress: String?,
        val boards: List<HomeHistory.Board>, val series: List<List<Reading>>, val units: Double?,
        val life: List<HomeHistory.Life>, val event: String?, val active: Experiment?,
        val results: List<ExperimentResult>, val interval: Int, val ringEnabled: Boolean,
        val widgetConnected: Boolean,
        val backupOn: Boolean, val singleFile: Boolean, val lastBackupMs: Long?, val backupFailCount: Int, val cloudProblem: String?,
        val androidEstimate: AndroidEstimate?, val widget: WidgetSnapshot?, val phone: Reading?,
        val slotLabels: Map<WidgetSlot, String?>
    )

    private data class HistoryWindow(val fromMs: Long, val readings: List<Reading>)
    private val historyCache = StatsCache<BatteryStore.StatsVersion, MutableMap<Pair<String, Int>, HistoryWindow>>()

    private fun load(widget: WidgetSnapshot?, includeLab: Boolean): Loaded {
        val app = applicationContext
        val now = System.currentTimeMillis()
        val ringAddress = PollScheduler.ringAddress(app)
        val ringId = PollScheduler.ringDeviceId(app)
        val watchId = store.primaryWatchId()
        val devices = listOf("phone" to "Phone", (watchId ?: "watch:unknown") to "Galaxy Watch8", ringId to "Galaxy Ring")
        val gaps = PollScheduler.gapLimits(app)
        val interval = PollScheduler.intervalMinutes(app)
        val missing = SamsungWidgetSource.missingDevices(app)
        val thisWeek = weekStart(now)
        val windows = historyCache.get(store.statsVersion()) { mutableMapOf() }
        fun historySince(id: String, weeks: Int, fromMs: Long): List<Reading> {
            val key = id to weeks
            val window = windows[key]
            // Keep the cutoff exact even as time passes between renders or the clock moves back.
            if (window != null && window.fromMs <= fromMs) {
                val first = window.readings.indexOfFirst { it.timeMs >= fromMs }
                return if (first < 0) emptyList() else window.readings.subList(first, window.readings.size)
            }
            return store.since(id, fromMs).also { windows[key] = HistoryWindow(fromMs, it) }
        }
        val histories = devices.map { (id, _) ->
            val recentStart = now - HomeHistory.RECENT_WEEKS * 7 * 86_400_000L
            val recent = historySince(id, HomeHistory.RECENT_WEEKS, recentStart)
            val life = HomeHistory.life(recent, gaps, thisWeek, ::weekStart)
            val weeks = HomeHistory.lifeWindowWeeks(life, recentStart, ::weekStart)
            if (weeks == HomeHistory.RECENT_WEEKS) recent to life else {
                val full = historySince(id, weeks, now - weeks * 7 * 86_400_000L)
                full to HomeHistory.life(full, gaps, thisWeek, ::weekStart)
            }
        }
        val boards = devices.mapIndexed { index, (id, _) ->
            val readings = histories[index].first
            // since() and recent() share the same order, including readings with equal timestamps.
            val history = if (readings.size >= 1000) readings.takeLast(1000) else store.recent(id, 1000)
            val last = DeviceCard.shown(history)
            val other = when {
                last == null -> null
                id == "phone" -> store.latest(SamsungWidgetSource.PHONE_WIDGET_DEVICE)
                id == SamsungWidgetSource.WATCH_DEVICE -> store.companionWatchReadings(last.timeMs - 30 * 60_000L).maxByOrNull { it.timeMs }
                else -> BatteryStats.fullHoldAsCharging(history).lastOrNull { it.source != last.source }
            }
            val staleAfter = if (id == "phone") maxOf(6 * 3_600_000L, gaps.stepMs)
                else maxOf(45 * 60_000L, 3L * interval * 60_000L)
            HomeHistory.board(history, other, now, staleAfter, id in missing, gaps)
        }
        val series = histories.map { (readings, _) -> readings.dropWhile { it.timeMs < now - 48 * 3_600_000L } }
        val units = HonestyAuditor.currentUnitsPerMa(histories.first().first.dropWhile { it.timeMs < now - 7 * 86_400_000L }, gaps)
        val life = histories.map { it.second }
        val runs = if (includeLab) store.experimentsOn(ringId) else emptyList()
        val results = HomeHistory.experiments(runs, now, store::between)
        return Loaded(devices, ringAddress, boards, series, units, life,
            if (includeLab) store.lastProbeEvent(ringId) else null, if (includeLab) store.activeExperiment() else null,
            results, interval, PollScheduler.ringEnabled(app), SamsungWidgetSource.widgetId(app) != null,
            DriveBackup.isOn(app), DriveBackup.treeUri(app) == null && DriveBackup.uri(app) != null, DriveBackup.lastBackupMs(app),
            DriveBackup.failCount(app), CloudBackupAgent.problem(app),
            if (boards[0].fresh) AndroidEstimates.read(app) else null, widget,
            if (includeLab && widget != null && widget.slots.isNotEmpty()) PhoneBattery.read(app, "app") else null,
            widget?.slots?.associateWith { SamsungWidgetSource.labelFor(app, it.fingerprint) } ?: emptyMap())
    }

    private fun render(force: Boolean = false) {
        val generation = ++renderGeneration
        val widget = widgetSnapshot
        val includeLab = labOpen
        if (body.childCount == 0) body.addView(label("Loading your history…", 13f, Palette.quiet)
            .apply { setPadding(dp(6), dp(4), dp(6), 0) })
        Background.io.execute {
            if (force) historyCache.clear()
            if (isDestroyed || isFinishing || generation != renderGeneration) return@execute
            val started = android.os.SystemClock.elapsedRealtime()
            val result = SectionResult.capture { load(widget, includeLab) }
            val loadMs = android.os.SystemClock.elapsedRealtime() - started
            Background.onMain {
                if (isDestroyed || isFinishing || generation != renderGeneration) return@onMain
                when (result) {
                    is SectionResult.Failed -> {
                        val exceptionName = result.cause.javaClass.simpleName
                        android.util.Log.w(TAG, "Home load failed: $exceptionName")
                        body.removeAllViews()
                        body.addView(label(historyLoadMessage(exceptionName), 13f, Palette.quiet))
                        body.addView(label(HISTORY_LOAD_ADVICE, 13f, Palette.quiet))
                        // Clearing first brings back "Loading your history…" so the tap shows it worked.
                        body.button("Try again", primary = true) { body.removeAllViews(); render(force = true) }
                    }
                    is SectionResult.Ok -> show(result.value, loadMs, generation)
                }
            }
        }
    }

    private fun show(l: Loaded, loadMs: Long, generation: Int) {
        renderMarks.clear(); renderMarkAt = android.os.SystemClock.elapsedRealtime()
        val oldScroll = scroll.scrollY
        body.removeAllViews()
        val exempt = (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        renderHeader()
        val ringAddress = l.ringAddress
        val devices = l.devices
        if (!exempt) section("Heads up", "Background checks may pause for hours",
            "Android limits apps it thinks you don't use. Set Battery Lab's battery usage to Unrestricted " +
                "(App info → Battery → Unrestricted) so it keeps checking every ${PollScheduler.intervalLabel(l.interval)}.", fill = Palette.amberSoft).apply {
            button("Open Battery Lab app info", primary = true) { openAppInfo() }
        }
        if (!l.widgetConnected) section("Get started", "Follow your Ring and Watch",
            "Battery Lab reads the numbers Samsung's Battery widget already shows. No Bluetooth, no extra wakeups.").apply {
            button("Connect Samsung's Battery widget", primary = true) { connectWidget() }
        }

        val colors = listOf(Palette.phone, Palette.watch, Palette.ring)
        section("Right now", "How your batteries are doing.", tagView = intervalPill(exempt, l.interval)).apply {
            devices.forEachIndexed { i, _ ->
                if (i > 0) addView(hairline(), LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(12); bottomMargin = dp(4) })
                addView(deviceBoard(devices[i].second, colors[i], l.boards[i], if (i == 0) l.androidEstimate else null))
            }
        }

        mark("header+right now")
        section("Last 48 hours", "How the last two days went.").apply {
            addView(chipRow(chip("Phone", colors[0]), chip("Watch", colors[1]), chip("Ring", colors[2])))
            val series = l.series
            val units = l.units
            val graph = BatteryGraph(this@MainActivity, series, colors, devices.map { it.second }, units)
            val readout = label("Drag across the graph to see each reading.", 11.5f, Palette.quiet)
            graph.onScrub = { text -> readout.text = text; readout.setTextColor(ink) }
            val metricChips = mutableListOf<TextView>()
            fun paintChips() = metricChips.forEach { c ->
                val on = c.tag == graph.metric
                c.background = rounded(if (on) Palette.tint else Color.TRANSPARENT, 14, Palette.cardStroke)
                c.setTextColor(if (on) Palette.tintInk else Palette.quiet)
            }
            val metricRow = LinearLayout(this@MainActivity).apply { setPadding(0, dp(6), 0, dp(2)) }
            for (m in BatteryGraph.Metric.values()) {
                if (m != BatteryGraph.Metric.PERCENT && !graph.available(m)) continue
                metricRow.addView(TextView(this@MainActivity).apply {
                    text = m.label; tag = m; textSize = 12f; typeface = medium
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    setOnClickListener { graph.metric = m; paintChips() }
                }.also { metricChips += it }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
            }
            paintChips()
            addView(android.widget.HorizontalScrollView(this@MainActivity).apply {
                isHorizontalScrollBarEnabled = false; addView(metricRow)
            })
            addView(graph, LinearLayout.LayoutParams(-1, dp(190)))
            addView(readout.apply { setPadding(0, dp(4), 0, 0) })
            addView(label(if (units == null) "Current and power appear once the counter's units are verified. " +
                "Gaps mean Android delayed a check, not that a battery stopped."
                else "Gaps mean Android delayed a check, not that a battery stopped.", 11.5f, Palette.quiet))
        }

        mark("48h graph")
        renderBatteryLifeSection(devices, colors, l.life)
        mark("battery life")

        val backupOn = l.backupOn
        val singleFile = l.singleFile
        val backup = backupCardText(backupOn, l.backupFailCount, l.lastBackupMs?.let { BatteryStore.format(it) },
            singleFile, l.lastBackupMs, System.currentTimeMillis(), l.cloudProblem)
        fun pickFolder() = launchSafely(FILE_PICKER_UNAVAILABLE) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_BACKUP)
        }
        section("Backup", backup.title, backup.text, tag = backup.tag).apply {
            if (!backupOn) button("Choose a Drive folder", primary = true) { pickFolder() }
            else {
                if (singleFile) button("Switch to a folder (keeps ${DriveBackup.KEEP} copies)") { pickFolder() }
                lateinit var backupButton: View
                backupButton = button("Back up now") {
                    backupButton.isEnabled = false
                    toast("Backing up\u2026")
                    val app = applicationContext
                    Background.io.execute {
                        val ok = try { DriveBackup.maybeBackup(app, store, force = true) } catch (e: Exception) {
                            saveProbe(store, "backup", "Backup failed: ${e.javaClass.simpleName}")
                            false
                        }
                        Background.onMain {
                            if (isDestroyed) return@onMain
                            backupButton.isEnabled = true
                            toast(if (ok) "Backup saved" else "Backup failed; check that the backup folder or file still exists")
                            render()
                        }
                    }
                }
                button("Stop backing up") {
                    confirm("Stop backing up?", "Battery Lab will stop saving copies to your Drive folder. Files already saved stay there.",
                        "Stop backing up", "Cancel") { DriveBackup.disable(this@MainActivity); render() }
                }
            }
        }

        section("Stats", "For the curious", "Battery health, charging habits, hungriest hours, " +
            "rolling averages and some very nerdy conversions.").apply {
            button("Open stats", primary = true) { startActivity(Intent(this@MainActivity, StatsActivity::class.java)) }
            button("Open RF Lab") {
                startActivity(Intent(this@MainActivity, com.batterylab.personal.rf.RfLabActivity::class.java))
            }
        }

        section("Lab tools", "Sources, tests and your data", tag = if (labOpen) "Open" else null).apply {
            addView(label("The widget connection, Ring Bluetooth, the A/B test and CSV export.", 13f))
            button(if (labOpen) "Hide lab tools" else "Show lab tools") { labOpen = !labOpen; render() }
        }
        if (!labOpen) { mark("rest"); logRender(loadMs); restoreScroll(oldScroll, generation); return }

        renderWidgetSection(l)

        section("Ring Bluetooth", "Direct Ring reading", "Optional fallback when the widget is unavailable. " +
            "Each request wakes the Ring, so it is off by default.").apply {
            addView(label("Selected: ${ringAddress ?: "None"}", 13f, quiet))
            addView(label("Ring monitoring: ${if (l.ringEnabled) "ON" else "OFF"}. " +
                "The default is OFF to avoid influencing your battery tests.", 13f, quiet))
            button("Choose paired Ring") { chooseRing() }
            button("Read Ring battery now") {
                Background.io.execute {
                    // Checked under the lock that guards test starts. A start that begins after this
                    // check sets testStartingSinceMs on the worker before its own reading, so the
                    // main-thread recheck below refuses rather than reading during a no-Bluetooth test.
                    val allowed = try {
                        synchronized(PollScheduler.experimentLock) {
                            if (startPendingNow()) false else {
                                val mode = store.activeExperiment()?.mode
                                !pendingAfterRetiringExpired(applicationContext) && ExperimentEndpoint.bleAllowed(mode)
                            }
                        }
                    } catch (e: Exception) {
                        reportTestReadFailure(e)
                        return@execute
                    }
                    Background.onMain {
                        if (isDestroyed || isFinishing) return@onMain
                        if (allowed && !startPendingNow()) readRing { }
                        else if (allowed) toast("A test is starting. Try again in a moment.")
                        else toast("This test keeps Ring Bluetooth off, or one is starting. Use the widget or enter the % manually.")
                    }
                }
            }
            button("Enter Ring % manually") { manualReading() }
            button(if (l.ringEnabled) "Stop Ring monitoring"
                else "Enable Ring monitoring (every ${PollScheduler.intervalLabel(l.interval)})") {
                if (ringAddress == null) { toast("Choose your paired Ring first"); return@button }
                // Do what the button said, even if retiring an expired start changes the setting first.
                setRingMonitoring(!l.ringEnabled)
            }
            val event = l.event
            if (event != null) addView(label("Last Bluetooth result: $event", 12f, quiet))
        }

        section("Ring test", "What costs the Ring battery?", "Run each arm for similar durations, ideally starting " +
            "near the same charge, and alternate the order. Only Ring monitoring polls Bluetooth; the others keep it off.").apply {
            val active = l.active
            if (active != null) {
                addView(label("${modeName(active.mode).uppercase(Locale.US)} (still running) · " +
                    "started ${BatteryStore.format(active.startMs)} at ${active.startPct}%", 14f, ink, true))
                addView(label("Elapsed: ${f((System.currentTimeMillis() - active.startMs) / 3_600_000.0)}h · Target 12h · " +
                    "set aside without a result after ${ExperimentEndpoint.MAX_RUN_MS / 3_600_000L}h", 13f, quiet))
                lateinit var finishButton: View
                finishButton = button("Finish active test") {
                    finishButton.isEnabled = false
                    finishTest(active.id) { finishButton.isEnabled = true }
                }
                button("Abandon test (no result)") {
                    confirm("Abandon this test?", "It ends now with no result. This can't be undone.",
                        "Abandon test", "Keep running") { abandon(active.id) }
                }
            } else {
                button("Start 12h baseline · monitoring OFF") { startTest("baseline") }
                button("Start 12h monitored · monitoring ON") { startTest("monitoring") }
                button("Start Ring alone · watch off your wrist") { startTest("ring_alone") }
                button("Start Ring + Watch · both worn") { startTest("ring_with_watch") }
            }
            val results = l.results.filterNot { it.experiment.endMs == null && it.experiment.abandonedMs == null }
            if (results.isEmpty()) addView(label("No completed tests yet", 13f, quiet))
            for (r in results.take(8)) {
                val e = r.experiment
                val percentages = "${e.startPct}%" + (e.endPct?.let { " → $it%" } ?: "")
                addView(label("${modeName(e.mode)} · ${BatteryStore.format(e.startMs)} · " +
                    "$percentages ${experimentStatusText(r)}", 13f, quiet))
            }
            olderNote(results.size, 8, "tests", "The comparison below counts them all.")?.let { addView(label(it, 12f, quiet)) }
            for ((armA, armB) in listOf("baseline" to "monitoring", "ring_alone" to "ring_with_watch")) {
                val c = ExperimentStats.compare(results, armA, armB)
                val diff = c.difference ?: continue
                // The headline and its range come from the same comparison.
                val ci = c.chosen
                addView(label("${modeName(armB)} − ${modeName(armA)}: ${if (diff > 0) "+" else ""}" +
                    "${f(diff)}% per hour", 15f, ink, true))
                addView(label(buildString {
                    append("${c.nA} vs ${c.nB} runs. ")
                    if (ci != null) append("95% range ${f(ci.low)} to ${f(ci.high)} (${if (ci === c.paired) "paired" else "Welch"}). ")
                    c.runtimeChange?.let { append("${modeName(armB)} lasts ${if (it >= 0) "${f(it * 100)}% longer" else "${f(-it * 100)}% shorter"}. ") }
                    if (ci == null) append("Needs at least 2 runs of each before there's a range.")
                    else if (ci.low <= 0 && ci.high >= 0) append("The range includes zero, so no clear difference yet.")
                }, 12f, quiet))
                val a = armDetail(results, armA)
                val b = armDetail(results, armB)
                for (arm in listOf(a, b)) {
                    addView(label(armDetailText(arm), 12f, quiet))
                }
                val notes = mutableListOf<String>()
                when (order(results, armA, armB)) {
                    OrderCheck.ALTERNATED -> notes += "Runs were alternated, which helps rule out slow drift."
                    OrderCheck.BLOCKED -> {
                        val first = results.filter { it.rate != null && it.experiment.mode in listOf(armA, armB) }
                            .minBy { it.experiment.startMs }.experiment.mode
                        val second = if (first == armA) armB else armA
                        notes += "All ${modeName(first)} runs came before the ${modeName(second)} runs, " +
                            "so a slow change over time could explain the difference. Alternate them (A, B, B, A)."
                    }
                    OrderCheck.TOO_FEW -> Unit
                }
                notes += conditionWarnings(a, b)
                if (notes.isNotEmpty()) addView(label(notes.joinToString(" "), 12f, quiet))
            }
        }

        section("Your data", "Stays on this phone", "No account and no server. Export it any time.").apply {
            button("Export full backup · CSV (restorable)") { export() }
            button("Export readings…") { startActivity(Intent(this@MainActivity, RangeExportActivity::class.java)) }
            button("Restore from a backup or export (.csv / .csv.gz)") {
                launchSafely(FILE_PICKER_UNAVAILABLE) {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                    }, RESTORE_CSV)
                }
            }
            button("Record current phone battery now") {
                val reading = PhoneBattery.read(this@MainActivity, "manual")
                if (reading == null) { toast("Couldn't read the phone battery. Try again."); return@button }
                appendReading(reading) { saved ->
                    if (isDestroyed) return@appendReading
                    toast(if (saved) "Saved: phone at ${reading.percent}%" else "Couldn't save that reading. Try again.")
                    render()
                }
            }
            addView(label("For Watch8 data, install the included Wear OS companion and open it once. " +
                "The optional watch app checks about every 2 hours, as a cross-check on Samsung's widget.", 12f, quiet))
        }
        mark("rest+lab tools"); logRender(loadMs)
        restoreScroll(oldScroll, generation)
    }

    /** Puts the scroll back after a rebuild, unless the screen closed or a newer render took over. */
    private fun restoreScroll(oldScroll: Int, generation: Int) = scroll.post {
        if (!isDestroyed && !isFinishing && generation == renderGeneration) scroll.scrollTo(0, oldScroll)
    }

    /**
     * Per-charge runtime history and weekly trends. Ring and Watch have no health data, so the
     * weekly full-charge runtime is the longevity signal; the phone also gets capacity from
     * Android's charge counter.
     */
    private fun renderBatteryLifeSection(devices: List<Pair<String, String>>, colors: List<Int>, perDevice: List<HomeHistory.Life>) {
        val now = System.currentTimeMillis()
        val locale = Locale.getDefault()
        val zone = TimeZone.getDefault()
        val weekFmt = java.text.SimpleDateFormat("MMM d", locale)
        // One scale for every bar so devices compare at a glance.
        val maxHours = perDevice.flatMap { it.stretches.takeLast(4).map { it.fullChargeHours } }.maxOrNull() ?: 1.0
        section("Battery life", "How long a charge lasts.", "Each bar is one stretch between charges, " +
            "projected to a full 100% → 0% at the rate it actually drained.").apply {
            devices.forEachIndexed { i, (id, name) ->
                val stretches = perDevice[i].stretches
                addView(deviceBanner(name, colors[i]))
                if (stretches.isEmpty()) {
                    addView(label("Not enough yet: needs an hour of use between charges.", 12.5f, Palette.quiet))
                    return@forEachIndexed
                }
                for (s in stretches.takeLast(4).asReversed()) addView(barRow(
                    batteryLifeStartLabel(s.startMs, now, locale, zone), s.fullChargeHours / maxHours,
                    "${s.fullChargeHours.roundToInt()} h", colors[i],
                    "${s.fromPct}% → ${s.toPct}% over ${f1(s.hours)} h"))
                val weeks = perDevice[i].weeks
                if (weeks.size > 1) {
                    addView(eyebrow("By week").apply { setPadding(0, dp(10), 0, dp(2)) })
                    val top = weeks.maxOf { it.fullChargeHours }
                    for (w in weeks.asReversed()) addView(barRow(weekFmt.format(w.weekStartMs).uppercase(Locale.getDefault()),
                        w.fullChargeHours / top, "${w.fullChargeHours.roundToInt()} h", colors[i]))
                }
                if (id == "phone") {
                    val mah = perDevice[i].capacityMah
                    if (mah != null) addView(label("Battery capacity this week: about ${String.format(Locale.getDefault(), "%,d", mah.roundToInt())} mAh " +
                        "· estimated from Android's charge counter", 12f, Palette.quiet).apply { setPadding(0, dp(8), 0, 0) })
                }
            }
        }
    }

    private fun renderHeader() {
        body.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(18))
            addView(TextView(this@MainActivity).apply {
                text = "b"
                textSize = 24f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(ink)
                gravity = android.view.Gravity.CENTER
                setPadding(0, 0, 0, dp(3))
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.amber) }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
                addView(TextView(this@MainActivity).apply {
                    text = "battery lab."
                    textSize = 28f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                    letterSpacing = -0.03f
                    setTextColor(ink)
                })
                addView(TextView(this@MainActivity).apply {
                    text = "Every charge, every device."
                    textSize = 12f
                    setTextColor(Palette.body)
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    /** "● Every 15 min ▾" pill for the Right now card; tapping it picks how often to check. */
    private fun intervalPill(exempt: Boolean, minutes: Int): View = TextView(this).apply {
        val words = if (exempt) "Every ${PollScheduler.intervalLabel(minutes)}" else "Checks limited"
        val s = android.text.SpannableString("●  $words  ▾")
        s.setSpan(android.text.style.ForegroundColorSpan(if (exempt) Palette.green else Palette.amber), 0, 1, 0)
        text = s
        textSize = 11.5f
        typeface = medium
        setTextColor(ink)
        setPadding(dp(10), dp(5), dp(10), dp(5))
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(Color.argb(40, 36, 69, 107)),
            rounded(Color.argb(215, 255, 253, 248), 14, Palette.cardStroke), null)
        contentDescription = "Check interval: $words. Tap to change."
        setOnClickListener { v ->
            android.widget.PopupMenu(this@MainActivity, v).apply {
                PollScheduler.INTERVAL_CHOICES.forEachIndexed { i, m ->
                    menu.add(0, m, i, "Every ${PollScheduler.intervalLabel(m)}" + if (m == 15) "  (recommended)" else "")
                        .apply { isCheckable = true; isChecked = m == minutes }
                }
                setOnMenuItemClickListener { item ->
                    if (item.itemId != minutes) {
                        PollScheduler.setIntervalMinutes(this@MainActivity, item.itemId)
                        toast("Checking every ${PollScheduler.intervalLabel(item.itemId)}")
                        render()
                    }
                    true
                }
                show()
            }
        }
    }

    /** One device: color gauge, name with a status pill, hours left on the right, a quiet meta line. */
    private fun deviceBoard(name: String, color: Int, board: HomeHistory.Board, androidEstimate: AndroidEstimate?): View {
        val recent = board.recent
        val last = board.last
        val fresh = board.fresh
        val projection = board.projection
        val historyRate = board.historyRate
        val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
        val seenAt = last?.let {
            android.text.format.DateUtils.formatDateTime(this, it.timeMs, android.text.format.DateUtils.FORMAT_SHOW_TIME or
                if (android.text.format.DateUtils.isToday(it.timeMs)) 0
                else android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_ABBREV_MONTH)
        }
        val other = board.other
        val otherLabel = readingSourceLabel(other?.source)
        // Android's own estimates exist only for this phone; Samsung's widget offers none.
        fun span(ms: Long) = BatteryMath.timeLeftLabel(ms / 3_600_000.0).let { (v, u) -> "$v ${u.removeSuffix(" left")}" }
        val androidLine = when {
            androidEstimate == null -> null
            last?.charging == true -> null   // shown as the big number on the right instead
            else -> androidEstimate.dischargeMs?.let { "Android: ${span(it)} left" }
        }
        val status = DeviceCard.status(last, fresh)
        val statusColor = when (status) {
            DeviceCard.NO_DATA -> Palette.quiet
            DeviceCard.OFFLINE -> Palette.amberInk
            DeviceCard.CHARGING, DeviceCard.FULL -> Palette.greenInk
            else -> Palette.tintInk
        }
        return LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(2))
            // An offline device gets an empty gauge; its last value moves to the line below.
            addView(GaugeView(this@MainActivity, if (fresh) last?.percent else null, color), LinearLayout.LayoutParams(dp(68), dp(68)))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), 0, dp(6), 0)
                // Name and status pill share one line to keep each device row compact.
                addView(LinearLayout(this@MainActivity).apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(TextView(this@MainActivity).apply {
                        text = name; textSize = 17f; typeface = medium; setTextColor(ink)
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(-2, -2, 0f))
                    addView(TextView(this@MainActivity).apply {
                        text = status; textSize = 11f; typeface = medium; letterSpacing = 0.04f
                        setTextColor(statusColor); maxLines = 1
                        setPadding(dp(8), dp(3), dp(8), dp(3))
                        background = rounded(Color.argb(28, Color.red(statusColor), Color.green(statusColor), Color.blue(statusColor)), 6)
                    }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
                addView(TextView(this@MainActivity).apply {
                    text = if (last != null && !fresh) "Last seen $seenAt at ${last.percent}%" else buildList {
                        if (last != null) add("Updated ${time.format(java.util.Date(last.timeMs))}")
                        // Read recently is not the same as changed recently (audit #4 A1).
                        val same = BatteryMath.unchangedSince(recent)
                        if (last != null && same != null && last.timeMs - same >= 60 * 60_000L && status != "Full")
                            add("same since ${time.format(java.util.Date(same))}")
                        if (projection != null) add("about ${f1(projection.percentPerHour)}% an hour")
                        else if (last != null && last.charging != true && status != "Full")
                            add(if (historyRate != null) "this stretch still calibrating" else "needs a 4% drop first")
                    }.joinToString(" · ").ifEmpty { "Waiting for the first reading" }
                    textSize = 11.5f; setTextColor(Palette.quiet)
                })
                if (androidLine != null) addView(TextView(this@MainActivity).apply {
                    text = androidLine
                    textSize = 11.5f; setTextColor(Palette.tintInk)
                })
                if (other != null) addView(TextView(this@MainActivity).apply {
                    text = "$otherLabel says ${other.percent}%"
                    textSize = 11.5f; typeface = medium; setTextColor(Palette.amberInk)
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.END
                // Count down from the reading's time, not from now: an old reading means less left.
                val chargeMs = if (last?.charging == true) androidEstimate?.chargeMs else null
                val (value, unit) = when {
                    projection != null && last != null -> BatteryMath.timeLeftLabel(
                        BatteryMath.timeLeftNow(projection.hoursRemaining, last.timeMs, System.currentTimeMillis()))
                    chargeMs != null -> BatteryMath.timeLeftLabel(chargeMs / 3_600_000.0).let { (v, u) -> v to u.replace("left", "to full") }
                    last?.charging == true && last.percent == 100 -> "Full" to "on charger"
                    // No live estimate: say why instead of a bare dash.
                    last == null -> "—" to "waiting"
                    !fresh -> "—" to "no recent reading"
                    last.charging == true -> "—" to "charging"
                    // A full wearable may still be in its case; don't count down yet.
                    last.percent == 100 && last.source == SamsungWidgetSource.SOURCE -> "—" to "full"
                    historyRate != null -> BatteryMath.timeLeftLabel(
                        BatteryMath.timeLeftNow(last.percent / historyRate, last.timeMs, System.currentTimeMillis()))
                        .let { (v, u) -> v to "$u (est.)" }
                    else -> "—" to "calibrating"
                }
                addView(TextView(this@MainActivity).apply {
                    text = value
                    textSize = 28f; typeface = medium; setTextColor(ink)
                })
                addView(TextView(this@MainActivity).apply {
                    text = unit
                    textSize = 11f; setTextColor(Palette.quiet)
                })
                if (projection != null || chargeMs != null || unit.endsWith("(est.)")) addView(TextView(this@MainActivity).apply {
                    text = if (chargeMs != null && projection == null) "Android's estimate" else "Battery Lab's estimate"
                    textSize = 9.5f; setTextColor(Palette.quiet)
                })
            })
        }
    }

    private fun weekStart(timeMs: Long): Long = java.util.Calendar.getInstance().run {
        timeInMillis = timeMs
        set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
        set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        while (get(java.util.Calendar.DAY_OF_WEEK) != firstDayOfWeek) add(java.util.Calendar.DAY_OF_MONTH, -1)
        timeInMillis
    }

    private fun renderWidgetSection(l: Loaded) {
        val connected = l.widgetConnected
        // The Unrestricted warning lives at the top of the page (see render): without the exemption,
        // Adaptive Battery demoted the app to RARE in the soak test and the job stopped for hours.
        section("Widget source", "Samsung Battery widget", "Reads the percentages Samsung's widget already shows, " +
            "about every ${PollScheduler.intervalLabel(l.interval)} and whenever you open Battery Lab. No Bluetooth, no extra wakeups.",
            tag = if (connected) "Connected" else "Off").apply {
            if (!connected) {
                addView(label("Not connected. Android will ask you to allow Battery Lab to use the widget.", 13f, quiet))
                button("Connect Samsung's Battery widget") { connectWidget() }
                return@apply
            }
            val snap = l.widget
            if (snap == null || snap.slots.isEmpty()) {
                addView(label("Connected, but no battery values were readable yet. Tap Read widget now in a few seconds.", 13f, quiet))
            } else {
                val phone = l.phone
                addView(label("Widget read ${BatteryStore.format(snap.timeMs)}. Tap a device to label it once.", 13f, quiet))
                for (slot in snap.slots) addView(slotRow(slot, phone, l.slotLabels[slot]))
                if (snap.slots.any { l.slotLabels[it] == null })
                    addView(label("Unlabeled devices are not recorded. Compare with your home-screen widget to label them.", 12f, quiet))
            }
            button("Read widget now") { refreshWidget(); render(force = true) }
            button("Disconnect Samsung's Battery widget") {
                confirm("Disconnect Samsung's Battery widget?", "Ring and Watch readings stop until you connect it again. Your history stays.",
                    "Disconnect", "Cancel") {
                    SamsungWidgetSource.disconnect(this@MainActivity)
                    widgetSnapshot = null
                    render()
                }
            }
        }
    }

    private fun slotRow(slot: WidgetSlot, phone: Reading?, slotLabel: String?): View {
        val labelName = when (slotLabel) {
            SamsungWidgetSource.LABEL_RING -> "Galaxy Ring"
            SamsungWidgetSource.LABEL_WATCH -> "Galaxy Watch"
            SamsungWidgetSource.LABEL_PHONE -> "This phone (kept for comparison)"
            SamsungWidgetSource.LABEL_OTHER -> "Other device (ignored)"
            else -> "Unlabeled — tap to label"
        }
        val hint = if (phone != null && kotlin.math.abs(phone.percent - slot.percent) <= 1)
            " · matches this phone's ${phone.percent}%" else ""
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            addView(ImageView(this@MainActivity).apply {
                setImageBitmap(slot.icon)
                background = GradientDrawable().apply { setColor(Color.rgb(233, 238, 245)); cornerRadius = dp(8).toFloat() }
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) })
            addView(label("${slot.percent}%${if (slot.chargingIcon) " ⚡" else ""}  ·  $labelName$hint", 14f, ink))
            setOnClickListener { chooseLabel(slot) }
        }
    }

    private fun chooseLabel(slot: WidgetSlot) {
        val fingerprint = slot.fingerprint ?: run { toast("This slot has no icon to remember"); return }
        val labels = listOf(SamsungWidgetSource.LABEL_RING, SamsungWidgetSource.LABEL_WATCH,
            SamsungWidgetSource.LABEL_PHONE, SamsungWidgetSource.LABEL_OTHER)
        val names = arrayOf("Galaxy Ring", "Galaxy Watch", "This phone", "Other device / ignore")
        AlertDialog.Builder(this).setTitle("Which device shows ${slot.percent}% in Samsung's widget?")
            .setItems(names) { _, which ->
                val app = applicationContext
                val snapshot = widgetSnapshot
                val label = labels[which]
                val store = store
                Background.io.execute {
                    try {
                        SamsungWidgetSource.setLabel(app, fingerprint, label)
                        if (snapshot != null) SamsungWidgetSource.record(app, store, snapshot, "manual")
                    } catch (e: Exception) {
                        saveProbe(store, SamsungWidgetSource.SOURCE, "Widget label save failed: ${e.javaClass.simpleName}")
                    }
                }
                render()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun connectWidget() {
        val info = SamsungWidgetSource.providerInfo(this)
            ?: run { toast("Samsung's Battery widget was not found on this phone"); return }
        val id = SamsungWidgetSource.host(this).allocateAppWidgetId()
        if (AppWidgetManager.getInstance(this).bindAppWidgetIdIfAllowed(id, info.profile, info.provider, null)) {
            widgetBound(id)
            return
        }
        pendingWidgetId = id
        val opened = launchSafely(WIDGET_BIND_UNAVAILABLE) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, info.profile), BIND_WIDGET)
        }
        if (!opened) {
            // No permission screen will answer, so free the slot instead of leaving it waiting.
            pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
            SamsungWidgetSource.host(this).deleteAppWidgetId(id)
        }
    }

    private fun widgetBound(id: Int) {
        SamsungWidgetSource.onBound(this, id)
        val configure = AppWidgetManager.getInstance(this).getAppWidgetInfo(id)?.configure
        if (configure != null) {
            try {
                SamsungWidgetSource.host(this).startAppWidgetConfigureActivityForResult(this, id, 0, CONFIGURE_WIDGET, null)
                return
            } catch (e: Exception) {
                queueProbe(SamsungWidgetSource.SOURCE, "Widget settings screen unavailable: ${e.javaClass.simpleName}")
            }
        }
        afterWidgetReady()
    }

    /**
     * Samsung renders asynchronously after binding/resizing; read shortly afterwards and report
     * what the widget actually shows, not just that binding finished.
     */
    private fun afterWidgetReady(settingsCancelled: Boolean = false) {
        if (settingsCancelled) queueProbe(SamsungWidgetSource.SOURCE, "Widget settings screen cancelled")
        toast(if (settingsCancelled) "Widget settings cancelled. Checking whether the widget still shows readings…"
              else "Checking the Samsung Battery widget…")
        render()
        body.postDelayed({
            if (isDestroyed) return@postDelayed
            refreshWidget()
            val slots = widgetSnapshot?.slots?.size ?: 0
            toast(when {
                slots > 0 -> "Samsung Battery widget connected ($slots ${if (slots == 1) "device" else "devices"} visible)"
                else -> "Widget added, but it shows no readings yet. If that stays, open Show lab tools, " +
                    "tap Disconnect widget source, then connect it again."
            })
            render()
        }, 1500)
    }

    private fun hasRingPermission() = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** Returns true while Android is handling the request for this action. */
    private fun requestRingPermission(action: RingAction): Boolean {
        if (hasRingPermission()) return false
        if (pendingRingAction == null) {
            pendingRingAction = action
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQUEST_BLUETOOTH)
        }
        return true
    }

    private fun setRingMonitoring(enable: Boolean) {
        if (enable && requestRingPermission(RingAction.ENABLE_MONITORING)) return
        val app = applicationContext
        Background.io.execute {
            // A pending start owns the monitoring setting until it starts or is undone.
            val changed = try {
                synchronized(PollScheduler.experimentLock) {
                    if (startPendingNow()) false else {
                        val mode = store.activeExperiment()?.mode
                        (!pendingAfterRetiringExpired(app) && ExperimentEndpoint.monitoringSwitchAllowed(mode)).also { allowed ->
                            if (allowed) PollScheduler.setRingEnabled(app, enable)
                        }
                    }
                }
            } catch (e: Exception) {
                reportTestReadFailure(e)
                return@execute
            }
            Background.onMain {
                if (isDestroyed || isFinishing) return@onMain
                if (changed) render()
                else toast("Finish the current test, or wait for one to start, before changing Ring monitoring")
            }
        }
    }

    private fun chooseRing() {
        if (requestRingPermission(RingAction.CHOOSE)) return
        val devices = RingReader.pairedDevices(this)
        if (devices.isEmpty()) {
            toast("No paired Bluetooth devices visible. Pair your Ring in Galaxy Wearable first.")
            return
        }
        // Every bonded device is listed (a renamed Ring must stay choosable), but likely Rings come
        // first and the rest are marked, so a headset or car is harder to pick by mistake.
        val ringFirst = try {
            devices.map { it.name to it.address }.sortedBy { (name, _) -> if (RingReader.looksLikeRing(name)) 0 else 1 }
        } catch (_: SecurityException) {
            toast(NEARBY_DEVICES_REQUIRED)
            return
        }
        val names = ringFirst.map { (name, address) ->
            "${name ?: "Unnamed"}  ($address)" + if (RingReader.looksLikeRing(name)) "" else "  · not a Ring?"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Choose your already-paired Galaxy Ring")
            .setItems(names) { _, which ->
                val app = applicationContext
                val address = ringFirst[which].second
                Background.io.execute {
                    val changed = try {
                        synchronized(PollScheduler.experimentLock) {
                            // Also refused while a start is pending, so one test never mixes two Rings.
                            if (startPendingNow()) false else {
                                val active = store.activeExperiment()
                                if (pendingAfterRetiringExpired(app) || active != null) false else {
                                    PollScheduler.setRingEnabled(app, false)
                                    PollScheduler.prefs(app).edit().putString(PollScheduler.RING_ADDRESS, address).apply()
                                    true
                                }
                            }
                        }
                    } catch (e: Exception) {
                        reportTestReadFailure(e)
                        return@execute
                    }
                    Background.onMain {
                        if (isDestroyed || isFinishing) return@onMain
                        if (changed) render()
                        else toast("Finish the current test, or wait for one to start, before changing Ring")
                    }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    /** [failed] runs when no reading reaches [ready]: no Ring chosen, busy, BLE error, or the screen closed. */
    private fun readRing(failed: () -> Unit = {}, ready: (Reading) -> Unit) {
        val address = PollScheduler.ringAddress(this)
        if (address == null) { toast("Choose your paired Ring first"); failed(); return }
        if (!hasRingPermission()) { toast(NEARBY_DEVICES_REQUIRED); failed(); return }
        if (reader != null) { toast("A Ring reading is already in progress"); failed(); return }
        toast("Requesting Ring battery percentage…")
        reader = RingReader(applicationContext, address, "manual") { reading, error ->
            reader = null
            // Leaving the screen cancels the read: keep a reading if one arrived, but don't toast,
            // log "Cancelled" as a Bluetooth failure, or render a destroyed page.
            // A rotation also destroys the page, so [failed] still runs to undo any setup.
            if (isDestroyed || isFinishing) { reading?.let { appendReading(it) }; failed(); return@RingReader }
            if (reading != null) {
                // [ready] runs only once the reading is saved, so a failed save never counts as a start.
                appendReading(reading) { saved ->
                    if (isDestroyed || isFinishing) { failed(); return@appendReading }
                    if (saved) { ready(reading); toast("Ring: ${reading.percent}%") }
                    else { toast("Couldn't save the Ring reading. Try again."); failed() }
                    render()
                }
            } else {
                queueProbe(BatteryStore.RING_ID, error ?: "Unknown BLE error")
                toast("Couldn't read the Ring over Bluetooth (${error ?: "unknown"}). You can enter the % yourself.")
                failed()
                render()
            }
        }.also { it.start() }
    }

    private fun manualReading() {
        val edit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Battery percentage (0–100)"
            setSingleLine(true)
        }
        val dialog = AlertDialog.Builder(this).setTitle("Enter Samsung widget Ring reading")
            .setView(edit).setPositiveButton("Save", null).setNegativeButton("Cancel", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pct = edit.text.toString().toIntOrNull()
            if (pct == null || pct !in 0..100) { edit.error = "Enter 0–100"; return@setOnClickListener }
            dialog.dismiss()
            val app = applicationContext
            appendReading(Reading(PollScheduler.ringDeviceId(app), System.currentTimeMillis(), pct, null, "manual_widget",
                detail = ReadingDetail.clock(app, "manual"))) { saved ->
                if (isDestroyed) return@appendReading
                if (!saved) toast("Couldn't save that reading. Try again.")
                render()
            }
        }
    }

    /** Saves off the main thread; [done] then runs on the main thread with whether the save worked. */
    private fun appendReading(reading: Reading, done: (Boolean) -> Unit = {}) {
        val store = store
        Background.io.execute {
            val saved = try { store.append(reading); true } catch (e: Exception) {
                android.util.Log.w("BatteryLabMain", "Reading save failed: ${e.javaClass.simpleName}")
                false
            }
            Background.onMain { done(saved) }
        }
    }

    private fun queueProbe(source: String, message: String) {
        val store = store
        Background.io.execute { saveProbe(store, source, message) }
    }

    /**
     * Prefers sources that do not wake the Ring: what the Samsung widget shows now, then a recent
     * manual entry, then BLE, which only the monitoring arm may use.
     */
    private fun freshRingReading(mode: String, failed: () -> Unit = {}, current: () -> Boolean = { true },
                                 currentForLookup: () -> Boolean = { true },
                                 next: (Reading) -> Unit) {
        refreshWidget()
        val app = applicationContext
        val snapshot = widgetSnapshot
        val store = store
        // The widget save and any pending manual entry are already ahead of this lookup.
        Background.io.execute {
            if (!currentForLookup()) return@execute
            val choice = try {
                val widgetRing = snapshot?.slots?.firstOrNull {
                    SamsungWidgetSource.labelFor(app, it.fingerprint) == SamsungWidgetSource.LABEL_RING
                }?.percent
                ExperimentEndpoint.choose(mode, widgetRing, store.latest(PollScheduler.ringDeviceId(app)),
                    System.currentTimeMillis(), PollScheduler.ringAddress(app) != null)
            } catch (e: Exception) {
                android.util.Log.w("BatteryLabMain", "Ring endpoint lookup failed: ${e.javaClass.simpleName}")
                ExperimentEndpoint.Choice.Refuse("Couldn't read the stored Ring history. Try again in a moment.")
            }
            Background.onMain {
                if (isDestroyed || isFinishing) { failed(); return@onMain }
                when (choice) {
                    is ExperimentEndpoint.Choice.Use -> next(choice.reading)
                    // A start a newer one replaced must not wake the Ring.
                    ExperimentEndpoint.Choice.ReadBle -> if (current()) readRing(failed, next) else failed()
                    is ExperimentEndpoint.Choice.Refuse -> { showRefusal(choice); failed() }
                }
            }
        }
    }

    /** The refusal names a way out; when that way is a manual Ring reading, offer it as a button. */
    private fun showRefusal(choice: ExperimentEndpoint.Choice.Refuse) {
        if (!choice.canEnterManually) { toast(choice.reason); return }
        AlertDialog.Builder(this).setTitle("No Ring reading yet").setMessage(choice.reason)
            .setPositiveButton("Enter Ring %") { _, _ -> manualReading() }
            .setNegativeButton("Not now", null).show()
    }

    private fun startTest(mode: String) {
        val app = applicationContext
        if (mode == "monitoring" && PollScheduler.ringAddress(app) != null &&
            requestRingPermission(RingAction.START_MONITORED_TEST)) return
        Background.io.execute {
            if (isDestroyed || isFinishing) return@execute
            val now = android.os.SystemClock.elapsedRealtime()
            val attempt = synchronized(PollScheduler.experimentLock) { maxOf(now, testStartingSinceMs + 1) }
            val current = { synchronized(PollScheduler.experimentLock) { testStartingSinceMs == attempt } }
            val refusal = try {
                synchronized(PollScheduler.experimentLock) {
                    when {
                        store.activeExperiment() != null -> "Finish current test first"
                        ExperimentEndpoint.startPending(testStartingSinceMs, now) -> "A test is already starting"
                        mode == "monitoring" && PollScheduler.ringAddress(app) == null ->
                            "A monitored test reads the Ring over Bluetooth. Choose your paired Ring first."
                        else -> {
                            // A replacement inherits the original monitoring setting.
                            testStartingWasMonitoring = ExperimentEndpoint.monitoringBeforeStart(testStartingSinceMs,
                                testStartingWasMonitoring, PollScheduler.ringEnabled(app))
                            testStartingSinceMs = attempt
                            PollScheduler.setRingEnabled(app, false)
                            null
                        }
                    }
                }
            } catch (e: Exception) {
                cancelTestStart(attempt)
                "Couldn't start the test. Try again in a moment."
            }
            Background.onMain {
                if (refusal != null) {
                    if (!isDestroyed && !isFinishing) toast(refusal)
                } else continueTestStart(mode, attempt, current)
            }
        }
    }

    /** Called on the worker. Only the attempt that owns the token can undo its setup. */
    private fun cancelTestStart(attempt: Long) {
        synchronized(PollScheduler.experimentLock) {
            if (testStartingSinceMs == attempt) {
                testStartingSinceMs = 0L
                PollScheduler.setRingEnabled(applicationContext, testStartingWasMonitoring)
            }
        }
    }

    private fun continueTestStart(mode: String, attempt: Long, currentForLookup: () -> Boolean) {
        val failed = { Background.io.execute { cancelTestStart(attempt) } }
        if (isDestroyed || isFinishing) { failed(); return }
        if (testStartingSinceMs != attempt) return
        val app = applicationContext
        freshRingReading(mode, failed = failed, current = { testStartingSinceMs == attempt },
            currentForLookup = currentForLookup) { reading ->
            Background.io.execute {
                val message = try {
                    synchronized(PollScheduler.experimentLock) {
                        when {
                            testStartingSinceMs != attempt -> "This start took too long and a newer one replaced it"
                            // A restore may have brought in a running test during the endpoint read.
                            store.activeExperiment() != null -> {
                                cancelTestStart(attempt)
                                "Another test is already running, so this one didn't start"
                            }
                            else -> {
                                store.startExperiment(reading.device, mode, reading)
                                testStartingSinceMs = 0L
                                PollScheduler.setRingBeforeTest(app, testStartingWasMonitoring)
                                PollScheduler.setRingEnabled(app, mode == "monitoring")
                                "${modeName(mode)} test started at ${reading.percent}%"
                            }
                        }
                    }
                } catch (e: Exception) {
                    cancelTestStart(attempt)
                    "Couldn't start the test. Try again in a moment."
                }
                showExperimentResult(message)
            }
        }
    }

    private fun finishTest(id: Long, done: () -> Unit) {
        Background.io.execute {
            val experiment = try { store.activeExperiment()?.takeIf { it.id == id } } catch (e: Exception) {
                showExperimentResult("Couldn't read the stored test. Try again in a moment.", done)
                return@execute
            }
            Background.onMain {
                if (isDestroyed || isFinishing) return@onMain
                if (experiment == null) { done(); render() } else finishTest(experiment, done)
            }
        }
    }

    private fun finishTest(experiment: Experiment, done: () -> Unit) {
        if (PollScheduler.ringDeviceId(this) != experiment.device) {
            toast("Original Ring no longer selected")
            done()
            return
        }
        // Monitoring stays as it was until the final reading has been saved.
        if (ExperimentEndpoint.pastCap(experiment.startMs, System.currentTimeMillis())) { setAsideOverdue(experiment, done); return }
        val app = applicationContext
        freshRingReading(experiment.mode, failed = done) { reading ->
            // The reading may arrive late: check again, and finish only the test that asked for it.
            if (ExperimentEndpoint.pastCap(experiment.startMs, System.currentTimeMillis())) {
                setAsideOverdue(experiment, done)
                return@freshRingReading
            }
            Background.io.execute {
                val message = try {
                    val finished = synchronized(PollScheduler.experimentLock) {
                        store.finishExperiment(experiment.id, reading).also { done ->
                            if (done) { PollScheduler.setRingEnabled(app, false); PollScheduler.setRingBeforeTest(app, null) }
                        }
                    }
                    if (finished) "Test finished" else "That test is no longer running; nothing saved"
                } catch (e: Exception) { "Couldn't finish the test. Try again in a moment." }
                showExperimentResult(message, done)
            }
        }
    }

    private fun setAsideOverdue(experiment: Experiment, done: () -> Unit) =
        abandon(experiment.id, overdue = experiment, done = done)

    /** Ends the requested test without a result and restores the previous monitoring setting. */
    private fun abandon(id: Long, overdue: Experiment? = null, done: () -> Unit = {}) {
        val app = applicationContext
        val maxHours = ExperimentEndpoint.MAX_RUN_MS / 3_600_000L
        Background.io.execute {
            val message = try {
                synchronized(PollScheduler.experimentLock) {
                    val experiment = overdue ?: store.activeExperiment()?.takeIf { it.id == id }
                    val reason = if (overdue == null) "Abandoned by hand" else "Ran past $maxHours hours before Finish"
                    when {
                        experiment == null -> null // The background job already set it aside.
                        !store.abandonExperiment(experiment.id, reason) -> "That test is no longer running"
                        else -> {
                            PollScheduler.setRingEnabled(app, ExperimentEndpoint.monitoringAfterAbandon(experiment.mode,
                                PollScheduler.ringEnabled(app), PollScheduler.ringBeforeTest(app), byUser = true))
                            PollScheduler.setRingBeforeTest(app, null)
                            if (overdue == null) "Test abandoned; it won't count"
                            else "This test ran past $maxHours hours, so it was set aside without a result"
                        }
                    }
                }
            } catch (e: Exception) { "Couldn't set aside the test. Try again in a moment." }
            showExperimentResult(message, done)
        }
    }

    private fun showExperimentResult(message: String?, done: () -> Unit = {}) {
        Background.onMain {
            if (isDestroyed || isFinishing) return@onMain
            done()
            if (message != null) toast(message)
            render()
        }
    }

    private fun reportTestReadFailure(error: Exception) {
        android.util.Log.w(TAG, "Test read failed: ${error.javaClass.simpleName}")
        Background.onMain {
            if (!isDestroyed && !isFinishing) toast("Couldn't read the stored test. Try again in a moment.")
        }
    }

    private fun confirm(title: String, message: String, action: String, cancel: String, confirmed: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton(action) { _, _ -> confirmed() }.setNegativeButton(cancel, null).show()
    }

    private fun export() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/csv"
            putExtra(Intent.EXTRA_TITLE, "battery-lab-${java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(java.util.Date())}.csv")
        }
        launchSafely(FILE_PICKER_UNAVAILABLE) { startActivityForResult(intent, EXPORT_CSV) }
    }

    @Deprecated("Legacy result API used to avoid extra runtime dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == BIND_WIDGET) {
            val id = pendingWidgetId
            pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
            if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
            if (resultCode == RESULT_OK) widgetBound(id)
            else {
                SamsungWidgetSource.host(this).deleteAppWidgetId(id)
                toast("Widget access was not allowed")
            }
            return
        }
        if (requestCode == CONFIGURE_WIDGET) {
            afterWidgetReady(settingsCancelled = resultCode != RESULT_OK)
            return
        }
        if (requestCode == PICK_BACKUP && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val app = applicationContext
            try {
                DriveBackup.enableFolder(this, uri)
            } catch (e: Exception) {
                queueProbe("backup", "Backup folder selection failed: ${e.javaClass.simpleName}")
                toast("Couldn't use that folder. Pick it again, or choose another one.")
                return
            }
            Background.io.execute {
                // Same guard as "Back up now": an error here would otherwise stop the app.
                val ok = try { DriveBackup.maybeBackup(app, store, force = true) } catch (e: Exception) {
                    saveProbe(store, "backup", "Backup failed: ${e.javaClass.simpleName}")
                    false
                }
                Background.onMain {
                    if (isDestroyed) return@onMain
                    toast(if (ok) "Backup on: first copy saved" else "Backup on; first save failed")
                    render()
                }
            }
            render()
            return
        }
        if (requestCode == RESTORE_CSV && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val app = applicationContext
            toast("Restoring\u2026")
            // The download runs on its own thread so a slow provider never delays reading saves on
            // Background.io; only the local import runs there, and the copy is deleted afterward.
            Thread({
                val message = try {
                    val result = withLocalRestoreFile(app.cacheDir, open = {
                        app.contentResolver.openInputStream(uri) ?: error("the file couldn't be opened")
                    }) { copy ->
                        try {
                            Background.io.submit(java.util.concurrent.Callable {
                                copy.inputStream().use { BackupStreams.readMaybeGzip(it, store::importCsv) }
                                    .also { PollScheduler.afterImport(app, store); CloudBackupAgent.releaseHold(app, store) }
                            }).get()
                        } catch (e: java.util.concurrent.ExecutionException) {
                            throw (e.cause as? Exception) ?: e
                        }
                    }
                    result.summary()
                } catch (e: Exception) { restoreFailureMessage(e) }
                Background.onMain { if (!isDestroyed) { toast(message); render() } }
            }, "restore-copy").start()
            return
        }
        if (requestCode == EXPORT_CSV && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val app = applicationContext
            // Like restore: only the local database read runs on Background.io; the copy to the
            // provider runs on its own thread, so a slow provider never delays saves.
            Thread({
                val error = try {
                    exportViaLocalFile(app.cacheDir, write = { file ->
                        try {
                            Background.io.submit(java.util.concurrent.Callable { file.bufferedWriter().use(store::exportCsv) }).get()
                        } catch (e: java.util.concurrent.ExecutionException) {
                            throw (e.cause as? Exception) ?: e
                        }
                    }, open = {
                        openTruncating { app.contentResolver.openOutputStream(uri, it) } ?: error("the app that holds the file didn't open it")
                    })
                    null
                } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                Background.onMain { if (!isDestroyed) toast(if (error == null) "CSV exported" else "CSV export failed: $error") }
            }, "export-copy").start()
        }
    }

    private fun f(number: Double): String = String.format(Locale.US, "%.2f", number)

    private fun openAppInfo() {
        launchSafely {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BLUETOOTH) return
        val action = pendingRingAction
        pendingRingAction = null
        if (action == null || grantResults.isEmpty() || isDestroyed || isFinishing) return
        if (grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            val permission = permissions.firstOrNull()
            if (permission != null && !shouldShowRequestPermissionRationale(permission)) {
                AlertDialog.Builder(this)
                    .setMessage("Nearby devices is turned off for Battery Lab. Turn it on in App info → Permissions.")
                    .setPositiveButton("Open App info") { _, _ -> openAppInfo() }
                    .setNegativeButton("Not now", null)
                    .show()
            } else toast(NEARBY_DEVICES_REQUIRED)
            return
        }
        when (action) {
            RingAction.CHOOSE -> chooseRing()
            RingAction.ENABLE_MONITORING -> setRingMonitoring(true)
            RingAction.START_MONITORED_TEST -> startTest("monitoring")
        }
    }

    override fun onDestroy() {
        ++renderGeneration
        reader?.cancel()
        super.onDestroy()
    }
}

/**
 * The 48-hour graph. Shows one metric at a time (percent, voltage, current, power or
 * temperature) and can be scrubbed: drag a finger across it and [onScrub] gets a readout of the
 * nearest reading on each line. Home creates a new graph for each history snapshot and time window.
 */
class BatteryGraph(context: android.content.Context, private val series: List<List<Reading>>,
                   private val colors: List<Int>, private val names: List<String> = emptyList(),
                   /** Raw current-counter units per mA, when verified; current and power need it. */
                   private val unitsPerMa: Double? = null) : View(context) {
    enum class Metric(val label: String) {
        PERCENT("Charge"), VOLTAGE("Voltage"), CURRENT("Current"), POWER("Power"), TEMP("Temp")
    }

    companion object {
        /** The unit of the numbers on the axis; null where each number already carries it. */
        fun unit(metric: Metric) = when (metric) {
            Metric.PERCENT -> null
            Metric.VOLTAGE -> "mV"
            Metric.CURRENT -> "mA"
            Metric.POWER -> "W"
            Metric.TEMP -> "\u00b0C"
        }
    }

    var metric = Metric.PERCENT
        set(value) {
            if (field == value) return
            field = value
            updateDescription()
            if (plot != null) plot = buildPlot()
            invalidate()
        }
    var onScrub: ((String?) -> Unit)? = null
    private var cursorMs: Long? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scrubTimeFormat = java.text.SimpleDateFormat("EEE h:mm a", Locale.getDefault())
    private val end = System.currentTimeMillis()
    private val start = end - 48L * 3_600_000L
    private val d = resources.displayMetrics.density
    private val left get() = 34f * d
    private val right get() = width - 6f * d
    private val top get() = 8f * d
    private val bottom get() = height.toFloat() - 22f * d

    private data class Line(val path: Path, val lastX: Float, val lastY: Float)
    private data class Tick(val y: Float, val label: String)
    private data class Plot(val lo: Double, val hi: Double, val lines: List<Line?>, val ticks: List<Tick>)
    private var plot: Plot? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        updateDescription()
    }

    private fun updateDescription() {
        val name = if (metric == Metric.TEMP) "temperature" else metric.label.lowercase(Locale.US)
        contentDescription = "48-hour chart of $name. Drag across it to read each value."
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        plot = if (w > 0 && h > 0) buildPlot() else null
    }

    private fun x(t: Long) = left + (right - left) * (t - start).toFloat() / (end - start)
    private fun y(v: Double, lo: Double, hi: Double) = (bottom - (bottom - top) * ((v - lo) / (hi - lo))).toFloat()

    fun value(r: Reading, m: Metric = metric): Double? = when (m) {
        Metric.PERCENT -> r.percent.toDouble()
        Metric.VOLTAGE -> r.voltageMv?.toDouble()
        Metric.CURRENT -> unitsPerMa?.let { u -> r.detail?.currentNowRaw?.let { it / u } }
        Metric.POWER -> value(r, Metric.CURRENT)?.let { ma -> r.voltageMv?.let { kotlin.math.abs(ma) * it / 1_000_000.0 } }
        Metric.TEMP -> r.tempTenthsC?.let { it / 10.0 }
    }

    fun available(m: Metric) = series.any { s -> s.any { it.timeMs >= start && value(it, m) != null } }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y; scrubbing = false }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dx = kotlin.math.abs(event.x - downX); val dy = kotlin.math.abs(event.y - downY)
                // Only a sideways drag scrubs; an up-or-down swipe is left to the page so it scrolls.
                if (!scrubbing && dx > slop && dx > dy) { scrubbing = true; parent?.requestDisallowInterceptTouchEvent(true) }
                if (scrubbing) scrubTo(event.x)
            }
            android.view.MotionEvent.ACTION_UP -> {
                if (!scrubbing) scrubTo(event.x)    // a tap shows the readout at that spot
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            android.view.MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    private var downX = 0f
    private var downY = 0f
    private var scrubbing = false
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    private fun scrubTo(px: Float) {
        val frac = ((px - left) / (right - left)).coerceIn(0f, 1f)
        val t = start + ((end - start) * frac).toLong()
        cursorMs = t
        onScrub?.invoke(readout(t))
        invalidate()
    }

    private fun readout(t: Long): String {
        val time = scrubTimeFormat.format(java.util.Date(t))
        val lines = series.mapIndexedNotNull { i, data ->
            val r = nearestHistoryReading(data, t) ?: return@mapIndexedNotNull null
            val parts = mutableListOf("${r.percent}%")
            r.voltageMv?.let { parts += "$it mV" }
            value(r, Metric.CURRENT)?.let { parts += CurrentConfidence.format(it) }
            value(r, Metric.POWER)?.let { parts += String.format(Locale.US, "%.2f W", it) }
            r.tempTenthsC?.let { parts += String.format(Locale.US, "%.1f\u00b0C", it / 10.0) }
            r.detail?.transport?.let { parts += it }
            parts += readingSourceLabel(r.source)
            "${names.getOrElse(i) { "Line ${i + 1}" }}: ${parts.joinToString(" \u00b7 ")}"
        }
        return if (lines.isEmpty()) "$time \u00b7 no reading nearby" else "$time\n${lines.joinToString("\n")}"
    }

    private fun buildPlot(): Plot {
        val visible = series.map { data ->
            data.mapNotNull { r ->
                if (r.timeMs in start..end) value(r)?.let { r.timeMs to it } else null
            }
        }
        val all = visible.flatten().map { it.second }
        val (lo, hi) = if (metric == Metric.PERCENT || all.isEmpty()) 0.0 to 100.0 else {
            val mn = all.minOrNull()!!; val mx = all.maxOrNull()!!
            val pad = ((mx - mn) * 0.08).coerceAtLeast(if (metric == Metric.VOLTAGE) 20.0 else 0.5)
            (mn - pad) to (mx + pad)
        }
        fun tick(v: Double) = when (metric) {
            Metric.PERCENT -> "${v.roundToInt()}%"
            Metric.POWER -> String.format(Locale.US, "%.1f", v)
            Metric.TEMP -> String.format(Locale.US, "%.0f\u00b0", v)
            else -> "${v.roundToInt()}"
        }
        val ticks = listOf(lo, (lo + hi) / 2, hi).map { Tick(y(it, lo, hi), tick(it)) }
        val lines = visible.map { pts ->
            if (pts.isEmpty()) return@map null
            val path = Path()
            pts.forEachIndexed { i, (t, v) ->
                if (i == 0 || t - pts[i - 1].first > 8 * 3_600_000L) path.moveTo(x(t), y(v, lo, hi))
                else path.lineTo(x(t), y(v, lo, hi))
            }
            val (lt, lv) = pts.last()
            Line(path, x(lt), y(lv, lo, hi))
        }
        return Plot(lo, hi, lines, ticks)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val (lo, hi, lines, ticks) = plot ?: return
        val h = height.toFloat()
        if (metric == Metric.CURRENT) {
            val bandTop = y(minOf(hi, CurrentConfidence.LOW_MA), lo, hi)
            val bandBottom = y(maxOf(lo, -CurrentConfidence.LOW_MA), lo, hi)
            if (bandTop < bandBottom) {
                paint.style = Paint.Style.FILL; paint.color = Palette.quiet; paint.alpha = 24
                canvas.drawRect(left, bandTop, right, bandBottom, paint)
                if (bandBottom - bandTop >= 12f * d) {
                    paint.color = Palette.quiet; paint.textSize = 8f * d
                    canvas.drawText("under 20 mA: low confidence", left + 3f * d, bandTop + 9f * d, paint)
                }
            }
        }
        paint.textSize = 10f * d
        for ((y, label) in ticks) {
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1f; paint.color = Palette.hairline
            canvas.drawLine(left, y, right, y, paint)
            paint.style = Paint.Style.FILL; paint.color = Palette.quiet
            canvas.drawText(label, 0f, y + 4f * d, paint)
        }
        // The axis numbers have no room for a unit, so it is named once, under the top line.
        unit(metric)?.let {
            paint.textAlign = Paint.Align.RIGHT
            canvas.drawText(it, right - 3f * d, top + 11f * d, paint)
            paint.textAlign = Paint.Align.LEFT
        }
        if (metric == Metric.CURRENT && lo < 0 && hi > 0) {
            paint.style = Paint.Style.STROKE; paint.color = Palette.quiet
            val zero = y(0.0, lo, hi)
            canvas.drawLine(left, zero, right, zero, paint)
        }
        lines.forEachIndexed { index, line ->
            if (line == null) return@forEachIndexed
            paint.color = colors[index % colors.size]
            paint.strokeWidth = 2.5f * d
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            paint.style = Paint.Style.STROKE
            canvas.drawPath(line.path, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawCircle(line.lastX, line.lastY, 5f * d, paint)
            paint.color = colors[index % colors.size]
            canvas.drawCircle(line.lastX, line.lastY, 3.5f * d, paint)
        }
        cursorMs?.let { t ->
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.5f * d; paint.color = Palette.ink
            canvas.drawLine(x(t), top, x(t), bottom, paint)
            paint.style = Paint.Style.FILL
            series.forEachIndexed { i, data ->
                val r = nearestHistoryReading(data, t) ?: return@forEachIndexed
                val v = value(r) ?: return@forEachIndexed
                paint.color = colors[i % colors.size]
                canvas.drawCircle(x(r.timeMs), y(v, lo, hi), 4.5f * d, paint)
            }
        }
        paint.style = Paint.Style.FILL
        paint.color = Palette.quiet
        paint.textSize = 10.5f * d
        canvas.drawText("2 days ago", left, h - 4f * d, paint)
        canvas.drawText("yesterday", (left + right) / 2 - 22f * d, h - 4f * d, paint)
        canvas.drawText("now", right - 20f * d, h - 4f * d, paint)
    }
}

/** Main-card choices that need no Android; pure so they can be tested. */
object DeviceCard {
    const val NO_DATA = "No data yet"
    const val OFFLINE = "Offline"
    const val CHARGING = "Charging"
    const val FULL = "Full"
    const val ON_BATTERY = "On battery"

    /** The newest reading exactly as read, without charging inferred by [BatteryStats.fullHoldAsCharging]. */
    fun shown(history: List<Reading>): Reading? = history.sortedBy { it.timeMs }.lastOrNull()

    fun status(last: Reading?, fresh: Boolean): String = when {
        last == null -> NO_DATA
        !fresh -> OFFLINE
        last.charging == true -> CHARGING
        // Widget shows a full wearable without a bolt whether or not it is still on the charger.
        last.percent == 100 && last.source == SamsungWidgetSource.SOURCE -> FULL
        else -> ON_BATTERY
    }
}
