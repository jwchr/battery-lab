package com.batterylab.personal

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal const val HISTORY_LOAD_ADVICE =
    "If this keeps happening, don't uninstall the app (that erases the history). Updating to the newest version usually fixes it."

internal data class BackupCardText(val title: String, val tag: String?, val text: String)

internal fun backupCardText(backupOn: Boolean, failCount: Int, lastSavedText: String?, singleFile: Boolean): BackupCardText {
    if (!backupOn) return BackupCardText("Keep a copy in Google Drive.", null,
        "Pick a folder in Google Drive once; Battery Lab saves your full history there about twice a day " +
            "and keeps the last ${DriveBackup.KEEP} copies. Your history otherwise lives only on this phone.")
    val lastSaved = lastSavedText?.let { "Last saved $it." }
    if (failCount > 0) return BackupCardText("The last backup didn't save.", "Check",
        "Tap Back up now to try again. If it fails again, the Drive folder may be gone: " +
            "tap Stop backing up, then choose the folder again." + (lastSaved?.let { " $it" } ?: ""))
    val status = lastSaved?.let { "$it Updated about twice a day with your full history (zipped CSV)." }
        ?: "Waiting for the first save."
    val retention = if (singleFile) "Each save replaces the one file; a folder keeps " +
        "the last ${DriveBackup.KEEP} copies, so a failed save can't erase the good one."
    else "The newest ${DriveBackup.KEEP} copies are kept."
    return BackupCardText("Backing up to your Drive.", "On", "$status $retention")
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
    val pattern = if (nowMs - startMs < 6 * 86_400_000L) "EEE h:mma" else "MMM d"
    return SimpleDateFormat(pattern, locale).apply { timeZone = zone }.format(startMs).uppercase(locale)
}
