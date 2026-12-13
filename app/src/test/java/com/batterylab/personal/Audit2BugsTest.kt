package com.batterylab.personal

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque
import java.util.Properties

class Audit2BugsTest {
    @get:Rule val files = TemporaryFolder()

    private class PowerQueue(connected: Boolean) {
        var now = 100_000L
        var sample = 1
        var finishes = 0
        val snapshots = mutableListOf<Pair<String, Long>>()
        val saved = mutableListOf<Pair<String, Int>>()
        val io = ArrayDeque<() -> Unit>()
        val timers = mutableMapOf<Long, () -> Unit>()

        init {
            PowerReceiverAsync.runWithSnapshot(
                connected = connected,
                isCurrent = { true },
                snapshot = { trigger ->
                    snapshots += trigger to now
                    val captured = sample
                    val save: () -> Unit = { saved.add(trigger to captured) }
                    save
                },
                logLate = { fail("The plug event was current") },
                finish = { finishes++ },
                postToIo = { io.addLast(it) },
                postDelayed = { delay, task -> timers[now + delay] = task },
                now = { now },
            )
        }

        fun drain() { while (io.isNotEmpty()) io.removeFirst().invoke() }
    }

    @Test fun powerSnapshotsHappenAtReceiptAndAtSettleEvenWithBusyIo() {
        val receiver = source("PowerConnectionReceiver.kt").substringBefore("internal object PowerReceiverAsync")
        assertTrue(receiver.contains("PowerReceiverAsync.runWithSnapshot("))
        assertTrue(receiver.contains("snapshot = { trigger -> snapshot(app, trigger) }"))
        val plug = PowerQueue(connected = true)
        assertEquals(listOf("plug" to 100_000L), plug.snapshots)
        plug.now = 103_500L
        plug.sample = 2
        plug.timers.getValue(plug.now).invoke()
        assertEquals(listOf("plug" to 100_000L, "plug_settled" to 103_500L), plug.snapshots)
        assertTrue(plug.saved.isEmpty())

        plug.now = 107_999L
        plug.sample = 3
        plug.drain()
        assertEquals(listOf("plug" to 1, "plug_settled" to 2), plug.saved)
        plug.timers.getValue(108_000L).invoke()
        assertEquals(1, plug.finishes)

        val unplug = PowerQueue(connected = false)
        assertEquals(listOf("unplug" to 100_000L), unplug.snapshots)
        unplug.now = 107_999L
        unplug.sample = 2
        unplug.drain()
        assertEquals(listOf("unplug" to 1), unplug.saved)
        unplug.timers.getValue(108_000L).invoke()
        assertEquals(1, unplug.finishes)
    }

    @Test fun powerSaveAtDeadlineStillSavesOnTimeSnapshotsEvenIfTheMainTimerHasNotRun() {
        val plug = PowerQueue(connected = true)
        plug.now = 103_500L
        plug.timers.getValue(plug.now).invoke()
        plug.now = 108_000L
        plug.drain()
        assertEquals(2, plug.snapshots.size)
        assertEquals(listOf("plug" to 1, "plug_settled" to 1), plug.saved)
        assertEquals(1, plug.finishes)
        plug.timers.getValue(plug.now).invoke()
        assertEquals(1, plug.finishes)
    }

    @Test fun lateSettledCallbackStillLetsTheOnTimePlugSnapshotSave() {
        val plug = PowerQueue(connected = true)
        plug.now = 106_000L
        plug.timers.getValue(103_500L).invoke()
        plug.drain()
        assertEquals(listOf("plug" to 100_000L), plug.snapshots)
        assertEquals(listOf("plug" to 1), plug.saved)
        assertEquals(1, plug.finishes)
    }

