package com.batterylab.personal

/**
 * Picks where an A/B test's start or finish Ring reading comes from.
 *
 * Only the monitoring arm may wake the Ring over BLE. Every other arm (baseline, ring_alone,
 * ring_with_watch) is meant to add zero Ring wakeups, so when no widget or fresh manual reading
 * exists it refuses instead of silently falling back to a BLE read.
 */
object ExperimentEndpoint {
    /** Whether anything may connect to the Ring over BLE while [activeMode] runs (null: no test). */
    fun bleAllowed(activeMode: String?) = activeMode == null || activeMode == "monitoring"

    /** Whether the background job may read the Ring: monitoring is on, a Ring is chosen, and no running test forbids BLE. */
    fun backgroundReadAllowed(monitoringOn: Boolean, hasRingAddress: Boolean, activeMode: String?) =
        monitoringOn && hasRingAddress && bleAllowed(activeMode)

    /** Whether Ring monitoring stays on after a restore, given the test that is now running (if any). */
    fun monitoringAfterImport(monitoringOn: Boolean, activeMode: String?) = monitoringOn && bleAllowed(activeMode)

    /** Whether the monitoring switch may change: never mid-test, since it would change the arm's conditions. */
    fun monitoringSwitchAllowed(activeMode: String?) = activeMode == null

    /** An imported copy completes a known test only if that test is still open and the end is valid. */
    fun importCompletes(knownEndMs: Long?, startMs: Long, endMs: Long?, endPct: Int?) =
        knownEndMs == null && endMs != null && endPct != null && endMs > startMs

    internal fun importKey(device: String, mode: String, startMs: Long) = "$device|$mode|$startMs"

    internal fun importKey(e: Experiment) = importKey(e.device, e.mode, e.startMs)

    internal fun nextFreeStart(readingMs: Long, usedStarts: Set<Long>): Long {
        var startMs = readingMs
        while (startMs in usedStarts) startMs = Math.addExact(startMs, 1L)
        return startMs
    }

    internal fun abandonmentToApply(local: Experiment, backupMs: Long?): Long? =
        if (local.endMs == null) ContextRows.markToApply(local.abandonedMs, backupMs) else null

    /** Only the four test types are imported; anything else in a backup file is skipped. */
    fun knownMode(mode: String) = mode in BatteryStore.EXPERIMENT_MODES

    /**
     * An imported test that is new here is added if it finished, or if it is still running and no
     * other test is running here, so a restore can't leave two tests running at once.
     */
    fun importAdds(endMs: Long?, anotherRunning: Boolean) = endMs != null || !anotherRunning

    /**
     * An imported end is usable only with its percentage and after the start; a running test has
     * neither (the export writes both or none). Anything else is a damaged row.
     */
    fun importEndValid(startMs: Long, endMs: Long?, endPct: Int?,
                       endGiven: Boolean = endMs != null, pctGiven: Boolean = endPct != null) = when {
        // A field that is in the file but didn't parse (a bad time, a 101%) is damage, not "running".
        endGiven && endMs == null || pctGiven && endPct == null -> false
        endMs == null -> endPct == null
        else -> endPct != null && endMs > startMs
    }

    /**
     * The running tests from a file still to add after the import: one the same file also lists as
     * finished (a merged or repeated backup) is already in, so it must not come back as running.
     */
    fun <V> runningLeft(running: Map<String, V>, added: Set<String>): List<V> =
        running.filterKeys { it !in added }.values.toList()

    /**
     * The monitoring setting a start must restore. A start taking over from a stale one keeps the
     * setting saved before that one switched monitoring off, not the "off" it finds now.
     */
    fun monitoringBeforeStart(pendingSinceMs: Long, pendingWasMonitoring: Boolean, monitoringNow: Boolean) =
        if (pendingSinceMs != 0L) pendingWasMonitoring else monitoringNow

    /**
     * A start waits on its first reading (Bluetooth gives up after 20 seconds); after this long it is
     * stale. Times are [android.os.SystemClock.elapsedRealtime], which a clock change can't move.
     */
    const val START_PENDING_MS = 60_000L

    fun startPending(sinceMs: Long, nowMs: Long) = sinceMs > 0 && nowMs - sinceMs in 0 until START_PENDING_MS

    const val MANUAL_MAX_AGE_MS = 120_000L

    /** A running test is abandoned automatically after this long: the 12-hour target plus 2 hours. */
    const val MAX_RUN_MS = 14 * 3_600_000L

    fun pastCap(startMs: Long, nowMs: Long) = nowMs - startMs > MAX_RUN_MS

    /**
     * Ring monitoring once a test is abandoned. The monitoring arm always turns it off. Abandoned
     * by the user, the other arms go back to how monitoring was before the test (or stay as they
     * are if that isn't known). Abandoned automatically, nothing else changes: a background step
     * never turns Bluetooth on.
     */
    fun monitoringAfterAbandon(mode: String, current: Boolean, beforeTest: Boolean?, byUser: Boolean): Boolean = when {
        allowsBle(mode) -> false
        byUser -> beforeTest ?: current
        else -> current
    }

    sealed class Choice {
        /** Use this stored reading as the endpoint. */
        data class Use(val reading: Reading) : Choice()
        /** Read the Ring over BLE (monitoring arm only). */
        object ReadBle : Choice()
        /** No zero-radio reading is available; the arm must not start or finish now. */
        /** [canEnterManually]: a fresh manual Ring reading would let this start, so offer that button. */
        data class Refuse(val reason: String, val canEnterManually: Boolean = false) : Choice()
    }

    fun allowsBle(mode: String) = mode == "monitoring"

    /**
     * @param widgetRingPercent the percent the Samsung widget shows for the labeled Ring slot right
     *   now, or null when the widget is unreadable or has no Ring slot.
     * @param latest the newest stored reading for the Ring device. Widget readings are deduplicated,
     *   so its time is when that value was first seen, which can be well before [nowMs].
     */
    fun choose(
        mode: String,
        widgetRingPercent: Int?,
        latest: Reading?,
        nowMs: Long,
        hasRingAddress: Boolean,
        widgetSource: String = SamsungWidgetSource.SOURCE,
    ): Choice {
        if (widgetRingPercent != null && latest != null && latest.source == widgetSource &&
            latest.percent == widgetRingPercent) return Choice.Use(latest)
        if (latest != null && latest.source == "manual_widget" && nowMs - latest.timeMs in 0..MANUAL_MAX_AGE_MS)
            return Choice.Use(latest)
        if (allowsBle(mode) && hasRingAddress) return Choice.ReadBle
        return Choice.Refuse(
            if (allowsBle(mode)) "No current Ring reading. Label the Ring in the Samsung widget section, enter it manually, or choose your paired Ring."
            else "The Samsung widget isn't showing the Ring right now, and this test must not wake the Ring. " +
                "Try again once the Ring shows in the widget, or enter its percent manually.",
            canEnterManually = true,
        )
    }
}
