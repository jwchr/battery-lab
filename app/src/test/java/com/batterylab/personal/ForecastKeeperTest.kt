package com.batterylab.personal

import org.junit.Assert.*
import org.junit.Test

class ForecastKeeperTest {
    private val hour = 3_600_000L
    private val day = 24 * hour
    private val now = 1_700_000_000_000L
    private val gaps = GapLimits()

    private fun reading(time: Long, percent: Int, charging: Boolean? = false, source: String = "android") =
        Reading("phone", time, percent, charging, source)

    private fun pending(time: Long, percent: Int = 90) =
        Forecast(1, "phone", time, percent, 2.0, percent / 2.0, null, null,
            ForecastScoring.MODEL_VERSION, null, null, null, "PENDING")

    private fun checkTick(history: List<Reading>, pending: List<Forecast>, expectedFrom: Long?,
                          lastForecast: Long? = pending.maxOfOrNull { it.issuedMs }): ForecastKeeper.Changes {
        val loads = mutableListOf<Long>()
        val actual = ForecastKeeper.evaluate("phone", pending, now, gaps, { history.lastOrNull() }, { lastForecast },
            { from -> loads += from; history.filter { it.timeMs >= from } },
            { from, to -> history.lastOrNull {
                it.timeMs in from..to && (it.percent != 100 || it.charging == true || it.source != SamsungWidgetSource.SOURCE)
            }?.takeIf { it.charging == true } })
        assertEquals(listOfNotNull(expectedFrom), loads)
        assertEquals(oldTick(history, pending, lastForecast), actual)
        return actual
    }

    @Test fun skippedIssuingWithoutPendingLoadsNoHistory() {
        val latest = reading(now, 80)
        assertNull(checkTick(listOf(latest), emptyList(), null, now - hour + 1).forecast)
        assertNull(checkTick(listOf(latest.copy(charging = true)), emptyList(), null).forecast)
        assertNull(checkTick(listOf(latest.copy(timeMs = now - hour / 2 - 1)), emptyList(), null).forecast)
        assertNull(checkTick(emptyList(), emptyList(), null).forecast)
    }

    @Test fun canIssueAtExactAgeAndIntervalBoundaries() {
        val latest = reading(now - hour / 2, 84).copy(
            detail = ReadingDetail(androidDischargeMs = 10 * hour, androidPersonalized = true))
        val history = listOf(reading(latest.timeMs - hour, 90), latest)
        val forecast = checkTick(history, emptyList(), now - 4 * day, now - hour).forecast!!
        assertEquals(latest.timeMs, forecast.issuedMs)
        assertEquals(6.0, forecast.labRatePerHour, 1e-9)
        assertEquals(10.0, forecast.androidHoursToEmpty!!, 1e-9)
        assertEquals(true, forecast.androidPersonalized)
    }

    @Test fun scoringOnlyLoadsFromOldestPending() {
        val from = now - 3 * hour
        val history = (0..3).map { reading(from + it * hour, 90 - it) }
        val recent = pending(now - hour / 2, 87).copy(id = 2)
        val scores = checkTick(history, listOf(pending(from), recent), from).scores
        assertEquals(ForecastScore(88.0, null, null, "PENDING"), scores.single().second)
    }

    @Test fun issuingAndScoringShareOneLoadWithEitherWindowWider() {
        val history = (0..3).map { reading(now - (3 - it) * hour, 90 - 2 * it) }
        val recent = pending(now - 3 * hour)
        val short = checkTick(history, listOf(recent), now - 4 * day)
        assertEquals(86.0, short.scores.single().second.actual2h!!, 1e-9)
        assertEquals(2.0, short.forecast!!.labRatePerHour, 1e-9)

        val cap = now - 30 * day
        val old = pending(now - 31 * day).copy(actual2h = 82.0)
        val long = checkTick(listOf(reading(cap - hour, 10, true)) + history, listOf(old), cap)
        assertEquals(ForecastScore(82.0, null, null, "SCORED"), long.scores.single().second)
        assertEquals(short.forecast, long.forecast)
        assertNull(checkTick(emptyList(), listOf(old), cap).forecast)
    }

    @Test fun scoringKeepsTheChargeThatStartedBeforeItsWindow() {
        val from = now - 10 * hour
        val widget = SamsungWidgetSource.SOURCE
        val history = listOf(reading(from - 2 * hour, 99, true, widget),
            reading(from - hour, 100, null, widget), reading(from, 100, false, widget),
            reading(from + hour, 100, false, widget), reading(from + 2 * hour, 99, false, widget))
        val scores = checkTick(history, listOf(pending(from, 100)), from).scores
        assertEquals("CENSORED_CHARGED", scores.single().second.status)
    }

    @Test fun rangeStartsDoNotCarryAFullHoldIntoTheWrongWindow() {
        val start = now - 4 * day
        val widget = SamsungWidgetSource.SOURCE
        val history = listOf(reading(start - hour, 99, true, widget), reading(start, 100, false, widget),
            reading(start + hour, 100, false, widget), reading(start + 2 * hour, 97, false, widget),
            reading(start + 3 * hour, 95, false, widget), reading(now, 100, false, widget))
        val old = pending(start - hour, 99)
        val result = checkTick(history, listOf(old), old.issuedMs)
        assertEquals("CENSORED_CHARGED", result.scores.single().second.status)
        assertEquals(5.0 / 3, result.forecast!!.labRatePerHour, 1e-9)
    }

    @Test fun latestInferredFullHoldSkipsTheHistoryLoadEvenWithEqualTimestamps() {
        val widget = SamsungWidgetSource.SOURCE
        val history = listOf(reading(now - 3 * hour, 93), reading(now - 2 * hour, 88),
            reading(now, 99, true, widget), reading(now, 100, false, widget))
        assertNull(checkTick(history, emptyList(), null).forecast)
    }

    private fun oldTick(history: List<Reading>, pending: List<Forecast>, lastForecast: Long?): ForecastKeeper.Changes {
        val readings = BatteryStats.fullHoldAsCharging(history.filter { it.timeMs >= now - 4 * day })
        val scoreFrom = maxOf(now - 30 * day, pending.minOfOrNull { it.issuedMs } ?: now)
        val scoring = if (scoreFrom >= now - 4 * day) readings
            else BatteryStats.fullHoldAsCharging(history.filter { it.timeMs >= scoreFrom })
        val scores = ForecastKeeper.rescore(pending, scoring, now, gaps)
        val last = readings.lastOrNull()
        if (last == null || last.charging == true || now - last.timeMs > 30 * 60_000L ||
            (lastForecast ?: 0L) > now - hour) return ForecastKeeper.Changes(scores, null)
        val points = readings.map { BatteryPoint.of(it) }
        val rate = BatteryMath.estimate(points, gaps)?.percentPerHour
            ?: BatteryMath.historicalRate(BatteryMath.dischargeStretches(points, gaps = gaps).filter { it.endMs < last.timeMs })
            ?: return ForecastKeeper.Changes(scores, null)
        if (rate <= 0) return ForecastKeeper.Changes(scores, null)
        return ForecastKeeper.Changes(scores, Forecast(0, last.device, last.timeMs, last.percent, rate, last.percent / rate,
            last.detail?.androidDischargeMs?.let { it / 3_600_000.0 }, last.detail?.androidPersonalized,
            ForecastScoring.MODEL_VERSION, null, null, null, "PENDING"))
    }
}
