package com.batterylab.personal

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Source checks for the Dec 14 leftovers: calls that could stop the app or block the main thread. */
class LeftoverHardeningTest {
    private fun source(name: String): String {
        val path = "src/main/java/com/batterylab/personal/$name.kt"
        return listOf(File(path), File("app/$path")).first { it.isFile }.readText()
    }

    /** The text between [start] and [end]; fails if either anchor is gone, so a rename can't make a check pass on the wrong text. */
    private fun String.between(start: String, end: String): String {
        val from = indexOf(start)
        assertTrue("Anchor not found: $start", from >= 0)
        val to = indexOf(end, from + start.length)
        assertTrue("Anchor not found: $end", to >= 0)
        return substring(from + start.length, to)
    }

    @Test fun everyForcedBackupFromHomeIsGuarded() {
        val main = source("MainActivity")
        val calls = Regex("""DriveBackup\.maybeBackup\(app, store, force = true\)""").findAll(main).count()
        val guarded = Regex("""try \{ DriveBackup\.maybeBackup\(app, store, force = true\) \} catch""").findAll(main).count()
        assertEquals(2, calls)
        assertEquals("Every forced backup on the worker thread must catch its errors", calls, guarded)
    }

    @Test fun widgetPermissionScreenIsOpenedSafelyAndFreedOnFailure() {
        val connect = source("MainActivity").between("private fun connectWidget()", "private fun widgetBound(")
        val launch = connect.indexOf("launchSafely(WIDGET_BIND_UNAVAILABLE)")
        assertTrue("The bind screen must go through launchSafely", launch >= 0)
        assertTrue(connect.indexOf("ACTION_APPWIDGET_BIND") > launch)
        val failed = connect.indexOf("if (!opened)")
        assertTrue("Missing the not-opened branch", failed >= 0)
        assertTrue(connect.substring(failed).contains("deleteAppWidgetId(id)"))
    }

    @Test fun stopReasonLogOpensTheDatabaseOffTheMainThread() {
        val stop = source("BatteryPollService").between("override fun onStopJob(", "internal fun jobStopReason(")
        assertFalse("onStopJob runs on the main thread", stop.contains("BatteryStore.get(this)"))
        assertTrue(stop.contains("bestEffort { BatteryStore.get(app).logProbe("))
    }

    @Test fun widgetSnapshotAsksAndroidForTheWidgetOnce() {
        val snapshot = source("SamsungWidgetSource").between("fun snapshot(", "view.measure(")
        assertFalse(snapshot.contains("getAppWidgetInfo("))
        assertFalse(snapshot.contains("widgetId(context)"))
    }
}
