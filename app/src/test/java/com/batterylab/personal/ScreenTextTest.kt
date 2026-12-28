package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Locale
import java.util.TimeZone

class ScreenTextTest {
    private val now = Instant.parse("2026-12-09T12:00:00Z").toEpochMilli()

    @Test fun backupOffOffersSetupEvenWithAnOldFailure() {
        val card = backupCardText(false, 2, "Monday", singleFile = false, now - 49 * 3_600_000L, now)
        assertEquals("Keep a copy in Google Drive.", card.title)
        assertEquals(null, card.tag)
        assertTrue(card.text.startsWith("Pick a folder in Google Drive once"))
        assertFalse(card.text.contains("Last saved"))
    }

    @Test fun healthyBackupShowsSaveStatusAndRetention() {
        val folder = backupCardText(true, 0, "Monday", singleFile = false, now - 3_600_000L, now)
        assertEquals("Backing up to your Drive.", folder.title)
        assertEquals("On", folder.tag)
        assertTrue(folder.text.startsWith("Last saved Monday. Updated about twice a day"))
        assertTrue(folder.text.endsWith("The newest 2 copies are kept."))
        val single = backupCardText(true, 0, null, singleFile = true, null, now)
        assertTrue(single.text.startsWith("Waiting for the first save. Each save replaces the one file"))
    }

    @Test fun failedBackupOffersRecoveryAndShowsAnyLastSave() {
        val recovery = "Tap Back up now to try again. If it fails again, the Drive folder may be gone: " +
            "tap Stop backing up, then choose the folder again."
        val card = backupCardText(true, 2, "Monday", singleFile = false, now - 49 * 3_600_000L, now)
        assertEquals("The last backup didn't save.", card.title)
        assertEquals("Check", card.tag)
        assertEquals("$recovery Last saved Monday.", card.text)
        assertEquals(recovery, backupCardText(true, 1, null, singleFile = true, null, now).text)
    }

    @Test fun backupChecksOnlyAfterTwoDaysWithoutASave() {
        val at47Hours = backupCardText(true, 0, "Monday", singleFile = false, now - 47 * 3_600_000L, now)
        val at48Hours = backupCardText(true, 0, "Monday", singleFile = false, now - 48 * 3_600_000L, now)
        val at49Hours = backupCardText(true, 0, "Monday", singleFile = false, now - 49 * 3_600_000L, now)
        assertEquals("On", at47Hours.tag)
        assertEquals("On", at48Hours.tag)
        assertEquals("Check", at49Hours.tag)
        assertEquals("Tap Back up now to save a fresh copy. Last saved Monday.", at49Hours.text)
    }

    @Test fun storageFailuresGiveStepsToReopenHistory() {
        val expected = "Battery Lab couldn't open its saved history. Your phone may be low on storage. " +
            "Free some space, then reopen the app."
        for (name in listOf("SQLiteDatabaseCorruptException", "SQLiteDiskIOException", "SQLiteFullException")) {
            assertEquals(name, expected, historyLoadMessage(name))
        }
    }

    @Test fun otherLoadFailuresAskTheUserToRetry() {
        assertEquals("Couldn't read the stored history. Try again in a moment.",
            historyLoadMessage("SQLiteDatabaseLockedException"))
    }

    @Test fun intentFailuresUseTheMessageForTheAction() {
        assertEquals("This phone doesn't have that settings screen.", SETTINGS_SCREEN_UNAVAILABLE)
        assertEquals("No app on this phone can share that.", SHARE_UNAVAILABLE)
    }

    @Test fun experimentStatusDistinguishesRunningSetAsideAndCompletedTests() {
        val experiment = Experiment(1, "ring", "baseline", 1L, 85, null, null)
        val running = ExperimentResult(experiment, null, null, "Still running")
        assertEquals("(still running)", experimentStatusText(running))
        assertEquals("(set aside)", experimentStatusText(running.copy(experiment = experiment.copy(abandonedMs = 2L))))
        val ended = running.copy(experiment = experiment.copy(endMs = 2L, endPct = 79))
        assertEquals("(set aside: Charged during the run)", experimentStatusText(ended.copy(quarantine = "Charged during the run")))
        assertEquals("(1.25% per hour)", experimentStatusText(ended.copy(quarantine = null, endpointRate = 1.25)))
    }

