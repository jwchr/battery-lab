package com.batterylab.personal

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Limits review, Dec 25, 2026: hitting a built-in limit must never drop or hide data without a word. */
class SilentLimitsTest {
    private val hour = 3_600_000L
    private val now = 1_800_000_000_000L
    private val sample = WatchSample(55, now, "Watch", false, runs = 1, failed = 0, stopped = 0, bucket = 40, upMs = 90 * hour)

    private class Store(val previousMs: Long? = null) {
        val saved = mutableListOf<Reading>()
        val log = mutableListOf<String>()
        var broken = false
        fun take(s: WatchSample, nowMs: Long, retry: Boolean = false) = takeWatchSample(s, nowMs, retry, { previousMs },
            { r -> if (broken) error("disk full"); if (r in saved) false else saved.add(r) }, { log += it })
    }

    @Test fun aSampleAheadOfThePhoneClockIsLoggedOnceAndSavedLater() {
        val store = Store()
        val early = now - hour
        assertEquals(WatchTake.TOO_EARLY, store.take(sample, early))
        assertEquals(WatchTake.TOO_EARLY, store.take(sample, early, retry = true))
        assertEquals(listOf("Watch app sample is ahead of the phone's clock; will try it again"), store.log)
        assertEquals(WatchTake.SAVED, store.take(sample, now, retry = true))
        assertEquals(now, store.saved.single().timeMs)
    }

    @Test fun aSampleWhoseSaveFailedIsSavedOnTheNextTry() {
        val store = Store().apply { broken = true }
        assertTrue(runCatching { store.take(sample, now) }.isFailure)
        store.broken = false
        assertEquals(WatchTake.SAVED, store.take(sample, now, retry = true))
        assertEquals(WatchTake.ALREADY_SAVED, store.take(sample, now, retry = true))
        assertEquals(1, store.saved.size)
    }

    @Test fun anUnusableSampleIsLogged() {
        for (bad in listOf(sample.copy(percent = -1), sample.copy(percent = 101), sample.copy(timeMs = 0))) {
            val store = Store()
            assertEquals(WatchTake.UNUSABLE, store.take(bad, now))
            assertEquals(listOf("Watch app sample refused: no usable percent or time"), store.log)
        }
    }

    @Test fun aLongSilenceIsLoggedWithItsReason() {
        val store = Store(previousMs = now - 14 * hour)
        store.take(sample.copy(runs = 4, failed = 2, stopped = 1), now)
        assertEquals(listOf("Watch app was quiet for 14.0 h. Scheduled runs since its last sample, up to this one: 4, 2 failed, " +
            "1 stopped by Android. Standby bucket 40. The Watch did not restart."), store.log)
        assertTrue(watchQuietNote(now - 14 * hour, sample.copy(upMs = hour))!!.endsWith("The Watch restarted in between."))
        assertTrue(watchQuietNote(now - 14 * hour, WatchSample(55, now, "Watch", false))!!.endsWith("This Watch app version doesn't say why."))
        assertNull(watchQuietNote(now - 5 * hour, sample))
        assertNull(watchQuietNote(null, sample))
        assertNull(watchQuietNote(now + hour, sample)) // a late sample, older than the newest one
    }

    @Test fun receiverTriesLeftoversAfterEverySampleAndKeepsEarlyOnes() {
        val receiver = source("WatchReceiver")
        val changed = receiver.substringAfter("override fun onDataChanged(").substringBefore("private fun takeLeftovers")
        assertTrue(changed.substringAfter("return@forEachIsolated").substringAfter("return@forEachIsolated").contains("arrived = true"))
        assertTrue(changed.contains("if (arrived) try { takeLeftovers(store) }"))
        assertTrue(receiver.contains("getDataItems(all, DataClient.FILTER_PREFIX)"))
        assertTrue(receiver.contains("items.release()"))
        assertTrue(receiver.contains("query.addOnSuccessListener { it.release() }"))
        assertTrue(receiver.contains("if (result != WatchTake.TOO_EARLY && path != \"/batterylab/watch\")"))
    }

