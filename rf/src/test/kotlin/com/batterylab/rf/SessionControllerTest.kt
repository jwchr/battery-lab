package com.batterylab.rf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** T1: the session state machine. Also R12 (nothing left running) and R18 (two probe lines). */
class SessionControllerTest {
    private fun props(dir: File) = Props.parse(File(dir, FileNames.PROPERTIES).readText())

    private fun simulated(seconds: Int = SessionController.DEFAULT_DURATION_S) =
        StartRequest(Scope.MY_LINKS, Provenance.SIMULATED, seconds, streams = { SimulatedStream.pair(1, it) })

    private class Hooks : SessionHooks {
        val lines = mutableListOf<String>()
        override fun started(scope: Scope, plannedS: Int) { lines += ProbeText.start(scope, plannedS) }
        override fun ended(scope: Scope, actualS: Int) { lines += ProbeText.end(scope, actualS) }
    }

    @Test fun startRefusesASecondStartAndStopIsSafeTwice() {
        val hooks = Hooks()
        val (c, sch) = controller(hooks = hooks)
        val first = c.start(simulated()) as StartResult.Started
        assertTrue(c.start(simulated()) is StartResult.Refused)
        assertEquals(Keys.STATE_RECORDING, props(c.store.dir(first.id))[Keys.STATE])
        sch.advanceSeconds(5.0)
        c.stop()
        c.stop()
        val p = props(c.store.dir(first.id))
        assertEquals(Keys.STATE_COMPLETE, p[Keys.STATE])
        assertEquals(StopReason.STOP, p[Keys.STOP_REASON])
        assertEquals("1", p[Keys.FORMAT]); assertEquals("1", p[Keys.MIN_READER])
        assertFalse(c.running)
        // R12: no timer is left after the session.
        assertEquals(1, sch.shutdowns)
        assertEquals(0, sch.pending())
        // R18: exactly two probe lines, scope and duration only.
        assertEquals(listOf("RF session start: scope=my_links duration_s=90", "RF session end: scope=my_links duration_s=5"),
            hooks.lines)
        // A new session can start after the stop.
        assertTrue(c.start(simulated()) is StartResult.Started)
    }

    @Test fun duplicateStreamIdsCloseTheWriterAndRemoveTheFailedSession() {
        val root = newRoot()
        val (c, sch) = controller(root)
        val failedDir = c.store.dir(c.store.newId(sch.wallMs()))
        val events = File(root, "failed-events.csv")
        try {
            val result = c.start(StartRequest(Scope.MY_LINKS, Provenance.SIMULATED, streams = { scheduler ->
                // Keep a link so the buffered header can be checked after the session folder is deleted.
                Files.createLink(events.toPath(), File(failedDir, FileNames.EVENTS).toPath())
                listOf(SimulatedStream("duplicate", 1, scheduler), SimulatedStream("duplicate", 2, scheduler))
            }))
            assertEquals(StartResult.Refused("Could not create the session: IllegalArgumentException"), result)
            assertFalse(failedDir.exists())
            assertEquals(Csv.line(Columns.EVENTS), events.readText())
            assertTrue(c.start(simulated()) is StartResult.Started)
        } finally {
            c.stop()
            root.deleteRecursively()
        }
    }

    @Test fun defaultIs90SecondsAndTheCapIs10Minutes() {
        assertEquals(90, StartRequest(Scope.MY_LINKS, Provenance.SIMULATED, streams = { emptyList() }).durationS)
        assertEquals(600, simulated(3600).durationS)
        val (c, sch) = controller()
        val r = c.start(simulated()) as StartResult.Started
        sch.advanceSeconds(89.9)
        assertTrue(c.running)
        sch.advanceSeconds(0.1)
        assertFalse(c.running)
        val p = props(c.store.dir(r.id))
        assertEquals(StopReason.TIME_LIMIT, p[Keys.STOP_REASON])
        assertEquals("90", p[Keys.DURATION_LIMIT_S])
    }

