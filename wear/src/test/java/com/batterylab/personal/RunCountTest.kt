package com.batterylab.personal

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Limits review, Dec 25, 2026: a run that fails or is stopped used to leave no trace anywhere. */
class RunCountTest {
    private val job = listOf(File("src/main/java/com/batterylab/personal/WatchBatteryJob.kt"),
        File("wear/src/main/java/com/batterylab/personal/WatchBatteryJob.kt")).first { it.isFile }.readText()

    @Test fun everyRunFailureAndStopIsCountedAndSent() {
        assertEquals(listOf("runs", "failed", "stopped"), WatchReporter.RUN_COUNTS) // the names the phone reads
        val start = job.substringAfter("override fun onStartJob(").substringBefore("override fun onStopJob(")
        assertTrue(start.indexOf("count(this, WatchReporter.RUNS)") in 0 until start.indexOf("WatchReporter.send(this)"))
        assertTrue(start.contains("if (outcome != SendOutcome.SENT) WatchReporter.count(this, WatchReporter.RUNS_FAILED)"))
        assertTrue(job.substringAfter("override fun onStopJob(").contains("count(this, WatchReporter.RUNS_STOPPED)"))
        assertTrue(job.contains("for (key in RUN_COUNTS) dataMap.putInt(key,"))
    }

    @Test fun countsRestartOnlyAfterASampleWasSent() {
        val reset = job.substringAfter("putDataItem(request)").substringBefore("finish(outcome)")
        assertTrue(reset.contains("if (outcome == SendOutcome.SENT)"))
        assertTrue(reset.contains("RUN_COUNTS.forEach { putInt(it, 0) }"))
    }
}
