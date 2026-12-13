package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlossaryTest {
    private fun rule(section: String, term: String) =
        Glossary.entries.single { it.section == section && it.term == term }.howWorkedOut

    @Test fun capacityCopyDescribesFullReadingPeaksAndDailyTrend() {
        val section = "Phone battery capacity"
        assertTrue(rule(section, "Capacity when full").contains("highest positive counter"))
        val trend = rule(section, "Capacity trend")
        assertTrue(trend.contains("at least 4 different days in each half"))
        assertTrue(trend.contains("3%"))
    }

    @Test fun temperatureCopyDescribesTheValidRangeAndTimeWeighting() {
        for (term in listOf("Average", "Hottest", "Coolest", "While charging")) {
            assertTrue(term, rule("Temperature", term).contains("-40°C through 70°C"))
        }
        for (term in listOf("Average", "While charging")) {
            assertTrue(term, rule("Temperature", term).contains("elapsed time"))
        }
    }

    @Test fun currentTemperatureCopyIncludesSubzeroReadings() {
        assertTrue(rule("Phone battery capacity", "Temperature now").contains("-40°C through 70°C"))
    }

    @Test fun plannerCopyDescribesDurationWeightingAndMeasuredChargeSteps() {
        val section = "Will it last?"
        assertTrue(rule(section, "Hours to reserve").contains("weighted by how long"))
        assertTrue(rule(section, "Likely hours range").contains("weighted by stretch duration"))
        assertTrue(rule(section, "Charge minutes first").contains("measured 10-point charge steps first"))
    }

    @Test fun changeJournalCopyIncludesDozeAndTemperatureThresholds() {
        val rule = rule("Change journal", "Other changes flagged")
        assertTrue(rule.contains("Doze"))
        assertTrue(rule.contains("4°C"))
    }

    @Test fun unusualIdleCopyDescribesTimeInsteadOfReadingCounts() {
        assertTrue(rule("Asleep and idle", "Unusual idle stretches").contains("at least half the measured time"))
    }

    @Test fun chargeCounterCycleCopyNamesTheCapacityUsedByTheStatsScreen() {
        val entry = Glossary.entries.single { it.term == "Charge-counter cycles" }
        assertTrue(entry.howWorkedOut.contains("capacity estimate shown at the top"))
    }

    @Test fun sectionsMatchStats() {
        assertEquals(StatsActivity.SECTION_ICONS.keys, Glossary.entries.map { it.section }.toSet())
    }

    @Test fun fieldsArePresentAndShort() {
        Glossary.entries.forEach { entry ->
            assertTrue(entry.toString(), listOf(entry.section, entry.term, entry.meaning, entry.howWorkedOut).all { it.isNotBlank() })
            assertTrue(entry.term, entry.meaning.length <= 300)
            assertTrue(entry.term, entry.howWorkedOut.length <= 600)
        }
    }

    @Test fun noEmDashes() {
        Glossary.entries.forEach { entry ->
            assertTrue(entry.term, listOf(entry.section, entry.term, entry.meaning, entry.howWorkedOut).none { '\u2014' in it })
        }
    }

    @Test fun termsAreUniqueWithinEachSection() {
        val keys = Glossary.entries.map { it.section to it.term }
        assertEquals(keys.size, keys.toSet().size)
    }
}
