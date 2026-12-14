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

    @Test fun everyForcedBackupFromHomeIsGuarded() {
        val main = source("MainActivity")
        val calls = Regex("""DriveBackup\.maybeBackup\(app, store, force = true\)""").findAll(main).count()
        val guarded = Regex("""try \{ DriveBackup\.maybeBackup\(app, store, force = true\) \} catch""").findAll(main).count()
        assertEquals(2, calls)
        assertEquals("Every forced backup on the worker thread must catch its errors", calls, guarded)
    }

    @Test fun widgetPermissionScreenIsOpenedSafelyAndFreedOnFailure() {
        val connect = source("MainActivity").substringAfter("private fun connectWidget()").substringBefore("private fun widgetBound(")
        val launch = connect.indexOf("launchSafely(WIDGET_BIND_UNAVAILABLE)")
        assertTrue("The bind screen must go through launchSafely", launch >= 0)
        assertTrue(connect.indexOf("ACTION_APPWIDGET_BIND") > launch)
        assertTrue(connect.substringAfter("if (!opened)").contains("deleteAppWidgetId(id)"))
    }

    @Test fun stopReasonLogOpensTheDatabaseOffTheMainThread() {
        val stop = source("BatteryPollService").substringAfter("override fun onStopJob(").substringBefore("internal fun jobStopReason(")
        assertFalse("onStopJob runs on the main thread", stop.contains("BatteryStore.get(this)"))
        assertTrue(stop.contains("bestEffort { BatteryStore.get(app).logProbe("))
    }

    @Test fun widgetSnapshotAsksAndroidForTheWidgetOnce() {
        val snapshot = source("SamsungWidgetSource").substringAfter("fun snapshot(").substringBefore("view.measure(")
        assertFalse(snapshot.contains("getAppWidgetInfo("))
        assertFalse(snapshot.contains("widgetId(context)"))
    }
}
