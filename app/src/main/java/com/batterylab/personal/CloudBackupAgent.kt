package com.batterylab.personal

import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.app.backup.FullBackupDataOutput
import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * Android's own backup (Google account, end-to-end encrypted with the screen lock on Android 9+).
 *
 * Only a gzipped CSV of the history is backed up, not the raw database: the raw file grows past
 * Android's 25 MB backup cap within months, while the compressed export stays small. Settings stay
 * on the phone: the widget id and Ring choice are tied to this phone, and the hidden-apps list and
 * electricity rate were designed never to leave it. See res/xml/backup_rules*.xml.
 *
 * On a new phone, Android restores the file at install and [onRestoreFinished] marks it for
 * import. The import itself runs later ([importPending], from the background check or app open):
 * Android gives the restore callback only a short time, and an import of years of history killed
 * part way would roll back with nothing retrying it. Until the import succeeds, backups keep the
 * restored file as is, so a nearly empty new database can't overwrite the history in the cloud.
 * The import skips readings that already exist, so a repeated restore is harmless.
 *
 * An import that skips rows dated more than a day ahead also stays pending (see [triesAfterFutureSkips]).
 *
 * If the import keeps failing, it gives up after [MAX_TRIES] but still holds the restored file as
 * the cloud copy: a fresh export replaces it only once it has at least as many history rows, so a new
 * phone's short history never overwrites a longer one in the cloud. Only reading and experiment
 * rows are compared ([historyRows]), not journal or forecast rows.
 */
class CloudBackupAgent : BackupAgent() {

    /** A phone-to-phone copy has its own limit, which says nothing about the Google backup. */
    @Volatile private var phoneToPhone = false

    override fun onFullBackup(data: FullBackupDataOutput) {
        phoneToPhone = data.transportFlags and FLAG_DEVICE_TO_DEVICE_TRANSFER != 0
        if (File(dir(this), PENDING).exists()) { super.onFullBackup(data); return }
        val store = BatteryStore.get(this)
        try {
            saveSnapshot(dir(this), store::exportCsv)?.let { store.logProbe("backup", it) }
        } catch (e: Exception) {
            store.logProbe("backup", "Cloud backup snapshot failed: ${e.javaClass.simpleName}")
        }
        // Android drops a backup over its limit (25 MB) without telling anyone; the Home card says so.
        if (!phoneToPhone) noteFull(this, fullAfterSizing(File(dir(this), FILE).length(), data.quota, isFull(this)))
        super.onFullBackup(data)
    }

    /** Android calls this instead of saving when the backup [onFullBackup] just sent is over its limit. */
    override fun onQuotaExceeded(backupDataBytes: Long, quotaBytes: Long) {
        super.onQuotaExceeded(backupDataBytes, quotaBytes)
        if (!phoneToPhone) noteFull(this, true)
    }

    override fun onRestoreFinished() {
        super.onRestoreFinished()
        if (File(dir(this), FILE).exists()) File(dir(this), PENDING).writeText("0")
    }

    // Key/value backup is not used; fullBackupOnly in the manifest routes everything through
    // onFullBackup above.
    override fun onBackup(oldState: ParcelFileDescriptor?, data: BackupDataOutput?, newState: ParcelFileDescriptor?) = Unit
    override fun onRestore(data: BackupDataInput?, appVersionCode: Int, newState: ParcelFileDescriptor?) = Unit

