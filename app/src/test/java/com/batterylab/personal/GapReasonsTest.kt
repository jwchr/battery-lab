package com.batterylab.personal

import com.batterylab.personal.GapReasons.GapNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GapReasonsTest {
    @Test fun reasonLabelsUseAndroidCodes() {
        val labels = mapOf(
            1 to "Battery Lab was blocked from running",
            2 to "Android moved Battery Lab to a low-priority standby group",
            3 to "Battery Lab's background use is restricted in Settings",
            10 to "Android expected the app wouldn't be opened soon",
            12 to "the phone was dozing, in battery saver, hot, or low on memory",
            13 to "Android delayed it to save battery",
            14 to "Battery Lab used up its background time allowance",
            15 to "a user action, like force stop, paused it",
        )
        labels.forEach { (code, label) -> assertEquals(label, GapReasons.reasonLabel(code)) }
        listOf(-2, -1, 0, 4, 5, 6, 7, 8, 9, 11, 16).forEach {
            assertNull("Reason code $it", GapReasons.reasonLabel(it))
        }
        assertEquals("another Android condition (code 99)", GapReasons.reasonLabel(99))
    }

    @Test fun bucketLabelsUseAndroidCodes() {
        val buckets = mapOf(5 to "exempted", 10 to "active", 20 to "working set", 30 to "frequent",
            40 to "rare", 45 to "restricted")
        buckets.forEach { (code, label) -> assertEquals(label, GapReasons.bucketLabel(code)) }
        assertNull(GapReasons.bucketLabel(50))
    }

    @Test fun explainCountsOnlyInWindowAndKeepsFirstSeenOrderForTies() {
        val history = listOf(
            99L to intArrayOf(1, 1, 1, 14),
            100L to intArrayOf(15, 14, -1),
            120L to intArrayOf(13, 4),
            150L to intArrayOf(13, 14),
            200L to intArrayOf(13, 15),
            201L to intArrayOf(3, 3, 3, 3),
        )

        val note = GapReasons.explain(100L, 200L, 50L, history, 40)

        assertEquals(GapNote(100L, 200L, false, listOf(
            "Android delayed it to save battery",
            "a user action, like force stop, paused it",
            "Battery Lab used up its background time allowance",
        ), "rare"), note)
    }

    @Test fun restartRequiresBootAfterPreviousRun() {
        assertFalse(GapReasons.explain(100L, 200L, 99L, emptyList(), null).restarted)
        assertFalse(GapReasons.explain(100L, 200L, 100L, emptyList(), null).restarted)
        assertTrue(GapReasons.explain(100L, 200L, 101L, emptyList(), null).restarted)
    }

    @Test fun summaryCoversUnknownRestartAndMultipleReasons() {
        val empty = GapNote(100L, 200L, false, emptyList(), null)
        assertEquals("Android didn't say why", GapReasons.summary(empty))
        assertEquals("Android didn't say why", GapReasons.summary(empty.copy(bucket = "active")))
        assertEquals("the phone restarted", GapReasons.summary(empty.copy(restarted = true)))
        val reasons = listOf("Android delayed it to save battery", "Battery Lab used up its background time allowance")
        assertEquals("Android delayed it to save battery; Battery Lab used up its background time allowance (standby group: rare)",
            GapReasons.summary(empty.copy(reasons = reasons, bucket = "rare")))
        assertEquals("the phone restarted; Android delayed it to save battery (standby group: restricted)",
            GapReasons.summary(empty.copy(restarted = true, reasons = reasons.take(1), bucket = "restricted")))
    }

    @Test fun notesRoundTripWithEmptyAndPopulatedFields() {
        val notes = listOf(
            GapNote(100L, 200L, false, emptyList(), null),
            GapNote(201L, 400L, true, listOf("Android delayed it to save battery", "another Android condition (code 99)"), "rare"),
        )
        assertEquals(notes, GapReasons.decode(GapReasons.encode(notes)))
        assertTrue(GapReasons.decode(GapReasons.encode(emptyList())).isEmpty())
        assertTrue(GapReasons.decode(null).isEmpty())
    }

    @Test fun encodingStripsTabAndLineBreaksFromReasons() {
        val note = GapNote(100L, 200L, false, listOf("a\tb\nc\rd", "a second reason"), null)
        assertEquals(listOf(note.copy(reasons = listOf("abcd", "a second reason"))),
            GapReasons.decode(GapReasons.encode(listOf(note))))
    }

    @Test fun decodeSkipsMalformedLinesAndReadsLaterNotes() {
        val first = GapNote(100L, 200L, false, emptyList(), null)
        val last = GapNote(300L, 400L, true, listOf("a reason"), "restricted")
        val text = listOf(GapReasons.encode(listOf(first)), "missing fields", "x\t200\tfalse\t",
            "200\t100\tfalse\t", "200\t300\tyes\t", "200\t9223372036854775808\tfalse\t", "",
            GapReasons.encode(listOf(last))).joinToString("\n")
        assertEquals(listOf(first, last), GapReasons.decode(text))
    }

    @Test fun appendKeepsOnlyTheNewestNotes() {
        val notes = (1L..22L).map { GapNote(it, it + 1L, false, emptyList(), null) }
        assertEquals(notes.takeLast(20), GapReasons.append(notes.dropLast(1), notes.last()))
        assertEquals(notes.takeLast(2), GapReasons.append(notes.dropLast(1), notes.last(), keep = 2))
        assertEquals(emptyList<GapNote>(), GapReasons.append(notes, notes.last(), keep = 0))
    }

    @Test fun olderAndroidSaysReasonUnavailable() {
        val empty = GapReasons.GapNote(0L, 1L, restarted = false, reasons = emptyList(), bucket = null)
        assertEquals("reason unavailable before Android 16", GapReasons.summary(empty, historySupported = false))
        assertEquals("the phone restarted", GapReasons.summary(empty.copy(restarted = true), historySupported = false))
    }

    @Test fun bootCountOverridesWallClockRestartGuess() {
        // A forward clock jump moves the wall-clock boot estimate past the previous run without a restart.
        assertEquals(false, GapReasons.explain(1_000L, 9_000L, bootMs = 5_000L, history = emptyList(), bucket = null,
            restartedByCount = false).restarted)
        assertEquals(true, GapReasons.explain(1_000L, 9_000L, bootMs = 500L, history = emptyList(), bucket = null,
            restartedByCount = true).restarted)
        assertEquals(true, GapReasons.explain(1_000L, 9_000L, bootMs = 5_000L, history = emptyList(), bucket = null).restarted)
    }

    @Test fun sameBootGapsUseTheSteadyClock() {
        // Wall clock jumped 2 h forward, but only 15 min passed: no gap within the same boot.
        assertEquals(15 * 60_000L, GapReasons.sinceLastRun(nowMs = 10_000_000L + 135 * 60_000L, previousMs = 10_000_000L,
            nowElapsedMs = 2_000_000L + 15 * 60_000L, previousElapsedMs = 2_000_000L, sameBoot = true))
        // After a restart or with an unknown boot, only the wall clock is comparable.
        assertEquals(135 * 60_000L, GapReasons.sinceLastRun(10_000_000L + 135 * 60_000L, 10_000_000L, 60_000L, 2_000_000L, sameBoot = false))
        assertEquals(135 * 60_000L, GapReasons.sinceLastRun(10_000_000L + 135 * 60_000L, 10_000_000L, 60_000L, 2_000_000L, sameBoot = null))
        // No stored steady-clock value yet (first run after this update).
        assertEquals(135 * 60_000L, GapReasons.sinceLastRun(10_000_000L + 135 * 60_000L, 10_000_000L, 9_000_000L, 0L, sameBoot = true))
    }
}
