package com.batterylab.personal

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RestoreRemovalTest {
    private val experiment = Experiment(1, "ring", "baseline", 100, 50, null, null)
    private val note = JournalEntry(1, 100, null, "phone", "manual", "New charger, with cable", null)

    @Test fun removalMarksDoNotChangeRestoreKeys() {
        val experiments = listOf(experiment.copy(abandonedMs = 200)).associateBy(ExperimentEndpoint::importKey)
        val journal = listOf(note.copy(deletedMs = 300)).associateBy(ContextRows::journalKey)
        assertEquals(200L, experiments.getValue(ExperimentEndpoint.importKey(experiment)).abandonedMs)
        assertEquals(300L, journal.getValue(ContextRows.journalKey(note)).deletedMs)
        assertTrue(ExperimentEndpoint.runningLeft(mapOf(ExperimentEndpoint.importKey(experiment) to experiment),
            experiments.keys).isEmpty())
    }

    @Test fun marksMoveForwardOnlyAndFinishedTestsStayFinished() {
        assertEquals(200L, ExperimentEndpoint.abandonmentToApply(experiment, 200))
        assertNull(ExperimentEndpoint.abandonmentToApply(experiment, null))
        assertNull(ExperimentEndpoint.abandonmentToApply(experiment.copy(abandonedMs = 200), null))
        assertNull(ExperimentEndpoint.abandonmentToApply(experiment.copy(abandonedMs = 200), 300))
        assertNull(ExperimentEndpoint.abandonmentToApply(experiment.copy(endMs = 150, endPct = 45), 200))
        assertEquals(200L, ContextRows.markToApply(null, 200))
        assertNull(ContextRows.markToApply(200, 300))
        assertNull(ContextRows.markToApply(200, null))
    }

    @Test fun backupMarksRoundTripAsOptionalUtcColumns() {
        val header = BatteryStore.EXPORT_COLUMNS
        val parseTime = CsvCodec.utcParser()
        assertEquals(listOf("abandoned_utc", "deleted_utc"), header.takeLast(2))
        val oldHeader = header.dropLast(2)
        val experimentFields = ContextRows.experimentFields(experiment.copy(abandonedMs = 2345), RangeExport::utc)
        val journalFields = ContextRows.journalFields(note.copy(deletedMs = 3456), RangeExport::utc)
        fun read(columns: List<String>, fields: Map<String, String>): Map<String, String> {
            val row = CsvCodec.parseLine(ContextRows.line(columns, fields))
            assertEquals(columns.size, row.size)
            return columns.zip(row).toMap().filterValues { it.isNotEmpty() }
        }
        val run = read(header, experimentFields)
        assertEquals("1970-01-01T00:00:02.345Z", run.getValue("abandoned_utc"))
        assertEquals(2345L, parseTime(run.getValue("abandoned_utc")))
        assertNull(run["end_timestamp_utc"])
        assertNull(run["deleted_utc"])
        val journal = read(header, journalFields)
        assertEquals("1970-01-01T00:00:03.456Z", journal.getValue("deleted_utc"))
        assertEquals(note.copy(id = 0, deletedMs = 3456), ContextRows.journal(journal::get, parseTime))
        assertNull(journal["abandoned_utc"])
        assertNull(read(oldHeader, experimentFields)["abandoned_utc"])
        val oldJournal = read(oldHeader, journalFields)
        assertEquals(note.copy(id = 0), ContextRows.journal(oldJournal::get, parseTime))
    }

    @Test fun visibleQueriesAndEndGuardsExcludeRemovedRows() {
        val store = source("BatteryStore")
        val active = store.bodyOf("activeExperiment")
        assertTrue(active.contains("""experiments(1, "end_ms IS NULL")"""))
        val experiments = store.bodyOf("experiments")
        assertTrue("Experiment list must hide abandoned rows",
            experiments.contains("""queryExperiments(limit, if (where == null) "abandoned_ms IS NULL" else "(${'$'}where) AND abandoned_ms IS NULL")"""))
        assertTrue(store.bodyOf("queryExperiments").contains("""query("experiments", null, where,"""))
        assertTrue("Journal list must hide deleted notes",
            store.bodyOf("journal").contains("""queryJournal(limit, "deleted_ms IS NULL")"""))
        assertTrue(store.bodyOf("queryJournal").contains("""query("context_journal", null, where,"""))
        val open = "id=? AND end_ms IS NULL AND abandoned_ms IS NULL"
        assertTrue(store.bodyOf("finishExperiment").contains(open))
        assertTrue(store.bodyOf("abandonExperiment").contains("markExperimentAbandoned("))
        assertTrue(store.bodyOf("markExperimentAbandoned").contains(open))
        assertTrue(store.bodyOf("deleteJournal").contains("markJournalDeleted("))
        assertTrue(store.bodyOf("markJournalDeleted").contains("id=? AND deleted_ms IS NULL"))
        assertTrue(store.bodyOf("startExperiment").contains("activeExperiment() == null"))
        assertFalse(store.contains("delete(\"experiments\""))
        assertFalse(store.contains("delete(\"context_journal\""))
    }

    @Test fun callersUseFilteredReadsAndStatsVersionTracksBothMarks() {
        val sql = source("BatteryStore").bodyOf("statsVersion")
        assertTrue(sql.contains("MAX(id) FROM context_journal WHERE deleted_ms IS NULL"))
        assertTrue(sql.contains("COUNT(*) FROM context_journal WHERE deleted_ms IS NULL"))
        assertTrue(sql.contains("COUNT(abandoned_ms) FROM experiments"))
        assertTrue(sql.contains("COUNT(deleted_ms) FROM context_journal"))
        val poll = source("BatteryPollService")
        assertTrue(poll.bodyOf("abandonOverdueTest").contains("store.activeExperiment()"))
        assertTrue(poll.bodyOf("afterImport").contains("store.activeExperiment()"))
        assertTrue(source("MainActivity").contains("store.experimentsOn(ringId)"))
        assertTrue(source("StatsActivity").contains("store.journal(Int.MAX_VALUE)"))
    }

    @Test fun restoreAndBackupReadAllRowsAndRestoreUsesGuardedUpdates() {
        val store = source("BatteryStore")
        val restore = store.substringAfter("internal fun importCsv(").substringBefore("private fun csv(")
        val export = store.bodyOf("exportCsv")
        for (body in listOf(restore, export)) {
            assertTrue(body.contains("queryExperiments(Int.MAX_VALUE, null)"))
            assertTrue(body.contains("queryJournal(Int.MAX_VALUE, null)"))
        }
        assertTrue(restore.contains("markExperimentAbandoned(db, known.id, mark)"))
        assertTrue(restore.contains("markJournalDeleted(db, known.id, mark)"))
        assertTrue(restore.contains("id=? AND end_ms IS NULL AND abandoned_ms IS NULL"))
        assertTrue(restore.contains("""get("abandoned_utc")"""))
    }

    @Test fun versionEightAddsNullableColumnsToExistingAndFreshDatabases() {
        val store = source("BatteryStore")
        assertTrue(store.contains("""SQLiteOpenHelper(context.applicationContext, "battery_lab.db", null, 8)"""))
        assertTrue(store.bodyOf("onUpgrade").contains("if (oldVersion < 8) addV8Columns(db)"))
        assertTrue(store.bodyOf("onCreate").contains("addV8Columns(db)"))
        val migration = store.bodyOf("addV8Columns")
        assertTrue(migration.contains("ALTER TABLE experiments ADD COLUMN abandoned_ms INTEGER\""))
        assertTrue(migration.contains("ALTER TABLE context_journal ADD COLUMN deleted_ms INTEGER\""))
    }

    private fun String.bodyOf(name: String): String =
        substringAfter("fun $name(", "").substringBefore("\n    }").substringBefore("\n    fun ")
            .substringBefore("\n    private fun ").substringBefore("\n    override fun ")

    private fun source(name: String): String {
        val path = "src/main/java/com/batterylab/personal/$name.kt"
        return listOf(File(path), File("app/$path")).first { it.isFile }.readText()
    }
}