    @Test fun mainActivityExperimentDatabaseCallsAreInsideWorkerBlocks() {
        val home = source("MainActivity.kt")
        val load = home.substringAfter("private fun load(").substringBefore("private fun render(")
        assertTrue(load.contains("store.activeExperiment()"))
        assertTrue(blocks(home, "Background.io.execute").any { home.substring(it).contains("load(widget, includeLab)") })
        val clicks = home.replace(load, "")
        val workers = blocks(clicks, "Background.io.execute")
        for (method in listOf("activeExperiment", "startExperiment", "finishExperiment", "abandonExperiment")) {
            val calls = Regex("""\bstore\.$method\(""").findAll(clicks).toList()
            assertTrue("Missing $method", calls.isNotEmpty())
            for (call in calls) assertTrue("$method must run on the worker", workers.any { call.range.first in it })
        }
        for (lock in blocks(clicks, "synchronized(PollScheduler.experimentLock)")) {
            val criticalSection = clicks.substring(lock)
            assertFalse(criticalSection.contains("Background.onMain"))
            assertFalse(criticalSection.contains("showExperimentResult("))
        }
        for (cancel in Regex("""(?<!fun )\bcancelTestStart\(""").findAll(clicks)) {
            assertTrue("The start cleanup must acquire its lock on the worker", workers.any { cancel.range.first in it })
        }
        assertTrue(clicks.contains("testStartingSinceMs != attempt ->"))
        assertTrue(clicks.contains("if (testStartingSinceMs == attempt)"))
    }