    companion object {
        const val DIR = "cloud"
        const val FILE = "history.csv.gz"
        private const val PENDING = "import.pending"
        private const val HELD = "restore.held"
        private const val MAX_TRIES = 3

        private const val FULL = "cloud_backup_full"

        /** Room for what Android adds around the snapshot (headers, app details), counted in its limit too. */
        internal const val QUOTA_ROOM = 1_000_000L

        /**
         * Whether the backup is over its limit, judged from the snapshot's size before Android sends it.
         * Close to the limit, or with no limit given, the size can't tell, so the last answer stands.
         */
        internal fun fullAfterSizing(bytes: Long, quota: Long, wasFull: Boolean): Boolean = when {
            bytes <= 0 || quota <= 0 || quota == Long.MAX_VALUE -> wasFull
            bytes > quota -> true
            bytes <= quota - QUOTA_ROOM -> false
            else -> wasFull
        }

        /** What Home should say about Android's own backup, or null when it is fine. */
        fun problem(context: Context): String? = cloudProblemText(File(dir(context), HELD).exists(), isFull(context))

        private fun isFull(context: Context) = PollScheduler.prefs(context).getBoolean(FULL, false)

        private fun noteFull(context: Context, full: Boolean) = bestEffort {
            if (full == isFull(context)) return@bestEffort
            // commit, not apply: Android may end this process as soon as the backup is done.
            PollScheduler.prefs(context).edit().putBoolean(FULL, full).commit()
            BatteryStore.get(context).logProbe("backup", if (full) "Android's cloud backup is over its limit and stopped"
                else "Android's cloud backup fits its limit again")
        }

        /** Replaces the snapshot in [dir] with a fresh [export], unless a held restore there is longer. Returns what to log, if anything. */
        internal fun saveSnapshot(dir: File, export: (java.io.Writer) -> Unit): String? {
            val target = File(dir, FILE)
            val held = File(dir, HELD)
            // Asked before the export: a restore from Home can end the hold meanwhile, and this export may predate it.
            val wasHeld = held.exists() && target.exists()
            val staged = File(dir, "$FILE.tmp")
            try {
                BackupStreams.writeGzip(staged.outputStream(), export)
                // Same check as the Drive backup: only a complete, readable archive replaces the last one.
                check(lineCount(staged) >= 1) { "empty archive" }
                val heldRows = if (wasHeld) heldRowsOrNull(target) else null
                if (heldRows != null && !replacesHeld(heldRows, historyRows(staged)))
                    return "Cloud backup kept the restored copy (local history still shorter)"
                if (!staged.renameTo(target)) error("could not replace snapshot")
                held.delete()
                return if (wasHeld && heldRows == null) "Cloud backup replaced a restored copy it couldn't read" else null
            } finally {
                staged.delete()
            }
        }

        private fun lineCount(gz: File) = BackupStreams.readGzip(gz.inputStream()) { it.lineSequence().count() }

        private fun historyRows(gz: File) = BackupStreams.readGzip(gz.inputStream()) { historyRows(it) }

        /**
         * History rows in a held restore, or null if the archive itself is damaged (cut off, or not
         * valid gzip). A damaged copy protects nothing, so a good fresh snapshot replaces it instead
         * of failing every backup from then on. Any other read error (a busy or full disk, say) is
         * thrown: it says nothing about the archive, so the backup fails and the held copy stays.
         */
        internal fun heldRowsOrNull(gz: File): Int? = try { historyRows(gz) }
            catch (_: java.util.zip.ZipException) { null }
            catch (_: java.io.EOFException) { null }

        /**
         * Reading and experiment rows in an export: the history the hold protects. Journal and
         * forecast rows don't count, so they can't make a short history look as long as a full one.
         */
        internal fun historyRows(reader: java.io.BufferedReader): Int {
            CsvCodec.readRecord(reader) ?: return 0   // header
            var n = 0
            while (true) {
                val record = CsvCodec.readRecord(reader) ?: break
                if (record.startsWith("reading,") || record.startsWith("experiment,")) n++
            }
            return n
        }

        /** A fresh export replaces a held, unimported restore only once it has at least as many history rows. */
        internal fun replacesHeld(heldRows: Int, freshRows: Int) = freshRows >= heldRows

        /**
         * Rows dated more than a day ahead usually mean the new phone's clock was behind at the
         * first import (a reset phone before network time). Keep the restore pending so a later
         * import, once the clock is right, brings them in; the import skips rows already present.
         * Each such retry counts as a try, so after [MAX_TRIES] the restore is held as when it fails.
         * Returns the try count to keep in the marker, or null when the restore is finished.
         */
        internal fun triesAfterFutureSkips(result: CsvImportResult, tries: Int): Int? =
            if ((result.skippedByReason[CsvImportSkip.TOO_FAR_IN_FUTURE] ?: 0) > 0) tries + 1 else null

        /** Out of tries: stops importing but holds the restored file as the cloud copy (see onFullBackup). */
        private fun hold(context: Context, store: BatteryStore, marker: File, tries: Int) {
            bestEffort {
                // Keep the pending marker if the hold could not be written.
                File(dir(context), HELD).writeText(tries.toString())
                marker.delete()
            }
            bestEffort { store.logProbe("backup", "Cloud restore gave up after $tries tries") }
        }

        /** Saves the try count. The last try holds the file right away, so Home says so without waiting. */
        private fun countTry(context: Context, store: BatteryStore, marker: File, tries: Int) {
            bestEffort { marker.writeText(tries.toString()) }
            if (tries >= MAX_TRIES) hold(context, store, marker, tries)
        }

        /**
         * After the user restores a backup from Home: once this phone has as much history as the held copy,
         * the hold and its note on Home are done. Call on [Background.io].
         */
        fun releaseHold(context: Context, store: BatteryStore) = bestEffort {
            val held = File(dir(context), HELD)
            if (!held.exists()) return@bestEffort
            val file = File(dir(context), FILE)
            val heldRows = if (file.exists()) heldRowsOrNull(file) else null
            if (heldRows == null || replacesHeld(heldRows, store.historyRowCount())) held.delete()
        }

        private fun dir(context: Context) = File(context.filesDir, DIR).apply { mkdirs() }

        /** Imports a restored history if one is waiting. Call on [Background.io]. */
        fun importPending(context: Context) {
            if (File(dir(context), PENDING).exists()) importPending(context, BatteryStore.get(context))
        }

        internal fun importPending(context: Context, store: BatteryStore) {
            val marker = File(dir(context), PENDING)
            val file = File(dir(context), FILE)
            val tries = marker.readText().trim().toIntOrNull() ?: 0
            if (!file.exists()) { bestEffort { marker.delete() }; return }
            if (tries >= MAX_TRIES) { hold(context, store, marker, tries); return }
            // Only a failure counts as a try: a process killed mid-import keeps its committed
            // progress and simply carries on next time.
            try {
                val result = BackupStreams.readGzip(file.inputStream(), store::importCsv)
                val (readings, experiments) = result
                // Rows skipped as future-dated keep the restore pending. If the new count can't be
                // written, keep the old marker anyway: deleting it would let a shorter local history
                // replace the cloud copy (re-importing is harmless, since imports skip duplicates).
                val retryTries = triesAfterFutureSkips(result, tries)
                if (retryTries == null) marker.delete() else countTry(context, store, marker, retryTries)
                PollScheduler.afterImport(context, store)
                val skipped = result.skippedByReason.entries.joinToString { (reason, count) -> "$count ${reason.description}" }
                val summary = "Cloud restore imported $readings readings, $experiments experiments"
                val retry = when {
                    retryTries == null -> ""
                    retryTries < MAX_TRIES -> " Will try again in case the phone clock was behind."
                    else -> " Keeping the cloud copy until the phone's history catches up."
                }
                store.logProbe("backup", (if (skipped.isEmpty()) summary else "$summary. Skipped ${result.skippedRows} rows ($skipped).") + retry)
            } catch (e: Throwable) {
                countTry(context, store, marker, tries + 1)
                val detail = if (e is BackupLimitException) e.message else e.javaClass.simpleName
                bestEffort { store.logProbe("backup", "Cloud restore failed: $detail") }
            }
        }
    }
}

internal inline fun bestEffort(action: () -> Unit) {
    try { action() } catch (_: Throwable) {}
}
