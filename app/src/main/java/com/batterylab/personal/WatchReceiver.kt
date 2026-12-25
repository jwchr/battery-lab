package com.batterylab.personal

import android.net.Uri
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal fun validWatchTimestamp(timeMs: Long, nowMs: Long): Boolean =
    timeMs > 0 && timeMs - nowMs <= 10 * 60_000L

/** Receives a Watch8 battery snapshot from the separately installed Wear OS companion. */
class WatchReceiver : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        val store = BatteryStore.get(this)
        var arrived = false
        forEachIsolated(events, onError = { _, error -> noteFailure(store, error) }) { event ->
            // Each sample has its own path (/batterylab/watch/<time>); older watch builds use
            // the single /batterylab/watch item.
            val path = event.dataItem.uri.path ?: return@forEachIsolated
            if (event.type != DataEvent.TYPE_CHANGED ||
                (path != "/batterylab/watch" && !path.startsWith(SAMPLES))) return@forEachIsolated
            arrived = true
            take(store, event.dataItem, path, retry = false)
        }
        // Not for the echoes of our own deletes.
        if (arrived) try { takeLeftovers(store) } catch (error: Exception) { noteFailure(store, error) }
    }

    /**
     * Android announces a sample once. One whose save failed, or that was ahead of this phone's
     * clock, stays on the Data Layer and used to be lost for good. Each new sample (about every
     * 2 hours) is a free moment to try those again, with no extra wakeup.
     */
    private fun takeLeftovers(store: BatteryStore) {
        val all = Uri.Builder().scheme("wear").authority("*").path(SAMPLES).build()
        val query = Wearable.getDataClient(this).getDataItems(all, DataClient.FILTER_PREFIX)
        val items = try { Tasks.await(query, 10, TimeUnit.SECONDS) } catch (error: TimeoutException) {
            query.addOnSuccessListener { it.release() } // an answer that comes too late still holds memory
            throw error
        }
        try {
            var saved = 0
            forEachIsolated(items, onError = { _, error -> noteFailure(store, error) }) { item ->
                if (take(store, item, item.uri.path ?: return@forEachIsolated, retry = true)) saved++
            }
            if (saved > 0) store.logProbe(WATCH_APP, "Saved $saved Watch app sample(s) that were missed the first time")
        } finally { items.release() }
    }

    /** True when the sample was new and is now saved. */
    private fun take(store: BatteryStore, item: DataItem, path: String, retry: Boolean): Boolean {
        val data = DataMapItem.fromDataItem(item).dataMap
        val sample = WatchSample(data.getInt("percent", -1), data.getLong("time_ms", 0L), data.getString("model"),
            data.getBoolean("charging"), data.getInt("runs", -1), data.getInt("failed", -1), data.getInt("stopped", -1),
            data.getInt("bucket", -1), data.getLong("up_ms", -1L))
        val result = takeWatchSample(sample, System.currentTimeMillis(), retry,
            previousMs = { store.latestFrom(it.device, it.source)?.timeMs }, save = store::appendIfNew,
            log = { bestEffort { store.logProbe(WATCH_APP, it) } })
        // Done with it: remove the sample so the watch's backlog doesn't grow. An early one stays for later.
        if (result != WatchTake.TOO_EARLY && path != "/batterylab/watch") Wearable.getDataClient(this).deleteDataItems(item.uri)
        return result == WatchTake.SAVED
    }

    private fun noteFailure(store: BatteryStore, error: Exception) {
        // Class name only: the message could carry the Watch's own text.
        val text = "Watch event processing failed: ${error.javaClass.simpleName}"
        Log.w("BatteryLab", text)
        bestEffort { store.logProbe(WATCH_APP, text) }
    }

    private companion object {
        const val SAMPLES = "/batterylab/watch/"
        const val WATCH_APP = "watch_app"
    }
}

/** One Watch sample. The last five say how the Watch app has run since its last sample; -1 = not sent. */
internal data class WatchSample(val percent: Int, val timeMs: Long, val model: String?, val charging: Boolean,
                                val runs: Int = -1, val failed: Int = -1, val stopped: Int = -1,
                                val bucket: Int = -1, val upMs: Long = -1L)

