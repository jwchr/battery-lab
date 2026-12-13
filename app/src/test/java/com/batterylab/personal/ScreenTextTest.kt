package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Locale
import java.util.TimeZone

class ScreenTextTest {
    @Test fun backupOffOffersSetupEvenWithAnOldFailure() {
        val card = backupCardText(false, 2, "Monday", singleFile = false)
        assertEquals("Keep a copy in Google Drive.", card.title)
        assertEquals(null, card.tag)
        assertTrue(card.text.startsWith("Pick a folder in Google Drive once"))
        assertFalse(card.text.contains("Last saved"))
    }

    @Test fun healthyBackupShowsSaveStatusAndRetention() {
        val folder = backupCardText(true, 0, "Monday", singleFile = false)
        assertEquals("Backing up to your Drive.", folder.title)
        assertEquals("On", folder.tag)
        assertTrue(folder.text.startsWith("Last saved Monday. Updated about twice a day"))
        assertTrue(folder.text.endsWith("The newest 2 copies are kept."))
        val single = backupCardText(true, 0, null, singleFile = true)
        assertTrue(single.text.startsWith("Waiting for the first save. Each save replaces the one file"))
    }

    @Test fun failedBackupOffersRecoveryAndShowsAnyLastSave() {
        val recovery = "Tap Back up now to try again. If it fails again, the Drive folder may be gone: " +
            "tap Stop backing up, then choose the folder again."
        val card = backupCardText(true, 2, "Monday", singleFile = false)
        assertEquals("The last backup didn't save.", card.title)
        assertEquals("Check", card.tag)
        assertEquals("$recovery Last saved Monday.", card.text)
        assertEquals(recovery, backupCardText(true, 1, null, singleFile = true).text)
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
        assertEquals("FRI 11:50PM", batteryLifeStartLabel(start, sixDaysLater - 1, Locale.US, zone))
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
}
