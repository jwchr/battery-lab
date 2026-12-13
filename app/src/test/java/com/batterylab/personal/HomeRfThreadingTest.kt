package com.batterylab.personal

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Regression tripwires for render I/O boundaries; numerical outcomes are tested separately. */
class HomeRfThreadingTest {
    private fun source(relative: String): String = listOf(File("src/main/java/$relative"), File("app/src/main/java/$relative"))
        .first { it.isFile }.readText()
    private fun home() = source("com/batterylab/personal/MainActivity.kt")
    private fun rf() = source("com/batterylab/personal/rf/RfLabActivity.kt")
    private fun method(source: String, name: String): String {
        val start = source.indexOf("    private fun $name(")
        assertTrue("Missing $name", start >= 0)
        return source.substring(start, source.indexOf("\n    private fun ", start + 1).let { if (it < 0) source.length else it })
    }
    private fun historyReads(source: String): List<String> {
        val query = Regex("""\bstore\s*\.\s*(?:since|recent|latest|primaryWatchId|companionWatchReadings|lastProbeEvent|experiments)\s*\(""")
        return listOf("render", "show", "deviceBoard", "renderBatteryLifeSection", "renderWidgetSection", "slotRow", "intervalPill")
            .flatMap { name -> method(source, name).lines().filter { query.containsMatchIn(it) } }
    }

    @Test fun homeViewBuildingHasNoHistoryQueries() {
        assertEquals(emptyList<String>(), historyReads(home()))
        // These two queries deliberately run when tapped, to guard actions with live experiment state.
        assertEquals(1, Regex("store\\.activeExperiment\\(").findAll(method(home(), "show")).count())
        assertEquals(1, Regex("store\\.activeExperiment\\(").findAll(method(home(), "setRingMonitoring")).count())
    }

    @Test fun queryGuardDetectsAnAccidentalMainThreadRead() {
        val broken = home().replace("        val devices = l.devices", "        val devices = l.devices\n        store.since(\"phone\", 0)")
        assertTrue(historyReads(broken).any { it.contains("store.since") })
    }

    @Test fun homeRetainsViewsDuringRefreshAndRejectsOldResults() {
        val render = method(home(), "render")
        assertTrue(render.contains("if (body.childCount == 0)"))
        assertFalse(render.substringBefore("Background.onMain").contains("removeAllViews"))
        assertTrue(render.indexOf("load(widget, includeLab)") > render.indexOf("Background.io.execute"))
        assertEquals(2, Regex("isDestroyed \\|\\| isFinishing \\|\\| generation != renderGeneration").findAll(render).count())
        assertTrue(render.contains("Couldn't read the stored history. Try again in a moment."))
        // #80: the failure message has a button that clears the screen and loads Home again.
        assertTrue(render.contains("body.button(\"Try again\", primary = true) { body.removeAllViews(); render() }"))
        assertTrue(render.indexOf("\"Try again\"") > render.indexOf("if (loaded == null)"))
        assertTrue(render.indexOf("\"Try again\"") < render.indexOf("show(loaded, loadMs, generation)"))
        assertTrue(home().substringAfter("override fun onDestroy()").contains("++renderGeneration"))
        assertTrue(method(home(), "logRender").contains("ms (background), views"))
    }

    @Test fun rfListUsesOnlySnapshotOnMainAndInvalidatesEveryParentRender() {
        val render = method(rf(), "renderSessions")
        assertTrue(render.indexOf("SavedSessions.load(") > render.indexOf("Background.io.execute"))
        assertTrue(render.indexOf("SavedSessions.load(") < render.indexOf("Background.onMain"))
        assertEquals(2, Regex("isDestroyed \\|\\| isFinishing \\|\\| generation != sessionsGeneration").findAll(render).count())
        val show = method(rf(), "showSessions")
        assertFalse(show.contains("store.")); assertFalse(show.contains("readText"))
        assertTrue(method(rf(), "render").contains("++sessionsGeneration"))
        assertTrue(rf().substringAfter("override fun onDestroy()").contains("++sessionsGeneration"))
    }

