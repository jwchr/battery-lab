package com.batterylab.personal

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.Reader
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class Reading(
    val device: String,
    val timeMs: Long,
    val percent: Int,
    val charging: Boolean?,
    val source: String,
    val tempTenthsC: Int? = null,
    val voltageMv: Int? = null,
    val remainingUah: Int? = null,
    val detail: ReadingDetail? = null
)

/**
 * Audit fields recorded alongside a reading, kept raw. Null always means unknown or unsupported,
 * never zero. Currents are exactly what Android reports (nominally microamps; the sign
 * convention and real units vary by phone and are worked out by [CapabilityProbe]), the energy
 * counter nominally nanowatt-hours.
 */
data class ReadingDetail(
    val currentNowRaw: Int? = null,
    val currentAvgRaw: Int? = null,
    /** BatteryManager.EXTRA_PLUGGED: 0 unplugged, 1 AC, 2 USB, 4 wireless, 8 dock. */
    val plugged: Int? = null,
    /** BatteryManager.EXTRA_STATUS: the full enum, not just charging yes/no. */
    val status: Int? = null,
    /** BatteryManager.EXTRA_HEALTH: a category, never a capacity number. */
    val health: Int? = null,
    val levelRaw: Int? = null,
    val scale: Int? = null,
    val cycleCount: Int? = null,
    val energyRaw: Long? = null,
    /** SystemClock.elapsedRealtime() at the read: immune to wall-clock changes within one boot. */
    val elapsedMs: Long? = null,
    val bootCount: Int? = null,
    /** What asked for the read: "job", "app", "manual", "plug", "unplug", "plug_settled". */
    val trigger: String? = null,
    /** Android's own estimates at this moment, recorded so they can be scored against what happened. */
    val androidDischargeMs: Long? = null,
    val androidChargeMs: Long? = null,
    /** Whether Android says its time-left estimate is learned from this phone's usage. */
    val androidPersonalized: Boolean? = null,
    /** PowerManager thermal status: 0 none, 1 light, 2 moderate, 3 severe, 4 critical, 5 emergency, 6 shutdown. */
    val thermalStatus: Int? = null,
    // ---- v6: context at the moment of the read ----
    /** "wifi", "cellular", "other" or "none", with "+vpn" when a VPN is up. */
    val transport: String? = null,
    /** Display.STATE_*: 1 off, 2 on, 3 doze (Always-On Display), 4 doze-suspend. */
    val displayState: Int? = null,
    val powerSave: Boolean? = null,
    val deviceIdle: Boolean? = null,
    /** PowerManager.getThermalHeadroom(10 s) × 10; 10 means the throttling threshold is reached. */
    val thermalHeadroomTenths: Int? = null,
    /** What the charger advertised, from the battery broadcast; 0 or null when unplugged. */
    val maxChargingUa: Int? = null,
    val maxChargingUv: Int? = null,
    /** [QualityFlags] bitmask; null means not assessed (rows recorded before v6). */
    val qualityFlags: Int? = null,
    /** Ring Bluetooth signal strength during a direct read. */
    val rssiDbm: Int? = null,
    /** Anything else worth keeping raw: widget arc progress, Ring packet bytes. */
    val rawExtra: String? = null
) {
    companion object {
        /** Just the clock fields, for readings taken on this phone right now. */
        fun clock(context: Context, trigger: String?) =
            ReadingDetail(elapsedMs = android.os.SystemClock.elapsedRealtime(), bootCount = bootCount(context), trigger = trigger)

        fun bootCount(context: Context): Int? = try {
            android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT)
        } catch (e: Exception) { null }
    }
}

data class Experiment(
    val id: Long,
    val device: String,
    val mode: String,
    val startMs: Long,
    val startPct: Int,
    val endMs: Long?,
    val endPct: Int?,
    val abandonedMs: Long? = null
)

/** A note about something that changed: an update, a new charger, a setting. */
data class JournalEntry(
    val id: Long,
    val timeMs: Long,
    /** For detected updates: the last time the old version was seen, so the change is a window. */
    val windowStartMs: Long?,
    val device: String,
    val category: String,
    val title: String,
    val detailsJson: String?,
    val deletedMs: Long? = null
)

/** What one field on one device can do, as last checked. */
data class CapabilityRow(
    val fieldKey: String,
    val deviceKind: String,
    val firmwareBuild: String,
    val status: String,
    val sourceApi: String,
    val units: String,
    val lastValueSample: String?,
    val observedMinStep: String?,
    val notes: String?,
    val checkedTimeMs: Long
)

/** A forecast frozen when it was made, scored later against what actually happened. */
data class Forecast(
    val id: Long,
    val device: String,
    val issuedMs: Long,
    val startPct: Int,
    val labRatePerHour: Double,
    val labHoursToEmpty: Double,
    val androidHoursToEmpty: Double?,
    val androidPersonalized: Boolean?,
    val modelVersion: String,
    val actual2h: Double?,
    val actual4h: Double?,
    val actual8h: Double?,
    val status: String
) {
    fun labPredicted(hours: Double) = startPct - labRatePerHour * hours
    /** Android only gives time to empty; as a straight line from [startPct] it implies this. */
    fun androidPredicted(hours: Double) = androidHoursToEmpty?.takeIf { it > 0 }?.let { startPct - startPct / it * hours }
}

/**
 * The history database. One shared instance per process (see [get]) so the screens, the poll job
 * and the watch receiver never hold competing connections; write-ahead logging lets reads and
 * writes overlap.
 */
class BatteryStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "battery_lab.db", null, 8) {
    init { setWriteAheadLoggingEnabled(true) }

    /** Shared for the life of the process; callers may still call close(), which does nothing. */
    override fun close() = Unit

