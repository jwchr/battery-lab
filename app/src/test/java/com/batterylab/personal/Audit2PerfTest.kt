package com.batterylab.personal

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.ZoneId

class Audit2PerfTest {
    private fun source(name: String): String {
        val path = "src/main/java/com/batterylab/personal/$name.kt"
        return listOf(File(path), File("app/$path")).first { it.isFile }.readText()
    }

    @Test fun statsReusesTheResultUntilAnInputChanges() {
        val cache = StatsCache<StatsActivity.CacheKey, Any>()
        val history = BatteryStore.StatsVersion(1, 2, 3, 4, 5, 6, 7)
        val key = StatsActivity.CacheKey(history, GapLimits(), SectionResult.Ok(true), SectionResult.Ok("sample.a"),
            15.0, false, ZoneId.of("UTC"), 100)
        val original = cache.get(key) { Any() }
        assertSame(original, cache.get(key.copy()) { error("Recomputed with unchanged inputs") })
        val changed = listOf(
            key.copy(history = history.copy(readingId = 2)),
            key.copy(history = history.copy(forecastCount = 3)),
            key.copy(history = history.copy(forecastEdits = 4)),
            key.copy(history = history.copy(journalCount = 4)),
            // A delete or prune leaves the newest id alone but changes the count.
            key.copy(history = history.copy(readingCount = 9)),
            key.copy(history = history.copy(probeCount = 9)),
            key.copy(history = history.copy(probeId = 7)),
            key.copy(history = history.copy(capabilityTime = 8)),
            key.copy(hiddenApps = SectionResult.Ok("sample.b")),
            key.copy(usageGranted = SectionResult.Ok(false)),
            key.copy(gaps = GapLimits.forInterval(30)),
            key.copy(rate = 20.0),
            key.copy(rateIsSet = true),
            key.copy(zone = ZoneId.of("America/New_York")),
            key.copy(timeBucket = 101)
        )
        for (next in changed) {
            val before = cache.get(key) { Any() }
            val after = cache.get(next) { Any() }
            assertNotSame(before, after)
            assertSame(after, cache.get(next) { error("Did not keep the new result") })
        }
    }

    @Test fun statsChecksTheKeyBeforeLoadingHistory() {
        val load = source("StatsActivity").substringAfter("private fun load(): Loaded {")
            .substringBefore("private fun renderTitle")
        val cache = load.substringBefore("val computed = cache.get(key, cacheable = { !it.hasFailedSection() }) {")
        val miss = load.substringAfter("val computed = cache.get(key, cacheable = { !it.hasFailedSection() }) {", "")
        assertTrue(cache.contains("store.statsVersion()"))
        assertTrue(cache.contains("now / 900_000L"))
        assertTrue(miss.contains("store.since("))
        assertTrue(miss.contains("StatsPrecomputer.compute(raw, now)"))
        assertFalse(cache.contains("store.since("))
    }

    @Test fun explicitRefreshReloadsEvenWhenTheCacheKeyIsUnchanged() {
        val cache = StatsCache<Int, Any>()
        val before = cache.get(1) { Any() }
        cache.clear()
        val after = cache.get(1) { Any() }
        assertNotSame(before, after)
        assertSame(after, cache.get(1) { error("Did not cache the refreshed result") })
    }

    @Test fun transactionMarksSuccessOnlyAfterTheBlockAndAlwaysEnds() {
        // The local Android stubs cannot open SQLite. Native nested transactions roll back
        // unless every level calls setTransactionSuccessful before ending.
        val transaction = source("BatteryStore").substringAfter("fun <T> writeTransaction(")
            .substringBefore("private val forecastEdits")
        assertTrue(Regex("""db\.beginTransactionNonExclusive\(\)\s+try \{\s+val result = block\(db\)\s+db\.setTransactionSuccessful\(\)\s+return result\s+} finally \{\s+db\.endTransaction\(\)""")
            .containsMatchIn(transaction))
    }

    @Test fun pollSavesReadingsInTheirOwnBatchBeforeTheAnalysisBatch() {
        val poll = source("BatteryPollService").substringAfter("private fun savePoll(")
            .substringBefore("override fun onStopJob")
        val prepare = poll.substringBefore("store.writeTransaction {")
        val readings = poll.substringAfter("store.writeTransaction {", "").substringBefore("store.writeTransaction {")
        val analysis = poll.substringAfter("store.writeTransaction {", "").substringAfter("store.writeTransaction {", "")
            .substringBefore("contextChanges.applySettings()")
        for (call in listOf("PhoneBattery.read(", "ContextWatcher.prepare(", "UsageSource.granted(")) {
            assertTrue(call, prepare.contains(call))
            assertFalse(call, readings.contains(call) || analysis.contains(call))
        }
        // A failed forecast or capability step must not roll back the readings.
        for (call in listOf("store::append", "saveWidget()", "store.logProbe(")) assertTrue(call, readings.contains(call))
        for (call in listOf("contextChanges.write(", "ForecastKeeper.tick(", "CapabilityProbe.refresh(")) {
            assertTrue(call, analysis.contains(call))
            assertFalse(call, readings.contains(call))
        }
        assertFalse(analysis.contains("prefs.edit()"))
    }

    @Test fun contextSeenWritesImmediatelyForChangesAndAtTheHourForUnchangedVersions() {
        val hour = 3_600_000L
        val lastSeen = 2 * hour
        val seenTimes = listOf(hour, lastSeen)
        assertFalse(ContextWatcher.shouldUpdateSeen(false, seenTimes, lastSeen + hour - 1))
        assertFalse(ContextWatcher.shouldUpdateSeen(false, seenTimes, lastSeen - 1))
        assertTrue(ContextWatcher.shouldUpdateSeen(false, seenTimes, lastSeen + hour))
        assertTrue(ContextWatcher.shouldUpdateSeen(true, seenTimes, lastSeen + 1))
        assertTrue(ContextWatcher.shouldUpdateSeen(false, listOf(0L), 1))
    }

    @Test fun widgetPassesItsSingleLookupThroughToQualityFlagsEvenWhenNull() {
        val widget = source("SamsungWidgetSource").substringAfter("fun <T> withRecording(")
            .substringBefore("private fun recognizePhoneSlot")
        val store = source("BatteryStore")
        val append = store.substringAfter("internal fun append(r: Reading, previous: Reading?)")
            .substringBefore("fun appendIfNew")
        val write = store.substringAfter("private fun writeReading(").substringBefore("private fun values")
        assertEquals(1, Regex("""store\.latestFrom\(""").findAll(widget).count())
        assertTrue(widget.contains("store.append(it, last)"))
        assertTrue(append.contains("writeReading(r, onlyIfNew = false) { previous }"))
        assertEquals(1, Regex("""latestFrom\(""").findAll(write).count())
        assertTrue(Regex("""if \(previous == null\) QualityFlags\.assess\(latestFrom\(r\.device, r\.source\), r\)\s+else QualityFlags\.assess\(previous\(\), r\)""")
            .containsMatchIn(write))
    }
}
