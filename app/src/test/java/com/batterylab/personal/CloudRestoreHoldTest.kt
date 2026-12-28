package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A restore that gave up must not let a shorter local export overwrite the cloud copy. */
class CloudRestoreHoldTest {
    @Test fun bestEffortSwallowsAFailureAndLetsLaterWorkRun() {
        bestEffort { throw AssertionError("Synthetic write failure") }
        var logged = false
        bestEffort { logged = true }
        assertTrue(logged)
    }

    @Test fun shorterLocalHistoryKeepsTheHeldRestore() {
        assertFalse(CloudBackupAgent.replacesHeld(heldRows = 50_000, freshRows = 12))
    }

    @Test fun equalOrLongerLocalHistoryReplacesIt() {
        assertTrue(CloudBackupAgent.replacesHeld(heldRows = 50_000, freshRows = 50_000))
        assertTrue(CloudBackupAgent.replacesHeld(heldRows = 50_000, freshRows = 50_001))
    }

    private fun rows(csv: String) = CloudBackupAgent.historyRows(java.io.StringReader(csv).buffered())

    @Test fun onlyReadingAndExperimentRowsCount() {
        val header = "kind,device,mode_or_source,timestamp_utc,percentage\n"
        val held = header + "reading,\"phone\",\"android\",2026-11-01T00:00:00.000Z,80\n".repeat(5) +
            "experiment,\"ring:samsung_widget\",baseline,2026-11-01T00:00:00.000Z,90\n"
        // A shorter history padded with forecast rows and a multi-line journal note.
        val fresh = header + "reading,\"phone\",\"android\",2026-11-02T00:00:00.000Z,70\n".repeat(2) +
            "forecast,\"phone\",,2026-11-02T00:00:00.000Z,70\n".repeat(20) +
            "journal,\"phone\",,2026-11-02T00:00:00.000Z,,\"line one\nreading,not a row\nline three\"\n"
        assertEquals(6, rows(held))
        assertEquals(2, rows(fresh))
        assertFalse(CloudBackupAgent.replacesHeld(rows(held), rows(fresh)))
        assertEquals(0, rows(""))
    }

    @Test fun futureDatedSkipsKeepTheRestorePendingAndCountATry() {
        val clockBehind = CsvImportResult(10, 1, mapOf(CsvImportSkip.TOO_FAR_IN_FUTURE to 4, CsvImportSkip.EXISTING to 2))
        assertEquals(1, CloudBackupAgent.triesAfterFutureSkips(clockBehind, tries = 0))
        assertEquals(3, CloudBackupAgent.triesAfterFutureSkips(clockBehind, tries = 2))
    }

    @Test fun otherSkipsFinishTheRestore() {
        val clean = CsvImportResult(10, 1, mapOf(CsvImportSkip.EXISTING to 2, CsvImportSkip.DAMAGED to 1))
        assertEquals(null, CloudBackupAgent.triesAfterFutureSkips(clean, tries = 0))
        assertEquals(null, CloudBackupAgent.triesAfterFutureSkips(CsvImportResult(0, 0, emptyMap()), tries = 1))
    }

    /** Runs a backup over a held restore of [heldRows] rows; [duringExport] is what else happens meanwhile. */
    private fun backUp(heldRows: Int, freshRows: Int, duringExport: (java.io.File) -> Unit = {}): Triple<Int, Boolean, String?> {
        val dir = java.nio.file.Files.createTempDirectory("hold").toFile()
        try {
            fun csv(rows: Int) = "kind,device\n" + "reading,\"phone\"\n".repeat(rows)
            val file = java.io.File(dir, CloudBackupAgent.FILE)
            val held = java.io.File(dir, "restore.held")
            BackupStreams.writeGzip(file.outputStream()) { it.write(csv(heldRows)) }
            held.writeText("3")
            val note = CloudBackupAgent.saveSnapshot(dir) { out ->
                out.write(csv(freshRows))
                duringExport(held)
            }
            assertEquals("no leftover working file", false, java.io.File(dir, CloudBackupAgent.FILE + ".tmp").exists())
            return Triple(CloudBackupAgent.heldRowsOrNull(file)!!, held.exists(), note)
        } finally { dir.deleteRecursively() }
    }

    @Test fun aHoldThatEndsDuringTheBackupStillProtectsTheLongerCopy() {
        // A restore from Home finished and ended the hold after this export had read the shorter history.
        val (rows, _, note) = backUp(heldRows = 100, freshRows = 99) { held -> assertTrue(held.delete()) }
        assertEquals(100, rows)
        assertEquals("Cloud backup kept the restored copy (local history still shorter)", note)
    }

    @Test fun theBackupKeepsOrReplacesAHeldCopyByLength() {
        assertEquals(Triple(100, true, "Cloud backup kept the restored copy (local history still shorter)"), backUp(100, 99))
        assertEquals(Triple(100, false, null), backUp(100, 100))
        assertEquals(Triple(150, false, null), backUp(100, 150))   // 150 rows: the fresh copy really took its place
    }
}
