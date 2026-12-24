package com.batterylab.personal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dec 23, 2026 planted-fault pass, third part: forecast scoring, the readiness planner, the heat
 * table, charge times, and the top-of-charge and capacity figures. Each test pins a number worked
 * out by hand that a deliberately wrong copy of the math used to get past the whole suite. The
 * math itself was right; the tests were too loose.
 */
class PlantedFaultGapsForecastTest {
    private val m = 60_000L
    private val h = 60 * m
    private val t = 1_000_000_000_000L

    // ---- forecast scoring ------------------------------------------------------------------

    private val forecast = Forecast(1, "phone", t, 80, 2.0, 40.0, null, null, ForecastScoring.MODEL_VERSION,
        null, null, null, "PENDING")

    private fun fr(min: Long, pct: Int, charging: Boolean? = false) = Reading("phone", t + min * m, pct, charging, "android")

    @Test fun aQuietRiseOfThreePointsCensorsTheForecastAndTwoPointsDoesNot() {
        val down = listOf(fr(0, 80), fr(30, 78), fr(60, 76))
        // Up 3 from the low of 76 with no charging flag: something topped it up unseen.
        val rise3 = down + listOf(fr(90, 79), fr(120, 79)) + (5..18).map { fr(it * 30L, 83 - it) }
        assertEquals(ForecastScore(null, null, null, "CENSORED_CHARGED"), ForecastScoring.score(forecast, rise3, t + 10 * h))
        // Up 2 is ordinary wobble, so every horizon is scored.
        val rise2 = down + listOf(fr(90, 78), fr(120, 77)) + (5..18).map { fr(it * 30L, 81 - it) }
        assertEquals(ForecastScore(77.0, 73.0, 65.0, "SCORED"), ForecastScoring.score(forecast, rise2, t + 10 * h))
    }

    @Test fun aHorizonIsScoredFromHalfAnHourAfterItAndNotAMillisecondSooner() {
        val steady = (0..6).map { fr(it * 30L, 80 - it) }
        assertEquals(ForecastScore(null, null, null, "PENDING"), ForecastScoring.score(forecast, steady, t + 150 * m - 1))
        assertEquals(ForecastScore(76.0, null, null, "PENDING"), ForecastScoring.score(forecast, steady, t + 150 * m))
    }

    @Test fun readingsExactlyHalfAnHourEitherSideOfAHorizonAreUsed() {
        // 78% half an hour before the 2 h mark and 76% half an hour after it, an hour apart: 77%.
        val readings = listOf(fr(0, 80), fr(45, 79), fr(90, 78), fr(150, 76))
        assertEquals(ForecastScore(77.0, null, null, "PENDING"), ForecastScoring.score(forecast, readings, t + 150 * m))
    }

    @Test fun aTwoPointStepUpRightAfterAHorizonIsWobbleAndThreeIsACharge() {
        val before = listOf(fr(0, 80), fr(30, 79), fr(60, 78), fr(90, 77), fr(110, 76))
        // 76% ten minutes before and 78% ten minutes after: halfway is 77%.
        val wobble = before + listOf(fr(130, 78), fr(150, 77))
        assertEquals(ForecastScore(77.0, null, null, "PENDING"), ForecastScoring.score(forecast, wobble, t + 150 * m))
        val charged = before + listOf(fr(130, 79), fr(150, 78))
        assertEquals(ForecastScore(null, null, null, "CENSORED_CHARGED"), ForecastScoring.score(forecast, charged, t + 150 * m))
    }

    @Test fun aRiseInTheNewestReadingWaitsForTheNextOneButNotForever() {
        val readings = listOf(fr(0, 80), fr(30, 79), fr(60, 78), fr(90, 77), fr(115, 85))
        // The wait ends 8 h + 30 min + one normal gap (60 min) after the forecast.
        val limit = t + 9 * h + 30 * m
        assertEquals("PENDING", ForecastScoring.score(forecast, readings, limit - 1).status)
        assertEquals("CENSORED_CHARGED", ForecastScoring.score(forecast, readings, limit).status)
    }

    // ---- readiness planner -----------------------------------------------------------------

    @Test fun aTopUpIsNeverLongerThanTheRoomLeftToFull() {
        // 5%/h for 24 h plus a 15% reserve needs 85 more points, but only 50 fit: 50 / 0.5 per minute.
        val r = ReadinessPlanner.assess("Ring", 50, listOf(5.0), 0.5, 24.0, 15)
        assertEquals(100.0, r.topUpMinutes!!, 1e-9)
    }

