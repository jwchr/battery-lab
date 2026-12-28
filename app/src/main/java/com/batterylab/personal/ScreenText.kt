package com.batterylab.personal

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal const val HISTORY_LOAD_ADVICE =
    "If this keeps happening, don't uninstall the app (that erases the history). Updating to the newest version usually fixes it."

internal const val SETTINGS_SCREEN_UNAVAILABLE = "This phone doesn't have that settings screen."
internal const val SHARE_UNAVAILABLE = "No app on this phone can share that."
internal const val WIDGET_BIND_UNAVAILABLE = "This phone didn't open the widget permission screen. Try again."
internal const val FILE_PICKER_UNAVAILABLE = "No file picker app is available on this phone."

internal fun historyLoadMessage(exceptionName: String): String = when (exceptionName) {
    "SQLiteDatabaseCorruptException", "SQLiteDiskIOException", "SQLiteFullException" ->
        "Battery Lab couldn't open its saved history. Your phone may be low on storage. Free some space, then reopen the app."
    else -> "Couldn't read the stored history. Try again in a moment."
}

internal fun experimentStatusText(result: ExperimentResult): String {
    val reason = result.quarantine?.takeUnless { it == "Still running" }
    return when {
        reason != null -> "(set aside: $reason)"
        result.experiment.abandonedMs != null -> "(set aside)"
        result.quarantine == "Still running" -> "(still running)"
        result.rate != null -> String.format(Locale.US, "(%.2f%% per hour)", result.rate)
        else -> ""
    }
}

internal data class BackupCardText(val title: String, val tag: String?, val text: String)

internal fun backupCardText(backupOn: Boolean, failCount: Int, lastSavedText: String?, singleFile: Boolean,
                            lastSavedMs: Long?, nowMs: Long, cloudProblem: String? = null): BackupCardText {
    if (cloudProblem != null) return backupCardText(backupOn, failCount, lastSavedText, singleFile, lastSavedMs, nowMs)
        .let { it.copy(tag = "Check", text = "${it.text} $cloudProblem") }
    if (!backupOn) return BackupCardText("Keep a copy in Google Drive.", null,
        "Pick a folder in Google Drive once; Battery Lab saves your full history there about twice a day " +
            "and keeps the last ${DriveBackup.KEEP} copies. Your history otherwise lives only on this phone.")
    val lastSaved = lastSavedText?.let { "Last saved $it." }
    if (failCount > 0) return BackupCardText("The last backup didn't save.", "Check",
        "Tap Back up now to try again. If it fails again, the Drive folder may be gone: " +
            "tap Stop backing up, then choose the folder again." + (lastSaved?.let { " $it" } ?: ""))
    if (lastSavedMs != null && nowMs - lastSavedMs > 48 * 3_600_000L)
        return BackupCardText("Your backup is overdue.", "Check",
            "Tap Back up now to save a fresh copy." + (lastSaved?.let { " $it" } ?: ""))
    val status = lastSaved?.let { "$it Updated about twice a day with your full history (zipped CSV)." }
        ?: "Waiting for the first save."
    val retention = if (singleFile) "Each save replaces the one file; a folder keeps " +
        "the last ${DriveBackup.KEEP} copies, so a failed save can't erase the good one."
    else "The newest ${DriveBackup.KEEP} copies are kept."
    return BackupCardText("Backing up to your Drive.", "On", "$status $retention")
}

/** "Unusual" when everything fits, "Unusual (latest 5 of 9)" when the list below is cut. */
internal fun latestTitle(title: String, total: Int, shown: Int): String =
    if (total > shown) "$title (latest $shown of $total)" else title

/** The line under a cut list; null when nothing was left out. */
internal fun olderNote(total: Int, shown: Int, what: String, kept: String): String? =
    if (total > shown) "Older $what not shown: ${total - shown}. $kept" else null

internal fun watchAppText(s: WatchAppSamples): String =
    "Watch app: ${s.seen} of about ${s.expected} samples arrived in the last ${if (s.days == 1) "day" else "${s.days} days"}, " +
        "longest quiet stretch ${String.format(Locale.US, "%.1f", s.longestQuietMs / 3_600_000.0)} h. It is quiet while the Watch is off."

internal fun cloudProblemText(restoreHeld: Boolean, full: Boolean): String? = when {
    restoreHeld -> "Android's own Google backup couldn't bring all your history back to this phone. " +
        "Restore your Drive backup to fill it in."
    full -> "Android's own Google backup has stopped: your history is now over its size limit."
    else -> null
}

internal fun readingSourceLabel(source: String?): String = when (source) {
    SamsungWidgetSource.SOURCE -> "Samsung widget"
    "ring_ble" -> "Ring over Bluetooth"
    "android" -> "Android"
    "wear_os" -> "Watch app"
    "manual_widget" -> "Your entry"
    else -> "Other source"
}

internal fun batteryLifeStartLabel(startMs: Long, nowMs: Long, locale: Locale, zone: TimeZone): String {
    val pattern = if (nowMs - startMs < 6 * 86_400_000L) "EEE ha" else "MMM d"
    return SimpleDateFormat(pattern, locale).apply { timeZone = zone }.format(startMs).uppercase(locale)
}

/** A signed average error in plain words. It is predicted minus actual, so above zero means the estimates ran too high. */
internal fun leanText(bias: Double?): String = when {
    bias == null || !bias.isFinite() -> "lean unknown"
    kotlin.math.abs(bias) < 0.05 -> "no lean either way"
    bias > 0 -> String.format(Locale.US, "%.1f too high on average", bias)
    else -> String.format(Locale.US, "%.1f too low on average", -bias)
}

/** Miles, like the "300 Wh per mile" beside it; feet under a tenth of a mile. */
internal fun roadDistanceText(meters: Double): String =
    if (meters >= 160.9) String.format(Locale.US, "%.1f mi", meters / 1609.0)
    else String.format(Locale.getDefault(), "%,d ft", Math.round(meters * 3.281))

/** Metric, like the kilograms beside it. */
internal fun liftHeightText(meters: Double): String =
    if (meters >= 1000) String.format(Locale.US, "%.1f km", meters / 1000)
    else String.format(Locale.getDefault(), "%,d m", Math.round(meters))

/** The charger-loss note belongs to both sentences, whether or not a rate is set. */
internal fun costCaption(rate: String, rateIsSet: Boolean): String =
    (if (rateIsSet) "At $rate\u00a2 per kWh, the rate you set."
    else "At $rate\u00a2 per kWh, the U.S. average home price. Set your own rate from your bill.") +
        " Battery side only; charger losses add roughly 15\u201320% at the wall."

/** The unit of the numbers on a graph's axis; null where each number already carries it. */
internal fun graphUnit(metric: BatteryGraph.Metric): String? = when (metric) {
    BatteryGraph.Metric.PERCENT -> null
    BatteryGraph.Metric.VOLTAGE -> "mV"
    BatteryGraph.Metric.CURRENT -> "mA"
    BatteryGraph.Metric.POWER -> "W"
    BatteryGraph.Metric.TEMP -> "\u00b0C"
}