    /** Problems with a delete action; empty when it is safe against a session started during the delete. */
    private fun deleteProblems(action: String, call: String): List<String> {
        val worker = action.indexOf("Background.io.execute")
        val onMain = action.indexOf("Background.onMain")
        val before = action.substring(0, worker.coerceAtLeast(0))
        return listOfNotNull(
            "running session read on the worker".takeIf { action.substring(worker, onMain).contains("rf.activeId") },
            "running session not read before the worker".takeIf { !before.contains("val activeId = rf.activeId") },
            "new starts not held".takeIf { !before.contains("RfRuntime.deletesInFlight.incrementAndGet()") },
            "hold not released on every path".takeIf { !action.substring(worker, onMain).contains("finally { RfRuntime.deletesInFlight.decrementAndGet() }") },
            "cached list not cleared at the tap".takeIf { !before.contains("lastSessions = null") },
            "delete not on the worker".takeIf { action.indexOf(call) !in worker..onMain },
            "screen not refreshed".takeIf { !action.substringAfter("Background.onMain").contains("render()") },
            "closed screen touched".takeIf { !action.substringAfter("Background.onMain").contains("if (isDestroyed || isFinishing) return@onMain") },
        )
    }

    private fun deleteAll() = method(rf(), "confirmDeleteAll").substringAfter("setPositiveButton")

    @Test fun rfDeletesHoldNewSessionsAndUseTheSessionRunningAtTheTap() {
        assertEquals(emptyList<String>(), deleteProblems(method(rf(), "deleteSession"), "rf.store.delete(id, activeId)"))
        assertEquals(emptyList<String>(), deleteProblems(deleteAll(), "rf.store.deleteAll(activeId)"))
        // A partial Delete all failure still refreshes, so the list shows what is left.
        assertFalse(deleteAll().substringAfter("Background.onMain").contains("if (deleted) {"))
    }

    @Test fun deleteGuardDetectsTheOldRace() {
        // The Nov 26 Neon P1: the running session read on the worker, with nothing holding new starts.
        val old = deleteAll().replace("rf.store.deleteAll(activeId)", "rf.store.deleteAll(rf.activeId)")
            .replace("RfRuntime.deletesInFlight.incrementAndGet()", "")
        assertTrue(deleteProblems(old, "rf.store.deleteAll(rf.activeId)").containsAll(
            listOf("running session read on the worker", "new starts not held")))
    }

    @Test fun everySessionStartWaitsForARunningDelete() {
        assertTrue(method(rf(), "deleteRunning").contains("RfRuntime.deletesInFlight.get() > 0"))
        assertTrue(method(rf(), "beginLive").lines()[1].contains("if (deleteRunning()) return"))
        assertTrue(method(rf(), "startSimulated").lines()[1].contains("if (deleteRunning()) return"))
        // Only these three places start a session.
        assertEquals(3, Regex("rf\\.start\\(").findAll(rf()).count())
    }

    @Test fun cachedSessionListIsDroppedWheneverSessionsMayHaveChanged() {
        assertTrue(method(rf(), "renderSessions").contains("lastSessions = snapshot?.let { it to showAll }"))
        assertTrue(method(rf(), "started").contains("lastSessions = null"))
        assertTrue(rf().substringAfter("IMPORT_ZIP").contains("lastSessions = null"))
        // Both places that notice a session ended (onResume and onTick) go through showEndedResult.
        assertTrue(method(rf(), "showEndedResult").contains("resultId = ended; result = null; lastSessions = null"))
        assertEquals(2, Regex("showEndedResult\\(running\\)").findAll(rf()).count())
        // A delete clears it at the tap and again when it finishes, since a list read queued
        // before the tap can refill it while the delete runs.
        for (name in listOf("deleteSession", "confirmDeleteAll")) {
            val onMain = method(rf(), name).substringAfter("Background.onMain")
            assertTrue(name, onMain.substringBefore("render()").contains("lastSessions = null"))
        }
    }

    @Test fun pinningWaitsForDeleteAllAndRechecksKeysOnConfirm() {
        val menu = method(rf(), "deviceMenu")
        assertTrue(menu.substringBefore("AlertDialog").contains("if (deleteRunning()) return"))
        val confirm = menu.substringAfter("setPositiveButton(\"Pin\")").substringBefore("pins.pin(")
        assertTrue(confirm.contains("deleteRunning()"))
        assertTrue(confirm.contains("rf.store.keysStale(sessionId)"))
    }

