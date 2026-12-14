package com.batterylab.personal

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.SystemClock

object PollScheduler {
    internal const val JOB_ID = 44007
    const val INTERVAL_MINUTES = "poll_interval_minutes"
    /** Choices offered in the app. 15 min is Android's floor for periodic jobs. */
    val INTERVAL_CHOICES = listOf(15, 30, 60, 120, 240)
    const val PREFS = "battery_settings"
    const val RING_ADDRESS = "ring_address"
    const val RING_ENABLED = "ring_monitoring_enabled"

    fun schedule(context: Context) {
        PowerConnectionReceiver.ensureRegistered(context)
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        // Re-scheduling an existing job replaces it, and Android then runs it right away.
        // That made every app open trigger an extra sample (and, with Ring monitoring on,
        // an extra Ring BLE wakeup). Keep the existing job; it reads settings when it runs.
        val existing = scheduler.getPendingJob(JOB_ID)
        val interval = intervalMinutes(context) * 60_000L
        if (existing != null && existing.isPeriodic && existing.intervalMillis == interval) return
        // Periodic jobs are opportunistic. Sample timestamps reflect actual collection time.
        scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, BatteryPollService::class.java))
            .setPeriodic(interval)
            .setPersisted(true)
            .build())
    }

    fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun intervalMinutes(context: Context) =
        prefs(context).getInt(INTERVAL_MINUTES, 15).takeIf { it in INTERVAL_CHOICES } ?: 15

    /** Changing the interval replaces the job, which also runs it once right away. */
    fun setIntervalMinutes(context: Context, minutes: Int) {
        prefs(context).edit().putInt(INTERVAL_MINUTES, minutes).apply()
        schedule(context)
    }

    /** Readings further apart than this are a gap in the record, not a measured stretch. */
    fun gapLimits(context: Context) = GapLimits.forInterval(intervalMinutes(context))

    fun intervalLabel(minutes: Int) = if (minutes < 60) "$minutes min" else if (minutes == 60) "hour" else "${minutes / 60} hours"

    fun ringEnabled(context: Context) = prefs(context).getBoolean(RING_ENABLED, false)
    fun ringAddress(context: Context) = prefs(context).getString(RING_ADDRESS, null)

    /** One Ring history whatever the source; the Bluetooth address is never part of it. */
    @Suppress("UNUSED_PARAMETER")
    fun ringDeviceId(context: Context) = BatteryStore.RING_ID
    /** Whether Ring monitoring was on before the running test started; null when unknown. */
    const val RING_BEFORE_TEST = "ring_monitoring_before_test"
    fun ringBeforeTest(context: Context): Boolean? =
        prefs(context).let { if (it.contains(RING_BEFORE_TEST)) it.getBoolean(RING_BEFORE_TEST, false) else null }
    fun setRingBeforeTest(context: Context, value: Boolean?) {
        prefs(context).edit().apply { if (value == null) remove(RING_BEFORE_TEST) else putBoolean(RING_BEFORE_TEST, value) }.apply()
    }

    /**
     * Abandons the running test once it is past [ExperimentEndpoint.MAX_RUN_MS], so a test whose
     * finish keeps failing (Ring dead or out of range) can't keep monitoring on forever. Abandoning
     * rather than finishing from the latest reading: an automatic end point could be a stale widget
     * value and bias the result, while an abandoned run simply isn't counted. Only ever turns Ring
     * monitoring off, never on, and reads nothing. Call off the main thread.
     */
    fun abandonOverdueTest(context: Context, store: BatteryStore, nowMs: Long) {
        synchronized(experimentLock) {
            val e = store.activeExperiment() ?: return
            if (!ExperimentEndpoint.pastCap(e.startMs, nowMs)) return
            // Only the test checked above, and its monitoring cleanup only if it was the one removed.
            if (!store.abandonExperiment(e.id, "Ran past ${ExperimentEndpoint.MAX_RUN_MS / 3_600_000L} hours without a finish")) return
            if (!ExperimentEndpoint.monitoringAfterAbandon(e.mode, ringEnabled(context), ringBeforeTest(context), byUser = false))
                prefs(context).edit().putBoolean(RING_ENABLED, false).apply()
            setRingBeforeTest(context, null)
        }
    }

    /**
     * Held while a test is started, finished or abandoned together with its monitoring settings,
     * so the background abandon and the screen's buttons never interleave.
     */
    val experimentLock = Any()

    fun setRingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(RING_ENABLED, enabled).apply()
        schedule(context)
    }

    /**
     * After a restore: if it brought in a running test other than the monitoring arm, periodic
     * Ring reads go off, as starting that test would have done. Call off the main thread.
     * Holds [experimentLock] so abandoning the restored test can't fall between the read and
     * the write and have its monitoring setting undone (Neon deep review, Nov 26, 2026, 2.P2c-1).
     */
    fun afterImport(context: Context, store: BatteryStore) = synchronized(experimentLock) {
        val on = ringEnabled(context)
        if (on && !ExperimentEndpoint.monitoringAfterImport(on, store.activeExperiment()?.mode))
            prefs(context).edit().putBoolean(RING_ENABLED, false).apply()
    }
}