internal enum class WatchTake { SAVED, ALREADY_SAVED, TOO_EARLY, UNUSABLE }

/** Saves one sample. A refusal or a long silence before it is logged, so neither passes unseen. */
internal fun takeWatchSample(sample: WatchSample, nowMs: Long, retry: Boolean, previousMs: (Reading) -> Long?,
                             save: (Reading) -> Boolean, log: (String) -> Unit): WatchTake {
    val reading = watchReading(sample.percent, sample.timeMs, sample.model, sample.charging, nowMs)
    if (reading == null) {
        if (sample.percent !in 0..100 || sample.timeMs <= 0) {
            log("Watch app sample refused: no usable percent or time")
            return WatchTake.UNUSABLE
        }
        // Logged once, when it arrives, not on every later try.
        if (!retry) log("Watch app sample is ahead of the phone's clock; will try it again")
        return WatchTake.TOO_EARLY
    }
    val previous = previousMs(reading)
    if (!save(reading)) return WatchTake.ALREADY_SAVED
    watchQuietNote(previous, sample)?.let(log)
    return WatchTake.SAVED
}

/** A silence this long means at least one 2-hour sample is missing even with the most delay and both retries. */
internal const val WATCH_QUIET_MS = 5 * 3_600_000L

internal fun watchQuietNote(previousMs: Long?, sample: WatchSample): String? {
    val quiet = sample.timeMs - (previousMs ?: return null)
    if (quiet <= WATCH_QUIET_MS) return null
    val why = if (sample.runs < 0) "This Watch app version doesn't say why."
        else "Scheduled runs since its last sample, up to this one: ${sample.runs}, ${sample.failed} failed, ${sample.stopped} stopped by Android. " +
            "Standby bucket ${sample.bucket}. " +
            if (sample.upMs in 0 until quiet) "The Watch restarted in between." else "The Watch did not restart."
    return "Watch app was quiet for ${String.format(Locale.US, "%.1f", quiet / 3_600_000.0)} h. $why"
}

/** How many of its 2-hour samples the Watch app delivered lately. */
internal data class WatchAppSamples(val seen: Int, val expected: Int, val days: Int, val longestQuietMs: Long) {
    companion object {
        private const val DAY = 86_400_000L
        /** Null until the Watch app has a full day of history. Extra samples from its button don't count. */
        fun of(watch: List<Reading>, nowMs: Long): WatchAppSamples? {
            val times = watch.filter { it.source == "wear_os" && it.timeMs <= nowMs }.map { it.timeMs }.sorted()
            val first = times.firstOrNull() ?: return null
            val days = ((nowMs - first) / DAY).toInt().coerceAtMost(7)
            if (days < 1) return null
            val from = nowMs - days * DAY
            var counted = Long.MIN_VALUE / 2
            var seen = 0
            for (t in times) if (t >= from && t - counted >= 90 * 60_000L) { seen++; counted = t }
            val marks = listOf(from) + times.filter { it >= from } + nowMs
            return WatchAppSamples(seen, days * 12, days, marks.zipWithNext { a, b -> b - a }.max())
        }
    }
}

/** Longest Watch model name kept; longer names are cut so a bad sample can't bloat the history. */
internal const val WATCH_MODEL_MAX = 40

/**
 * The reading a Watch sample stands for, or null when it can't be real: percent outside 0..100,
 * a missing time, or a time more than 10 minutes ahead of the phone's clock.
 */
internal fun watchReading(percent: Int, timeMs: Long, model: String?, charging: Boolean, nowMs: Long): Reading? {
    if (percent !in 0..100) return null
    if (!validWatchTimestamp(timeMs, nowMs)) return null
    val name = model?.trim()?.take(WATCH_MODEL_MAX)?.ifEmpty { null } ?: "Watch"
    return Reading("watch:$name", timeMs, percent, charging, "wear_os")
}
