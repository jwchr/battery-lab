package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargeTimesTest {
    private val M = 60_000L
    private fun ring(min: Long, pct: Int, charging: Boolean = true) =
        Reading("ring", min * M, pct, charging, SamsungWidgetSource.SOURCE)

    // Charges at a steady 10% per 6 minutes from 10%, read every 15 minutes: 10, 35, 60, 85, 100.
    private val steady = listOf(ring(0, 10), ring(15, 35), ring(30, 60), ring(45, 85), ring(54, 100), ring(69, 100, false))

    @Test fun stepsAreInterpolatedBetweenReadings() {
        val t = ChargeTimes.analyze(steady)!!
        for (lo in 10..90 step 10) assertEquals("step $lo", 6.0, t.steps.getValue(lo), 1e-9)
        assertNull(t.steps[0])
        assertEquals(1, t.charges)
    }

    @Test fun twentyToEightyIsMeasuredDirectly() {
        val e = ChargeTimes.analyze(steady)!!.twentyToEighty!!
        assertEquals(36.0, e.minutes, 1e-9)
        assertEquals(1, e.samples)
    }

    @Test fun zeroToFullBorrowsTheLowestStepAndSaysSo() {
        val e = ChargeTimes.analyze(steady)!!.zeroToFull!!
        assertEquals(60.0, e.minutes, 1e-9)
        assertFalse(e.measured)
    }

    @Test fun lastChargeStopsTheClockAtTheTop() {
        val (from, to, minutes) = ChargeTimes.analyze(steady)!!.last!!
        assertEquals(10, from); assertEquals(100, to); assertEquals(54.0, minutes, 1e-9)
    }

    @Test fun missingTopStepGivesNoEstimate() {
        val steps = (0..80 step 10).associateWith { 5.0 }   // 90→100 never seen
        assertNull(ChargeTimes.estimate(steps, 0, 100))
        val partial = ChargeTimes.estimate(steps, 25, 80)!!
        assertEquals(27.5, partial.minutes, 1e-9)
        assertTrue(partial.measured)
    }

    @Test fun noChargesMeansNothingToShow() {
        assertNull(ChargeTimes.analyze(listOf(ring(0, 80, false), ring(15, 79, false))))
    }

    @Test fun emptyToFullIsNeverShorterThanAMeasuredTwentyToFull() {
        // Two charges: a fast one that only covers 10→30 (short low steps) and a timed 20→100.
        val fastLow = listOf(ring(0, 10), ring(4, 30), ring(19, 30, false))
        val full = listOf(ring(100, 20), ring(115, 40), ring(130, 60), ring(145, 80), ring(175, 95), ring(190, 100), ring(205, 100, false))
        val t = ChargeTimes.analyze(fastLow + full)!!
        val twentyToFull = ChargeCurves.bandMinutes(full.dropLast(1), 20, 100)!!
        assertTrue(t.zeroToFull!!.minutes >= twentyToFull)
        // 20→100 as timed, plus 0→20 estimated from the 10→20 step (2 min) borrowed for 0→10.
        assertEquals(twentyToFull + 4.0, t.zeroToFull!!.minutes, 1e-9)
        assertFalse(t.zeroToFull!!.measured)
    }

    private fun phone(min: Long, pct: Int, boot: Int?) =
        Reading("phone", min * M, pct, true, "android", detail = ReadingDetail(bootCount = boot))

    @Test fun aRestartDuringAChargeIsNotTimedAsCharging() {
        // A normal charge, then one where the gauge sticks low and jumps after a restart.
        val normal = listOf(phone(0, 15, 7), phone(15, 40, 7), phone(30, 65, 7), phone(45, 90, 7), phone(51, 100, 7))
        val stuck = listOf(phone(1000, 5, 7), phone(1030, 5, 7), phone(1050, 95, 8), phone(1065, 95, 8))
        val t = ChargeTimes.analyze(normal + stuck)!!
        assertEquals(1, t.charges)
        assertEquals(36.0, t.fastest2080!!, 1e-9)
        assertEquals(1, t.stepSamples.getValue(20))
        assertEquals(15, t.last!!.first)
        assertEquals(1, ChargeCurves.observedCharges(normal + stuck).size)
    }

    @Test fun chargingBeforeAndAfterARestartStillCounts() {
        val r = listOf(phone(0, 10, 7), phone(15, 35, 7), phone(20, 40, 8), phone(35, 65, 8), phone(50, 90, 8))
        val t = ChargeTimes.analyze(r)!!
        assertEquals(2, t.charges)
        assertEquals(6.0, t.steps.getValue(20), 1e-9)
        assertEquals(6.0, t.steps.getValue(70), 1e-9)
        assertNull(t.fastest2080)
    }

    @Test fun readingsWithoutARestartCountAreTimedAsBefore() {
        val none = listOf(phone(0, 10, null), phone(15, 35, null), phone(30, 60, null), phone(45, 85, null))
        assertEquals(36.0, ChargeTimes.analyze(none)!!.fastest2080!!, 1e-9)
        val some = listOf(phone(0, 10, null), phone(15, 35, 7), phone(30, 60, null), phone(45, 85, 7))
        assertEquals(36.0, ChargeTimes.analyze(some)!!.fastest2080!!, 1e-9)
    }

    @Test fun aRestartIsSeenAcrossAReadingWithoutACount() {
        val r = listOf(phone(0, 5, 7), phone(15, 5, null), phone(30, 95, 8), phone(45, 95, 8))
        assertNull(ChargeTimes.analyze(r))
    }

    @Test fun aPhoneRestartDoesNotSplitARingOrWatchCharge() {
        // Their readings carry the phone's boot count, not their own.
        val r = listOf(phone(0, 10, 7), phone(15, 35, 7), phone(30, 60, 8), phone(45, 85, 8))
        for (device in listOf("ring", "ring:samsung_widget", "watch:samsung_widget")) {
            val t = ChargeTimes.analyze(r.map { it.copy(device = device) })!!
            assertEquals(device, 1, t.charges)
            assertEquals(device, 36.0, t.fastest2080!!, 1e-9)
        }
        assertEquals(2, ChargeTimes.analyze(r.map { it.copy(device = "phone:samsung_widget") })!!.charges)
    }
}
