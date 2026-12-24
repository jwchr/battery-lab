package com.batterylab.personal

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.roundToInt

class CapacityProxyTest {
    private val day = 86_400_000L
    private val now = 40 * day
    private fun formatMah(mah: Double) = String.format(Locale.US, "%,d", mah.roundToInt())

    @Test fun capacityCaptionKeepsRatedMinimumWithAdvertisedCapacity() {
        assertEquals(
            "Roughly 95% of the 4,500 mAh advertised (4,400 mAh rated minimum). " +
                "This is a charge-counter estimate, not a battery health test.",
            CapacityProxy.capacityCaption(95, PhoneSpec(4500.0, 4400.0), ::formatMah),
        )
    }

    @Test fun capacityCaptionWithoutPercentStillIncludesRatedMinimum() {
        assertEquals("Advertised: 4,500 mAh (4,400 mAh rated minimum).",
            CapacityProxy.capacityCaption(null, PhoneSpec(4500.0, 4400.0), ::formatMah))
    }

    @Test fun capacityCaptionWithoutSpecRemainsEmpty() {
        assertEquals("", CapacityProxy.capacityCaption(null, null, ::formatMah))
    }

    @Test fun fullReadingCaptionCountsOtherReadingsAndKeepsSpread() {
        val estimate = CapacityProxy.summarize(listOf(
            reading(0, 4500, 100, true),
            reading(1, 4000, 20), reading(2, 4200, 50), reading(3, 5000, 90), reading(4, 4400, 60),
            reading(1, 4500, 10),
        ), now)
        assertEquals(
            "From the highest counter in the latest 100% stretch; 4 other readings between 20% and 90%, not charging " +
                "(1 skipped while charging, 1 below 20%). Spread ±200 mAh.",
            CapacityProxy.readingsCaption(estimate, ::formatMah),
        )
    }

    @Test fun fullReadingCaptionWithoutOtherReadingsOmitsPartialSampleClaim() {
        val estimate = CapacityProxy.summarize(listOf(
            reading(0, 4500, 100, true), reading(1, 4500, 10),
        ), now)
        assertEquals(
            "From the highest counter in the latest 100% stretch (1 skipped while charging, 1 below 20%).",
            CapacityProxy.readingsCaption(estimate, ::formatMah),
        )
    }

    @Test fun partialReadingCaptionStaysUnchanged() {
        val estimate = CapacityProxy.summarize(listOf(reading(1, 4500, 30), reading(2, 4500, 70)), now)
        assertEquals("From 2 readings between 30% and 70%, not charging (0 skipped while charging, 0 below 20%).",
            CapacityProxy.readingsCaption(estimate, ::formatMah))
    }

    @Test fun singleNonChargingFullReadingHasNoOtherReadings() {
        val estimate = CapacityProxy.summarize(listOf(reading(0, 4500, 100)), now)
        assertEquals(1, estimate.samples)
        assertEquals(0, estimate.otherSamples)
        assertNull(estimate.otherLowPct)
        assertNull(estimate.otherHighPct)
        assertEquals("From the highest counter in the latest 100% stretch (0 skipped while charging, 0 below 20%).",
            CapacityProxy.readingsCaption(estimate, ::formatMah))
    }

    @Test fun nonChargingFullReadingIsExcludedFromOtherCountAndRange() {
        val estimate = CapacityProxy.summarize(listOf(
            reading(0, 4500, 100), reading(1, 4200, 20), reading(2, 4400, 70),
        ), now)
        assertEquals(4500.0, estimate.estimateMah!!, 1e-9)
        assertEquals(3, estimate.samples)
        assertEquals(2, estimate.otherSamples)
        assertEquals("From the highest counter in the latest 100% stretch; 2 other readings between 20% and 70%, not charging " +
            "(0 skipped while charging, 0 below 20%).",
            CapacityProxy.readingsCaption(estimate, ::formatMah))
    }

    @Test fun fullReadingCaptionUsesSingularForOneOtherReading() {
        val estimate = CapacityProxy.summarize(listOf(
            reading(0, 4500, 100), reading(1, 4200, 80),
        ), now)
        assertEquals("From the highest counter in the latest 100% stretch; 1 other reading between 80% and 80%, not charging " +
            "(0 skipped while charging, 0 below 20%).",
            CapacityProxy.readingsCaption(estimate, ::formatMah))
    }

