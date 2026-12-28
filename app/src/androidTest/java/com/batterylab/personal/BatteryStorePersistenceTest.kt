package com.batterylab.personal

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.io.StringWriter
import java.io.Writer
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Actual Android SQLite, WAL enabled. Every test uses its own disposable database directory. */
class BatteryStorePersistenceTest {
    companion object { lateinit var context: Context }
    private lateinit var dir: File
    private val stores = mutableListOf<BatteryStore>()
    private val opened = mutableListOf<SQLiteDatabase>()
    private var databaseOpens = 0
    private lateinit var store: BatteryStore

    private fun newStore(allowOpen: Boolean = true, beforeOpen: (File) -> Unit = {}): BatteryStore {
        val dbDir = File(dir, "db-${stores.size}").apply { mkdirs() }
        beforeOpen(File(dbDir, "battery_lab.db"))
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String): File = File(dbDir, name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                openOrCreateDatabase(name, mode, factory, null)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase {
                databaseOpens++
                check(allowOpen) { "Database access forbidden in this test" }
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler).also { opened += it }
            }
        }
        val constructor = BatteryStore::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
        return constructor.newInstance(isolated).also { stores += it; if (allowOpen) it.writableDatabase }
    }

    @Before fun setup() {
        dir = File(context.cacheDir, "range-persistence-${System.nanoTime()}").apply { mkdirs() }
        store = newStore()
    }

    @After fun cleanup() {
        // BatteryStore.close() intentionally keeps the shared production helper alive; these are
        // private helpers, so close their databases explicitly before deleting the test directory.
        opened.filter { it.isOpen }.forEach { it.close() }
        dir.deleteRecursively()
    }

    private fun seed() {
        val db = store.writableDatabase
        db.execSQL("INSERT INTO readings(device,time_ms,percent,source,charging,plugged) VALUES('phone',100,50,'android',0,1)")
        db.execSQL("INSERT INTO readings(device,time_ms,percent,source) VALUES('watch:synthetic',200,50,'wear_os')")
        db.execSQL("INSERT INTO experiments(device,mode,start_ms,start_pct) VALUES('phone','baseline',100,50)")
        db.execSQL("INSERT INTO probe_events(time_ms,device,message) VALUES(100,'phone','synthetic')")
        db.execSQL("INSERT INTO context_journal(time_ms,device,category,title) VALUES(100,'phone','manual','synthetic')")
        db.execSQL("INSERT INTO capability_probes(field_key,device_kind,firmware_build,status,source_api,units,checked_time_ms) VALUES('synthetic','phone','synthetic','unknown','synthetic','count',100)")
        db.execSQL("INSERT INTO forecasts(device,issued_ms,start_pct,lab_rate_pp_per_hr,lab_hours_to_empty,model_version) VALUES('phone',100,50,1,50,'synthetic')")
    }

    /** Fail on any attempted row write, even one that would leave identical values behind. */
    private fun guardWrites() {
        val db = store.writableDatabase
        val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        for (table in tables) for (action in listOf("INSERT", "UPDATE", "DELETE"))
            db.execSQL("CREATE TRIGGER guard_${table}_$action BEFORE $action ON \"$table\" BEGIN SELECT RAISE(ABORT, 'analysis must not write'); END")
    }

    /** Every table including sqlite_sequence, all columns including nulls, plus schema/version. */
    private fun snapshot(s: BatteryStore = store): List<String> {
        val db = s.readableDatabase
        val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' ORDER BY name", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        return buildList {
            add("version=${db.version}")
            db.rawQuery("SELECT type,name,sql FROM sqlite_master ORDER BY type,name", null).use { c ->
                while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "<null>" else c.getString(it) })
            }
            for (table in tables) {
                val rows = db.rawQuery("SELECT * FROM \"$table\"", null).use { c ->
                    buildList { while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") {
                        if (c.isNull(it)) "<null>" else "${c.getType(it)}:${c.getString(it)}"
                    }) }
                }
                add(table); addAll(rows.sorted())
            }
        }
    }

    private fun backup(s: BatteryStore = store) = StringWriter().also(s::exportCsv).toString()
    private fun analysis(bounds: RangeExport.Bounds = RangeExport.Bounds(null, null)): String = StringWriter().also { out ->
        val encoder = RangeExport.Encoder(out, RangeExport.Request(bounds, ZoneId.of("UTC"), false))
        store.rangeExportReadings(bounds, store.rangeExportMaxId(), encoder::write)
    }.toString()
    private fun gzip(text: String): ByteArray = ByteArrayOutputStream().also { bytes ->
        GZIPOutputStream(bytes).bufferedWriter().use { it.write(text) }
    }.toByteArray()

    @Test fun exportAndRepeatedPlainAndGzipRejectionsLeaveEveryTableAndBackupUnchanged() {
        seed()
        // A newer row and the active experiment must survive every rejected attempt.
        store.writableDatabase.execSQL("INSERT INTO readings(device,time_ms,percent,source) VALUES('phone',9999,50,'android')")
        guardWrites()
        val before = snapshot()
        val originalBackup = backup()
        val output = analysis()
        assertEquals(before, snapshot())
        assertEquals(originalBackup, backup())
        repeat(3) {
            for (reader in listOf(StringReader(output), GZIPInputStream(ByteArrayInputStream(gzip(output))).reader())) {
                reader.use {
                    val failure = assertThrows(IllegalArgumentException::class.java) { store.importCsv(it) }
                    assertEquals(RangeExport.RESTORE_ERROR, failure.message)
                }
                assertEquals(before, snapshot())
                assertEquals(originalBackup, backup())
            }
        }
    }

    @Test fun rejectionDoesNotEvenOpenTheDatabase() {
        val output = analysis()
        val unopened = newStore(allowOpen = false)
        val before = databaseOpens
        assertEquals(RangeExport.RESTORE_ERROR,
            assertThrows(IllegalArgumentException::class.java) { unopened.importCsv(StringReader(output)) }.message)
        assertEquals(before, databaseOpens)
    }

    @Test fun rawChargingAndMultipleSourceRowsAreRetainedAndBoundariesMatchSql() {
        seed()
        store.writableDatabase.execSQL("INSERT INTO readings(device,time_ms,percent,source) VALUES('phone',100,50,'samsung_widget')")
        val before = snapshot()
        val rows = mutableListOf<Reading>()
        store.rangeExportReadings(RangeExport.Bounds(100, 200), store.rangeExportMaxId(), rows::add)
        assertEquals(2, rows.size)
        assertEquals(listOf("android", "samsung_widget"), rows.map { it.source })
        assertEquals(false, rows.first().charging) // The UI reader would reinterpret plugged=1.
        assertEquals(before, snapshot())
    }

    @Test fun emptyExactAndMultiplePagesExcludeConcurrentBackdatedAppends() {
        for (count in listOf(0, 499, 500, 501, 1000, 1001)) {
            store.writableDatabase.execSQL("DELETE FROM readings")
            store.writableDatabase.beginTransaction()
            try {
                repeat(count) { i ->
                    store.writableDatabase.execSQL("INSERT INTO readings(device,time_ms,percent,source) VALUES('phone',?,50,'android')", arrayOf(i))
                }
                store.writableDatabase.setTransactionSuccessful()
            } finally { store.writableDatabase.endTransaction() }
            val max = store.rangeExportMaxId()
            var seen = 0
            store.rangeExportReadings(RangeExport.Bounds(null, null), max) {
                seen++
                if (seen == 1) store.writableDatabase.execSQL("INSERT INTO readings(device,time_ms,percent,source) VALUES('phone',0,50,'android')")
            }
            assertEquals(count, seen)
        }
    }

    @Test fun failedWriterLeavesEveryTableAndBackupUntouched() {
        seed()
        guardWrites()
        val before = snapshot(); val originalBackup = backup()
        val failing = object : Writer() {
            var fail = false
            override fun write(cbuf: CharArray, off: Int, len: Int) { if (fail) throw IOException("synthetic output failure") }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val encoder = RangeExport.Encoder(failing, RangeExport.Request(RangeExport.Bounds(null, null), ZoneId.of("UTC"), false))
        failing.fail = true
        assertThrows(IOException::class.java) {
            store.rangeExportReadings(RangeExport.Bounds(null, null), store.rangeExportMaxId(), encoder::write)
        }
        assertEquals(before, snapshot()); assertEquals(originalBackup, backup())
    }

    @Test fun oldAndCurrentBackupsStillImportAndRepeatWithoutDuplicates() {
        seed()
        val target = newStore()
        assertEquals(2 to 1, target.importCounts(StringReader(backup())))
        val before = snapshot(target)
        assertEquals(0 to 0, target.importCounts(StringReader(backup())))
        assertEquals(before, snapshot(target))
        store.writableDatabase.execSQL("UPDATE experiments SET end_ms=200,end_pct=50 WHERE end_ms IS NULL")
        assertEquals(0 to 1, target.importCounts(StringReader(backup())))
        val completed = snapshot(target)
        assertEquals(0 to 0, target.importCounts(StringReader(backup())))
        assertEquals(completed, snapshot(target))
        val old = "kind,device,mode_or_source,timestamp_utc,percentage\n" +
            "reading,phone,android,2024-01-01T00:00:00.000Z,50\n"
        assertEquals(1 to 0, target.importCounts(StringReader(old)))
        val after = snapshot(target)
        assertEquals(0 to 0, target.importCounts(StringReader(old)))
        assertEquals(after, snapshot(target))
    }

    @Test fun restoredForecastsAndTestsKeepEveryValueInItsOwnColumn() {
        // Every number differs, so a value restored into the wrong column can't pass.
        val header = "kind,device,mode_or_source,timestamp_utc,percentage,lab_rate_pp_per_hr,lab_hours_to_empty," +
            "android_hours_to_empty,forecast_android_personalized,model_version,actual_2h_pct,actual_4h_pct,actual_8h_pct,forecast_status\n"
        store.importCsv(StringReader(header + "forecast,phone,,${RangeExport.utc(4000)},51,5.0,10.0,12.0,true,v1,41.0,31.0,11.0,DONE\n"))
        assertEquals(Forecast(0, "phone", 4000, 51, 5.0, 10.0, 12.0, true, "v1", 41.0, 31.0, 11.0, "DONE"),
            store.forecasts().single().copy(id = 0))

        val tests = "kind,device,mode_or_source,timestamp_utc,percentage,end_timestamp_utc,end_percentage\n"
        // A list, not a set: a duplicate row must fail.
        fun restored() = store.experiments().sortedBy { it.startMs }
            .map { listOf(it.mode, it.startMs, it.startPct, it.endMs, it.endPct) }
        // One restored already finished; one restored running, then finished by a later backup.
        store.importCsv(StringReader(tests + "experiment,phone,baseline,${RangeExport.utc(100_000)},90,${RangeExport.utc(7_300_000)},70\n"))
        val finished = listOf("baseline", 100_000L, 90, 7_300_000L, 70)
        assertEquals(listOf(finished), restored())
        store.importCsv(StringReader(tests + "experiment,phone,baseline,${RangeExport.utc(8_000_000)},60,,\n"))
        assertEquals(listOf(finished, listOf("baseline", 8_000_000L, 60, null, null)), restored())
        store.importCsv(StringReader(tests + "experiment,phone,baseline,${RangeExport.utc(8_000_000)},60,${RangeExport.utc(15_200_000)},45\n"))
        assertEquals(listOf(finished, listOf("baseline", 8_000_000L, 60, 15_200_000L, 45)), restored())
    }

    @Test fun cutOffReadingDoesNotBlockTheCompleteReadingOnRetry() {
        val header = "kind,device,mode_or_source,timestamp_utc,percentage,charging\n"
        val first = "reading,phone,android,${RangeExport.utc(100)},51,true\n"
        val cutOff = "reading,phone,android,${RangeExport.utc(200)},6"
        assertEquals(1 to 0, store.importCounts(StringReader(header + first + cutOff)))
        assertEquals(100L, store.latest("phone")?.timeMs)

        val complete = header + first + cutOff + "2,false\n"
        assertEquals(1 to 0, store.importCounts(StringReader(complete)))
        assertEquals(62, store.latest("phone")?.percent)
        assertEquals(0 to 0, store.importCounts(StringReader(complete)))
    }

    @Test fun upgradingVersionSevenKeepsEveryRowAndAddsNullRemovalMarks() {
        seed()
        val before = snapshot()
        val upgraded = newStore { file ->
            // Start with the seeded history, then remove just the v8 columns from its disposable copy.
            store.writableDatabase.execSQL("VACUUM INTO ?", arrayOf(file.path))
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { v7 ->
                v7.execSQL("ALTER TABLE experiments DROP COLUMN abandoned_ms")
                v7.execSQL("ALTER TABLE context_journal DROP COLUMN deleted_ms")
                v7.version = 7
            }
        }
        assertEquals(8, upgraded.readableDatabase.version)
        assertEquals(before, snapshot(upgraded))
        assertNull(upgraded.activeExperiment()!!.abandonedMs)
        assertNull(upgraded.journal().single().deletedMs)
    }

    @Test fun olderRestoreKeepsRemovalsAndLeavesRingMonitoringOn() {
        seed()
        val oldBackup = backup().lineSequence().filter { it.isNotEmpty() }
            .joinToString("\n", postfix = "\n") { it.substringBeforeLast(',').substringBeforeLast(',') }
        val start = store.activeExperiment()!!
        val note = store.journal().single()
        val before = store.statsVersion()
        assertTrue(store.abandonExperiment(start.id, "synthetic"))
        val abandoned = store.statsVersion()
        assertEquals(before.abandonedCount + 1, abandoned.abandonedCount)
        assertFalse(store.finishExperiment(start.id, Reading(start.device, 200, 45, false, "synthetic")))
        store.deleteJournal(note.id)
        assertEquals(abandoned.deletedCount + 1, store.statsVersion().deletedCount)
        val removedBackup = backup()
        assertFalse(store.abandonExperiment(start.id, "synthetic repeat"))
        store.deleteJournal(note.id)
        assertEquals(removedBackup, backup())

        assertEquals(0 to 0, store.importCounts(StringReader(oldBackup)))
        assertEquals(removedBackup, backup())
        assertTrue(store.experiments().isEmpty())
        assertTrue(store.journal().isEmpty())

        val prefsName = "removal-test-${System.nanoTime()}"
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) = context.getSharedPreferences(prefsName, mode)
        }
        try {
            PollScheduler.prefs(isolated).edit().putBoolean(PollScheduler.RING_ENABLED, true).apply()
            PollScheduler.setRingBeforeTest(isolated, true)
            PollScheduler.afterImport(isolated, store)
            PollScheduler.abandonOverdueTest(isolated, store, start.startMs + ExperimentEndpoint.MAX_RUN_MS + 1)
            assertTrue(PollScheduler.ringEnabled(isolated))
            assertEquals(true, PollScheduler.ringBeforeTest(isolated))
        } finally {
            context.deleteSharedPreferences(prefsName)
        }

        store.startExperiment(start.device, "baseline", Reading(start.device, 300, 49, false, "synthetic"))
        assertEquals(300L, store.activeExperiment()?.startMs)
        assertEquals(1, store.experiments().size)
    }

    @Test fun newerBackupAppliesMarksAndKeepsExistingFinishAndFirstMarks() {
        seed()
        val visible = backup()
        val newer = newStore()
        newer.importCsv(StringReader(visible))
        assertTrue(newer.abandonExperiment(newer.activeExperiment()!!.id, "synthetic"))
        newer.deleteJournal(newer.journal().single().id)
        val marked = backup(newer)
        val before = store.statsVersion()

        assertEquals(0 to 0, store.importCounts(StringReader(marked)))
        assertEquals(before.abandonedCount + 1, store.statsVersion().abandonedCount)
        assertEquals(before.deletedCount + 1, store.statsVersion().deletedCount)
        assertNull(store.activeExperiment())
        assertTrue(store.journal().isEmpty())
        assertEquals(marked, backup())
        assertEquals(0 to 0, store.importCounts(StringReader(visible)))
        assertEquals(marked, backup())

        val fresh = newStore()
        fresh.startExperiment("ring", "monitoring", Reading("ring", 300, 49, false, "synthetic"))
        assertEquals(2 to 1, fresh.importCounts(StringReader(marked)))
        assertEquals("monitoring", fresh.activeExperiment()?.mode)
        assertTrue(fresh.journal().isEmpty())
        assertEquals(1L, fresh.statsVersion().abandonedCount)

        val finished = newStore()
        finished.importCsv(StringReader(visible))
        val run = finished.activeExperiment()!!
        assertTrue(finished.finishExperiment(run.id, Reading(run.device, 200, 45, false, "synthetic")))
        val completed = backup(finished)
        assertEquals(0 to 0, finished.importCounts(StringReader(marked)))
        assertEquals(200L, finished.experiments().single().endMs)
        assertEquals(0L, finished.statsVersion().abandonedCount)
        assertEquals(0 to 0, store.importCounts(StringReader(completed)))
        assertEquals(marked, backup())
    }

    /** Home used to take the newest 40 tests of every device, then keep the Ring's. */
    @Test fun manyNewerPhoneTestsDoNotHideOlderRingTests() {
        fun add(device: String, startMs: Long) = store.writableDatabase.execSQL(
            "INSERT INTO experiments(device,mode,start_ms,start_pct,end_ms,end_pct) VALUES(?,'baseline',?,50,?,40)",
            arrayOf<Any>(device, startMs, startMs + 10))
        repeat(3) { add("ring:sample", 1_000L + it * 100) }
        repeat(45) { add("phone", 10_000L + it * 100) }
        assertEquals(listOf(1_200L, 1_100L, 1_000L), store.experimentsOn("ring:sample").map { it.startMs })
        assertEquals(45, store.experimentsOn("phone").size)
    }

    @Test fun homeSaysACloudRestoreGaveUpUntilTheHistoryIsBack() {
        val files = File(dir, "files").apply { mkdirs() }
        val phone = object : ContextWrapper(context) {
            override fun getFilesDir(): File = files
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("test_hold_$name", mode)
        }
        val now = System.currentTimeMillis()
        fun add(s: BatteryStore, timeMs: Long) = s.writableDatabase.execSQL(
            "INSERT INTO readings(device,time_ms,percent,source) VALUES('phone',?,50,'android')", arrayOf<Any>(timeMs))
        // The backup holds one reading dated ahead of this phone's clock, so each import leaves one out.
        val old = newStore()
        listOf(now - 7_200_000, now - 3_600_000, now + 3 * 86_400_000L).forEach { add(old, it) }
        val cloud = File(files, "cloud").apply { mkdirs() }
        File(cloud, "history.csv.gz").writeBytes(gzip(backup(old)))
        val marker = File(cloud, "import.pending").apply { writeText("0") }
        repeat(2) {
            CloudBackupAgent.importPending(phone, store)
            assertTrue(marker.exists())
            assertNull(CloudBackupAgent.problem(phone))
        }
        // The last try says so at once, without waiting for another check.
        CloudBackupAgent.importPending(phone, store)
        assertFalse(marker.exists())
        assertTrue(CloudBackupAgent.problem(phone)!!.contains("Restore your Drive backup"))
        // A restore that still leaves history missing keeps the note; one that fills it in clears it.
        assertEquals(2, store.historyRowCount())
        CloudBackupAgent.releaseHold(phone, store)
        assertNotNull(CloudBackupAgent.problem(phone))
        add(store, now)
        CloudBackupAgent.releaseHold(phone, store)
        assertNull(CloudBackupAgent.problem(phone))
        assertTrue(File(cloud, "history.csv.gz").exists())
    }

    @Test fun restoringTheSameMarksDoesNotHideNewRowsWithTheSameKey() {
        seed()
        val original = store.activeExperiment()!!
        val note = store.journal().single()
        assertTrue(store.abandonExperiment(original.id, "synthetic"))
        store.deleteJournal(note.id)
        val marked = backup()
        // A legacy restart could reuse the start time of a test it replaced.
        store.writableDatabase.execSQL("INSERT INTO experiments(device,mode,start_ms,start_pct) VALUES(?,?,?,?)",
            arrayOf<Any>(original.device, original.mode, original.startMs, original.startPct))
        store.addJournal(note.device, note.category, note.title, note.timeMs)
        val restarted = store.activeExperiment()
        val newNote = store.journal().single()
        val before = snapshot()

        assertEquals(0 to 0, store.importCounts(StringReader(marked)))
        assertEquals(before, snapshot())
        assertEquals(restarted, store.activeExperiment())
        assertEquals(newNote, store.journal().single())
    }

    @Test fun restartingWithTheSameReadingSurvivesRestore() {
        val reading = Reading("phone", 100, 50, false, "synthetic")
        store.startExperiment(reading.device, "baseline", reading)
        val original = store.activeExperiment()!!
        assertTrue(store.abandonExperiment(original.id, "synthetic"))
        store.startExperiment(reading.device, original.mode, reading)

        val fresh = newStore()
        assertEquals(0 to 2, fresh.importCounts(StringReader(backup())))
        assertEquals(101L, fresh.activeExperiment()?.startMs)
    }

    @Test fun interruptedChunkRetryRetainsCommittedRowsAndDoesNotDuplicate() {
        val header = "kind,device,mode_or_source,timestamp_utc,percentage\n"
        val complete = header + (0 until 2501).joinToString("") { i ->
            "reading,phone,android,${RangeExport.utc(i * 1000L)},50\n"
        }
        // Reader fails after more than one committed 2,000-row chunk.
        val cut = header.length + complete.substring(header.length).lineSequence().take(2200).sumOf { it.length + 1 }
        val interrupted = object : Reader() {
            var position = 0
            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                if (position >= cut) throw IOException("synthetic interrupted input")
                val size = minOf(len, cut - position)
                complete.toCharArray(cbuf, off, position, position + size); position += size
                return size
            }
            override fun close() = Unit
        }
        assertThrows(IOException::class.java) { store.importCsv(interrupted) }
        val count = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM readings", null).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(2000, count)
        assertEquals(501 to 0, store.importCounts(StringReader(complete)))
        val before = snapshot()
        assertEquals(0 to 0, store.importCounts(StringReader(complete)))
        assertEquals(before, snapshot())
    }

    @Test fun appendIfNewRejectsAnExistingKeyWithoutChangingAnyRow() {
        val reading = Reading("watch:synthetic", 100, 50, false, "wear_os")
        assertTrue(store.appendIfNew(reading))
        val before = snapshot()
        assertFalse(store.appendIfNew(reading.copy(percent = 49)))
        assertEquals(before, snapshot())
        assertTrue(store.appendIfNew(reading.copy(timeMs = 101)))
        assertTrue(store.appendIfNew(reading.copy(source = "samsung_widget")))
        assertTrue(store.appendIfNew(reading.copy(device = "phone")))
        assertEquals(4, store.since("watch:synthetic", 0).size + store.since("phone", 0).size)
        assertTrue(QualityFlags.has(store.latestFrom("watch:synthetic", "wear_os")?.detail?.qualityFlags,
            QualityFlags.UNCHANGED_REPEAT))
    }

    private fun <T> simultaneousWrites(write: (Int) -> T): List<T> {
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = (0..1).map { index -> executor.submit<T> {
                ready.countDown()
                check(start.await(10, TimeUnit.SECONDS)) { "Writer start timed out" }
                write(index)
            } }
            assertTrue("Both writers must be ready", ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            return futures.map { it.get(20, TimeUnit.SECONDS) }
        } finally {
            start.countDown()
            executor.shutdownNow()
            assertTrue("Writers must exit before database cleanup", executor.awaitTermination(20, TimeUnit.SECONDS))
        }
    }

    @Test fun simultaneousAppendsAssessFlagsAgainstEachOther() {
        repeat(40) { round ->
            val device = "watch:synthetic-$round"
            store.append(Reading(device, 100, 50, false, "wear_os"))
            // Same new timestamp/value: either ordering must flag exactly the second insert.
            simultaneousWrites {
                store.append(Reading(device, 200, 49, false, "wear_os",
                    detail = ReadingDetail(qualityFlags = QualityFlags.AMBIGUOUS_WIDGET_SLOT)))
            }
            val rows = store.since(device, 200)
            assertEquals(2, rows.size)
            assertEquals(1, rows.count { QualityFlags.has(it.detail?.qualityFlags, QualityFlags.UNCHANGED_REPEAT) })
            assertTrue(rows.all { QualityFlags.has(it.detail?.qualityFlags, QualityFlags.AMBIGUOUS_WIDGET_SLOT) })
        }
    }

    @Test fun simultaneousAppendIfNewStoresExactlyOneSample() {
        repeat(40) { round ->
            val reading = Reading("watch:synthetic-$round", 100, 50, false, "wear_os")
            val results = simultaneousWrites { store.appendIfNew(reading) }
            assertEquals(1, results.count { it })
            assertEquals(1, store.since(reading.device, 0).size)
        }
    }

    @Test fun failureBetweenChunksSurfacesItselfAndKeepsTheCommittedChunk() {
        val header = "kind,device,mode_or_source,timestamp_utc,percentage\n"
        val csv = header + (0 until 2500).joinToString("") { i ->
            "reading,phone,android,${RangeExport.utc(i * 1000L)},50\n"
        }
        val failure = assertThrows(IOException::class.java) {
            store.importCsv(StringReader(csv)) { throw IOException("synthetic failure between chunks") }
        }
        assertEquals("synthetic failure between chunks", failure.message)
        val count = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM readings", null).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(2000, count)
        assertFalse(store.writableDatabase.inTransaction())
    }

    /** 2.P2b-1: a test finished on this phone while a restore ran was counted as completed by the restore. */
    @Test fun restoreDoesNotCountATestFinishedHereDuringTheRestore() {
        seed()
        val target = newStore()
        assertEquals(2 to 1, target.importCounts(StringReader(backup())))
        store.writableDatabase.execSQL("UPDATE experiments SET end_ms=200,end_pct=50 WHERE end_ms IS NULL")
        val lines = backup().lines().filter { it.isNotEmpty() }
        val (finished, rest) = lines.drop(1).partition { it.startsWith("experiment,") }
        // 2,000 new readings put one chunk commit before the finished test's row.
        val blanks = ",".repeat(BatteryStore.EXPORT_COLUMNS.size - 5)
        val bulk = (0 until 2000).map { i -> "reading,phone,android,${RangeExport.utc(1_000_000L + i * 1000L)},50$blanks" }
        val csv = (listOf(lines.first()) + rest + bulk + finished).joinToString("\n", postfix = "\n")
        var boundaries = 0
        val (added, experiments) = target.importCsv(StringReader(csv)) {
            boundaries++
            target.writableDatabase.execSQL("UPDATE experiments SET end_ms=300,end_pct=40 WHERE end_ms IS NULL")
        }
        assertEquals(1, boundaries)
        assertEquals(2000, added)
        assertEquals("Finished here during the restore, not by it", 0, experiments)
        val end = target.readableDatabase.rawQuery("SELECT end_ms,end_pct FROM experiments", null).use { it.moveToFirst(); it.getLong(0) to it.getInt(1) }
        assertEquals("The local end stays", 300L to 40, end)
    }

    @Test fun restorePastTheFirstChunkWithAConcurrentWriterKeepsOneCopyOfEachKey() {
        val header = "kind,device,mode_or_source,timestamp_utc,percentage\n"
        val csv = header + (0 until 3000).joinToString("") { i ->
            "reading,phone,android,${RangeExport.utc(i * 1000L)},50\n"
        }
        // Backdated key that restore reaches only after its first 2,000-row commit.
        val late = Reading("phone", 2500 * 1000L, 50, false, "android")
        fun copies() = store.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM readings WHERE device='phone' AND source='android' AND time_ms=?",
            arrayOf(late.timeMs.toString())).use { it.moveToFirst(); it.getInt(0) }
        var writes = 0
        // Another writer saves the key exactly between the chunks, from its own thread, while
        // no restore transaction is open; restore must then see it and skip its own copy.
        val (added, _) = store.importCsv(StringReader(csv)) {
            val writer = Executors.newSingleThreadExecutor()
            try { assertTrue(writer.submit<Boolean> { store.appendIfNew(late) }.get(20, TimeUnit.SECONDS)) }
            finally { writer.shutdownNow() }
            writes++
        }
        assertEquals("One chunk boundary in 3,000 rows", 1, writes)
        assertEquals("Restore skipped the key the other writer saved", 2999, added)
        assertEquals("Concurrent backdated key stored once", 1, copies())
        val total = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM readings", null).use { it.moveToFirst(); it.getInt(0) }
        assertEquals("Each CSV key stored once", 3000, total)
    }

    @Test fun failedAppendRollsBackAndReleasesTheWriteTransaction() {
        store.writableDatabase.execSQL("CREATE TRIGGER reject_reading BEFORE INSERT ON readings BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END")
        val reading = Reading("watch:synthetic", 100, 50, false, "wear_os")
        assertThrows(android.database.sqlite.SQLiteException::class.java) { store.append(reading) }
        assertFalse(store.writableDatabase.inTransaction())
        assertThrows(android.database.sqlite.SQLiteException::class.java) { store.appendIfNew(reading) }
        assertFalse(store.writableDatabase.inTransaction())
        store.writableDatabase.execSQL("DROP TRIGGER reject_reading")
        assertTrue(store.appendIfNew(reading))
        assertEquals(1, store.since(reading.device, 0).size)
    }

    @Test fun widgetRepeatAfterBluetoothReadingIsNotInsertedAgain() {
        val prefsName = "synthetic-widget-${System.nanoTime()}"
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = context.getSharedPreferences(prefsName, mode)
        }
        try {
            val fingerprint = "0".repeat(128)
            // Prelabel the phone too so this synthetic test never reads the phone battery.
            SamsungWidgetSource.setLabel(isolated, "f".repeat(128), SamsungWidgetSource.LABEL_PHONE)
            SamsungWidgetSource.setLabel(isolated, fingerprint, SamsungWidgetSource.LABEL_RING)
            fun widget(time: Long, percent: Int = 50, charging: Boolean = false) = SamsungWidgetSource.record(isolated, store,
                WidgetSnapshot(time, listOf(WidgetSlot(0, percent, null, charging, fingerprint, null)), elapsedMs = time))
            assertEquals(100L, widget(100).single().timeMs)
            store.append(Reading(BatteryStore.RING_ID, 200, 50, false, "ring_ble"))
            assertEquals(100L, widget(300).single().timeMs)
            assertEquals(2, store.since(BatteryStore.RING_ID, 0).size)
            // Exactly five minutes is outside the duplicate window; changed values still save.
            assertEquals(300_100L, widget(300_100).single().timeMs)
            assertEquals(300_101L, widget(300_101, percent = 49).single().timeMs)
            assertEquals(300_102L, widget(300_102, percent = 49, charging = true).single().timeMs)
            assertEquals(5, store.since(BatteryStore.RING_ID, 0).size)
        } finally { context.deleteSharedPreferences(prefsName) }
    }

    // ---- the database row reader and what a restore does with a damaged file -----------------

    private fun rawInt(sql: String, s: BatteryStore = store): Int? =
        s.readableDatabase.rawQuery(sql, null).use { c -> c.moveToFirst(); if (c.isNull(0)) null else c.getInt(0) }

    /** Every field set to a different value, so a column read or written in the wrong place shows. */
    private val fullReading = Reading("phone", 1_700_000_000_123, 73, true, "android", 317, 4123, 3_456_000,
        ReadingDetail(currentNowRaw = -412_000, currentAvgRaw = -398_000, plugged = 2, status = 3, health = 4,
            levelRaw = 72, scale = 100, cycleCount = 211, energyRaw = 9_876_543_210L, elapsedMs = 86_400_123L,
            bootCount = 17, trigger = "job", androidDischargeMs = 3_600_001L, androidChargeMs = 1_800_002L,
            androidPersonalized = true, thermalStatus = 1, transport = "wifi+vpn", displayState = 5,
            powerSave = true, deviceIdle = false, thermalHeadroomTenths = 6, maxChargingUa = 3_000_000,
            maxChargingUv = 9_000_000, rssiDbm = -61, rawExtra = "arc=0.73, \"quoted\"\nsecond line"))

    @Test fun everyFieldOfAReadingSurvivesTheDatabaseAndABackup() {
        store.append(fullReading)
        val saved = store.since("phone", 0).single()
        assertEquals(fullReading.copy(detail = fullReading.detail!!.copy(qualityFlags = saved.detail!!.qualityFlags)), saved)
        // The writer and the reader could be wrong in the same way, so check the stored columns too.
        val raw = store.readableDatabase.rawQuery("SELECT * FROM readings", null).use { c ->
            c.moveToFirst()
            (0 until c.columnCount).associate { c.getColumnName(it) to if (c.isNull(it)) null else c.getString(it) }
        }
        val expected = mapOf("device" to "phone", "time_ms" to "1700000000123", "percent" to "73", "charging" to "1",
            "source" to "android", "temp_tenths_c" to "317", "voltage_mv" to "4123", "remaining_uah" to "3456000",
            "current_now_raw" to "-412000", "current_avg_raw" to "-398000", "plugged" to "2", "status" to "3",
            "health" to "4", "level_raw" to "72", "scale" to "100", "cycle_count" to "211",
            "energy_raw" to "9876543210", "elapsed_ms" to "86400123", "boot_count" to "17", "read_trigger" to "job",
            "android_discharge_ms" to "3600001", "android_charge_ms" to "1800002", "android_personalized" to "1",
            "thermal_status" to "1", "transport" to "wifi+vpn", "display_state" to "5", "power_save" to "1",
            "device_idle" to "0", "thermal_headroom_tenths" to "6", "max_charging_ua" to "3000000",
            "max_charging_uv" to "9000000", "rssi_dbm" to "-61", "raw_extra" to "arc=0.73, \"quoted\"\nsecond line")
        for ((name, value) in expected) assertEquals(name, value, raw[name])
        // A column added later must be added to this test as well.
        assertEquals(setOf("id", "quality_flags"), raw.keys - expected.keys)

        val target = newStore()
        assertEquals(1 to 0, target.importCounts(StringReader(backup())))
        assertEquals(saved, target.since("phone", 0).single())
    }

    @Test fun placeholderChargeCountersReadAsUnknownAndAreLeftOutOfARestore() {
        val counters = listOf(0, -1, Int.MAX_VALUE, 4_200_000)
        for ((i, counter) in counters.withIndex()) store.writableDatabase.execSQL(
            "INSERT INTO readings(device,time_ms,percent,source,remaining_uah) VALUES('phone',${100 + i},50,'android',$counter)")
        val known = listOf(null, null, null, 4_200_000)
        assertEquals(known, store.since("phone", 0).map { it.remainingUah })

        val target = newStore()
        assertEquals(4 to 0, target.importCounts(StringReader(backup())))
        assertEquals(1, rawInt("SELECT COUNT(remaining_uah) FROM readings", target))
        assertEquals(4_200_000, rawInt("SELECT MAX(remaining_uah) FROM readings", target))
        assertEquals(known, target.since("phone", 0).map { it.remainingUah })
    }

    @Test fun damagedRowsAreCountedByReasonAndTheGoodRowsAroundThemStay() {
        val header = "kind,device,mode_or_source,timestamp_utc,percentage,charging,temp_c\n"
        fun row(time: Long, percent: String = "50", kind: String = "reading", device: String = "phone", source: String = "android") =
            "$kind,$device,$source,${RangeExport.utc(time)},$percent,false,21.5\n"
        val file = header +
            row(1000) +
            "reading,phone,android,${RangeExport.utc(2000)},50\n" +   // cut short
            row(3000, percent = "abc") + row(4000, percent = "101") + row(5000, percent = "-1") +
            "reading,phone,android,not-a-time,50,false,21.5\n" +
            row(6000, device = "") + row(7000, source = "") +
            row(8000, kind = "mystery") +
            "\n" +
            row(System.currentTimeMillis() + 2 * 86_400_000L) +
            row(1000) +                                                // a repeat of the first row
            row(9000, percent = "0") + row(10_000, percent = "100")
        val result = store.importCsv(StringReader(file))
        assertEquals(3, result.readings)
        assertEquals(mapOf(CsvImportSkip.DAMAGED to 7, CsvImportSkip.UNKNOWN_KIND to 1, CsvImportSkip.BLANK to 1,
            CsvImportSkip.TOO_FAR_IN_FUTURE to 1, CsvImportSkip.EXISTING to 1), result.skippedByReason)
        assertEquals(listOf(1000L to 50, 9000L to 0, 10_000L to 100), store.since("phone", 0).map { it.timeMs to it.percent })
    }

    @Test fun nonsenseTemperaturesAreLeftOutButTheReadingIsKept() {
        val header = "kind,device,mode_or_source,timestamp_utc,percentage,temp_c\n"
        val temps = listOf("NaN", "Infinity", "-Infinity", "1e300", "5000", "abc", "31.7", "-12.5")
        val file = header + temps.withIndex().joinToString("") { (i, temp) ->
            "reading,phone,android,${RangeExport.utc(1000L + i)},50,$temp\n"
        }
        assertEquals(temps.size to 0, store.importCounts(StringReader(file)))
        assertEquals(listOf(null, null, null, null, null, null, 317, -125), store.since("phone", 0).map { it.tempTenthsC })
    }

    @Test fun forecastWithANonsenseNumberIsSkippedAndTheRestOfTheFileRestores() {
        val header = "kind,device,mode_or_source,timestamp_utc,percentage,lab_rate_pp_per_hr,lab_hours_to_empty,model_version,forecast_status\n"
        val file = header +
            "reading,phone,android,${RangeExport.utc(1000)},50,,,,\n" +
            "forecast,phone,,${RangeExport.utc(2000)},50,NaN,10.0,v1,PENDING\n" +
            "forecast,phone,,${RangeExport.utc(3000)},50,5.0,NaN,v1,PENDING\n" +
            "forecast,phone,,${RangeExport.utc(4000)},50,5.0,10.0,v1,PENDING\n" +
            "reading,phone,android,${RangeExport.utc(5000)},49,,,,\n"
        val result = store.importCsv(StringReader(file))
        assertEquals(2, result.readings)
        assertEquals(mapOf(CsvImportSkip.DAMAGED to 2), result.skippedByReason)
        assertEquals(listOf(4000L), store.forecasts().map { it.issuedMs })
        assertEquals(listOf(1000L, 5000L), store.since("phone", 0).map { it.timeMs })
    }

    @Test fun fileCutInsideAQuotedNoteKeepsEarlierRowsAndTheWholeFileFinishesLater() {
        store.append(Reading("phone", 1000, 50, false, "android"))
        store.append(Reading("phone", 2000, 49, false, "android"))
        store.addJournal("phone", "manual", "Trip, \"day one\"", timeMs = 3000,
            detailsJson = "line one\nline \"two\", with a comma")
        val whole = backup()
        val cut = whole.substring(0, whole.indexOf("line one") + "line one\nli".length)

        val target = newStore()
        val first = target.importCsv(StringReader(cut))
        assertEquals(2, first.readings)
        assertEquals(mapOf(CsvImportSkip.DAMAGED to 1), first.skippedByReason)
        assertEquals(emptyList<JournalEntry>(), target.journal())

        val second = target.importCsv(StringReader(whole))
        assertEquals(0, second.readings)
        assertEquals(mapOf(CsvImportSkip.EXISTING to 2), second.skippedByReason)
        assertEquals(store.journal().map { it.copy(id = 0) }, target.journal().map { it.copy(id = 0) })
        assertEquals("line one\nline \"two\", with a comma", target.journal().single().detailsJson)
    }

    @Test fun cutOffGzipKeepsWholeChunksAndTheCompleteFileFinishesTheRestore() {
        val header = "kind,device,mode_or_source,timestamp_utc,percentage\n"
        val whole = header + (0 until 5000).joinToString("") { i ->
            "reading,phone,android,${RangeExport.utc(i * 1000L)},${i % 101}\n"
        }
        val bytes = gzip(whole)
        val cut = bytes.copyOf(bytes.size * 3 / 5)
        val stopped = assertThrows(IOException::class.java) { BackupStreams.readMaybeGzip(ByteArrayInputStream(cut), store::importCsv) }
        // What this phone's gzip reader throws has to be one the plain "cut off" message covers.
        assertTrue(restoreFailureMessage(stopped), restoreFailureMessage(stopped).startsWith("Restore stopped:"))
        val kept = rawInt("SELECT COUNT(*) FROM readings")!!
        assertTrue("kept $kept", kept in listOf(2000, 4000))

        val result = BackupStreams.readMaybeGzip(ByteArrayInputStream(bytes), store::importCsv)
        assertEquals(5000 - kept, result.readings)
        assertEquals(5000, rawInt("SELECT COUNT(*) FROM readings"))
        assertEquals(5000, rawInt("SELECT COUNT(DISTINCT time_ms) FROM readings"))
        assertEquals(4999 % 101, store.latest("phone")?.percent)
    }

    @Test fun filesThatAreNotBackupsAreRefusedAndChangeNothing() {
        seed()
        val before = snapshot()
        for (text in listOf("hello\nworld\n", "kind,device\nreading,phone\n", "\u0000\u0001\u0002 not text",
            "<html><body>Sign in to continue</body></html>")) {
            assertThrows(text, IllegalArgumentException::class.java) { store.importCsv(StringReader(text)) }
            assertEquals(before, snapshot())
        }
        assertEquals(CsvImportResult(0, 0, emptyMap()), store.importCsv(StringReader("")))
        assertEquals(before, snapshot())
    }
}

private fun BatteryStore.importCounts(input: java.io.Reader) = importCsv(input).let { it.readings to it.experiments }