    @Test fun csvRestoreUsesLocalCopyAndCleansUpAfterSuccess() {
        val home = source("MainActivity.kt")
        val restore = home.substringAfter("if (requestCode == RESTORE_CSV").substringBefore("if (requestCode == EXPORT_CSV")
        // The download runs on its own thread; only the local import runs on the shared worker.
        assertFalse(blocks(restore, "Background.io.execute").any { restore.substring(it).contains("withLocalRestoreFile(") })
        assertTrue(blocks(restore, "Thread(").any { restore.substring(it).contains("withLocalRestoreFile(app.cacheDir") })
        assertTrue(blocks(restore, "Background.io.submit(java.util.concurrent.Callable").any {
            restore.substring(it).contains("copy.inputStream().use { BackupStreams.readMaybeGzip(it, store::importCsv) }")
        })

        val cache = files.newFolder()
        var closed = false
        val input = object : java.io.ByteArrayInputStream("sample csv".toByteArray()) {
            override fun close() { closed = true }
        }
        val restored = withLocalRestoreFile(cache, { input }) { copy ->
            assertTrue(closed)
            assertEquals(cache, copy.parentFile)
            copy.readText()
        }
        assertEquals("sample csv", restored)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun csvRestoreCopyAndImportErrorsCleanUpAndCopyErrorNeverImports() {
        val cache = files.newFolder()
        val broken = object : InputStream() {
            private var remaining = 3
            override fun read(): Int {
                if (remaining-- > 0) return 42
                throw IOException("provider read failed")
            }
        }
        val copyError = assertThrows(IOException::class.java) {
            withLocalRestoreFile(cache, { broken }) { fail("A partial copy must never be imported") }
        }
        assertEquals("provider read failed", copyError.message)
        assertTrue(cache.listFiles()!!.isEmpty())

        val importError = assertThrows(IOException::class.java) {
            withLocalRestoreFile(cache, { "sample csv".byteInputStream() }) { copy ->
                assertEquals("sample csv", copy.readText())
                throw IOException("import failed")
            }
        }
        assertEquals("import failed", importError.message)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun privateAppsFailedWriteLeavesTheCompletePreviousList() {
        val dir = files.newFolder()
        val list = File(dir, "private_apps.txt")
        val old = "test.package.one\ntest.package.two\n"
        list.writeText(old)

        assertThrows(IOException::class.java) {
            writePrivateAppsAtomically(list) { out ->
                out.write("test.package.one\n".toByteArray())
                assertEquals(old, list.readText())
                throw IOException("short write")
            }
        }
        assertEquals(old, list.readText())
        assertEquals(listOf(list), dir.listFiles()!!.toList())

        val updated = old + "test.package.three\n"
        writePrivateAppsAtomically(list) { it.write(updated.toByteArray()) }
        assertEquals(updated, list.readText())
        assertEquals(listOf(list), dir.listFiles()!!.toList())
    }

    @Test fun privacyUpdatesAreQueuedBeforeTheStatsRefresh() {
        val usage = source("DrainAnalysis.kt")
        val hide = usage.substringAfter("fun hideApps(").substringBefore("fun unhideAll(")
        assertTrue(blocks(hide, "Background.io.execute").any {
            hide.substring(it).contains("writePrivateAppsAtomically(")
        })
        val stats = source("StatsActivity.kt")
        val render = stats.substringAfter("private fun render(").substringBefore("\n    private fun ")
        assertTrue(render.contains("Background.io.execute"))
    }

    @Test fun versionStampDisablesGradleConfigurationCache() {
        val file = listOf(File("../gradle.properties"), File("gradle.properties")).first { it.isFile }
        val props = Properties().apply { file.inputStream().use { load(it) } }
        assertEquals("false", props.getProperty("org.gradle.configuration-cache"))
    }

    private fun window(readings: List<Reading>) = HomeHistory.lifeWindowWeeks(
        HomeHistory.life(readings.filter { it.timeMs >= now - 8 * week }, gaps, weekOf(now), ::weekOf),
        now - 8 * week, ::weekOf)

    @Test fun homeLifeWindowUsesEightWeeksWhenEverythingShownIsWhole() {
        assertEquals(8, window(history(0, 1, 2, 3, 4, 5, 6, 7)))
    }

    @Test fun homeLifeWindowWidensWhenTooFewStretchesOrAShownWeekIsCut() {
        assertEquals(26, window(history(1, 2, 3, 4)))
        assertEquals(26, window(history(1, 2, 3)))
        assertEquals(26, window(emptyList()))
        // Five stretches, but the oldest shown weekly bar is the oldest stretch's own week.
        assertEquals(26, window(history(0, 1, 2, 3, 4, 5)))
        // A stretch crossing the window start is cut; it must not count as a whole one.
        assertEquals(26, window(crossingStart() + history(0, 1, 2, 3)))
    }

    @Test fun homeLifeDisplayMatchesFullHistoryOnDenseSparseAndCutFixtures() {
        for (readings in listOf(history(0, 1, 2, 3, 4, 5, 6, 7, 10, 18), history(0, 1, 2, 3, 4, 5, 10, 18),
                history(0, 1, 2, 10, 18), crossingStart() + history(0, 1, 2, 3, 4, 5, 6))) {
            fun life(weeks: Int) = HomeHistory.life(readings.filter { it.timeMs >= now - weeks * week },
                gaps, weekOf(now), ::weekOf)
            val actual = life(window(readings))
            val old = life(26)
            assertEquals(old.stretches.takeLast(4), actual.stretches.takeLast(4))
            assertEquals(old.weeks, actual.weeks)
            assertEquals(old.capacityMah, actual.capacityMah)
            assertEquals(4000.0, actual.capacityMah!!, 1e-9)
        }
    }

    /** One discharge from 2 hours before the 8-week window start to 2 hours after it. */
    private fun crossingStart(): List<Reading> = (-2..2).map { h ->
        val percent = 80 - 5 * (h + 2)
        Reading("phone", now - 8 * week + h * hour, percent, false, "test", remainingUah = percent * 40_000)
    }

    private val hour = 3_600_000L
    private val week = 168 * hour
    private val now = 30 * week + 8 * hour
    private val gaps = GapLimits(2 * hour, 8 * hour)

    private fun weekOf(timeMs: Long) = timeMs / week * week

    private fun history(vararg weeksAgo: Int): List<Reading> = weeksAgo.sortedDescending().flatMap { offset ->
        (0..4).map { h ->
            val percent = 80 - 5 * h
            Reading("phone", weekOf(now) - offset * week + h * hour, percent, false, "test",
                remainingUah = percent * 40_000)
        }
    }

    private fun source(name: String): String {
        val relative = "src/main/java/com/batterylab/personal/$name"
        return listOf(File(relative), File("app/$relative")).first { it.isFile }.readText()
    }

    private fun blocks(source: String, call: String): List<IntRange> =
        Regex(Regex.escape(call) + """\s*\{""").findAll(source).map { match ->
            val start = match.range.last
            var depth = 1
            var end = start
            while (depth > 0 && ++end < source.length) {
                when (source[end]) {
                    '{' -> depth++
                    '}' -> depth--
                }
            }
            assertEquals("Unclosed $call", 0, depth)
            start..end
        }.toList()

    @Test fun onTimeSnapshotsAreSavedEvenWhenTheWorkerIsBusyPastTheDeadline() {
        val plug = PowerQueue(connected = true)
        plug.sample = 2
        plug.now += 3_500
        plug.timers.remove(100_000L + 3_500)!!.invoke()
        plug.now += 6_000
        plug.timers.remove(100_000L + PowerReceiverAsync.DEADLINE_MS)!!.invoke()
        assertEquals(1, plug.finishes)
        plug.drain()
        assertEquals(listOf("plug" to 1, "plug_settled" to 2), plug.saved)
        assertEquals(1, plug.finishes)
    }

    @Test fun manualRingReadIsRefusedWhileATestIsStarting() {
        val home = source("MainActivity.kt")
        val read = home.substringAfter("button(\"Read Ring battery now\")").substringBefore("button(")
        assertTrue(read.contains("synchronized(PollScheduler.experimentLock)"))
        assertTrue(read.indexOf("if (startPendingNow()) false") in 0 until read.indexOf("store.activeExperiment()"))
        assertTrue(read.contains("!pendingAfterRetiringExpired(applicationContext) && ExperimentEndpoint.bleAllowed(mode)"))
        assertTrue(read.contains("if (allowed && !startPendingNow()) readRing"))
    }

    @Test fun ringChoiceAndMonitoringSwitchAreRefusedWhileATestIsStarting() {
        val home = source("MainActivity.kt")
        val choose = home.substringAfter("Choose your already-paired Galaxy Ring").substringBefore("Background.onMain")
        assertTrue(choose.indexOf("if (startPendingNow()) false") in 0 until choose.indexOf("store.activeExperiment()"))
        assertTrue(choose.contains("if (pendingAfterRetiringExpired(app) || active != null) false"))
        val toggle = home.substringAfter("private fun setRingMonitoring(").substringBefore("Background.onMain")
        assertTrue(toggle.indexOf("if (startPendingNow()) false") in 0 until toggle.indexOf("store.activeExperiment()"))
        assertTrue(toggle.contains("(!pendingAfterRetiringExpired(app) &&"))
    }

    @Test fun aStartWhoseReplyNeverCameStopsBlockingAfterTheTimeout() {
        val since = 1_000L
        assertTrue(ExperimentEndpoint.startPending(since, since + 1))
        assertFalse(ExperimentEndpoint.startPending(since, since + ExperimentEndpoint.START_PENDING_MS))
        assertTrue(source("MainActivity.kt").contains(
            "private fun startPendingNow() = ExperimentEndpoint.startPending(testStartingSinceMs, android.os.SystemClock.elapsedRealtime())"))
    }

    @Test fun anExpiredStartIsRetiredBeforeRingActionsReopen() {
        val helper = source("MainActivity.kt").substringAfter("private fun pendingAfterRetiringExpired(").substringBefore("\n}\n")
        // The token is cleared, so the late completion (which checks testStartingSinceMs == attempt) can't start a test.
        assertTrue(helper.contains("if (testStartingSinceMs != 0L && !startPendingNow()) {"))
        assertTrue(helper.contains("testStartingSinceMs = 0L"))
        assertTrue(helper.contains("PollScheduler.setRingEnabled(context, testStartingWasMonitoring)"))
        val start = source("MainActivity.kt").substringAfter("private fun continueTestStart(")
        assertTrue(start.contains("testStartingSinceMs != attempt ->"))
    }

    @Test fun monitoringButtonAppliesTheShownAction() {
        val home = source("MainActivity.kt")
        assertTrue(home.substringAfter("Enable Ring monitoring (every").contains("setRingMonitoring(!l.ringEnabled)"))
        val toggle = home.substringAfter("private fun setRingMonitoring(").substringBefore("Background.onMain")
        assertTrue(toggle.contains("PollScheduler.setRingEnabled(app, enable)"))
        assertFalse(toggle.contains("!PollScheduler.ringEnabled(app)"))
    }
}
