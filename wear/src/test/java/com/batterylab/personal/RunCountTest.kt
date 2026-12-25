package com.batterylab.personal

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Limits review, Dec 25, 2026: a run that fails or is stopped used to leave no trace anywhere. */
class RunCountTest {
    private val job = listOf(File("src/main/java/com/batterylab/personal/WatchBatteryJob.kt"),
        File("wear/src/main/java/com/batterylab/personal/WatchBatteryJob.kt")).first { it.isFile }.readText()

    private val saved = mutableMapOf<String, Int>()
    private val counts = RunCounts({ saved[it] ?: 0 }, { key, n -> saved[key] = n })
    private fun runs(runs: Int, failed: Int, stopped: Int) = mapOf("runs" to runs, "failed" to failed, "stopped" to stopped)

    @Test fun countsGoOutWithTheNextSampleAndThenRestart() {
        counts.add(RunCounts.RUNS); counts.add(RunCounts.FAILED)
        counts.add(RunCounts.RUNS)
        val sending = counts.now()
        assertEquals(runs(2, 1, 0), sending)
        counts.delivered(sending)
        assertEquals(runs(0, 0, 0), counts.now())
    }

    @Test fun aStopWhileTheSampleIsOnItsWayGoesOutWithTheNextOne() {
        counts.add(RunCounts.RUNS)
        val sending = counts.now()
        counts.add(RunCounts.STOPPED)
        counts.delivered(sending)
        assertEquals(runs(0, 0, 1), counts.now())
        counts.delivered(sending) // never below zero
        assertEquals(runs(0, 0, 1), counts.now())
    }

    @Test fun everyRunIsCountedOnceAsSentFailedOrStopped() {
        val start = job.substringAfter("override fun onStartJob(").substringBefore("override fun onStopJob(")
        assertTrue(start.indexOf("add(RunCounts.RUNS)") in 0 until start.indexOf("WatchReporter.send(this)"))
        assertTrue(start.substringAfter("gate.finish {").substringBefore("jobFinished(")
            .contains("if (outcome != SendOutcome.SENT) WatchReporter.runCounts(this).add(RunCounts.FAILED)"))
        assertEquals(2, start.split("add(RunCounts.").size - 1)
        assertTrue(job.substringAfter("override fun onStopJob(").contains("add(RunCounts.STOPPED)"))
        assertTrue(job.contains("for ((key, count) in sending) dataMap.putInt(key, count)"))
        assertTrue(job.contains("if (outcome == SendOutcome.SENT) counts.delivered(sending)"))
    }
}