    @Test fun sizeLimitEndsTheSession() {
        val limit = 6_000L
        val (c, sch) = controller(sizeLimit = limit)
        val r = c.start(simulated()) as StartResult.Started
        sch.advanceSeconds(60.0)
        assertFalse(c.running)
        val dir = c.store.dir(r.id)
        assertEquals(StopReason.SIZE_LIMIT, props(dir)[Keys.STOP_REASON])
        val rows = dir.listFiles()!!.filter { it.name.startsWith("obs_") }.sumOf { it.length() }
        assertTrue(rows < limit)
        assertTrue("headers and metadata count too", dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() } <= limit)
        assertEquals(16L * 1024 * 1024, SessionController.SIZE_LIMIT_BYTES)
    }

    @Test fun finishEnforcesRetentionAfterTheSessionGrows() {
        val root = newRoot()
        val (c, sch) = controller(root)
        try {
            val older = c.store.newId(sch.wallMs() - 1)
            val folder = c.store.dir(older).apply { mkdirs() }
            // A sparse file simulates a nearly full store without writing 200 MB.
            RandomAccessFile(File(folder, "fixture.dat"), "rw").use {
                it.setLength(SessionStore.MAX_TOTAL_BYTES - 4_096L)
            }
            val recent = c.start(simulated(180)) as StartResult.Started
            assertEquals(listOf(older, recent.id), c.store.ids())
            sch.advance(179 * SEC)
            assertTrue(c.store.sizeOf(older) + c.store.sizeOf(recent.id) > SessionStore.MAX_TOTAL_BYTES)
            assertTrue(c.running)
            c.stop()
            assertEquals(listOf(recent.id), c.store.ids())
            assertEquals(Keys.STATE_COMPLETE, props(c.store.dir(recent.id))[Keys.STATE])
        } finally {
            c.stop()
            root.deleteRecursively()
        }
    }

    @Test fun startupKeepsGoingWhenOneInterruptedSessionCannotBeRewritten() {
        val root = newRoot()
        try {
            val store = SessionStore(root)
            fun unfinished(time: Long) = store.dir(store.newId(time)).apply {
                mkdirs()
                File(this, FileNames.PROPERTIES).writeText("${Keys.STATE}=${Keys.STATE_RECORDING}\n")
            }
            val broken = unfinished(10)
            assertTrue(File(broken, FileNames.PROPERTIES + ".tmp").mkdir())
            val healthy = unfinished(20)
            val (c, _) = controller(root)
            assertFalse(c.running)
            assertEquals(Keys.STATE_RECORDING, props(broken)[Keys.STATE])
            assertEquals(Keys.STATE_INTERRUPTED, props(healthy)[Keys.STATE])
            assertEquals(StopReason.INTERRUPTED, props(healthy)[Keys.STOP_REASON])
        } finally { root.deleteRecursively() }
    }

    @Test fun statusSnapshotOmitsTracesAndKeepsTheOtherFields() {
        val (c, sch) = controller()
        c.start(simulated())
        sch.advance(3 * SEC)
        fun check() {
            val full = c.snapshot()!!
            assertTrue(full.streams.any { it.trace.isNotEmpty() })
            assertEquals(full.copy(streams = full.streams.map { it.copy(trace = emptyList()) }),
                c.snapshot(includeTrace = false))
        }
        check()
        c.stop()
        check()
    }

    /** Fails after three seconds through its sink. */
    private class FailingStream(private val sch: Scheduler) : Stream {
        override val id = "flaky"
        override val kind = Kinds.SIMULATED
        override val nominalRateHz = 1.0
        @Volatile var stops = 0
        override fun start(sink: StreamSink) {
            sch.schedule(3 * SEC) { sink.failed("radio_error") }
        }
        override fun stop() { stops++ }
    }

    @Test fun aStreamErrorEndsOnlyThatStream() {
        val (c, sch) = controller()
        var flaky: FailingStream? = null
        val r = c.start(StartRequest(Scope.MY_LINKS, Provenance.SIMULATED, 20, streams = {
            listOf(SimulatedStream("steady", 3, it), FailingStream(it).also { f -> flaky = f })
        })) as StartResult.Started
        sch.advanceSeconds(5.0)
        assertTrue(c.running)
        // The failed stream is stopped on its own thread.
        val t0 = System.nanoTime()
        while (flaky!!.stops == 0 && System.nanoTime() - t0 < 2_000_000_000L) Thread.sleep(5)
        assertEquals(1, flaky!!.stops)
        val rowsAt5 = c.snapshot()!!.streams.first { it.id == "steady" }.rows
        assertEquals(Status.ERROR, c.snapshot()!!.streams.first { it.id == "flaky" }.status)
        sch.advanceSeconds(5.0)
        assertTrue(c.snapshot()!!.streams.first { it.id == "steady" }.rows > rowsAt5)
        c.stop()
        val events = SessionReader.events(c.store.dir(r.id))
        assertTrue(events.rows.any { events.cell(it, "stream") == "flaky" && events.cell(it, "value") == Status.ERROR })
    }

    /** Closes files of the running session under it, so the next write to disk fails as on full storage. */
    private fun breakFiles(c: SessionController, name: String) {
        fun field(o: Any, name: String): Any = o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o)
        val writer = field(field(c, "active"), "writer")
        val files = field(writer, name).let { if (it is Map<*, *>) it.values.toList() else listOf(it) }
        files.forEach { (field(it!!, "stream") as java.io.OutputStream).close() }
    }

    private fun assertEndedInterrupted(c: SessionController, sch: FakeScheduler, id: String) {
        assertFalse(c.running)
        assertEquals(0, sch.pending())
        assertEquals(StopReason.INTERRUPTED, c.snapshot()!!.stopReason)
        val p = props(c.store.dir(id))
        assertEquals(Keys.STATE_INTERRUPTED, p[Keys.STATE])
        assertEquals(StopReason.INTERRUPTED, p[Keys.STOP_REASON])
        assertTrue(c.start(simulated()) is StartResult.Started)
        c.stop()
    }

    @Test fun aFlushThatFailsEndsTheSessionAsInterrupted() {
        val (c, sch) = controller()
        val r = c.start(simulated()) as StartResult.Started
        sch.advanceSeconds(3.5)
        assertTrue(c.running)
        breakFiles(c, "obsOut")
        sch.advanceSeconds(2.0)
        assertEndedInterrupted(c, sch, r.id)
    }

    @Test fun aWriteThatFailsEndsTheSessionAndNeverReachesTheStream() {
        val (c, sch) = controller()
        val r = c.start(StartRequest(Scope.MY_LINKS, Provenance.SIMULATED, 20, streams = { listOf(MockBinaryStream(it)) }))
            as StartResult.Started
        // A folder where the data file belongs: every payload write fails, every other file still works.
        assertTrue(File(c.store.dir(r.id), FileNames.bin("radar_points")).mkdir())
        sch.advanceSeconds(1.5)
        assertEndedInterrupted(c, sch, r.id)
    }

    @Test fun stoppingRightAfterAFailedWriteIsNotReportedAsComplete() {
        val (c, sch) = controller()
        lateinit var held: StreamSink
        val stream = object : Stream by MockBinaryStream(sch) {
            override fun start(sink: StreamSink) { held = sink }
        }
        val r = c.start(StartRequest(Scope.MY_LINKS, Provenance.SIMULATED, 20, streams = { listOf(stream) })) as StartResult.Started
        // Only the payload file fails, so every open file still closes cleanly at the stop.
        assertTrue(File(c.store.dir(r.id), FileNames.bin("radar_points")).mkdir())
        held.binary(sch.bootNs(), sch.wallMs(), byteArrayOf(1, 2, 3))
        // The user's stop comes before the one the failed write asked for.
        assertTrue(c.running)
        c.stop()
        val events = SessionReader.events(c.store.dir(r.id))
        assertEquals(StopReason.INTERRUPTED, FreeText.decode(events.cell(events.rows.last(), "text")!!))
        assertEndedInterrupted(c, sch, r.id)
    }

    @Test fun aStartThatFailsPartwayLeavesNoSessionRunning() {
        val root = newRoot()
        var fail = true
        val (c, sch) = controller(root, hooks = object : SessionHooks {
            override fun started(scope: Scope, plannedS: Int) { if (fail) { fail = false; error("synthetic") } }
            override fun ended(scope: Scope, actualS: Int) { }
        })
        assertEquals(StartResult.Refused("Could not start the session: IllegalStateException"), c.start(simulated()))
        assertEndedInterrupted(c, sch, c.lastEndedId!!)
    }

    @Test fun anUnfinishedFolderAtStartupIsMarkedInterruptedAndKept() {
        val root = newRoot()
        val (c, _) = controller(root)
        val r = c.start(simulated()) as StartResult.Started
        // The process dies here: no stop. A new process builds a new controller.
        val (c2, _) = controller(root)
        val p = props(c2.store.dir(r.id))
        assertEquals(Keys.STATE_INTERRUPTED, p[Keys.STATE])
        assertEquals(StopReason.INTERRUPTED, p[Keys.STOP_REASON])
        assertTrue(c2.store.ids().contains(r.id))
    }

    @Test fun leavingTheScreenAndMarkersAreRecorded() {
        val (c, sch) = controller()
        assertFalse(c.marker("near"))
        val r = c.start(simulated()) as StartResult.Started
        sch.advanceSeconds(2.0)
        assertTrue(c.marker("near"))
        sch.advanceSeconds(2.0)
        c.stop(StopReason.LEFT_SCREEN)
        val dir = c.store.dir(r.id)
        assertEquals(StopReason.LEFT_SCREEN, props(dir)[Keys.STOP_REASON])
        assertEquals(listOf("near"), SessionReader.markers(dir).map { it.label })
        assertNotNull(c.snapshot())
        assertFalse(c.snapshot()!!.running)
        assertNull(c.activeId)
    }

    @Test fun statusChangesAreEventsAndRowsAreFlushedEachSecond() {
        val (c, sch) = controller()
        val r = c.start(simulated()) as StartResult.Started
        sch.advanceSeconds(3.0)
        val obs = File(c.store.dir(r.id), FileNames.obs("sim_near"))
        // Flushed by the one-second tick while the session is still running.
        assertTrue(Csv.parse(obs.readText()).rows.size >= 2)
        c.stop()
        val ev = SessionReader.events(c.store.dir(r.id))
        val statuses = ev.rows.filter { ev.cell(it, "type") == EventType.STATUS && ev.cell(it, "stream") == "sim_near" }
            .map { ev.cell(it, "value") }
        assertEquals(listOf(Status.STARTING, Status.RECORDING, Status.ENDED), statuses)
    }
}