    @Test fun rotationDoesNotCancelAPendingStart() {
        val stop = rf().substringAfter("override fun onStop()").substringBefore("override fun onDestroy()")
        val guard = stop.indexOf("if (!isChangingConfigurations)")
        val bump = stop.indexOf("++startGeneration")
        assertTrue("leaving the screen must cancel a queued start", bump >= 0)
        assertTrue("a rotation must not cancel a queued start", guard in 0 until bump)
        // A rotated-in screen must be able to cancel the start the old screen queued.
        assertTrue(rf().substringAfter("companion object {").contains("private var startGeneration"))
    }

    @Test fun ringReadingCountsOnlyAfterItIsSaved() {
        val read = method(home(), "readRing")
        val save = read.indexOf("appendReading(reading) { saved ->")
        assertTrue("the reading must be saved before it is used", save >= 0)
        assertTrue("ready must wait for the save", read.indexOf("ready(reading)") > save)
        assertTrue("a failed save must undo the start", read.substringAfter("else { toast(\"Couldn't save").contains("failed()"))
        assertTrue(method(home(), "appendReading").contains("Background.onMain { done(saved) }"))
    }

    @Test fun replacedStartDoesNotWakeTheRing() {
        assertTrue(method(home(), "freshRingReading").contains("ReadBle -> if (current()) readRing(failed, next) else failed()"))
        assertTrue(method(home(), "startTest").contains("current = { synchronized(PollScheduler.experimentLock) { testStartingSinceMs == attempt } }"))
    }

    @Test fun rfStartKeepsItsResultCardAndGuideStep() {
        assertTrue(method(rf(), "queueStart").contains("else if (!isDestroyed && r is StartResult.Started) wasRunning = true"))
        assertTrue(method(rf(), "guideTap").substringBefore("when (action)").contains("if (startPending()) return"))
        assertTrue(rf().contains("guideLink(\"Back\") { if (!startPending()) guideEvent(GuideSteps.Back("))
    }

    @Test fun sessionEndedUnseenStillGetsItsResultCard() {
        val show = method(rf(), "showEndedResult")
        assertTrue(show.contains("wasRunning || stopRequested || (ended != null && ended != seenEndedId)"))
        assertTrue(show.contains("seenEndedId = ended; resultId = ended"))
        assertTrue(rf().substringAfter("override fun onCreate(").substringBefore("setUpPage()").contains("else rf.lastEndedId"))
        assertTrue(rf().substringAfter("override fun onResume()").substringBefore("override fun onPause()").contains("showEndedResult(running)"))
        assertTrue(method(rf(), "onTick").contains("if (showEndedResult(running)) render()"))
    }

    @Test fun seenEndedSessionSurvivesRotation() {
        assertTrue(rf().substringAfter("override fun onSaveInstanceState(").contains("outState.putString(\"seenEndedId\", seenEndedId)"))
        val create = rf().substringAfter("override fun onCreate(").substringBefore("setUpPage()")
        assertTrue(create.contains("seenEndedId = if (savedInstanceState?.containsKey(\"seenEndedId\") == true) savedInstanceState.getString(\"seenEndedId\") else rf.lastEndedId"))
    }

    @Test fun guideResetWaitsForAPendingStart() {
        val open = method(rf(), "openGuideSteps")
        assertTrue("starting the guide must wait", open.indexOf("if (startPending()) return") in 0 until open.indexOf("guide = GuideSteps.start"))
        val reset = open.substringAfter(".setPositiveButton(\"Reset\")")
        assertTrue("reset must wait", reset.indexOf("if (startPending()) return@setPositiveButton") in 0 until reset.indexOf("guide = GuideSteps.start"))
    }

    @Test fun ringReadingSkipsAFinishingScreen() {
        val read = method(home(), "readRing")
        assertTrue(read.contains("if (isDestroyed || isFinishing) { reading?.let { appendReading(it) }; failed(); return@RingReader }"))
        assertTrue(read.contains("if (isDestroyed || isFinishing) { failed(); return@appendReading }"))
    }