    @Test fun watchAppCountsWhatArrived() {
        fun at(vararg hoursAgo: Double) = hoursAgo.map { Reading("watch:W", now - (it * hour).toLong(), 50, false, "wear_os") }
        assertNull(WatchAppSamples.of(emptyList(), now))
        assertNull(WatchAppSamples.of(at(23.0, 1.0), now))
        val steady = at(*(0..200).map { it * 2.0 }.toDoubleArray())
        val full = WatchAppSamples.of(steady, now)!!
        assertEquals(84, full.expected)
        assertEquals(85, full.seen)
        assertEquals(2 * hour, full.longestQuietMs)
        // Two days with a 20-hour hole; button presses minutes apart and widget rows don't count.
        val holed = at(48.0, 46.0, 26.0, 25.9, 25.8, 24.0) + at(30.0).map { it.copy(source = "samsung_widget") }
        val cut = WatchAppSamples.of(holed, now)!!
        assertEquals(WatchAppSamples(4, 24, 2, 24 * hour), cut)
        assertEquals("Watch app: 4 of about 24 samples arrived in the last 2 days, longest quiet stretch 24.0 h. " +
            "It is quiet while the Watch is off.", watchAppText(cut))
    }

    @Test fun cutListsSaySo() {
        assertEquals("Unusual", latestTitle("Unusual", 5, 5))
        assertEquals("Unusual (latest 5 of 9)", latestTitle("Unusual", 9, 5))
        assertNull(olderNote(12, 12, "entries", "Kept."))
        assertEquals("Older entries not shown: 3. Kept.", olderNote(15, 12, "entries", "Kept."))
    }

    @Test fun homeSaysWhenAndroidsOwnBackupStopped() {
        val fine = backupCardText(true, 0, "Monday", false, now - hour, now)
        assertEquals("On", fine.tag)
        assertNull(cloudProblemText(restoreHeld = false, full = false))
        val problem = cloudProblemText(restoreHeld = false, full = true)!!
        val full = backupCardText(true, 0, "Monday", false, now - hour, now, problem)
        assertEquals("Check", full.tag)
        assertEquals("${fine.text} $problem", full.text)
        assertEquals("Check", backupCardText(false, 0, null, false, null, now, problem).tag)
        // A restore that ran out of tries matters more: history is missing from this phone.
        assertTrue(cloudProblemText(restoreHeld = true, full = true)!!.contains("couldn't bring all your history back"))
        assertTrue(source("MainActivity").contains("System.currentTimeMillis(), l.cloudProblem)"))
    }

    @Test fun theOverLimitNoteNeitherClearsWronglyNorFlickers() {
        val limit = 25L * 1024 * 1024
        for (was in listOf(true, false)) {
            assertTrue(CloudBackupAgent.fullAfterSizing(limit + 1, limit, was))
            assertFalse(CloudBackupAgent.fullAfterSizing(limit / 2, limit, was))
            // Just under the limit, no limit given, a phone-to-phone copy or no snapshot: the last answer stands.
            assertEquals(was, CloudBackupAgent.fullAfterSizing(limit - 500, limit, was))
            assertEquals(was, CloudBackupAgent.fullAfterSizing(limit + 1, 0, was))
            assertEquals(was, CloudBackupAgent.fullAfterSizing(limit + 1, Long.MAX_VALUE, was))
            assertEquals(was, CloudBackupAgent.fullAfterSizing(0, limit, was))
        }
        val agent = source("CloudBackupAgent")
        val backup = agent.substringAfter("override fun onFullBackup(").substringBefore("override fun")
        // Set before the early return for a waiting restore, since Android may report the limit after that too.
        assertTrue(backup.indexOf("phoneToPhone = data.transportFlags and FLAG_DEVICE_TO_DEVICE_TRANSFER != 0") in 0 until backup.indexOf("return"))
        assertTrue(backup.contains("if (!phoneToPhone) noteFull(this, fullAfterSizing("))
        assertTrue(agent.substringAfter("override fun onQuotaExceeded(").substringBefore("override fun").contains("if (!phoneToPhone) noteFull(this, true)"))
    }

    @Test fun aJournalNoteCannotBeTypedLongerThanWhatIsSaved() {
        assertTrue(source("BatteryStore").contains("title.take(JOURNAL_TITLE_MAX)"))
        assertTrue(source("StatsActivity").contains("LengthFilter(BatteryStore.JOURNAL_TITLE_MAX)"))
    }

    private fun source(name: String) = listOf("src/main/java/com/batterylab/personal/$name.kt",
        "app/src/main/java/com/batterylab/personal/$name.kt").map(::File).first { it.isFile }.readText()
}