    @Test fun nonPositiveCountersAreNotCountedAsSkipped() {
        val estimate = CapacityProxy.summarize(listOf(
            reading(1, 0, charging = true), reading(1, -4500, charging = true),
            reading(1, 0, 10), reading(1, -4500, 10),
            reading(1, 4500, charging = true), reading(1, 4500, 10),
        ), now)
        assertNull(estimate.estimateMah)
        assertEquals(0, estimate.samples)
        assertEquals(1, estimate.skippedCharging)
        assertEquals(1, estimate.skippedLowPercent)
    }

    @Test fun emptyReadingCaptionStaysUnchanged() {
        val estimate = CapacityProxy.summarize(emptyList(), now)
        assertEquals("From 0 readings, not charging (0 skipped while charging, 0 below 20%).",
            CapacityProxy.readingsCaption(estimate, ::formatMah))
    }

    // All fixtures are synthetic; mah is the implied full capacity, not a device measurement.
    private fun reading(daysAgo: Long, mah: Int, pct: Int = 50, charging: Boolean? = false) =
        Reading("phone", now - daysAgo * day, pct, charging, "android", remainingUah = mah * pct * 10)

    private fun halves(early: List<Int>, late: List<Int>) =
        early.mapIndexed { i, mah -> reading(20, mah).copy(timeMs = now - 20 * day + i) } +
            late.mapIndexed { i, mah -> reading(5, mah).copy(timeMs = now - 5 * day + i) }

    @Test fun latestFullReadingSuppliesHeadlineEvenWhileCharging() {
        val result = CapacityProxy.summarize(listOf(
            reading(1, 4600, 100, true), reading(2, 4500, 100), reading(0, 4200),
        ), now)
        assertEquals(4600.0, result.estimateMah!!, 1e-9)
        assertTrue(result.fromFullReading)
        assertEquals(2, result.samples)
        assertEquals(1, result.skippedCharging)
    }

    @Test fun fullCapacityUsesThePeakAfterTheLastReadingBelowFull() {
        fun at(min: Long, mah: Int, pct: Int = 100) = reading(0, mah, pct).copy(timeMs = now + min * 60_000)
        val result = CapacityProxy.summarize(listOf(
            at(-15, 4810), at(-60, 5100), at(-30, 4900), at(-45, 5000, 99), at(0, 4790, 99),
        ), now)

        assertEquals(4900.0, result.estimateMah!!, 1e-9)
        assertTrue(result.fromFullReading)
    }

    @Test fun fullCapacityUsesThePeakAfterTheLastGap() {
        fun at(min: Long, mah: Int) = reading(0, mah, 100).copy(timeMs = now + min * 60_000)
        val readings = listOf(at(-120, 5100), at(-30, 4900), at(-15, 4810))

        assertEquals(4900.0, CapacityProxy.summarize(readings, now).estimateMah!!, 1e-9)
        val longerGap = GapLimits(stepMs = 90 * 60_000L)
        assertEquals(5100.0, CapacityProxy.summarize(readings, now, gaps = longerGap).estimateMah!!, 1e-9)
    }

    @Test fun partialReadingsUseMedianAndReportExclusionsAndBand() {
        val result = CapacityProxy.summarize(listOf(
            reading(1, 4000, 20), reading(2, 4200, 50), reading(3, 5000, 90), reading(4, 4400, 60),
            reading(1, 6000, charging = true), reading(1, 7000, pct = 19),
            reading(1, 7000, pct = 10, charging = true), reading(1, 4500).copy(remainingUah = null),
        ), now)
        assertEquals(4300.0, result.estimateMah!!, 1e-9)
        assertFalse(result.fromFullReading)
        assertEquals(4, result.samples)
        assertEquals(2, result.skippedCharging)
        assertEquals(1, result.skippedLowPercent)
        assertEquals(20, result.lowPct)
        assertEquals(90, result.highPct)
        assertEquals(400.0, result.spreadMah!!, 1e-9)
    }

    @Test fun ignoresOldReadingsIncludingFullReadingsAndExclusions() {
        val result = CapacityProxy.summarize(listOf(
            reading(31, 6000, 100), reading(31, 6000, charging = true), reading(31, 6000, 10),
            reading(30, 4200), reading(0, 4400),
        ), now)
        assertEquals(4300.0, result.estimateMah!!, 1e-9)
        assertFalse(result.fromFullReading)
        assertEquals(2, result.samples)
        assertEquals(0, result.skippedCharging)
        assertEquals(0, result.skippedLowPercent)
    }