private const val KEY_LAST_BUCKET = "last_standby_bucket"
private const val KEY_LAST_CAPABILITY = "last_capability_probe"

internal object GapRecorder {
    private const val KEY_NOTES = "notes"
    private const val KEY_LAST_RUN = "last_job_run_ms"
    private const val KEY_BOOT_COUNT = "last_job_boot_count"
    private const val KEY_LAST_ELAPSED = "last_job_elapsed_ms"

    private fun prefs(context: Context) = context.getSharedPreferences("gap_notes", Context.MODE_PRIVATE)

    fun load(context: Context) = GapReasons.decode(prefs(context).getString(KEY_NOTES, null))

    /** Called on Background.io so the previous run and the note are updated together. */
    fun record(context: Context, nowMs: Long, nowElapsedMs: Long) {
        val prefs = prefs(context)
        val editor = prefs.edit()
        try {
            val previous = prefs.getLong(KEY_LAST_RUN, 0L)
            val bootCount = try {
                android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
            } catch (_: Exception) { -1 }
            val previousBootCount = prefs.getInt(KEY_BOOT_COUNT, -1)
            if (bootCount >= 0) editor.putInt(KEY_BOOT_COUNT, bootCount)
            val sameBoot = if (bootCount >= 0 && previousBootCount >= 0) bootCount == previousBootCount else null
            val sinceMs = GapReasons.sinceLastRun(nowMs, previous, nowElapsedMs, prefs.getLong(KEY_LAST_ELAPSED, 0L), sameBoot)
            if (previous > 0L && sinceMs > PollScheduler.gapLimits(context).stepMs) {
                val history = try {
                    if (Build.VERSION.SDK_INT >= 36) {
                        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                        scheduler.getPendingJobReasonsHistory(PollScheduler.JOB_ID).map {
                            it.timestampMillis to it.pendingJobReasons
                        }
                    } else emptyList()
                } catch (_: Exception) { emptyList() }
                val bucket = try {
                    (context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager).appStandbyBucket
                } catch (_: Exception) { null }
                val bootMs = System.currentTimeMillis() - SystemClock.elapsedRealtime()
                val note = GapReasons.explain(previous, nowMs, bootMs, history, bucket,
                    restartedByCount = sameBoot?.not())
                val notes = GapReasons.append(GapReasons.decode(prefs.getString(KEY_NOTES, null)), note)
                editor.putString(KEY_NOTES, GapReasons.encode(notes))
            }
        } finally {
            editor.putLong(KEY_LAST_RUN, nowMs).putLong(KEY_LAST_ELAPSED, nowElapsedMs).apply()
        }
    }
}

/** One background worker for database, analysis and file work, so the main thread never waits on it. */
object Background {
    val io: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "battery-lab-io").apply { isDaemon = true }
    }
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    fun onMain(block: () -> Unit) { main.post(block) }
    fun onMainDelayed(delayMs: Long, block: () -> Unit) { main.postDelayed(block, delayMs) }
}

/**
 * Which run of the job is current. Android can stop one run and start the next on the same
 * service before the first run's background work returns; that late work checks [live] so it
 * can't finish the new run or start a second Ring read.
 */
