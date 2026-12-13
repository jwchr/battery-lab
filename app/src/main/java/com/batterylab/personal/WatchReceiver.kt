package com.batterylab.personal

import android.util.Log
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService

internal fun validWatchTimestamp(timeMs: Long, nowMs: Long): Boolean =
    timeMs > 0 && timeMs - nowMs <= 10 * 60_000L

/** Receives a Watch8 battery snapshot from the separately installed Wear OS companion. */
class WatchReceiver : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        val store = BatteryStore.get(this)
        forEachIsolated(events, onError = { _, error ->
            // Class name only: the message could carry the Watch's own text.
            Log.w("BatteryLab", "Watch event processing failed: ${error.javaClass.simpleName}")
        }) { event ->
            // Each sample has its own path (/batterylab/watch/<time>); older watch builds use
            // the single /batterylab/watch item.
            val path = event.dataItem.uri.path ?: return@forEachIsolated
            if (event.type != DataEvent.TYPE_CHANGED ||
                (path != "/batterylab/watch" && !path.startsWith("/batterylab/watch/"))) return@forEachIsolated
            val data = DataMapItem.fromDataItem(event.dataItem).dataMap
            val reading = watchReading(data.getInt("percent", -1), data.getLong("time_ms", 0L),
                data.getString("model"), data.getBoolean("charging"), System.currentTimeMillis())
                ?: return@forEachIsolated
            store.appendIfNew(reading)
            // Stored: remove the sample so the watch's backlog doesn't grow.
            if (path != "/batterylab/watch") Wearable.getDataClient(this).deleteDataItems(event.dataItem.uri)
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