    /** One value per day, with [perDay] polls on each day, early half 16+ days ago, late half under 15. */
    private fun days(early: List<Int>, late: List<Int>, perDay: Int = 3) =
        early.flatMapIndexed { d, mah -> List(perDay) { p -> reading(16L + d, mah).copy(timeMs = now - (16L + d) * day + p) } } +
            late.flatMapIndexed { d, mah -> List(perDay) { p -> reading(1L + d, mah).copy(timeMs = now - (1L + d) * day + p) } }

    @Test fun theDayHoldingTheMidpointCountsInOneHalfOnly() {
        // Hourly polls over 7 UTC calendar days with the midpoint at 14:00 on the fourth: that day goes
        // to the later half, so the earlier half has 3 days, not 4.
        val at = now + 14 * 3_600_000L
        val mid = at - 15 * day
        val polls = (0 until 7 * 24).map { hr ->
            val t = (25L - 3) * day + hr * 3_600_000L
            reading(0, if (t < mid) 5000 else 4000).copy(timeMs = t)
        }
        assertEquals(Trend.NOT_ENOUGH, CapacityProxy.summarize(polls, at, ZoneOffset.UTC).trend)
        // One more earlier day gives each half 4 days, and the drop is named.
        val more = (0 until 24).map { hr -> reading(0, 5000).copy(timeMs = (25L - 4) * day + hr * 3_600_000L) }
        assertEquals(Trend.LOWER, CapacityProxy.summarize(more + polls, at, ZoneOffset.UTC).trend)
    }

    private val newYork = ZoneId.of("America/New_York")
    private fun newYorkTime(local: String) = LocalDateTime.parse(local).atZone(newYork).toInstant().toEpochMilli()
    private fun newYorkReading(local: String, mah: Int) = reading(0, mah).copy(timeMs = newYorkTime(local))

    private fun trendDaysInNewYork() =
        (6..9).map { newYorkReading("2026-01-0${it}T12:00:00", 5000) } +
            (17..18).map { newYorkReading("2026-01-${it}T12:00:00", 4000) }

    @Test fun eveningPollsOnOneLocalDateCountOnce() {
        val at = newYorkTime("2026-01-29T12:00:00")
        val days = trendDaysInNewYork()
        val lateEvening = listOf(newYorkReading("2026-01-19T21:00:00", 4000),
            newYorkReading("2026-01-19T23:00:00", 4000))
        assertEquals(Trend.NOT_ENOUGH, CapacityProxy.summarize(days + lateEvening, at, newYork).trend)

        // UTC midnight is 7 pm in New York in January. Both readings are on the third local day.
        val acrossUtcMidnight = listOf(newYorkReading("2026-01-19T18:59:00", 4000),
            newYorkReading("2026-01-19T19:01:00", 4000))
        assertEquals(Trend.NOT_ENOUGH, CapacityProxy.summarize(days + acrossUtcMidnight, at, newYork).trend)
    }

    @Test fun pollsAcrossLocalMidnightCountAsTwoDays() {
        val at = newYorkTime("2026-01-29T12:00:00")
        val acrossLocalMidnight = listOf(newYorkReading("2026-01-19T23:59:00", 4000),
            newYorkReading("2026-01-20T00:01:00", 4000))
        val result = CapacityProxy.summarize(trendDaysInNewYork() + acrossLocalMidnight, at, newYork)
        assertEquals(Trend.LOWER, result.trend)
    }

    @Test fun theWholeLocalMidpointDateGoesToTheLaterHalf() {
        val at = newYorkTime("2026-01-29T21:00:00")
        val polls = listOf(newYorkReading("2026-01-14T18:00:00", 5000),
            newYorkReading("2026-01-14T22:00:00", 4000))
        val result = CapacityProxy.summarize(polls, at, newYork)
        assertNull(result.earlyMah)
        assertEquals(4500.0, result.lateMah!!, 1e-9)
    }

    @Test fun threeDaysInAHalfCannotEstablishTrend() {
        val result = CapacityProxy.summarize(days(List(3) { 5000 }, List(4) { 4000 }), now)
        assertEquals(Trend.NOT_ENOUGH, result.trend)
    }