    @Test fun exactlyEnoughChargeMeetsTheTargetWithNoTopUp() {
        // 63% less a 15% reserve is 48 points, exactly 24 h at 2%/h.
        val enough = ReadinessPlanner.assess("Phone", 63, listOf(2.0), null, 24.0, 15)
        assertEquals(true, enough.meetsTarget)
        assertEquals(24.0, enough.hoursToReserve!!, 1e-9)
        assertEquals(0.0, enough.topUpMinutes!!, 0.0)
        assertEquals(42.5, enough.hoursFromFull!!, 1e-9)
        // One point less falls short, and with no known charge speed there is no top-up time.
        val short = ReadinessPlanner.assess("Phone", 62, listOf(2.0), null, 24.0, 15)
        assertEquals(false, short.meetsTarget)
        assertNull(short.topUpMinutes)
    }

    @Test fun aZeroRateIsLeftOutAndAZeroLengthStretchCountsAsOne() {
        // Rates 2 and 4 %/h: typical 3, quartiles 2.5 and 3.5; 60 usable points.
        val zeroRate = ReadinessPlanner.assess("Phone", 75, listOf(0.0, 2.0, 4.0), null, 12.0, 15)
        assertEquals(20.0, zeroRate.hoursToReserve!!, 1e-9)
        assertEquals(60 / 3.5, zeroRate.hoursToReserveFast!!, 1e-9)
        assertEquals(24.0, zeroRate.hoursToReserveSlow!!, 1e-9)
        // A stretch with no usable length falls back to a weight of one rather than dropping its rate.
        val zeroHours = ReadinessPlanner.assess("Phone", 75, listOf(2.0, 4.0), null, 12.0, 15, stretchHours = listOf(0.0, 1.0))
        assertEquals(20.0, zeroHours.hoursToReserve!!, 1e-9)
    }

    @Test fun chargingOrderPutsTheSoonestShortfallFirstAndUnknownLast() {
        fun device(name: String, hours: Double?, meets: Boolean) = DeviceReadiness(name, 50, hours, null, null, meets, null)
        val order = ReadinessPlanner.order(listOf(device("a", 5.0, false), device("d", null, false),
            device("b", 2.0, false), device("c", 30.0, true)))
        assertEquals(listOf("b", "a", "d"), order.map { it.name })
    }

    // ---- heat table ------------------------------------------------------------------------

    @Test fun heatBandsPutEachEdgeInTheRightCell() {
        fun hr(i: Int, temp: Int?, pct: Int) = Reading("phone", t + i * 30 * m, pct, false, "android", tempTenthsC = temp)
        // Each reading stands for the half hour after it; the last three have no usable temperature.
        val readings = listOf(hr(0, 299, 19), hr(1, 300, 20), hr(2, 380, 80), hr(3, 381, 81), hr(4, -400, 50),
            hr(5, 700, 50), hr(6, -401, 50), hr(7, 701, 50), hr(8, null, 50), hr(9, 250, 50))
        val matrix = HeatExposure.matrix(readings)
        assertArrayEquals(doubleArrayOf(0.5, 0.5, 0.0), matrix[0], 1e-9)   // under 30 °C
        assertArrayEquals(doubleArrayOf(0.0, 1.0, 0.0), matrix[1], 1e-9)   // 30 to 38 °C
        assertArrayEquals(doubleArrayOf(0.0, 0.5, 0.5), matrix[2], 1e-9)   // over 38 °C
        assertEquals(listOf("<30°C", "30–38°C", ">38°C"), HeatExposure.TEMP_BANDS)
    }

    // ---- charge times ----------------------------------------------------------------------