internal class JobRuns {
    // Atomic so a start and a stop on different threads can't lose a count and revive a stopped run.
    private val current = java.util.concurrent.atomic.AtomicInteger(0)
    fun start(): Int = current.incrementAndGet()
    fun stop() { current.incrementAndGet() }
    fun live(run: Int) = run == current.get()
}

class BatteryPollService : JobService() {
    private var reader: RingReader? = null
    private val runs = JobRuns()

    /**
     * Runs on the main thread, so it only does what must happen there: render Samsung's widget
     * offscreen. Saving readings and the backup happen on [Background.io]; the job finishes
     * once that work (and the optional Ring read) is done.
     */
    override fun onStartJob(params: JobParameters): Boolean {
        val run = runs.start()
        val runAtMs = System.currentTimeMillis()
        PowerConnectionReceiver.ensureRegistered(this)
        val store = BatteryStore.get(this)
        val startedMs = SystemClock.elapsedRealtime()
        val startedCpu = android.os.Process.getElapsedCpuTime()
        val snapshot = try { SamsungWidgetSource.snapshot(this, includeIcons = false) to null } catch (e: Exception) { null to e }
        Background.io.execute {
            try {
                try { GapRecorder.record(this, runAtMs, startedMs) }
                catch (e: Throwable) {
                    try { store.logProbe("gaps", "Gap note failed: ${e.javaClass.simpleName}") } catch (_: Throwable) { }
                }
                // A failed restore import must not skip the overdue check before the Ring decision.
                try { CloudBackupAgent.importPending(this) }
                catch (e: Exception) { store.logProbe("backup", "Restore import failed: ${e.javaClass.simpleName}") }
                try { PollScheduler.abandonOverdueTest(this, store, System.currentTimeMillis()) }
                catch (e: Exception) { store.logProbe("experiment", "Overdue test check failed: ${e.javaClass.simpleName}") }
                savePoll(store, snapshot.first, snapshot.second)
                // Phone-side only: writes the backup file (at most every 12 h); the Drive app uploads it.
                if (runs.live(run)) DriveBackup.maybeBackup(this, store)
            } catch (e: Throwable) {
                // Throwable, not Exception: an Error here would kill the single io thread's process.
                try { store.logProbe("job", "Background work failed: ${e.javaClass.simpleName}") } catch (_: Throwable) { }
            }
            // Includes backup time and reads file sizes, so the overhead line follows the poll commit.
            try {
                Overhead.logPoll(this, store, android.os.SystemClock.elapsedRealtime() - startedMs,
                    android.os.Process.getElapsedCpuTime() - startedCpu)
            } catch (_: Throwable) { }
            // Read here, off the main thread. A running test other than the monitoring arm must
            // not wake the Ring; if the test can't be read, don't risk it.
            val ringAllowed = try {
                ExperimentEndpoint.backgroundReadAllowed(PollScheduler.ringEnabled(this),
                    PollScheduler.ringAddress(this) != null, store.activeExperiment()?.mode)
            } catch (_: Throwable) { false }
            Background.onMain { readRingOrFinish(params, store, ringAllowed, run) }
        }
        return true
    }

    private fun readRingOrFinish(params: JobParameters, store: BatteryStore, ringAllowed: Boolean, run: Int) {
        if (!runs.live(run)) return
        val address = PollScheduler.ringAddress(this)
        if (!ringAllowed || !PollScheduler.ringEnabled(this) || address == null) {
            jobFinished(params, false)
            return
        }
        val bleStart = android.os.SystemClock.elapsedRealtime()
        reader = RingReader(applicationContext, address, "job") { reading, error ->
            reader = null
            Background.io.execute {
                try {
                    store.writeTransaction {
                        Overhead.logBle(store, android.os.SystemClock.elapsedRealtime() - bleStart, reading != null)
                        if (reading != null) store.append(reading)
                        if (error != null) store.logProbe(BatteryStore.RING_ID, error)
                    }
                } catch (_: Throwable) { }
                // Always finish, or the job holds its wakelock until the system stops it.
                Background.onMain { if (runs.live(run)) jobFinished(params, false) }
            }
        }.also { it.start() }
    }