    @Test fun manyPollsOnOneDayCountAsOneDay() {
        // 40 polls a half used to pass the old 10-sample rule; they are one day each.
        val result = CapacityProxy.summarize(halves(List(40) { 5000 }, List(40) { 4000 }), now)
        assertEquals(Trend.NOT_ENOUGH, result.trend)
    }

    @Test fun equalMediansGiveNoClearChange() {
        val result = CapacityProxy.summarize(days(List(4) { 4500 }, List(4) { 4500 }), now)
        assertEquals(Trend.NO_CLEAR_CHANGE, result.trend)
    }

    @Test fun aFlatCounterWithASmallShiftIsNoClearChange() {
        // Both halves have zero spread; a 2 percent shift is within counter drift.
        val result = CapacityProxy.summarize(days(List(4) { 4500 }, List(4) { 4590 }), now)
        assertEquals(Trend.NO_CLEAR_CHANGE, result.trend)
        val drop = CapacityProxy.summarize(days(List(4) { 4500 }, List(4) { 4410 }), now)
        assertEquals(Trend.NO_CLEAR_CHANGE, drop.trend)
    }

    @Test fun aChangeJustOverThreePercentOfAFlatCounterCounts() {
        val result = CapacityProxy.summarize(days(List(4) { 5000 }, List(4) { 4849 }), now)
        assertEquals(Trend.LOWER, result.trend)
        val edge = CapacityProxy.summarize(days(List(4) { 5000 }, List(4) { 4850 }), now)
        assertEquals("exactly 3 percent is not a clear change", Trend.NO_CLEAR_CHANGE, edge.trend)
    }

    @Test fun clearDropGivesLower() {
        val result = CapacityProxy.summarize(days(List(4) { 5000 }, List(4) { 4000 }), now)
        assertEquals(Trend.LOWER, result.trend)
        assertEquals(5000.0, result.earlyMah!!, 1e-9)
        assertEquals(4000.0, result.lateMah!!, 1e-9)
    }

    @Test fun clearRiseGivesHigher() {
        val result = CapacityProxy.summarize(days(List(4) { 4000 }, List(4) { 5000 }), now)
        assertEquals(Trend.HIGHER, result.trend)
    }

    @Test fun differenceMustExceedLargerHalfSpread() {
        // Early daily IQR is 1,000; the difference is exactly 1,000, so it is not a clear change.
        val result = CapacityProxy.summarize(days(listOf(4000, 4000, 5000, 5000), List(4) { 3500 }), now)
        assertEquals(Trend.NO_CLEAR_CHANGE, result.trend)
    }

    @Test fun oneDaysPollsCountOnceInTheMedian() {
        // A busy day of 30 polls at 4,000 no longer outweighs three quiet days at 5,000.
        val early = days(List(4) { 5000 }, emptyList(), perDay = 1) +
            List(30) { p -> reading(20, 4000).copy(timeMs = now - 20 * day + 1000 + p) }
        val result = CapacityProxy.summarize(early + days(emptyList(), List(4) { 5000 }), now)
        assertEquals(5000.0, result.earlyMah!!, 1e-9)
    }

    @Test fun splitUsesWindowMidpointRatherThanSampleCount() {
        val result = CapacityProxy.summarize(days(List(4) { 5000 }, List(4) { 4000 }), now)
        assertEquals(Trend.LOWER, result.trend)
        val allEarly = CapacityProxy.summarize(days(List(8) { 5000 }, emptyList()), now)
        assertEquals(Trend.NOT_ENOUGH, allEarly.trend)
    }

    @Test fun spreadIsNullUnderFourSamples() {
        val result = CapacityProxy.summarize(List(3) { reading(1, 4500) }, now)
        assertNull(result.spreadMah)
    }

    @Test fun emptyWindowHasNoEstimateBandOrSpread() {
        val result = CapacityProxy.summarize(emptyList(), now)
        assertNull(result.estimateMah)
        assertFalse(result.fromFullReading)
        assertEquals(0, result.samples)
        assertNull(result.lowPct)
        assertNull(result.highPct)
        assertNull(result.spreadMah)
        assertNull(result.earlyMah)
        assertNull(result.lateMah)
        assertEquals(Trend.NOT_ENOUGH, result.trend)
    }

