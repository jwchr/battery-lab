package com.batterylab.personal

import java.io.StringReader
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CsvImportSafetyTest {
    private val now = Instant.parse("2026-12-13T17:00:00Z").toEpochMilli()

    @Test fun timestampsMoreThanOneDayAheadAreSkipped() {
        val tomorrow = Instant.parse("2026-12-14T17:00:00Z").toEpochMilli()
        assertNull(csvImportTimestampSkip(tomorrow, now))
        assertEquals(CsvImportSkip.TOO_FAR_IN_FUTURE, csvImportTimestampSkip(tomorrow + 1, now))
    }

    @Test fun restoreSummaryListsOnlyUnexpectedSkips() {
        assertEquals("Restored 3 readings and 1 tests (duplicates skipped)",
            CsvImportResult(3, 1, mapOf(CsvImportSkip.EXISTING to 9, CsvImportSkip.BLANK to 1)).summary())
        assertEquals("Restored 3 readings and 1 tests (duplicates skipped). Skipped 2 rows: 2 dated more than one day ahead.",
            CsvImportResult(3, 1, mapOf(CsvImportSkip.EXISTING to 9, CsvImportSkip.TOO_FAR_IN_FUTURE to 2)).summary())
    }

    @Test fun oldTimestampsAreNotSkipped() {
        // On-device fixtures use small synthetic times; only future rows are dropped.
        assertEquals(null, csvImportTimestampSkip(100, Instant.parse("2026-12-13T00:00:00Z").toEpochMilli()))
    }

    @Test fun rejectsOverlongHeadersAndRowsIncludingMultilineRows() {
        val limit = CsvImportReader.MAX_RECORD_CHARS
        val line = "x".repeat(limit)
        assertEquals(line, CsvImportReader(StringReader(line)).readRecord())

        val longHeader = CsvImportReader(StringReader("${line}x"))
        assertTrue(assertThrows(BackupLimitException::class.java) { longHeader.readRecord(header = true) }
            .message.orEmpty().contains("$limit characters"))

        val longRow = CsvImportReader(StringReader("$line,extra\n"))
        assertThrows(BackupLimitException::class.java) { longRow.readRecord() }

        val multiline = CsvImportReader(StringReader("\"${line.take(limit / 2)}\r\n${line.take(limit / 2)}\""))
        assertThrows(BackupLimitException::class.java) { multiline.readRecord() }
    }

    @Test fun rowLimitExcludesTheHeaderAndStopsAtTheFirstExtraRow() {
        fun rows(csv: String) = CsvImportReader(StringReader(csv), maxRows = 2).also {
            assertEquals("header", it.readRecord(header = true))
            assertEquals("first", it.readRecord())
            assertEquals("", it.readRecord())
        }
        assertNull(rows("header\r\nfirst\r\n\r\n").readRecord())
        val overLimit = rows("header\r\nfirst\r\n\r\nextra")
        assertTrue(assertThrows(BackupLimitException::class.java) { overLimit.readRecord() }
            .message.orEmpty().contains("2 rows"))
    }

    @Test fun quotedNewlinesAndEscapedQuotesStillFormOneRow() {
        val rows = CsvImportReader(StringReader("a,\"two\r\n\"\"lines\"\"\",c\rnext\n"), maxRows = 2)
        assertEquals("a,\"two\n\"\"lines\"\"\",c", rows.readRecord())
        assertEquals("next", rows.readRecord())
        assertNull(rows.readRecord())
    }
}
