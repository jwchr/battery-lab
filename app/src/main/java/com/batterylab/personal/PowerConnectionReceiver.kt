package com.batterylab.personal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger

/**
 * Records the phone the moment it's plugged in or unplugged, plus a second read 3.5 s after
 * plugging in once fast-charging negotiation has settled. Android won't deliver these events to an
 * app that isn't running, so this only works while Battery Lab's process is alive (after a check
 * or while the app is open); the 15-minute checks still record plug type either way.
 */
class PowerConnectionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val connected = when (intent.action) {
            Intent.ACTION_POWER_CONNECTED -> true
            Intent.ACTION_POWER_DISCONNECTED -> false
            else -> return
        }
        val app = context.applicationContext
        val pending = goAsync()
        PowerReceiverAsync.runWithSnapshot(
            connected = connected,
            // Android 14+ can deliver cached broadcasts late. Do not label the current reading
            // with a plug state that is already known to be wrong.
            isCurrent = { PlugEvent.stillCurrent(connected, PhoneBattery.isPlugged(app)) },
            snapshot = { trigger -> snapshot(app, trigger) },
            logLate = {
                try { BatteryStore.get(app).logProbe("power", "Skipped a late ${if (connected) "plug" else "unplug"} event") } catch (_: Throwable) { }
            },
            finish = { pending.finish() },
            postToIo = { Background.io.execute(it) },
            postDelayed = { delayMs, block -> Background.onMainDelayed(delayMs, block) },
            // Same clock as Handler.postDelayed, so the checks agree with the timers.
            now = { SystemClock.uptimeMillis() },
        )
    }

    private fun snapshot(context: Context, trigger: String): () -> Unit {
        val reading = runCatching {
            if (trigger == "plug_settled" && PhoneBattery.isPlugged(context) == false) null
            else PhoneBattery.read(context, trigger)
        }
        return {
            try {
                reading.getOrThrow()?.let { BatteryStore.get(context).append(it) }
            } catch (e: Throwable) {
                try { BatteryStore.get(context).logProbe("power", "Plug read or save failed: ${e.javaClass.simpleName}") } catch (_: Throwable) { }
            }
        }
    }

    companion object {
        @Volatile private var registered = false

        /** Registers once per process on the application context; safe to call often. */
        fun ensureRegistered(context: Context) {
            if (registered) return
            synchronized(this) {
                if (registered) return
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
                }
                if (android.os.Build.VERSION.SDK_INT >= 33)
                    context.applicationContext.registerReceiver(PowerConnectionReceiver(), filter, Context.RECEIVER_NOT_EXPORTED)
                else context.applicationContext.registerReceiver(PowerConnectionReceiver(), filter)
                registered = true
            }
        }
    }
}

/** Pure check, unit-tested: an event is current unless the charger state is known and disagrees. */
internal object PlugEvent {
    fun stillCurrent(connected: Boolean, pluggedNow: Boolean?) = pluggedNow == null || pluggedNow == connected
}

/** Plain-lambda broadcast lifetime, independent of Android so queued work and time are testable. */
internal object PowerReceiverAsync {
    private const val WAITING = 0
    private const val SETTLED_STARTED = 1
    private const val FINISHED = 2
    /** The broadcast is finished by then at the latest, under Android's 10 s receiver limit. */
    internal const val DEADLINE_MS = 8_000L
    /** A settled read that hasn't started by then is skipped, leaving its save time before the limit. */
    internal const val SETTLED_START_CUTOFF_MS = 6_000L

    /** Combined worker reads still need time to take the reading before the deadline. */
    fun run(
        connected: Boolean,
        isCurrent: () -> Boolean,
        read: (String) -> Unit,
        logLate: () -> Unit,
        finish: () -> Unit,
        postToIo: (() -> Unit) -> Unit,
        postDelayed: (Long, () -> Unit) -> Unit,
        now: () -> Long,
    ) = runWithSnapshot(connected, isCurrent, { trigger -> { read(trigger) } }, logLate, finish,
        postToIo, postDelayed, now, settledSaveCutoffMs = SETTLED_START_CUTOFF_MS, saveAfterDeadline = false)

    fun runWithSnapshot(
        connected: Boolean,
        isCurrent: () -> Boolean,
        snapshot: (String) -> (() -> Unit),
        logLate: () -> Unit,
        finish: () -> Unit,
        postToIo: (() -> Unit) -> Unit,
        postDelayed: (Long, () -> Unit) -> Unit,
        now: () -> Long,
        settledSaveCutoffMs: Long = DEADLINE_MS,
        /** A snapshot was taken on time, so a busy worker saves it late rather than dropping it. */
        saveAfterDeadline: Boolean = true,
    ) {
        val state = AtomicInteger(WAITING)
        fun finishOnce() {
            if (state.getAndSet(FINISHED) != FINISHED) finish()
        }
        fun guarded(block: () -> Unit) {
            try { block() } catch (failure: Throwable) {
                finishOnce()
                throw failure
            }
        }

        guarded {
            val startedAt = now()
            fun queueSave(save: () -> Unit, finishAfter: Boolean, cutoffMs: Long = DEADLINE_MS) {
                postToIo {
                    guarded {
                        if (saveAfterDeadline || (state.get() != FINISHED && now() - startedAt < cutoffMs)) save()
                        if (finishAfter) finishOnce()
                    }
                }
            }
            // Every path gets the cap, so a stuck I/O thread can't hold the broadcast past
            // Android's limit. This callback runs on main, not behind a possibly busy I/O queue.
            // A save that already started can still complete after the cap if the process lives.
            postDelayed((DEADLINE_MS - (now() - startedAt)).coerceAtLeast(0)) { finishOnce() }
            if (!isCurrent()) {
                queueSave(logLate, finishAfter = true)
                return@guarded
            }
            queueSave(snapshot(if (connected) "plug" else "unplug"), finishAfter = !connected)
            if (connected && state.get() != FINISHED) {
                postDelayed((3_500 - (now() - startedAt)).coerceAtLeast(0)) {
                    guarded {
                        if (state.compareAndSet(WAITING, SETTLED_STARTED)) {
                            val elapsed = now() - startedAt
                            when {
                                elapsed >= DEADLINE_MS -> finishOnce()
                                elapsed >= SETTLED_START_CUTOFF_MS -> queueSave({}, finishAfter = true)
                                else -> queueSave(snapshot("plug_settled"), finishAfter = true, cutoffMs = settledSaveCutoffMs)
                            }
                        }
                    }
                }
            }
        }
    }
}