    /** Nested calls share the outer transaction. Any unsuccessful level rolls back the batch. */
    internal fun <T> writeTransaction(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private val forecastEdits = java.util.concurrent.atomic.AtomicLong()

    internal data class StatsVersion(val readingId: Long, val forecastCount: Long, val forecastEdits: Long,
                                     val journalId: Long, val journalCount: Long, val probeId: Long, val capabilityTime: Long,
                                     val readingCount: Long = 0, val probeCount: Long = 0,
                                     val abandonedCount: Long = 0, val deletedCount: Long = 0)

    /** Read only scalar markers. Forecasts can also change in place when scored. */
    internal fun statsVersion(): StatsVersion {
        val edits = forecastEdits.get()
        return readableDatabase.rawQuery("""
            SELECT (SELECT MAX(id) FROM readings), (SELECT COUNT(*) FROM forecasts),
                   (SELECT MAX(id) FROM context_journal WHERE deleted_ms IS NULL),
                   (SELECT COUNT(*) FROM context_journal WHERE deleted_ms IS NULL),
                   (SELECT MAX(id) FROM probe_events), (SELECT MAX(checked_time_ms) FROM capability_probes),
                   (SELECT COUNT(*) FROM readings), (SELECT COUNT(*) FROM probe_events),
                   (SELECT COUNT(abandoned_ms) FROM experiments), (SELECT COUNT(deleted_ms) FROM context_journal)
        """.trimIndent(), null).use { c ->
            check(c.moveToFirst())
            // Counts as well as newest ids: a delete or prune leaves the newest id unchanged.
            StatsVersion(c.getLong(0), c.getLong(1), edits, c.getLong(2), c.getLong(3), c.getLong(4), c.getLong(5),
                c.getLong(6), c.getLong(7), c.getLong(8), c.getLong(9))
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE readings (
            id INTEGER PRIMARY KEY AUTOINCREMENT, device TEXT NOT NULL,
            time_ms INTEGER NOT NULL, percent INTEGER NOT NULL, charging INTEGER,
            source TEXT NOT NULL, temp_tenths_c INTEGER, voltage_mv INTEGER,
            remaining_uah INTEGER)""")
        addColumns(db, DETAIL_COLUMNS)
        db.execSQL("CREATE INDEX idx_readings_device_time ON readings(device, time_ms)")
        db.execSQL("""CREATE TABLE experiments (
            id INTEGER PRIMARY KEY AUTOINCREMENT, device TEXT NOT NULL,
            mode TEXT NOT NULL, start_ms INTEGER NOT NULL, start_pct INTEGER NOT NULL,
            end_ms INTEGER, end_pct INTEGER)""")
        db.execSQL("""CREATE TABLE probe_events (
            id INTEGER PRIMARY KEY AUTOINCREMENT, time_ms INTEGER NOT NULL,
            device TEXT NOT NULL, message TEXT NOT NULL)""")
        createV6Tables(db)
        createV7Indexes(db)
        addV8Columns(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // v2: one stable Ring history. Readings taken over Bluetooth used "ring:<address>",
            // which split the Ring's timeline and put its address in backups.
            for (table in listOf("readings", "experiments", "probe_events")) {
                db.execSQL("UPDATE $table SET device=? WHERE device LIKE 'ring:%' AND device<>?",
                    arrayOf(RING_ID, RING_ID))
            }
        }
        // v3: audit columns, added empty. Existing rows keep every value and read as unknown.
        if (oldVersion < 3) addColumns(db, V3_COLUMNS)
        // v4: Android's own time-left / time-to-full estimates.
        if (oldVersion < 4) addColumns(db, V4_COLUMNS)
        // v5: Android's thermal status (is the phone being throttled for heat).
        if (oldVersion < 5) addColumns(db, V5_COLUMNS)
        // v6: context per read (network, screen, saver, Doze, headroom, charger limits), data
        // quality flags, Ring signal and raw extras; plus the journal, capability and forecast tables.
        if (oldVersion < 6) {
            addColumns(db, V6_COLUMNS)
            createV6Tables(db)
        }
        if (oldVersion < 7) createV7Indexes(db)
        if (oldVersion < 8) addV8Columns(db)
    }

    private fun addV8Columns(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE experiments ADD COLUMN abandoned_ms INTEGER")
        db.execSQL("ALTER TABLE context_journal ADD COLUMN deleted_ms INTEGER")
    }

    /**
     * v7: indexes only. Each save looks up the device's last reading from the same source, which
     * walked the device's whole history for a rarely used source; and every check scans pending
     * forecasts by status.
     */
    private fun createV7Indexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_readings_device_source_time ON readings(device, source, time_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_forecasts_device_status ON forecasts(device, status)")
    }

    private fun addColumns(db: SQLiteDatabase, columns: List<Pair<String, String>>) {
        for ((name, type) in columns) db.execSQL("ALTER TABLE readings ADD COLUMN $name $type")
    }

    private fun createV6Tables(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS capability_probes (
            field_key TEXT NOT NULL, device_kind TEXT NOT NULL, firmware_build TEXT NOT NULL,
            status TEXT NOT NULL, source_api TEXT NOT NULL, units TEXT NOT NULL,
            last_value_sample TEXT, observed_min_step TEXT, notes TEXT,
            checked_time_ms INTEGER NOT NULL, PRIMARY KEY (field_key, device_kind))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS context_journal (
            id INTEGER PRIMARY KEY AUTOINCREMENT, time_ms INTEGER NOT NULL,
            window_start_ms INTEGER, device TEXT NOT NULL, category TEXT NOT NULL,
            title TEXT NOT NULL, details_json TEXT)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS forecasts (
            id INTEGER PRIMARY KEY AUTOINCREMENT, device TEXT NOT NULL,
            issued_ms INTEGER NOT NULL, start_pct INTEGER NOT NULL,
            lab_rate_pp_per_hr REAL NOT NULL, lab_hours_to_empty REAL NOT NULL,
            android_hours_to_empty REAL, android_personalized INTEGER,
            model_version TEXT NOT NULL, actual_2h_pct REAL, actual_4h_pct REAL,
            actual_8h_pct REAL, status TEXT NOT NULL DEFAULT 'PENDING')""")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_forecasts_device_issued ON forecasts(device, issued_ms)")
    }

    // ---- readings ------------------------------------------------------------------------

    /**
     * Saves a reading. Quality flags are assessed against the previous reading of the same device
     * and source, keeping any flags the caller already set.
     */
    fun append(r: Reading) {
        writeReading(r, onlyIfNew = false)
    }

    /** The widget already looked up the previous reading inside the same write transaction. */
    internal fun append(r: Reading, previous: Reading?) {
        writeReading(r, onlyIfNew = false) { previous }
    }

    /** Saves a watch sample only once, including when restore or another receiver is writing. */
    fun appendIfNew(r: Reading): Boolean = writeReading(r, onlyIfNew = true)

    private fun writeReading(r: Reading, onlyIfNew: Boolean, previous: (() -> Reading?)? = null): Boolean {
        require(r.percent in 0..100)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val insert = !onlyIfNew || !has(r.device, r.source, r.timeMs)
            if (insert) {
                val flags = if (previous == null) QualityFlags.assess(latestFrom(r.device, r.source), r)
                    else QualityFlags.assess(previous(), r)
                val withFlags = r.copy(detail = (r.detail ?: ReadingDetail()).copy(qualityFlags = flags))
                db.insertOrThrow("readings", null, values(withFlags))
            }
            db.setTransactionSuccessful()
            return insert
        } finally { db.endTransaction() }
    }

    private fun values(r: Reading) = ContentValues().apply {
        put("device", r.device); put("time_ms", r.timeMs)
        put("percent", r.percent)
        if (r.charging != null) put("charging", if (r.charging) 1 else 0) else putNull("charging")
        put("source", r.source)
        r.tempTenthsC?.let { put("temp_tenths_c", it) }
        r.voltageMv?.let { put("voltage_mv", it) }
        r.remainingUah?.let { put("remaining_uah", it) }
        r.detail?.let { d ->
            d.currentNowRaw?.let { put("current_now_raw", it) }
            d.currentAvgRaw?.let { put("current_avg_raw", it) }
            d.plugged?.let { put("plugged", it) }
            d.status?.let { put("status", it) }
            d.health?.let { put("health", it) }
            d.levelRaw?.let { put("level_raw", it) }
            d.scale?.let { put("scale", it) }
            d.cycleCount?.let { put("cycle_count", it) }
            d.energyRaw?.let { put("energy_raw", it) }
            d.elapsedMs?.let { put("elapsed_ms", it) }
            d.bootCount?.let { put("boot_count", it) }
            d.trigger?.let { put("read_trigger", it) }
            d.androidDischargeMs?.let { put("android_discharge_ms", it) }
            d.androidChargeMs?.let { put("android_charge_ms", it) }
            d.androidPersonalized?.let { put("android_personalized", if (it) 1 else 0) }
            d.thermalStatus?.let { put("thermal_status", it) }
            d.transport?.let { put("transport", it) }
            d.displayState?.let { put("display_state", it) }
            d.powerSave?.let { put("power_save", if (it) 1 else 0) }
            d.deviceIdle?.let { put("device_idle", if (it) 1 else 0) }
            d.thermalHeadroomTenths?.let { put("thermal_headroom_tenths", it) }
            d.maxChargingUa?.let { put("max_charging_ua", it) }
            d.maxChargingUv?.let { put("max_charging_uv", it) }
            d.qualityFlags?.let { put("quality_flags", it) }
            d.rssiDbm?.let { put("rssi_dbm", it) }
            d.rawExtra?.let { put("raw_extra", it) }
        }
    }

    fun latest(device: String): Reading? = recent(device, 1).lastOrNull()

    internal fun latestFrom(device: String, source: String): Reading? =
        query("device=? AND source=?", arrayOf(device, source), "1").lastOrNull()

    fun recent(device: String, limit: Int = 500): List<Reading> =
        query("device=?", arrayOf(device), limit.coerceIn(1, 10000).toString())

    /** Every reading for [device] since [fromMs], oldest first; for long-range history. */
    fun since(device: String, fromMs: Long): List<Reading> =
        query("device=? AND time_ms>=?", arrayOf(device, fromMs.toString()), null)

    /** Every reading in the inclusive window, in the same order as [since]. */
    fun between(device: String, fromMs: Long, toMs: Long): List<Reading> =
        query("device=? AND time_ms BETWEEN ? AND ?", arrayOf(device, fromMs.toString(), toMs.toString()), null)

    /**
     * The last reading in the window that is not a full-hold candidate (the SQL mirror of
     * [BatteryStats.isFullHoldCandidate]: not 100%, charging, or not from the widget), returned only
     * if it was charging, since only then does a hold after it count as charging.
     */
    internal fun fullHoldAnchor(device: String, fromMs: Long, toMs: Long): Reading? =
        query("device=? AND time_ms BETWEEN ? AND ? AND (percent IS NOT 100 OR charging=1 OR source IS NOT ?)",
            arrayOf(device, fromMs.toString(), toMs.toString(), SamsungWidgetSource.SOURCE), "1")
            .lastOrNull()?.takeIf { it.charging == true }

    /**
     * The one Watch history the screens and forecasts use: Samsung's widget when it has ever
     * reported, else the watch app. Picking whichever id wrote last made the Watch card and its
     * stats flip between two separate histories from one check to the next.
     */
    fun primaryWatchId(): String? {
        val ids = deviceIds().filter { it.startsWith("watch:") }
        return if (SamsungWidgetSource.WATCH_DEVICE in ids) SamsungWidgetSource.WATCH_DEVICE else ids.firstOrNull()
    }

    /** Watch-app readings kept beside the widget's, for the audit's widget-vs-watch comparison. */
    fun companionWatchReadings(fromMs: Long): List<Reading> =
        deviceIds().filter { it.startsWith("watch:") && it != SamsungWidgetSource.WATCH_DEVICE }.flatMap { since(it, fromMs) }

