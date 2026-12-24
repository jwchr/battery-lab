package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Dec 23, 2026 planted-fault pass: every test here pins a result that a deliberately wrong copy
 * of the math (a swapped operator, a dropped rule, a moved limit) used to get past the whole
 * suite. The math itself was right; the tests were too loose.
 */
class PlantedFaultGapsTest {
    private val m = 60_000L
    private val h = 60 * m
    private val t = 1_000_000_000_000L
    private fun p(min: Long, pct: Int, charging: Boolean? = false) = BatteryPoint(t + min * m, pct, charging)
    private fun kept(vararg pts: BatteryPoint) = BatteryMath.withoutSpikes(pts.toList()).map { it.percent }

    @Test fun timeLeftIsThePercentLeftDividedByTheRate() {
        // 80% to 70% over 5 hours is 2 points an hour; 70% left at that rate lasts 35 hours.
        val e = BatteryMath.estimate((0..5).map { p(it * 60L, 80 - it * 2) })!!
        assertEquals(2.0, e.percentPerHour, 1e-9)
        assertEquals(35.0, e.hoursRemaining, 1e-9)
    }

    @Test fun theEstimateUsesTheWholeScaleAndARateOfExactlyOneHundred() {
        val e = BatteryMath.estimate(listOf(p(0, 100), p(60, 0)))!!
        assertEquals(100.0, e.percentPerHour, 1e-9)
        assertEquals(0.0, e.hoursRemaining, 1e-9)
    }

    @Test fun theEstimateLooksBackAcrossAnEightHourGapATwoPointRiseAndSeventyTwoHours() {
        // Readings exactly 8 hours apart still belong to one stretch: 80 to 69 over 9 hours.
        assertEquals(11.0 / 9, BatteryMath.estimate(listOf(p(0, 80), p(480, 70), p(540, 69)))!!.percentPerHour, 1e-9)
        // A rise of exactly 2 points is noise, not a charge: 80 to 66 over 4 hours.
        assertEquals(3.5, BatteryMath.estimate(listOf(p(0, 80), p(60, 70), p(120, 72), p(240, 66)))!!.percentPerHour, 1e-9)
        // A reading exactly 72 hours before the last one is still used: 90 to 77 over 72 hours.
        val threeDays = listOf(p(0, 90)) + (1..9).map { p(it * 480L, 86 - it) }
        assertEquals(13.0 / 72, BatteryMath.estimate(threeDays)!!.percentPerHour, 1e-9)
    }

    @Test fun aChargingReadingEndsAStretchEvenWhenThePercentDidNotRise() {
        // A short top-up that leaves the level where it was is still a charge: two stretches, not one.
        val s = BatteryMath.dischargeStretches(listOf(
            p(0, 80), p(60, 78), p(120, 76), p(180, 74),
            p(190, 74, charging = true),
            p(200, 74), p(260, 72), p(320, 70), p(380, 68)))
        assertEquals(listOf(80 to 74, 74 to 68), s.map { it.fromPct to it.toPct })
        assertEquals(listOf(3.0, 3.0), s.map { it.hours })
    }

    @Test fun stretchesUseTheWholeScaleAndTheStatedMinimums() {
        val whole = BatteryMath.dischargeStretches(listOf(p(0, 100), p(60, 50), p(120, 0))).single()
        assertEquals(100 to 0, whole.fromPct to whole.toPct)
        // Exactly 1 hour and exactly 4 points is enough, for a stretch and for a rate.
        assertEquals(1, BatteryMath.dischargeStretches(listOf(p(0, 80), p(30, 78), p(60, 76))).size)
        assertEquals(4.0, BatteryMath.historicalRate(listOf(DischargeStretch(t, t + h, 80, 76)))!!, 1e-9)
        assertNull(BatteryMath.historicalRate(listOf(DischargeStretch(t, t + h, 80, 77))))
        assertNull(BatteryMath.historicalRate(listOf(DischargeStretch(t, t + h - 1, 80, 76))))
    }

    @Test fun anOddReadingIsOnlyDroppedWhenBothNeighboursAreWithinTheHour() {
        assertEquals(listOf(80, 79), kept(p(0, 80), p(15, 5), p(30, 79)))
        // More than an hour to either neighbour: a real low and an unseen charge look the same, so keep it.
        assertEquals(listOf(80, 5, 79), kept(p(0, 80), p(61, 5), p(76, 79)))
        assertEquals(listOf(80, 5, 79), kept(p(0, 80), p(15, 5), p(76, 79)))
        assertEquals(listOf(80, 79), kept(p(0, 80), p(60, 5), p(120, 79)))
    }

    @Test fun aChargingReadingIsNeverDroppedAsOdd() {
        assertEquals(listOf(80, 5, 79), kept(p(0, 80), p(15, 5, charging = true), p(30, 79)))
    }

    @Test fun anOddReadingMustBeMoreThanTenPointsFromBothNeighbours() {
        assertEquals(listOf(50, 40, 50), kept(p(0, 50), p(15, 40), p(30, 50)))   // exactly 10 away: kept
        assertEquals(listOf(50, 50), kept(p(0, 50), p(15, 39), p(30, 50)))       // 11 away: dropped
        // 11 from one neighbour but only 8 from the other: kept, whichever side it is.
        assertEquals(listOf(50, 39, 47), kept(p(0, 50), p(15, 39), p(30, 47)))
        assertEquals(listOf(47, 39, 50), kept(p(0, 47), p(15, 39), p(30, 50)))
        // Neighbours 3 points apart still agree; 4 apart do not, so nothing is dropped.
        assertEquals(listOf(50, 47), kept(p(0, 50), p(15, 20), p(30, 47)))
        assertEquals(listOf(50, 20, 46), kept(p(0, 50), p(15, 20), p(30, 46)))
    }

    @Test fun experimentDrainUsesTheTimeBetweenStartAndEnd() {
        assertEquals(5.0, BatteryMath.experimentDrain(t, t + 2 * h, 80, 70)!!, 1e-9)
        // 15 minutes is the shortest test that gets a rate.
        assertEquals(4.0, BatteryMath.experimentDrain(t, t + 15 * m, 80, 79)!!, 1e-9)
        assertNull(BatteryMath.experimentDrain(t, t + 15 * m - 1, 80, 79))
        // No drop at all is a rate of zero, not "unknown"; a rise is not a drain.
        assertEquals(0.0, BatteryMath.experimentDrain(t, t + 2 * h, 80, 80)!!, 1e-9)
        assertNull(BatteryMath.experimentDrain(t, t + 2 * h, 80, 81))
    }

    @Test fun exactlyOneHourLeftIsShownInHours() {
        assertEquals("1" to "hour left", BatteryMath.timeLeftLabel(1.0))
        // Minutes go to the nearest 5 and stop at 55, so just under an hour never reads "60 min left".
        assertEquals("55" to "min left", BatteryMath.timeLeftLabel(0.99))
    }

    @Test fun headlineCapacityIsTheHighestCounterInTheLatestFullStretch() {
        // Wherever the highest value sits in the stretch, it is the one shown (synthetic values).
        fun at(i: Int, mah: Int) = Reading("phone", t + i * 10 * m, 100, true, "android", remainingUah = mah * 1000)
        for (order in listOf(listOf(4480, 4500, 4490), listOf(4500, 4480, 4490), listOf(4480, 4490, 4500))) {
            val result = CapacityProxy.summarize(order.mapIndexed(::at), t + h)
            assertEquals(order.toString(), 4500.0, result.estimateMah!!, 1e-9)
        }
    }
}