    @Test fun readingSourcesUseFriendlyLabels() {
        assertEquals("Samsung widget", readingSourceLabel("samsung_widget"))
        assertEquals("Ring over Bluetooth", readingSourceLabel("ring_ble"))
        assertEquals("Android", readingSourceLabel("android"))
        assertEquals("Watch app", readingSourceLabel("wear_os"))
        assertEquals("Your entry", readingSourceLabel("manual_widget"))
        assertEquals("Other source", readingSourceLabel("unrecognized"))
        assertEquals("Other source", readingSourceLabel(null))
    }

    @Test fun stretchLabelSwitchesFromCompactLocalTimeToDateAtSixDays() {
        val start = Instant.parse("2026-12-05T04:50:00Z").toEpochMilli()
        val sixDaysLater = start + 6 * 86_400_000L
        val zone = TimeZone.getTimeZone("America/New_York")
        assertEquals("FRI 11PM", batteryLifeStartLabel(start, sixDaysLater - 1, Locale.US, zone))
        assertEquals("DEC 4", batteryLifeStartLabel(start, sixDaysLater, Locale.US, zone))
    }

    @Test fun onlyMatchingCsvCopiesOlderThanAnHourAreStale() {
        val now = 7_200_000L
        val hourAgo = now - 3_600_000L
        for (prefix in listOf("battery-export-", "battery-restore-", "analysis-")) {
            assertTrue(staleCsvCopy("${prefix}1.csv", prefix, hourAgo - 1, now))
            assertFalse(staleCsvCopy("${prefix}1.csv", prefix, hourAgo, now))
            assertFalse(staleCsvCopy("${prefix}1.csv", prefix, now + 1, now))
            assertFalse(staleCsvCopy("${prefix}1.csv.gz", prefix, hourAgo - 1, now))
            assertFalse(staleCsvCopy("other.csv", prefix, hourAgo - 1, now))
        }
    }

    @Test fun `the lean says which way the estimates ran`() {
        assertEquals("2.1 too high on average", leanText(2.1))   // predicted minus actual above zero
        assertEquals("0.4 too low on average", leanText(-0.4))
        assertEquals("no lean either way", leanText(0.04))
        assertEquals("no lean either way", leanText(-0.04))
        assertEquals("lean unknown", leanText(null))
        assertEquals("lean unknown", leanText(Double.NaN))
    }

    @Test fun `road distance is in miles from a tenth of a mile and feet below it`() {
        assertEquals("0 ft", roadDistanceText(0.0))
        assertEquals("528 ft", roadDistanceText(160.8))
        assertEquals("0.1 mi", roadDistanceText(160.9))
        assertEquals("1.0 mi", roadDistanceText(1609.0))
        assertEquals("12.4 mi", roadDistanceText(20_000.0))
    }

    @Test fun `lift height stays metric`() {
        assertEquals("525 m", liftHeightText(524.6))
        assertEquals("1.0 km", liftHeightText(1000.0))
    }

    @Test fun `the charger loss note shows whether or not a rate is set`() {
        val note = "charger losses add roughly 15\u201320% at the wall."
        assertEquals(true, costCaption("17.0", true).startsWith("At 17.0\u00a2 per kWh, the rate you set.") && costCaption("17.0", true).endsWith(note))
        assertEquals(true, costCaption("17.0", false).contains("U.S. average home price") && costCaption("17.0", false).endsWith(note))
    }

    @Test fun `each graph names the unit its numbers are in`() {
        assertEquals(listOf(null, "mV", "mA", "W", "\u00b0C"), listOf(BatteryGraph.Metric.PERCENT, BatteryGraph.Metric.VOLTAGE,
            BatteryGraph.Metric.CURRENT, BatteryGraph.Metric.POWER, BatteryGraph.Metric.TEMP).map(::graphUnit))
        assertEquals(5, BatteryGraph.Metric.values().size)
    }
}