    fun has(device: String, source: String, timeMs: Long): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM readings WHERE device=? AND source=? AND time_ms=? LIMIT 1",
            arrayOf(device, source, timeMs.toString())).use { it.moveToFirst() }

    /**
     * The watch's history from every path it arrives by (Samsung's widget and, once installed,
     * Battery Lab's watch app), merged in time order. A widget reading within 5 minutes of a
     * watch-app reading is dropped, since the watch app measured it directly. Each source's own
     * rows stay separate in the database for the widget-lag scorecard.
     */
    fun mergedWatchReadings(fromMs: Long): List<Reading> {
        val ids = deviceIds().filter { it.startsWith("watch:") }
        return mergeWatch(ids.flatMap { since(it, fromMs) })
    }

    private fun query(where: String, args: Array<String>, limit: String?): List<Reading> {
        val output = mutableListOf<Reading>()
        readableDatabase.query("readings", null, where, args, null, null,
            "time_ms DESC, id DESC", limit).use { c ->
            val columns = ReadingColumns(c)
            while (c.moveToNext()) output.add(readingAt(c, columns))
        }
        return output.reversed()
    }

    private class ReadingColumns(c: Cursor) {
        val device = c.getColumnIndexOrThrow("device")
        val timeMs = c.getColumnIndexOrThrow("time_ms")
        val percent = c.getColumnIndexOrThrow("percent")
        val charging = c.getColumnIndexOrThrow("charging")
        val source = c.getColumnIndexOrThrow("source")
        val tempTenthsC = c.getColumnIndexOrThrow("temp_tenths_c")
        val voltageMv = c.getColumnIndexOrThrow("voltage_mv")
        val remainingUah = c.getColumnIndexOrThrow("remaining_uah")
        val currentNowRaw = c.getColumnIndexOrThrow("current_now_raw")
        val currentAvgRaw = c.getColumnIndexOrThrow("current_avg_raw")
        val plugged = c.getColumnIndexOrThrow("plugged")
        val status = c.getColumnIndexOrThrow("status")
        val health = c.getColumnIndexOrThrow("health")
        val levelRaw = c.getColumnIndexOrThrow("level_raw")
        val scale = c.getColumnIndexOrThrow("scale")
        val cycleCount = c.getColumnIndexOrThrow("cycle_count")
        val energyRaw = c.getColumnIndexOrThrow("energy_raw")
        val elapsedMs = c.getColumnIndexOrThrow("elapsed_ms")
        val bootCount = c.getColumnIndexOrThrow("boot_count")
        val trigger = c.getColumnIndexOrThrow("read_trigger")
        val androidDischargeMs = c.getColumnIndexOrThrow("android_discharge_ms")
        val androidChargeMs = c.getColumnIndexOrThrow("android_charge_ms")
        val androidPersonalized = c.getColumnIndexOrThrow("android_personalized")
        val thermalStatus = c.getColumnIndexOrThrow("thermal_status")
        val transport = c.getColumnIndexOrThrow("transport")
        val displayState = c.getColumnIndexOrThrow("display_state")
        val powerSave = c.getColumnIndexOrThrow("power_save")
        val deviceIdle = c.getColumnIndexOrThrow("device_idle")
        val thermalHeadroomTenths = c.getColumnIndexOrThrow("thermal_headroom_tenths")
        val maxChargingUa = c.getColumnIndexOrThrow("max_charging_ua")
        val maxChargingUv = c.getColumnIndexOrThrow("max_charging_uv")
        val qualityFlags = c.getColumnIndexOrThrow("quality_flags")
        val rssiDbm = c.getColumnIndexOrThrow("rssi_dbm")
        val rawExtra = c.getColumnIndexOrThrow("raw_extra")
    }

    private fun readingAt(c: Cursor, columns: ReadingColumns): Reading {
        fun int(i: Int): Int? = if (c.isNull(i)) null else c.getInt(i)
        fun long(i: Int): Long? = if (c.isNull(i)) null else c.getLong(i)
        fun str(i: Int): String? = if (c.isNull(i)) null else c.getString(i)
        val detail = ReadingDetail(
            currentNowRaw = int(columns.currentNowRaw), currentAvgRaw = int(columns.currentAvgRaw),
            plugged = int(columns.plugged), status = int(columns.status), health = int(columns.health),
            levelRaw = int(columns.levelRaw), scale = int(columns.scale), cycleCount = int(columns.cycleCount),
            energyRaw = long(columns.energyRaw), elapsedMs = long(columns.elapsedMs), bootCount = int(columns.bootCount),
            trigger = str(columns.trigger),
            androidDischargeMs = long(columns.androidDischargeMs), androidChargeMs = long(columns.androidChargeMs),
            androidPersonalized = int(columns.androidPersonalized)?.let { it == 1 },
            thermalStatus = int(columns.thermalStatus),
            transport = str(columns.transport), displayState = int(columns.displayState),
            powerSave = int(columns.powerSave)?.let { it == 1 }, deviceIdle = int(columns.deviceIdle)?.let { it == 1 },
            thermalHeadroomTenths = int(columns.thermalHeadroomTenths),
            maxChargingUa = int(columns.maxChargingUa), maxChargingUv = int(columns.maxChargingUv),
            qualityFlags = int(columns.qualityFlags), rssiDbm = int(columns.rssiDbm), rawExtra = str(columns.rawExtra)
        ).takeIf { it != ReadingDetail() }
        return Reading(c.getString(columns.device),
            c.getLong(columns.timeMs),
            c.getInt(columns.percent),
            // Plugged in counts as on the charger, for old readings too (see PhoneBattery.read).
            int(columns.charging)?.let { it == 1 || (detail?.plugged ?: 0) > 0 },
            c.getString(columns.source),
            int(columns.tempTenthsC), int(columns.voltageMv), BatteryMath.validChargeCounter(int(columns.remainingUah)), detail)
    }

    fun deviceIds(): List<String> {
        val ids = mutableListOf<String>()
        readableDatabase.rawQuery(DEVICE_IDS_SQL, null).use { c ->
            while (c.moveToNext()) ids.add(c.getString(0))
        }
        return ids
    }

    // ---- experiments ---------------------------------------------------------------------

    fun startExperiment(device: String, mode: String, reading: Reading) {
        require(mode in EXPERIMENT_MODES)
        writeTransaction { db ->
            check(activeExperiment() == null) { "Finish the existing experiment first" }
            val usedStarts = queryExperiments(Int.MAX_VALUE, "device=? AND mode=? AND start_ms>=?",
                arrayOf(device, mode, reading.timeMs.toString())).mapTo(HashSet()) { it.startMs }
            val startMs = ExperimentEndpoint.nextFreeStart(reading.timeMs, usedStarts)
            db.insertOrThrow("experiments", null, ContentValues().apply {
                put("device", device); put("mode", mode)
                put("start_ms", startMs); put("start_pct", reading.percent)
            })
        }
    }

    /**
     * Finishes running test [id] with [reading]. False if that test is no longer running (it was
     * abandoned, or another test replaced it), so a late reading can't finish the wrong test.
     */
    fun finishExperiment(id: Long, reading: Reading): Boolean {
        val exp = activeExperiment()?.takeIf { it.id == id } ?: return false
        check(exp.device == reading.device) { "Select the same Ring as when the test began" }
        return writableDatabase.update("experiments", ContentValues().apply {
            put("end_ms", reading.timeMs); put("end_pct", reading.percent)
        }, "id=? AND end_ms IS NULL AND abandoned_ms IS NULL", arrayOf(id.toString())) == 1
    }

    /**
     * Ends running test [id] without a result (for example when the final read failed). False if
     * that test is no longer running. The log line is best effort: a failure there never undoes
     * or blocks the caller's cleanup.
     */
    fun abandonExperiment(id: Long, reason: String): Boolean {
        val changed = markExperimentAbandoned(writableDatabase, id, System.currentTimeMillis())
        if (changed) try { logProbe("experiment", "Test abandoned: $reason") } catch (_: Exception) {}
        return changed
    }

    private fun markExperimentAbandoned(db: SQLiteDatabase, id: Long, timeMs: Long): Boolean =
        db.update("experiments", ContentValues().apply { put("abandoned_ms", timeMs) },
            "id=? AND end_ms IS NULL AND abandoned_ms IS NULL", arrayOf(id.toString())) == 1

    /** The newest running test, however many finished or abandoned ones came after it. */
    fun activeExperiment(): Experiment? = experiments(1, "end_ms IS NULL").firstOrNull()

    fun experiments(limit: Int = 100, where: String? = null): List<Experiment> =
        queryExperiments(limit, if (where == null) "abandoned_ms IS NULL" else "($where) AND abandoned_ms IS NULL")

    /** Every test on [device], newest first. No limit: one taken before the device filter would drop old tests. */
    fun experimentsOn(device: String): List<Experiment> =
        queryExperiments(Int.MAX_VALUE, "device=? AND abandoned_ms IS NULL", arrayOf(device))

    // Backups and restore deduplication also need the rows hidden from normal reads.
    private fun queryExperiments(limit: Int, where: String?, args: Array<String>? = null): List<Experiment> {
        val result = mutableListOf<Experiment>()
        readableDatabase.query("experiments", null, where, args, null, null,
            "start_ms DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                fun nullableLong(name: String): Long? {
                    val i = c.getColumnIndexOrThrow(name)
                    return if (c.isNull(i)) null else c.getLong(i)
                }
                fun nullableInt(name: String): Int? {
                    val i = c.getColumnIndexOrThrow(name)
                    return if (c.isNull(i)) null else c.getInt(i)
                }
                result += Experiment(c.getLong(c.getColumnIndexOrThrow("id")),
                    c.getString(c.getColumnIndexOrThrow("device")),
                    c.getString(c.getColumnIndexOrThrow("mode")),
                    c.getLong(c.getColumnIndexOrThrow("start_ms")),
                    c.getInt(c.getColumnIndexOrThrow("start_pct")),
                    nullableLong("end_ms"), nullableInt("end_pct"), nullableLong("abandoned_ms"))
            }
        }
        return result
    }

    // ---- diagnostics ---------------------------------------------------------------------

    fun logProbe(device: String, message: String) {
        val id = writableDatabase.insert("probe_events", null, ContentValues().apply {
            put("time_ms", System.currentTimeMillis())
            put("device", device)
            put("message", message.take(300))
        })
        // Diagnostics only: keep the newest few thousand rows (readings are never trimmed).
        if (id > 0 && id % 100 == 0L) writableDatabase.delete("probe_events", "id<=?", arrayOf((id - PROBE_KEEP).toString()))
    }

    fun lastProbeEvent(device: String): String? {
        readableDatabase.query("probe_events", arrayOf("time_ms", "message"),
            "device=?", arrayOf(device), null, null, "time_ms DESC", "1").use { c ->
            return if (c.moveToFirst()) "${format(c.getLong(0))}: ${c.getString(1)}" else null
        }
    }

    /** Probe events for [device] since [fromMs], oldest first, as (time, message). */
    fun probeEvents(device: String, fromMs: Long): List<Pair<Long, String>> {
        val out = mutableListOf<Pair<Long, String>>()
        readableDatabase.query("probe_events", arrayOf("time_ms", "message"), "device=? AND time_ms>=?",
            arrayOf(device, fromMs.toString()), null, null, "time_ms ASC", null).use { c ->
            while (c.moveToNext()) out += c.getLong(0) to c.getString(1)
        }
        return out
    }

    // ---- context journal -----------------------------------------------------------------

    fun addJournal(device: String, category: String, title: String, timeMs: Long = System.currentTimeMillis(),
                   windowStartMs: Long? = null, detailsJson: String? = null) {
        writableDatabase.insertOrThrow("context_journal", null, ContentValues().apply {
            put("time_ms", timeMs); windowStartMs?.let { put("window_start_ms", it) }
            put("device", device); put("category", category); put("title", title.take(JOURNAL_TITLE_MAX))
            detailsJson?.let { put("details_json", it.take(2000)) }
        })
    }

    fun journal(limit: Int = 500): List<JournalEntry> = queryJournal(limit, "deleted_ms IS NULL")

    private fun queryJournal(limit: Int, where: String?): List<JournalEntry> {
        val out = mutableListOf<JournalEntry>()
        readableDatabase.query("context_journal", null, where, null, null, null, "time_ms DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                val ws = c.getColumnIndexOrThrow("window_start_ms")
                val dj = c.getColumnIndexOrThrow("details_json")
                val deleted = c.getColumnIndexOrThrow("deleted_ms")
                out += JournalEntry(c.getLong(c.getColumnIndexOrThrow("id")), c.getLong(c.getColumnIndexOrThrow("time_ms")),
                    if (c.isNull(ws)) null else c.getLong(ws), c.getString(c.getColumnIndexOrThrow("device")),
                    c.getString(c.getColumnIndexOrThrow("category")), c.getString(c.getColumnIndexOrThrow("title")),
                    if (c.isNull(dj)) null else c.getString(dj), if (c.isNull(deleted)) null else c.getLong(deleted))
            }
        }
        return out
    }

    fun deleteJournal(id: Long) {
        markJournalDeleted(writableDatabase, id, System.currentTimeMillis())
    }

    private fun markJournalDeleted(db: SQLiteDatabase, id: Long, timeMs: Long) {
        db.update("context_journal", ContentValues().apply { put("deleted_ms", timeMs) },
            "id=? AND deleted_ms IS NULL", arrayOf(id.toString()))
    }

    // ---- capability probes ---------------------------------------------------------------

    fun saveCapabilities(rows: List<CapabilityRow>) {
        writeTransaction { db ->
            for (r in rows) db.insertWithOnConflict("capability_probes", null, ContentValues().apply {
                put("field_key", r.fieldKey); put("device_kind", r.deviceKind); put("firmware_build", r.firmwareBuild)
                put("status", r.status); put("source_api", r.sourceApi); put("units", r.units)
                put("last_value_sample", r.lastValueSample); put("observed_min_step", r.observedMinStep)
                put("notes", r.notes); put("checked_time_ms", r.checkedTimeMs)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun capabilities(): List<CapabilityRow> {
        val out = mutableListOf<CapabilityRow>()
        readableDatabase.query("capability_probes", null, null, null, null, null, "device_kind, field_key", null).use { c ->
            fun s(n: String): String? { val i = c.getColumnIndexOrThrow(n); return if (c.isNull(i)) null else c.getString(i) }
            while (c.moveToNext()) out += CapabilityRow(s("field_key")!!, s("device_kind")!!, s("firmware_build")!!,
                s("status")!!, s("source_api")!!, s("units")!!, s("last_value_sample"), s("observed_min_step"),
                s("notes"), c.getLong(c.getColumnIndexOrThrow("checked_time_ms")))
        }
        return out
    }

    // ---- forecasts -----------------------------------------------------------------------

    fun addForecast(f: Forecast) {
        writableDatabase.insertOrThrow("forecasts", null, ContentValues().apply {
            put("device", f.device); put("issued_ms", f.issuedMs); put("start_pct", f.startPct)
            put("lab_rate_pp_per_hr", f.labRatePerHour); put("lab_hours_to_empty", f.labHoursToEmpty)
            f.androidHoursToEmpty?.let { put("android_hours_to_empty", it) }
            f.androidPersonalized?.let { put("android_personalized", if (it) 1 else 0) }
            put("model_version", f.modelVersion); put("status", f.status)
        })
    }

    fun forecasts(device: String? = null, status: String? = null): List<Forecast> {
        val where = listOfNotNull(device?.let { "device=?" }, status?.let { "status=?" }).joinToString(" AND ").ifEmpty { null }
        val args = listOfNotNull(device, status).toTypedArray().ifEmpty { null }
        val out = mutableListOf<Forecast>()
        readableDatabase.query("forecasts", null, where, args, null, null, "issued_ms ASC", null).use { c ->
            fun d(n: String): Double? { val i = c.getColumnIndexOrThrow(n); return if (c.isNull(i)) null else c.getDouble(i) }
            while (c.moveToNext()) {
                val p = c.getColumnIndexOrThrow("android_personalized")
                out += Forecast(c.getLong(c.getColumnIndexOrThrow("id")), c.getString(c.getColumnIndexOrThrow("device")),
                    c.getLong(c.getColumnIndexOrThrow("issued_ms")), c.getInt(c.getColumnIndexOrThrow("start_pct")),
                    d("lab_rate_pp_per_hr")!!, d("lab_hours_to_empty")!!, d("android_hours_to_empty"),
                    if (c.isNull(p)) null else c.getInt(p) == 1, c.getString(c.getColumnIndexOrThrow("model_version")),
                    d("actual_2h_pct"), d("actual_4h_pct"), d("actual_8h_pct"), c.getString(c.getColumnIndexOrThrow("status")))
            }
        }
        return out
    }

    fun lastForecastMs(device: String): Long? = readableDatabase.rawQuery(
        "SELECT MAX(issued_ms) FROM forecasts WHERE device=?", arrayOf(device)).use { c ->
        if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
    }

    fun updateForecast(id: Long, actual2h: Double?, actual4h: Double?, actual8h: Double?, status: String) {
        val updated = writableDatabase.update("forecasts", ContentValues().apply {
            if (actual2h != null) put("actual_2h_pct", actual2h) else putNull("actual_2h_pct")
            if (actual4h != null) put("actual_4h_pct", actual4h) else putNull("actual_4h_pct")
            if (actual8h != null) put("actual_8h_pct", actual8h) else putNull("actual_8h_pct")
            put("status", status)
        }, "id=?", arrayOf(id.toString()))
        if (updated > 0) forecastEdits.incrementAndGet()
    }

    // ---- export / restore ----------------------------------------------------------------

    /** A fixed append cutoff for an analysis export. No merged UI readings or derived rows. */
    fun rangeExportMaxId(): Long = readableDatabase.rawQuery("SELECT MAX(id) FROM readings", null).use { c ->
        if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
    }

    /** Bounded pages; the cursor is closed before file I/O, and values retain their stored meaning. */
    fun rangeExportReadings(bounds: RangeExport.Bounds, maxId: Long, emit: (Reading) -> Unit) {
        var afterId = Long.MIN_VALUE
        while (true) {
            val page = RangeExport.Page(bounds, maxId, afterId)
            val rows = readableDatabase.rawQuery(page.sql, page.args).use { c ->
                val columns = ReadingColumns(c)
                val id = c.getColumnIndexOrThrow("id")
                val charging = columns.charging
                buildList {
                    while (c.moveToNext()) {
                        add(c.getLong(id) to readingAt(c, columns).copy(
                            charging = if (c.isNull(charging)) null else c.getInt(charging) == 1))
                    }
                }
            }
            for ((id, reading) in rows) { emit(reading); afterId = id }
            if (rows.size < page.size) return
        }
    }

    /** Reading and experiment rows, as [exportCsv] would write them. */
    fun historyRowCount(): Int = readableDatabase.rawQuery(
        "SELECT (SELECT COUNT(*) FROM readings) + (SELECT COUNT(*) FROM experiments)", null).use { it.moveToFirst(); it.getInt(0) }

    fun exportCsv(out: Writer) {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        fun utc(ms: Long) = iso.format(Date(ms))
        out.write(EXPORT_COLUMNS.joinToString(",") + "\n")
        // Audit, context and removal columns follow the original columns.
        val contextBlanks = List(ContextRows.COLUMNS.size) { "" }
        // Paged by row id (the order readings were saved, which is nearly time order). One cursor
        // sorted by time had no index to use, and Android re-runs a cursor's query each time its
        // 2 MB window refills, so a long history was re-sorted dozens of times per export.
        val sql = "SELECT device,time_ms,percent,charging,source,temp_tenths_c,voltage_mv,remaining_uah," +
            DETAIL_COLUMNS.joinToString(",") { it.first } + ",id FROM readings WHERE id>? ORDER BY id LIMIT $EXPORT_PAGE"
        var lastId = -1L
        var pageRows = EXPORT_PAGE
        while (pageRows == EXPORT_PAGE) readableDatabase.rawQuery(sql, arrayOf(lastId.toString())).use { c ->
            pageRows = 0
            while (c.moveToNext()) {
                pageRows++
                lastId = c.getLong(c.columnCount - 1)
                val charging = if (c.isNull(3)) "" else if (c.getInt(3) == 1) "true" else "false"
                val temp = if (c.isNull(5)) "" else (c.getInt(5) / 10.0).toString()
                val volt = if (c.isNull(6)) "" else c.getInt(6).toString()
                val charge = if (c.isNull(7)) "" else c.getInt(7).toString()
                out.write(listOf("reading", csv(c.getString(0)), csv(c.getString(4)),
                    utc(c.getLong(1)), c.getInt(2).toString(), charging, temp, volt, charge,
                    "", "", "").plus(DETAIL_COLUMNS.indices.map { i ->
                        val ix = 8 + i
                        when {
                            c.isNull(ix) -> ""
                            DETAIL_COLUMNS[i].second == "TEXT" -> csv(c.getString(ix))
                            else -> c.getLong(ix).toString()
                        }
                    }).plus(contextBlanks).joinToString(",") + "\n")
            }
        }
        for (e in queryExperiments(Int.MAX_VALUE, null).reversed())
            out.write(ContextRows.line(EXPORT_COLUMNS, ContextRows.experimentFields(e, ::utc)) + "\n")
        for (e in queryJournal(Int.MAX_VALUE, null).reversed())
            out.write(ContextRows.line(EXPORT_COLUMNS, ContextRows.journalFields(e, ::utc)) + "\n")
        for (f in forecasts()) out.write(ContextRows.line(EXPORT_COLUMNS, ContextRows.forecastFields(f, ::utc)) + "\n")
    }

    /**
     * Reads an export made by [exportCsv] (any version, columns matched by name) and inserts the
     * readings, experiments, journal entries and forecasts that aren't already here. A newer
     * backup can finish a running test or carry a removal forward onto an existing row.
     * Returns readings added, experiments added or completed, and counts of skipped rows by reason.
     */
    fun importCsv(input: Reader): CsvImportResult = importCsv(input) {}

    /** [afterChunkCommit] runs between chunks, when no restore transaction is open; tests use it. */
    internal fun importCsv(input: Reader, afterChunkCommit: () -> Unit): CsvImportResult {
        val rows = CsvImportReader(input)
        val now = System.currentTimeMillis()
        var committed = 0
        fun readRecord(header: Boolean = false): String? = try {
            rows.readRecord(header)
        } catch (e: BackupLimitException) {
            throw BackupLimitException("${e.message} This restore imported $committed rows before it stopped.", e)
        }
        val first = readRecord(header = true) ?: return CsvImportResult(0, 0, emptyMap())
        when (RangeExport.classify(first)) {
            RangeExport.FirstRecord.ANALYSIS -> throw IllegalArgumentException(RangeExport.RESTORE_ERROR)
            RangeExport.FirstRecord.INVALID -> throw IllegalArgumentException("Not a Battery Lab export")
            RangeExport.FirstRecord.BACKUP -> Unit
        }
        val head = CsvCodec.parseLine(first)
        val col = head.withIndex().associate { (i, n) -> n to i }
        require("kind" in col && "timestamp_utc" in col && "percentage" in col) { "Not a Battery Lab export" }
        val existing = ReadingImportDedupe()
        val existingExp = HashMap<String, Experiment>()
        val existingJournal = HashMap<String, JournalEntry>()
        val existingForecasts = forecasts().mapTo(HashSet(), ContextRows::forecastKey)
        var added = 0; var addedExp = 0; var otherApplied = 0; var skippedDamaged = 0
        val skipped = mutableMapOf<CsvImportSkip, Int>()
        fun skip(reason: CsvImportSkip, count: Int = 1) {
            if (count > 0) skipped[reason] = (skipped[reason] ?: 0) + count
        }
        // New running tests are added after the import, under the test lock (see below).
        val running = LinkedHashMap<String, ContentValues>()
        val parseTime = CsvCodec.utcParser()
        val db = writableDatabase
        // Called only after acquiring the write lock, so no writer can slip between refresh
        // and insert. AUTOINCREMENT ids also cover backdated readings from other writers.
        fun refreshReadings() {
            db.rawQuery("SELECT id, device, source, time_ms FROM readings WHERE id > ?",
                arrayOf(existing.watermark.toString())).use { c ->
                while (c.moveToNext()) existing.includeCommitted(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))
            }
        }
        fun refreshExperimentAndJournalKeys() {
            // A restarted test can reuse the same reading and key. If a matching mark already
            // exists, applying it again must not hide a different row with the same key.
            for (e in queryExperiments(Int.MAX_VALUE, null)) {
                val key = ExperimentEndpoint.importKey(e)
                if (existingExp[key]?.abandonedMs == null) existingExp[key] = e
            }
            for (e in queryJournal(Int.MAX_VALUE, null)) {
                val key = ContextRows.journalKey(e)
                if (existingJournal[key]?.deletedMs == null) existingJournal[key] = e
            }
        }
        db.beginTransaction()
        try {
            refreshReadings()
            refreshExperimentAndJournalKeys()
            while (true) {
                val line = readRecord() ?: break
                if (line.isBlank()) { skip(CsvImportSkip.BLANK); continue }
                val f = CsvCodec.parseLine(line)
                fun get(name: String): String? = col[name]?.let { f.getOrNull(it) }?.takeIf { it.isNotEmpty() }
                val kind = get("kind")
                if (!CsvCodec.hasAllFields(f, head.size)) {
                    if (kind == "experiment") skippedDamaged++
                    skip(CsvImportSkip.DAMAGED)
                    continue
                }
                val time = get("timestamp_utc")?.let(parseTime)
                if (time == null) { skip(CsvImportSkip.DAMAGED); continue }
                val timestampSkip = csvImportTimestampSkip(time, now)
                if (timestampSkip != null) { skip(timestampSkip); continue }
                // Old exports may carry "ring:<address>"; v2 folded those into one Ring history.
                val device = get("device")?.let { if (it.startsWith("ring:")) RING_ID else it }
                if (device == null) { skip(CsvImportSkip.DAMAGED); continue }
                when (kind) {
                    "journal" -> {
                        val e = ContextRows.journal(::get, parseTime)?.copy(device = device)
                        if (e == null) { skip(CsvImportSkip.DAMAGED); continue }
                        val key = ContextRows.journalKey(e)
                        val known = existingJournal[key]
                        if (known != null) {
                            val mark = ContextRows.markToApply(known.deletedMs, e.deletedMs)
                            if (mark != null) {
                                markJournalDeleted(db, known.id, mark)
                                existingJournal[key] = known.copy(deletedMs = mark)
                                otherApplied++
                            } else skip(CsvImportSkip.EXISTING)
                            continue
                        }
                        val id = db.insertOrThrow("context_journal", null, ContentValues().apply {
                            put("time_ms", e.timeMs); e.windowStartMs?.let { put("window_start_ms", it) }
                            put("device", e.device); put("category", e.category); put("title", e.title)
                            e.detailsJson?.let { put("details_json", it) }
                            e.deletedMs?.let { put("deleted_ms", it) }
                        })
                        existingJournal[key] = e.copy(id = id)
                        otherApplied++
                        continue
                    }
                    "forecast" -> {
                        val f = ContextRows.forecast(::get, parseTime)?.copy(device = device)
                        if (f == null) { skip(CsvImportSkip.DAMAGED); continue }
                        if (!existingForecasts.add(ContextRows.forecastKey(f))) { skip(CsvImportSkip.EXISTING); continue }
                        db.insertOrThrow("forecasts", null, ContentValues().apply {
                            put("device", f.device); put("issued_ms", f.issuedMs); put("start_pct", f.startPct)
                            put("lab_rate_pp_per_hr", f.labRatePerHour); put("lab_hours_to_empty", f.labHoursToEmpty)
                            f.androidHoursToEmpty?.let { put("android_hours_to_empty", it) }
                            f.androidPersonalized?.let { put("android_personalized", if (it) 1 else 0) }
                            put("model_version", f.modelVersion)
                            f.actual2h?.let { put("actual_2h_pct", it) }
                            f.actual4h?.let { put("actual_4h_pct", it) }
                            f.actual8h?.let { put("actual_8h_pct", it) }
                            put("status", f.status)
                        })
                        otherApplied++
                        continue
                    }
                    "reading", "experiment" -> Unit
                    else -> { skip(CsvImportSkip.UNKNOWN_KIND); continue }
                }
                val pct = get("percentage")?.toIntOrNull()?.takeIf { it in 0..100 }
                if (pct == null) { skip(CsvImportSkip.DAMAGED); continue }
                when (kind) {
                    "reading" -> {
                        val source = get("mode_or_source")
                        if (source == null) { skip(CsvImportSkip.DAMAGED); continue }
                        if (!existing.add(device, source, time)) { skip(CsvImportSkip.EXISTING); continue }
                        val v = ContentValues().apply {
                            put("device", device); put("time_ms", time); put("percent", pct); put("source", source)
                            get("charging")?.let { put("charging", if (it == "true") 1 else 0) }
                            CsvCodec.tempTenths(get("temp_c"))?.let { put("temp_tenths_c", it) }
                            get("voltage_mv")?.toIntOrNull()?.let { put("voltage_mv", it) }
                            BatteryMath.validChargeCounter(get("remaining_uah")?.toIntOrNull())?.let { put("remaining_uah", it) }
                            for ((name, type) in DETAIL_COLUMNS) {
                                val raw = get(name) ?: continue
                                if (type == "TEXT") put(name, raw) else raw.toLongOrNull()?.let { put(name, it) }
                            }
                        }
                        db.insertOrThrow("readings", null, v); added++
                        // Commit in chunks: a long restore doesn't lock out the 15-minute job, and if
                        // the process dies part way, what was imported stays (the import skips it next time).
                        if (added % 2000 == 0) {
                            db.setTransactionSuccessful(); db.endTransaction()
                            afterChunkCommit()
                            db.beginTransaction()
                            refreshReadings()
                            refreshExperimentAndJournalKeys()
                            committed = added + addedExp + otherApplied
                        }
                    }
                    "experiment" -> {
                        val mode = get("mode_or_source")?.takeIf(ExperimentEndpoint::knownMode)
                        if (mode == null) { skip(CsvImportSkip.DAMAGED); continue }
                        val endRaw = get("end_timestamp_utc")
                        val pctRaw = get("end_percentage")
                        val endMs = endRaw?.let(parseTime)
                        val endPct = pctRaw?.toIntOrNull()?.takeIf { it in 0..100 }
                        val key = ExperimentEndpoint.importKey(device, mode, time)
                        val abandonedRaw = if (endMs == null) get("abandoned_utc") else null
                        val abandonedMs = abandonedRaw?.let(parseTime)
                        if (abandonedRaw != null && abandonedMs == null) { skip(CsvImportSkip.DAMAGED); continue }
                        val known = existingExp[key]
                        if (known != null) {
                            // A later backup can finish a test that was restored while still running.
                            val mark = ExperimentEndpoint.abandonmentToApply(known, abandonedMs)
                            if (mark != null && markExperimentAbandoned(db, known.id, mark)) {
                                existingExp[key] = known.copy(abandonedMs = mark)
                                otherApplied++
                                continue
                            } else if (known.abandonedMs == null && ExperimentEndpoint.importCompletes(known.endMs, time, endMs, endPct)) {
                                val changed = db.update("experiments", ContentValues().apply { put("end_ms", endMs); put("end_pct", endPct) },
                                    "id=? AND end_ms IS NULL AND abandoned_ms IS NULL", arrayOf(known.id.toString()))
                                if (changed > 0) {
                                    existingExp[key] = known.copy(endMs = endMs, endPct = endPct); addedExp++
                                    continue
                                }
                            }
                            skip(CsvImportSkip.EXISTING)
                            continue
                        }
                        if (!ExperimentEndpoint.importEndValid(time, endMs, endPct, endRaw != null, pctRaw != null)) {
                            skippedDamaged++
                            skip(CsvImportSkip.DAMAGED)
                            continue
                        }
                        val values = ContentValues().apply {
                            put("device", device); put("mode", mode); put("start_ms", time); put("start_pct", pct)
                            endMs?.let { put("end_ms", it) }
                            endPct?.let { put("end_pct", it) }
                            abandonedMs?.let { put("abandoned_ms", it) }
                        }
                        if (endMs == null && abandonedMs == null) {
                            if (running.put(key, values) != null) skip(CsvImportSkip.EXISTING)
                            continue
                        }
                        val id = db.insertOrThrow("experiments", null, values); addedExp++
                        existingExp[key] = Experiment(id, device, mode, time, pct, endMs, endPct, abandonedMs)
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            // Between chunks no transaction is open; ending one then would hide the real error.
            if (db.inTransaction()) db.endTransaction()
        }
        // A test started on this phone during the import must win over a running one from the file.
        // Taking the test lock outside the import's transaction keeps the same order as starting a
        // test (lock, then database), so the two can't wait on each other.
        var skippedRunning = 0
        if (running.isNotEmpty()) synchronized(PollScheduler.experimentLock) {
            writeTransaction { db ->
                val keys = queryExperiments(Int.MAX_VALUE, null).mapTo(HashSet(), ExperimentEndpoint::importKey)
                val pending = ExperimentEndpoint.runningLeft(running, keys)
                skip(CsvImportSkip.EXISTING, running.size - pending.size)
                for (values in pending) {
                    if (!ExperimentEndpoint.importAdds(null, activeExperiment() != null)) { skippedRunning++; continue }
                    db.insertOrThrow("experiments", null, values); addedExp++
                }
            }
        }
        skip(CsvImportSkip.RUNNING_TEST, skippedRunning)
        if (skippedRunning > 0) try {
            logProbe("experiment", "Restore skipped $skippedRunning running test(s): a test was already running here")
        } catch (_: Exception) {}
        if (skippedDamaged > 0) try {
            logProbe("experiment", "Restore skipped $skippedDamaged damaged test row(s)")
        } catch (_: Exception) {}
        return CsvImportResult(added, addedExp, skipped.toMap())
    }

    /** Quoted CSV field; a leading = + - @ or control character is defused for spreadsheets. */
    private fun csv(value: String): String = CsvCodec.quote(value)

    companion object {
        /** Every Ring reading, from the widget or Bluetooth, shares this history id. */
        const val RING_ID = "ring:samsung_widget"
        // Each MIN seeks to the next distinct value in idx_readings_device_time.
        const val DEVICE_IDS_SQL = """WITH RECURSIVE d(device) AS (
            SELECT MIN(device) FROM readings
            UNION ALL
            SELECT (SELECT MIN(device) FROM readings WHERE device > d.device) FROM d WHERE d.device IS NOT NULL
        ) SELECT device FROM d WHERE device IS NOT NULL"""
        private const val EXPORT_PAGE = 2000
        /** baseline/monitoring: Ring Bluetooth polling off vs on. ring_alone/ring_with_watch: Samsung's synergy claim. */
        val EXPERIMENT_MODES = listOf("baseline", "monitoring", "ring_alone", "ring_with_watch")
        private const val PROBE_KEEP = 3000L
        /** The journal box stops typing here, so a typed note is never cut later. */
        const val JOURNAL_TITLE_MAX = 200
        private val CSV_HEAD = listOf("kind", "device", "mode_or_source", "timestamp_utc", "percentage", "charging",
            "temp_c", "voltage_mv", "remaining_uah", "end_timestamp_utc", "end_percentage", "drop_pp_per_hour")
        /** Audit columns added in schema v3, in export order. */
        private val V3_COLUMNS = listOf(
            "current_now_raw" to "INTEGER", "current_avg_raw" to "INTEGER", "plugged" to "INTEGER",
            "status" to "INTEGER", "health" to "INTEGER", "level_raw" to "INTEGER", "scale" to "INTEGER",
            "cycle_count" to "INTEGER", "energy_raw" to "INTEGER", "elapsed_ms" to "INTEGER",
            "boot_count" to "INTEGER", "read_trigger" to "TEXT")
        private val V4_COLUMNS = listOf("android_discharge_ms" to "INTEGER", "android_charge_ms" to "INTEGER",
            "android_personalized" to "INTEGER")
        private val V5_COLUMNS = listOf("thermal_status" to "INTEGER")
        private val V6_COLUMNS = listOf("transport" to "TEXT", "display_state" to "INTEGER",
            "power_save" to "INTEGER", "device_idle" to "INTEGER", "thermal_headroom_tenths" to "INTEGER",
            "max_charging_ua" to "INTEGER", "max_charging_uv" to "INTEGER", "quality_flags" to "INTEGER",
            "rssi_dbm" to "INTEGER", "raw_extra" to "TEXT")
        private val DETAIL_COLUMNS = V3_COLUMNS + V4_COLUMNS + V5_COLUMNS + V6_COLUMNS
        /** The export header, in order. */
        internal val EXPORT_COLUMNS = CSV_HEAD + DETAIL_COLUMNS.map { it.first } + ContextRows.COLUMNS
        @Volatile private var shared: BatteryStore? = null
        fun get(context: Context): BatteryStore =
            shared ?: synchronized(this) { shared ?: BatteryStore(context).also { shared = it } }

        fun format(ms: Long): String = SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(ms))

        /** Pure merge used by [mergedWatchReadings]; exposed for tests. */
        fun mergeWatch(readings: List<Reading>): List<Reading> {
            val sorted = readings.sortedBy { it.timeMs }
            // Sorted, so the nearest direct reading on each side is found by binary search instead
            // of scanning every direct reading for every widget reading.
            val direct = sorted.filter { it.source != SamsungWidgetSource.SOURCE }.map { it.timeMs }
            val window = 5 * 60_000L
            fun nearDirect(t: Long): Boolean {
                val found = direct.binarySearch(t)
                if (found >= 0) return true
                val after = -found - 1
                return (after < direct.size && direct[after] - t <= window) || (after > 0 && t - direct[after - 1] <= window)
            }
            return sorted.filter { it.source != SamsungWidgetSource.SOURCE || !nearDirect(it.timeMs) }
        }
    }
}

/** Restore's reading keys and forward-only database scan position; no Android dependencies. */
internal class ReadingImportDedupe {
    private val keys = HashSet<String>()
    var watermark: Long = 0
        private set

    fun add(device: String, source: String, timeMs: Long): Boolean =
        keys.add("$device|$source|$timeMs")

    fun includeCommitted(id: Long, device: String, source: String, timeMs: Long) {
        add(device, source, timeMs)
        watermark = maxOf(watermark, id)
    }
}

data class CsvImportResult(
    val readings: Int,
    val experiments: Int,
    val skippedByReason: Map<CsvImportSkip, Int>
) {
    val skippedRows: Int get() = skippedByReason.values.sum()

    /** What the Restore button shows: duplicates and blank lines are expected, so only the rest is listed. */
    fun summary(): String {
        val base = "Restored $readings readings and $experiments tests (duplicates skipped)"
        val notable = skippedByReason.filterKeys { it != CsvImportSkip.EXISTING && it != CsvImportSkip.BLANK }
        if (notable.isEmpty()) return base
        return "$base. Skipped ${notable.values.sum()} rows: " +
            notable.entries.joinToString { (reason, count) -> "$count ${reason.description}" } + "."
    }
}

enum class CsvImportSkip(internal val description: String) {
    TOO_FAR_IN_FUTURE("dated more than one day ahead"),
    DAMAGED("damaged or incomplete"),
    EXISTING("already present or superseded"),
    RUNNING_TEST("a test was already running"),
    UNKNOWN_KIND("unknown row type"),
    BLANK("blank")
}

/** A row dated more than a day ahead would stay the "latest" reading until that date. */
internal fun csvImportTimestampSkip(timeMs: Long, nowMs: Long): CsvImportSkip? =
    if (timeMs > nowMs + 86_400_000L) CsvImportSkip.TOO_FAR_IN_FUTURE else null

/** Bounds the header and each CSV record, including quoted values that span several lines. */
internal class CsvImportReader(private val input: Reader, private val maxRows: Int = MAX_IMPORT_ROWS) {
    private val buffer = CharArray(8192)
    private var position = 0
    private var length = 0
    private var skipLf = false
    private var rows = 0

    fun readRecord(header: Boolean = false): String? {
        var ch = nextChar()
        if (ch == -1) return null
        if (!header && ++rows > maxRows) throw BackupLimitException("The backup exceeds the limit of $maxRows rows.")
        val record = StringBuilder()
        var quoted = false
        while (ch != -1) {
            if (ch == '\n'.code) {
                if (!quoted) break
                ch = nextChar()
                if (ch == -1) break
                append(record, '\n')
                continue
            }
            append(record, ch.toChar())
            if (ch == '"'.code) quoted = !quoted
            ch = nextChar()
        }
        return record.toString()
    }

    private fun append(record: StringBuilder, ch: Char) {
        if (record.length == MAX_RECORD_CHARS) {
            throw BackupLimitException("A CSV row exceeds the limit of $MAX_RECORD_CHARS characters.")
        }
        record.append(ch)
    }

    private fun nextChar(): Int {
        var ch = readChar()
        if (skipLf && ch == '\n'.code) ch = readChar()
        skipLf = ch == '\r'.code
        return if (skipLf) '\n'.code else ch
    }

    private fun readChar(): Int {
        if (position == length) {
            length = input.read(buffer)
            position = 0
        }
        return if (length < 0) -1 else buffer[position++].code
    }

    companion object {
        const val MAX_IMPORT_ROWS = 2_000_000
        // CSV can double every quote in a journal title or its 2,000-character details field.
        const val MAX_RECORD_CHARS = 8192
    }
}

/** CSV helpers shared by export and restore; pure so they can be tested. */
object CsvCodec {
    internal fun hasAllFields(fields: List<String>, headerSize: Int): Boolean = fields.size >= headerSize

    fun quote(value: String): String {
        // A leading apostrophe is escaped too, so a real "'=x" survives the round trip.
        val safe = if (value.isNotEmpty() && value[0] in DEFUSE) "'$value" else value
        return "\"${safe.replace("\"", "\"\"")}\""
    }

    /** Splits one CSV line, undoing [quote] (including its spreadsheet-safety apostrophe). */
    fun parseLine(line: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var i = 0; var quoted = false; var wasQuoted = false
        while (i < line.length) {
            val ch = line[i]
            when {
                quoted && ch == '"' && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                ch == '"' -> { quoted = !quoted; wasQuoted = true }
                ch == ',' && !quoted -> { out += finish(sb.toString(), wasQuoted); sb.clear(); wasQuoted = false }
                else -> sb.append(ch)
            }
            i++
        }
        out += finish(sb.toString(), wasQuoted)
        return out
    }

    private fun finish(v: String, wasQuoted: Boolean) =
        if (wasQuoted && v.length >= 2 && v[0] == '\'' && v[1] in DEFUSE) v.substring(1) else v

    private const val DEFUSE = "=+-@\t\r'"

    /** One CSV record, which may span lines when a quoted value holds a newline; null at the end. */
    fun readRecord(reader: java.io.BufferedReader): String? {
        val first = reader.readLine() ?: return null
        if (first.count { it == '"' } % 2 == 0) return first
        val sb = StringBuilder(first)
        var quotes = first.count { it == '"' }
        while (quotes % 2 == 1) {
            val next = reader.readLine() ?: break
            sb.append('\n').append(next); quotes += next.count { it == '"' }
        }
        return sb.toString()
    }

    /**
     * One reusable parser for loops; not thread-safe, so make one per caller. Strict, so a damaged
     * date such as month 13 or February 31 is refused instead of rolling over into a real date.
     */
    fun utcParser(): (String) -> Long? {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC"); isLenient = false
        }
        // parse(String) stops where the pattern ends, so text after the Z would pass; the whole
        // field has to be the time (Neon review of #146, Dec 23, 2026).
        return { s ->
            try {
                val pos = java.text.ParsePosition(0)
                f.parse(s, pos)?.time?.takeIf { pos.index == s.length }
            } catch (e: Exception) { null }
        }
    }

    /**
     * A backup's temp_c as tenths of a degree, or null when it is not a temperature a battery
     * could report. "NaN" and "Infinity" parse as numbers, and would otherwise be stored as 0.0
     * and -0.1 degrees.
     */
    fun tempTenths(raw: String?): Int? =
        raw?.toDoubleOrNull()?.takeIf { it in -100.0..200.0 }?.let { Math.round(it * 10).toInt() }
}

/**
 * Export rows for experiments, the context journal and forecasts. Context fields have
 * columns of their own at the end of the header, so tools that read the original columns, and
 * older versions of the app (which skip these kinds), are unaffected. Pure so it can be tested.
 */
object ContextRows {
    val JOURNAL_COLUMNS = listOf("window_start_utc", "journal_category", "journal_title", "journal_details")
    val FORECAST_COLUMNS = listOf("lab_rate_pp_per_hr", "lab_hours_to_empty", "android_hours_to_empty",
        "forecast_android_personalized", "model_version", "actual_2h_pct", "actual_4h_pct", "actual_8h_pct", "forecast_status")
    val COLUMNS = JOURNAL_COLUMNS + FORECAST_COLUMNS + listOf("abandoned_utc", "deleted_utc")

    /** One CSV line for [header]: [fields] (already encoded) by column name, blank elsewhere. */
    fun line(header: List<String>, fields: Map<String, String>): String = header.joinToString(",") { fields[it] ?: "" }

    fun experimentFields(e: Experiment, utc: (Long) -> String): Map<String, String> = buildMap {
        put("kind", "experiment"); put("device", CsvCodec.quote(e.device)); put("mode_or_source", CsvCodec.quote(e.mode))
        put("timestamp_utc", utc(e.startMs)); put("percentage", e.startPct.toString())
        e.endMs?.let { put("end_timestamp_utc", utc(it)) }
        e.endPct?.let { put("end_percentage", it.toString()) }
        BatteryMath.experimentDrain(e.startMs, e.endMs, e.startPct, e.endPct)?.let { put("drop_pp_per_hour", it.toString()) }
        e.abandonedMs?.let { put("abandoned_utc", utc(it)) }
    }

    fun journalFields(e: JournalEntry, utc: (Long) -> String): Map<String, String> = buildMap {
        put("kind", "journal"); put("device", CsvCodec.quote(e.device)); put("timestamp_utc", utc(e.timeMs))
        e.windowStartMs?.let { put("window_start_utc", utc(it)) }
        put("journal_category", CsvCodec.quote(e.category)); put("journal_title", CsvCodec.quote(e.title))
        e.detailsJson?.let { put("journal_details", CsvCodec.quote(it)) }
        e.deletedMs?.let { put("deleted_utc", utc(it)) }
    }

    fun forecastFields(f: Forecast, utc: (Long) -> String): Map<String, String> = buildMap {
        put("kind", "forecast"); put("device", CsvCodec.quote(f.device)); put("timestamp_utc", utc(f.issuedMs))
        put("percentage", f.startPct.toString())
        put("lab_rate_pp_per_hr", f.labRatePerHour.toString()); put("lab_hours_to_empty", f.labHoursToEmpty.toString())
        f.androidHoursToEmpty?.let { put("android_hours_to_empty", it.toString()) }
        f.androidPersonalized?.let { put("forecast_android_personalized", it.toString()) }
        put("model_version", CsvCodec.quote(f.modelVersion))
        f.actual2h?.let { put("actual_2h_pct", it.toString()) }
        f.actual4h?.let { put("actual_4h_pct", it.toString()) }
        f.actual8h?.let { put("actual_8h_pct", it.toString()) }
        put("forecast_status", CsvCodec.quote(f.status))
    }

    /** A journal row read back; [get] gives a column's non-empty value. Null if incomplete. The id is 0. */
    fun journal(get: (String) -> String?, parseTime: (String) -> Long?): JournalEntry? {
        val time = get("timestamp_utc")?.let(parseTime) ?: return null
        val device = get("device") ?: return null
        val deletedMs = get("deleted_utc")?.let { parseTime(it) ?: return null }
        return JournalEntry(0, time, get("window_start_utc")?.let(parseTime), device,
            get("journal_category") ?: "", get("journal_title") ?: "", get("journal_details"), deletedMs)
    }

    /** A forecast row read back, as [journal]. */
    fun forecast(get: (String) -> String?, parseTime: (String) -> Long?): Forecast? {
        val issued = get("timestamp_utc")?.let(parseTime) ?: return null
        val device = get("device") ?: return null
        val pct = get("percentage")?.toIntOrNull()?.takeIf { it in 0..100 } ?: return null
        // "NaN" parses as a number, but the database stores it as empty, and the two required
        // numbers may not be empty: one such row used to stop the whole restore.
        fun number(name: String): Double? = get(name)?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val rate = number("lab_rate_pp_per_hr") ?: return null
        val hours = number("lab_hours_to_empty") ?: return null
        return Forecast(0, device, issued, pct, rate, hours, number("android_hours_to_empty"),
            get("forecast_android_personalized")?.toBooleanStrictOrNull(), get("model_version") ?: return null,
            number("actual_2h_pct"), number("actual_4h_pct"),
            number("actual_8h_pct"), get("forecast_status") ?: return null)
    }

    /** What makes two journal entries the same note, for skipping duplicates on import. */
    fun journalKey(e: JournalEntry) = "${e.device}|${e.timeMs}|${e.title}"

    /** Restore only writes a mark if the local row has none. */
    internal fun markToApply(localMs: Long?, backupMs: Long?): Long? = if (localMs == null) backupMs else null

    /** A device issues at most one forecast at a time. */
    fun forecastKey(f: Forecast) = "${f.device}|${f.issuedMs}"
}

/**
 * Data-quality bits stored with each reading so later analysis can tell a fresh measurement from
 * a repeat of a cached value, and spot clock or counter glitches.
 */
object QualityFlags {
    const val NONE = 0
    /** Widget reading: when the wearable actually measured it is unknown. */
    const val UNKNOWN_SOURCE_AGE = 1 shl 0
    /** Same value and charging state as this source's previous reading. */
    const val UNCHANGED_REPEAT = 1 shl 1
    /** Wall-clock time and the monotonic clock disagree by more than a minute, or a reboot happened. */
    const val CLOCK_OR_BOOT_DISCONTINUITY = 1 shl 2
    /** The charge counter rose by more than 20 mAh without charging. */
    const val COUNTER_RESET_OR_JUMP = 1 shl 3
    /** The widget icon only loosely matched its label. */
    const val AMBIGUOUS_WIDGET_SLOT = 1 shl 4

    fun has(flags: Int?, bit: Int) = flags != null && flags and bit != 0

    /** Flags for [cur] given the previous reading from the same device and source. */
    fun assess(prev: Reading?, cur: Reading): Int {
        var f = cur.detail?.qualityFlags ?: NONE
        if (cur.source == SamsungWidgetSource.SOURCE) f = f or UNKNOWN_SOURCE_AGE
        if (prev == null) return f
        if (prev.percent == cur.percent && prev.charging == cur.charging) f = f or UNCHANGED_REPEAT
        val pe = prev.detail?.elapsedMs; val ce = cur.detail?.elapsedMs
        val pb = prev.detail?.bootCount; val cb = cur.detail?.bootCount
        if (pb != null && cb != null && pb != cb) f = f or CLOCK_OR_BOOT_DISCONTINUITY
        else if (pe != null && ce != null && kotlin.math.abs((cur.timeMs - prev.timeMs) - (ce - pe)) > 60_000L)
            f = f or CLOCK_OR_BOOT_DISCONTINUITY
        val pr = prev.remainingUah; val cr = cur.remainingUah
        if (pr != null && cr != null && cr > pr + 20_000 && cur.charging != true && prev.charging != true)
            f = f or COUNTER_RESET_OR_JUMP
        return f
    }
}