    @Test fun usualPlugInLevelAndTheTimeFromItToFullComeFromTheCharges() {
        fun ring(min: Long, pct: Int, charging: Boolean = true) = Reading("ring", t + min * m, pct, charging, "android")
        // Both charge at 10% per 6 minutes; one starts at 10%, the other at 35%.
        val first = listOf(ring(0, 10), ring(15, 35), ring(30, 60), ring(45, 85), ring(54, 100), ring(69, 100, false))
        val second = listOf(ring(200, 35), ring(215, 60), ring(230, 85), ring(239, 100), ring(254, 100, false))
        val c = ChargeTimes.analyze(first + second)!!
        assertEquals(2, c.charges)
        // The median start is 22.5%, shown as 23%; only the first charge covers 23% to full.
        assertEquals(23, c.usualPlugIn)
        assertEquals(ChargeEstimate(46.2, true, 1), c.fromUsualToFull!!.let { it.copy(minutes = Math.round(it.minutes * 1e6) / 1e6) })
        assertEquals(12.0, c.eightyToFull!!.minutes, 1e-9)
        assertEquals(2, c.eightyToFull!!.samples)
        // Steps nobody covered are left out; the second charge covers 40% and up.
        assertEquals(mapOf(10 to 1, 20 to 1, 30 to 1, 40 to 2, 50 to 2, 60 to 2, 70 to 2, 80 to 2, 90 to 2), c.stepSamples)
        assertEquals(Triple(35, 100, 39.0), c.last)
        assertNull(ChargeTimes.estimate(c.steps, 50, 50))
    }

    // ---- top of the charge -----------------------------------------------------------------

    private fun p(min: Long, pct: Int, charging: Boolean, uah: Int?) =
        Reading("phone", t + min * m, pct, charging, "android", remainingUah = uah)

    /** Unplugged at 100% ten minutes in, still 100% at 25 and 40, then [next] arrives. */
    private fun held(next: Reading) = listOf(p(0, 100, true, 4_500_000), p(10, 100, false, 4_500_000),
        p(25, 100, false, 4_470_000), p(40, 100, false, 4_440_000), next)

    @Test fun timeAndChargeUsedWhileStillShowingFullRunFromTheUnplugToTheFirstDrop() {
        val gaps = GapLimits()
        // 45 minutes from the unplug to 99%, with the counter 90 mAh lower.
        assertEquals(listOf(45.0 to 90.0), HonestyAuditor.topHold(held(p(55, 99, false, 4_410_000)), gaps))
        // A drop that arrives exactly one normal gap later still counts; a minute more does not.
        assertEquals(listOf(90.0 to 90.0), HonestyAuditor.topHold(held(p(100, 99, false, 4_410_000)), gaps))
        assertTrue(HonestyAuditor.topHold(held(p(101, 99, false, 4_410_000)), gaps).isEmpty())
        // Skipping 99%, going back on the charger, or no later reading at all: nothing to report.
        assertTrue(HonestyAuditor.topHold(held(p(55, 98, false, 4_410_000)), gaps).isEmpty())
        assertTrue(HonestyAuditor.topHold(held(p(55, 99, true, 4_510_000)), gaps).isEmpty())
        assertTrue(HonestyAuditor.topHold(held(p(55, 99, false, 4_410_000)).dropLast(1), gaps).isEmpty())
        // The time still counts when the counter is missing or did not fall.
        assertEquals(listOf(45.0 to null), HonestyAuditor.topHold(held(p(55, 99, false, null)), gaps))
        assertEquals(listOf(45.0 to null), HonestyAuditor.topHold(held(p(55, 99, false, 4_500_000)), gaps))
        // Readings an hour apart while still at 100% keep the hold going.
        val sparse = listOf(p(0, 100, true, null), p(10, 100, false, null), p(70, 100, false, null), p(85, 99, false, null))
        assertEquals(listOf(75.0 to null), HonestyAuditor.topHold(sparse, gaps))
        // Unplugging below 100% is not a hold.
        assertTrue(HonestyAuditor.topHold(listOf(p(0, 99, true, null), p(10, 99, false, null), p(25, 98, false, null)), gaps).isEmpty())
    }

    @Test fun theAuditShowsTheMedianHoldTimeAndBuffer() {
        val a = held(p(55, 99, false, 4_410_000))                                                   // 45 min, 90 mAh
        val b = listOf(p(300, 100, true, null), p(310, 100, false, null), p(340, 99, false, null))  // 30 min, no counter
        val c = listOf(p(600, 100, true, 4_500_000), p(610, 100, false, 4_500_000), p(640, 100, false, 4_450_000),
            p(670, 99, false, 4_390_000))                                                           // 60 min, 110 mAh
        val audit = HonestyAuditor.audit(a + b + c, emptyList(), emptyList(), emptyList(), 4500.0)
        assertEquals(45.0, audit.topHoldMinutes!!, 1e-9)
        assertEquals(100.0, audit.medianTopHoldBufferMah!!, 1e-9)
    }