    @Test fun unknownChargingAndInvalidCountersFollowExistingImpliedRules() {
        val result = CapacityProxy.summarize(listOf(
            reading(1, 4500, charging = null), reading(1, 0), reading(1, -4500),
        ), now)
        assertEquals(4500.0, result.estimateMah!!, 1e-9)
        assertEquals(1, result.samples)
    }

    @Test fun nonPhoneAndFutureReadingsDoNotEnterSummary() {
        val result = CapacityProxy.summarize(listOf(
            reading(1, 4500), reading(0, 6000, 100).copy(device = "other"), reading(-1, 6000, 100),
        ), now)
        assertEquals(4500.0, result.estimateMah!!, 1e-9)
        assertEquals(1, result.samples)
        assertFalse(result.fromFullReading)
    }

    // A counter that is only the percent, in tenths, times one fixed number (synthetic 5,000 mAh).
    private fun fixedCounterDays(fullUah: Int = 5_000_000, days: Int = 3, perDay: Int = 30, extra: (Int, Int) -> Int = { _, uah -> uah }): List<Reading> =
        (1..days).flatMap { d ->
            val start = now - d * day
            (0 until perDay).map { i ->
                val tenths = 1000 - i * 17 - d          // 100.0% downward in uneven fine steps
                val uah = if (i == 0) fullUah else extra(i, fullUah / 1000 * tenths)
                Reading("phone", start + i * 10 * 60_000L, if (i == 0) 100 else tenths / 10, false, "android", remainingUah = uah)
            }
        }

    @Test fun counterThatIsPercentTimesAFixedNumberIsNamed() {
        val result = CapacityProxy.summarize(fixedCounterDays(), now)
        assertEquals(5000.0, result.fixedScaleMah!!, 1e-9)
        assertEquals("On this phone the charge counter is the battery percent times a fixed 5,000 mAh. " +
            "So this figure is the phone's own setting, not something Battery Lab measured, and it only " +
            "changes if the phone changes that setting.", CapacityProxy.fixedScaleCaption(result.fixedScaleMah!!, ::formatMah))
    }

    @Test fun counterWithReadingsBetweenTheFineStepsIsNotCalledFixed() {
        // One reading 1 mAh off the fine steps: a measured counter, so no note.
        val readings = fixedCounterDays(extra = { i, uah -> if (i == 7) uah + 1000 else uah })
        assertNull(CapacityProxy.summarize(readings, now).fixedScaleMah)
    }

    @Test fun counterWhoseFullValueMovesIsNotCalledFixed() {
        val readings = fixedCounterDays().map {
            if (it.percent == 100 && it.timeMs < now - 2 * day) it.copy(remainingUah = 4_995_000) else it
        }
        assertNull(CapacityProxy.summarize(readings, now).fixedScaleMah)
    }

    @Test fun fixedCounterNeedsThreeFullStretchesAndEnoughReadings() {
        assertNull(CapacityProxy.summarize(fixedCounterDays(days = 2), now).fixedScaleMah)
        // 48 readings over three full stretches are one short of enough; 51 are enough.
        assertNull(CapacityProxy.fixedScaleMah(fixedCounterDays(perDay = 16)))
        assertEquals(5000.0, CapacityProxy.fixedScaleMah(fixedCounterDays(perDay = 17))!!, 1e-9)
    }

    @Test fun fixedCounterNeverReportsACapacityTrend() {
        // Early days sit at low percents, where rounding the percent down inflates the implied
        // capacity; late days sit high. A measured counter with these numbers would read "lower".
        fun dayAt(daysAgo: Int, tenths: Int) = (0 until 12).map { i ->
            Reading("phone", now - daysAgo * day + i * 10 * 60_000L, tenths / 10, false, "android", remainingUah = 5000 * tenths)
        }
        val moving = (16..19).flatMap { dayAt(it, 209) } + (4..7).flatMap { dayAt(it, 900) }
        assertEquals(Trend.LOWER, CapacityProxy.summarize(moving, now).trend)
        val fixed = CapacityProxy.summarize(moving + fixedCounterDays(), now)
        assertEquals(5000.0, fixed.fixedScaleMah!!, 1e-9)
        assertEquals(Trend.NO_CLEAR_CHANGE, fixed.trend)
    }