    /**
     * Collect system inputs before opening the transaction. The forecasts and capability
     * inventory then see the new readings, and settings are advanced only after commit.
     */
    private fun savePoll(store: BatteryStore, snapshot: WidgetSnapshot?, widgetError: Exception?) {
        val prefs = PollScheduler.prefs(this)
        val bucket = try {
            (getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager).appStandbyBucket
        } catch (_: Exception) { null }
        // Bucket changes explain gaps in background history when Android reduces the job quota.
        val changedBucket = bucket?.takeIf { it != prefs.getInt(KEY_LAST_BUCKET, -1) }
        val phone = PhoneBattery.read(this, "job")
        val contextChanges = ContextWatcher.prepare(this)
        val gaps = PollScheduler.gapLimits(this)
        val now = System.currentTimeMillis()
        val refresh = now - prefs.getLong(KEY_LAST_CAPABILITY, 0L) >= 24 * 3_600_000L
        val ringEnabled = refresh && PollScheduler.ringEnabled(this)
        val usageGranted = refresh && UsageSource.granted(this)
        // Readings commit on their own first: a failure in the analysis below must never roll
        // back this run's battery readings.
        SamsungWidgetSource.withRecording(this, store, snapshot) { saveWidget ->
            store.writeTransaction {
                changedBucket?.let { store.logProbe("job", "Standby bucket now $it") }
                phone?.let(store::append)
                saveWidget()
                widgetError?.let { store.logProbe(SamsungWidgetSource.SOURCE, "Widget read failed: ${it.javaClass.simpleName}") }
            }
        }
        changedBucket?.let { prefs.edit().putInt(KEY_LAST_BUCKET, it).apply() }
        // Database-only analysis in a second batch: update journal, score/issue forecasts,
        // refresh capabilities daily. It sees the readings committed above.
        store.writeTransaction {
            contextChanges.write(store)
            ForecastKeeper.tick(store, listOfNotNull("phone", store.primaryWatchId(), BatteryStore.RING_ID), gaps)
            if (refresh) CapabilityProbe.refresh(store, ringEnabled, usageGranted, now, gaps)
        }
        contextChanges.applySettings()
        if (refresh) prefs.edit().putLong(KEY_LAST_CAPABILITY, now).apply()
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runs.stop()
        reader?.cancel()
        reader = null
        // Android cut this check short: note why, so a gap in the readings has a reason.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val reason = jobStopReason(params.stopReason)
            val app = applicationContext
            Background.io.execute { bestEffort { BatteryStore.get(app).logProbe("job", "Background check stopped early: $reason") } }
        }
        return false
    }
}

/** Plain words for [JobParameters.getStopReason] (Android 12 and later). */
internal fun jobStopReason(code: Int): String = when (code) {
    JobParameters.STOP_REASON_CANCELLED_BY_APP -> "cancelled by the app"
    JobParameters.STOP_REASON_PREEMPT -> "replaced by another job"
    JobParameters.STOP_REASON_TIMEOUT -> "ran out of time"
    JobParameters.STOP_REASON_DEVICE_STATE -> "phone state changed"
    JobParameters.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW -> "battery low"
    JobParameters.STOP_REASON_CONSTRAINT_CHARGING -> "charger unplugged"
    JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY -> "network lost"
    JobParameters.STOP_REASON_CONSTRAINT_DEVICE_IDLE -> "phone no longer idle"
    JobParameters.STOP_REASON_CONSTRAINT_STORAGE_NOT_LOW -> "storage low"
    JobParameters.STOP_REASON_QUOTA -> "background time used up"
    JobParameters.STOP_REASON_BACKGROUND_RESTRICTION -> "background use restricted"
    JobParameters.STOP_REASON_APP_STANDBY -> "app standby"
    JobParameters.STOP_REASON_USER -> "stopped by the user"
    JobParameters.STOP_REASON_SYSTEM_PROCESSING -> "system busy"
    JobParameters.STOP_REASON_ESTIMATED_APP_LAUNCH_TIME_CHANGED -> "app launch estimate changed"
    JobParameters.STOP_REASON_TIMEOUT_ABANDONED -> "ran out of time (abandoned)"
    else -> "reason $code"
}
