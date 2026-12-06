package com.batterylab.rf

import org.junit.Test
import java.util.concurrent.SynchronousQueue
import kotlin.concurrent.thread

class ThreadSchedulerTest {
    @Test fun schedulingAfterShutdownReturnsACancellable() {
        val scheduler = ThreadScheduler(SystemClockJvm)
        scheduler.shutdown()
        scheduler.schedule(0) { }.cancel()
    }

    @Test(timeout = 10_000) fun schedulingDuringShutdownDoesNotThrow() {
        val shutdowns = SynchronousQueue<ThreadScheduler>()
        val shutdownThread = thread(isDaemon = true) {
            try {
                repeat(1_000) { shutdowns.take().shutdown() }
            } catch (_: InterruptedException) { }
        }
        try {
            // Race on a fresh scheduler each time so all 1,000 calls can overlap shutdown.
            repeat(1_000) {
                val scheduler = ThreadScheduler(SystemClockJvm)
                shutdowns.put(scheduler)
                scheduler.schedule(0) { }.cancel()
            }
            shutdownThread.join()
        } finally {
            shutdownThread.interrupt()
        }
    }
}