    @Test fun lateSessionListKeepsTheUsersScroll() {
        val sessions = method(rf(), "renderSessions")
        assertTrue(sessions.contains("val keep = if (userScrolled) scroll.scrollY else oldScroll"))
        assertTrue(sessions.contains("scroll.scrollTo(0, keep)"))
        assertTrue(method(rf(), "render").contains("userScrolled = false"))
        // scroll is lateinit and set by setUpPage(); touching it earlier crashes RF Lab on open.
        val create = rf().substringAfter("override fun onCreate(")
        assertTrue(create.indexOf("setUpPage()") in 0 until create.indexOf("scroll.setOnTouchListener"))
    }

    @Test fun homeScrollRestoreChecksTheScreenAndGeneration() {
        assertTrue(method(home(), "restoreScroll").contains("!isDestroyed && !isFinishing && generation == renderGeneration"))
        assertEquals(0, Regex("scroll\\.post").findAll(method(home(), "show")).count())
        assertEquals(2, Regex("restoreScroll\\(oldScroll, generation\\)").findAll(method(home(), "show")).count())
    }

    @Test
    fun startRefusalSurvivesRotation() {
        val queue = method(rf(), "queueStart")
        assertTrue(queue.contains("else if (isDestroyed && generation == startGeneration && r is StartResult.Refused) orphanRefusal = r"))
        assertTrue(method(rf(), "onTick").contains("orphanRefusal?.let { orphanRefusal = null; started(it); return }"))
        // Leaving the screen cancels the start, so a kept refusal must not show on a later visit.
        val src = rf()
        val onStop = src.substring(src.indexOf("override fun onStop()")).substringBefore("override fun onDestroy()")
        assertTrue(onStop.contains("++startGeneration\n            orphanRefusal = null"))
    }

    @Test
    fun newStartDropsAKeptRefusal() {
        assertTrue(method(rf(), "queueStart").contains("starting = true\n        // A new start replaces any refusal kept from a rotated-away screen, so it can't show over this one.\n        orphanRefusal = null"))
    }

    @Test
    fun missingEndedIdAfterProcessDeathKeepsTheRestoredCard() {
        assertTrue(method(rf(), "showEndedResult").contains("(ended != null && ended != seenEndedId)"))
    }

    @Test
    fun phoneSlotRecognitionUsesThePercentSeenWithTheSnapshot() {
        val src = source("com/batterylab/personal/SamsungWidgetSource.kt")
        assertTrue(src.contains("phonePercent = PhoneBattery.percentNow(context))"))
        assertTrue(method(src, "recognizePhoneSlot").contains("val android = snapshot.phonePercent ?: "))
    }

    @Test
    fun idleRfLabStopsTicking() {
        // #105 F12: the half-second refresh only runs while something on screen is changing.
        val src = rf()
        assertTrue(src.contains("if (inForeground && needsTick()) main.postDelayed(this, 500) else ticking = false"))
        assertTrue(src.contains("private fun needsTick() = starting || orphanRefusal != null || rf.running || stopRequested || wasRunning || guide.needsTick"))
        assertTrue(method(src, "render").contains("ensureTicking()"))
        assertTrue(method(src, "queueStart").contains("ensureTicking()"))
        // A screen that replaces a rotated one keeps ticking through a start the old screen queued:
        // the start flag and the kept refusal are shared (companion object), not per screen.
        val shared = src.substringAfter("companion object {")
        assertTrue(shared.contains("private var starting = false"))
        assertTrue(shared.contains("private var orphanRefusal: StartResult.Refused? = null"))
        // The live device list is not rebuilt under a finger that is pressing a row.
        assertTrue(method(src, "fillLive").contains("anyPressed(devices)"))
    }

    @Test
    fun scanReceiversRunOffTheScreenThread() {
        // #105 F13: Wi-Fi results and Bluetooth on/off changes arrive on the shared receiver thread.
        assertTrue(source("com/batterylab/personal/rf/WifiScanAdapter.kt").contains("val handler = RfReceiverThread.handler"))
        assertTrue(source("com/batterylab/personal/rf/BleScanAdapter.kt").contains("watch.start(RfReceiverThread.handler, listener)"))
    }
}
