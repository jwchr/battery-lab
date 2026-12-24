package com.batterylab.personal

import java.io.StringReader
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun impossibleDatesAreRefusedNotRolledIntoARealDate() {
        val parse = CsvCodec.utcParser()
        assertEquals(1_700_000_000_123L, parse(RangeExport.utc(1_700_000_000_123L)))
        assertEquals(Instant.parse("2024-02-29T23:59:59.999Z").toEpochMilli(), parse("2024-02-29T23:59:59.999Z"))
        for (bad in listOf("2026-02-31T10:00:00.000Z", "2026-13-01T10:00:00.000Z", "2026-12-23T25:00:00.000Z",
            "2026-12-23T10:61:00.000Z", "2026-02-29T10:00:00.000Z", "2026-12-23", "not-a-time", "",
            // Anything after the Z, or a time that stops short of it, is damage too.
            "2026-12-23T10:00:00.000Zcorrupt", "2026-12-23T10:00:00.000Z ", "2026-12-23T10:00:00.000Z1",
            "2026-12-23T10:00:00.000", "2026-12-23T10:00:00")) {
            assertNull(bad, parse(bad))
        }
    }

    @Test fun backupTemperaturesKeepOnlyValuesABatteryCouldReport() {
        assertEquals(317, CsvCodec.tempTenths("31.7"))
        assertEquals(-125, CsvCodec.tempTenths("-12.5"))
        assertEquals(0, CsvCodec.tempTenths("0.0"))
        for (bad in listOf("NaN", "Infinity", "-Infinity", "1e300", "5000", "-273.2", "abc", "")) {
            assertNull(bad, CsvCodec.tempTenths(bad))
        }
        assertNull(CsvCodec.tempTenths(null))
    }

    @Test fun forecastRowsWithNumbersThatAreNotNumbersAreDamaged() {
        val parse = CsvCodec.utcParser()
        fun forecast(vararg change: Pair<String, String>): Forecast? {
            val fields = mapOf("device" to "phone", "timestamp_utc" to "2026-12-13T17:00:00.000Z", "percentage" to "50",
                "lab_rate_pp_per_hr" to "5.0", "lab_hours_to_empty" to "10.0", "model_version" to "v1",
                "forecast_status" to "PENDING") + change
            return ContextRows.forecast({ fields[it]?.takeIf(String::isNotEmpty) }, parse)
        }
        assertEquals(5.0, forecast()!!.labRatePerHour, 0.0)
        for (bad in listOf("NaN", "Infinity", "-Infinity", "abc", "")) {
            assertNull(bad, forecast("lab_rate_pp_per_hr" to bad))
            assertNull(bad, forecast("lab_hours_to_empty" to bad))
        }
        // The optional numbers are left out instead; the row itself is still good.
        val partial = forecast("android_hours_to_empty" to "NaN", "actual_2h_pct" to "Infinity", "actual_4h_pct" to "48.5")!!
        assertNull(partial.androidHoursToEmpty)
        assertNull(partial.actual2h)
        assertEquals(48.5, partial.actual4h!!, 0.0)
    }

    @Test fun cutOffBackupSaysWhatHappenedAndWhatToDo() {
        val cutOff = restoreFailureMessage(java.io.EOFException("Unexpected end of ZLIB input stream"))
        assertTrue(cutOff, cutOff.startsWith("Restore stopped: the backup file is cut off or damaged."))
        assertTrue(cutOff, "Pick a complete copy" in cutOff)
        // Only whole chunks are kept, so the message must not promise that everything read was saved.
        assertTrue(cutOff, "Part of it may already be saved" in cutOff)
        assertFalse(cutOff, "Anything read" in cutOff)
        assertEquals(cutOff, restoreFailureMessage(java.util.zip.ZipException("invalid block type")))
        assertEquals("Restore failed: Not a Battery Lab export",
            restoreFailureMessage(IllegalArgumentException("Not a Battery Lab export")))
        assertEquals("Restore failed: A CSV row exceeds the limit of 8192 characters.",
            restoreFailureMessage(BackupLimitException("A CSV row exceeds the limit of 8192 characters.")))
        assertEquals("Restore failed: IllegalStateException", restoreFailureMessage(IllegalStateException()))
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