    @Test fun coarseMeasuredCounterThatDriftsFromThePercentIsNotCalledFixed() {
        // A worn battery behind a gauge with 5 mAh steps that tops out at a round 5,000 mAh: every
        // reading is a whole thousandth of full, but below full it holds 8% less than the percent
        // says (Neon review of #144).
        val worn = fixedCounterDays(extra = { _, uah -> (uah * 0.92 / 5000).toInt() * 5000 })
        assertTrue(worn.all { it.remainingUah!! % 5000 == 0 })
        assertNull(CapacityProxy.fixedScaleMah(worn))
        assertNull(CapacityProxy.summarize(worn, now).fixedScaleMah)
    }

    @Test fun fixedCounterAllowsTheShownPercentToTrailByAPointOrTwo() {
        // The shown percent 2 points under the counter's own percent is still the same fixed counter.
        val trailing = fixedCounterDays().map { if (it.percent in 10..99) it.copy(percent = it.percent - 2) else it }
        assertEquals(5000.0, CapacityProxy.fixedScaleMah(trailing)!!, 1e-9)
        val tooFar = fixedCounterDays().map { if (it.percent == 60) it.copy(percent = 56) else it }
        assertNull(CapacityProxy.fixedScaleMah(tooFar))
    }

    @Test fun oneFullChargeSplitByLoggingHolesIsOneStretchNotThree() {
        // Two real full charges, then one long sit at 100% logged in three bursts hours apart:
        // two charges plus one, so three. Without the earlier two it is one, which is not enough.
        val sit = (0 until 3).flatMap { burst ->
            (0 until 4).map { i -> Reading("phone", now - day / 2 + burst * 3 * 3_600_000L + i * 60_000L, 100, true, "android", remainingUah = 5_000_000) }
        }
        assertNull(CapacityProxy.fixedScaleMah(fixedCounterDays(days = 2, perDay = 30).map { it.copy(timeMs = it.timeMs - day) }.filter { it.percent != 100 } + sit))
        assertNull(CapacityProxy.fixedScaleMah(fixedCounterDays(days = 1, perDay = 50).map { it.copy(timeMs = it.timeMs - day) } + sit))
        assertEquals(5000.0, CapacityProxy.fixedScaleMah(fixedCounterDays(days = 2, perDay = 30).map { it.copy(timeMs = it.timeMs - day) } + sit)!!, 1e-9)
    }

    @Test fun fixedCounterShowsNoTrendLine() {
        val fixed = CapacityProxy.summarize(fixedCounterDays(), now)
        assertNull(CapacityProxy.trendCaption(fixed, ::formatMah))
        val measured = fixed.copy(fixedScaleMah = null, trend = Trend.NO_CLEAR_CHANGE)
        assertEquals("No clear change over the last 30 days.", CapacityProxy.trendCaption(measured, ::formatMah))
        assertEquals("Not enough readings yet to tell if this is changing.",
            CapacityProxy.trendCaption(measured.copy(trend = Trend.NOT_ENOUGH), ::formatMah))
        assertEquals("Lower than earlier in the month (about 5,000 to 4,800 mAh). Counter estimates drift with " +
            "temperature and calibration, so this is not proof of battery wear.",
            CapacityProxy.trendCaption(measured.copy(trend = Trend.LOWER, earlyMah = 5000.0, lateMah = 4800.0), ::formatMah))
    }

    @Test fun fixedCounterWithAFullValueThatIsNotWholeMahIsNamed() {
        // Percent times 50,005 uAh: full is 5,000.5 mAh, still one fixed number (CodeRabbit review of #144).
        val readings = (1..3).flatMap { d ->
            (0 until 30).map { i ->
                val percent = 100 - i * 2
                Reading("phone", now - d * day + i * 10 * 60_000L, percent, false, "android", remainingUah = percent * 50_005)
            }
        }
        assertEquals(5000.5, CapacityProxy.summarize(readings, now).fixedScaleMah!!, 1e-9)
    }

    @Test fun fixedCounterNoteIsOffWhenTheHeadlineIsNotTheFullReading() {
        // The latest 100% stretch has no counter, so the headline falls back to a median. The note
        // would call that fallback "the phone's own setting", so it stays off; still no trend.
        val readings = fixedCounterDays() + Reading("phone", now - 60 * 60_000L, 100, false, "android", remainingUah = null)
        assertEquals(5000.0, CapacityProxy.fixedScaleMah(readings)!!, 1e-9)
        val result = CapacityProxy.summarize(readings, now)
        assertFalse(result.fromFullReading)
        assertNull(result.fixedScaleMah)
    }
}