    @Test fun eachChargeThatReachesFullGetsItsOwnSlowFinish() {
        val readings = listOf(
            p(0, 98, true, 3_950_000),
            // First charge: at 100% from minute 10, still rising at 30 and (a full hour later) at 90.
            p(10, 100, true, 4_000_000), p(30, 100, true, 4_060_000), p(90, 100, true, 4_090_000),
            // 61 minutes later is a gap, and a reading already at 100% does not start a new finish.
            p(151, 100, true, 4_095_000),
            p(200, 99, false, 4_080_000), p(230, 97, false, 4_000_000),
            // Second charge: 15 minutes and 20 mAh at 100% before the unplug.
            p(260, 100, true, 4_010_000), p(275, 100, true, 4_030_000), p(290, 100, false, 4_030_000),
            p(300, 99, false, 4_020_000),
            // One lone reading at 100% is not a finish.
            p(320, 100, true, 4_025_000), p(330, 100, false, 4_025_000))
        assertEquals(listOf(80.0 to 90.0, 15.0 to 20.0), HonestyAuditor.cvTaper(readings, GapLimits()))
    }

    // ---- capacity --------------------------------------------------------------------------

    /** A quarter hour at 100% on the charger topping out at [peakUah], then unplugged. */
    private fun plateau(k: Int, peakUah: Int) = listOf(p(k * 120L, 100, true, peakUah - 10_000),
        p(k * 120L + 15, 100, true, peakUah), p(k * 120L + 30, 99, false, peakUah - 20_000))

    @Test fun capacitySpreadNeedsFourSamplesAndIsTheMiddleHalfOfThem() {
        val peaks = listOf(4_400_000, 4_420_000, 4_460_000, 4_500_000)
        val four = HonestyAuditor.estimatePhoneCapacity(peaks.flatMapIndexed { k, uah -> plateau(k, uah) })
        assertEquals(4, four.peakSamples)
        assertEquals(4440.0, four.saturatedPeakMah!!, 1e-9)
        assertEquals(4440.0, four.combinedMah!!, 1e-9)
        // Quartiles 4415 and 4470.
        assertEquals(55.0, four.iqrMah!!, 1e-9)
        assertEquals(4, four.sampleCount)
        assertEquals(0, four.slopeSamples)
        assertNull(four.slopeCapacityMah)
        val three = HonestyAuditor.estimatePhoneCapacity(peaks.take(3).flatMapIndexed { k, uah -> plateau(k, uah) })
        assertEquals(3, three.sampleCount)
        assertNull(three.iqrMah)
    }

    @Test fun sixLevelsAcrossThirtyPointsIsJustEnoughForACapacityFromTheSlope() {
        // 45 mAh per 1% all the way down: 4500 mAh.
        fun drain(levels: List<Int>) = levels.mapIndexed { i, pct -> p(i * 30L, pct, false, pct * 45_000) }
        val enough = HonestyAuditor.estimatePhoneCapacity(drain(listOf(90, 84, 78, 72, 66, 60)))
        assertEquals(1, enough.slopeSamples)
        assertEquals(4500.0, enough.slopeCapacityMah!!, 1e-6)
        assertEquals(4500.0, enough.combinedMah!!, 1e-6)
        assertEquals(0, enough.peakSamples)
        assertNull(enough.iqrMah)
        assertEquals(0, HonestyAuditor.estimatePhoneCapacity(drain(listOf(90, 84, 78, 72, 66))).slopeSamples)
        assertEquals(0, HonestyAuditor.estimatePhoneCapacity(drain(listOf(90, 84, 78, 72, 66, 61))).slopeSamples)
    }

    @Test fun aDrainRunHoldsThroughSmallCounterStepsAndEndsAtAJumpOverTwentyMah() {
        fun run(jumpTo: Int) = listOf(p(0, 80, false, 4_000_000), p(5, 80, false, 3_990_000), p(10, 79, false, 3_980_000),
            p(15, 79, false, jumpTo), p(20, 79, false, jumpTo - 5_000))
        // Up exactly 20 mAh is counter noise; any more is a reset, which starts a new run.
        assertEquals(listOf(5), HonestyAuditor.dischargeRuns(run(4_000_000), GapLimits()).map { it.size })
        assertEquals(listOf(3, 2), HonestyAuditor.dischargeRuns(run(4_000_001), GapLimits()).map { it.size })
    }
}
