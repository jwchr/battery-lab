package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatteryStatsTest {
    private val m = 60_000L
    private val t0 = 1_000_000_000_000L
    private fun r(min: Long, pct: Int, charging: Boolean? = false, temp: Int? = null) =
        Reading("phone", t0 + min * m, pct, charging, "android", temp)
    private val hourOf = { ms: Long -> (((ms - t0) / (60 * m)) % 24).toInt() }

    @Test fun countsUsageChargesAndTime() {
        val s = BatteryStats.device(listOf(
            r(0, 50), r(30, 45), r(60, 40),                   // used 10 on battery
            r(75, 41, true), r(105, 80, true), r(120, 90, true),  // watched charge 40 -> 90
            r(135, 90), r(165, 85),                            // used 5
            r(180, 96)                                          // inferred charge 85 -> 96
        ), hourOf)
        assertEquals(15, s.percentUsed)
        assertEquals(2, s.charges.size)
        assertEquals(40, s.charges[0].fromPct)
        assertEquals(90, s.charges[0].toPct)
        assertEquals(50.0 / 60.0, s.charges[0].ratePerMinute!!, 1e-9)   // 50 points from the last unplugged reading, 60 min
        assertEquals(85, s.charges[1].fromPct)
        assertEquals((40 + 85) / 2.0, s.averagePlugIn!!, 1e-9)
        assertEquals(40 to (t0 + 60 * m), s.lowest)
        assertEquals(1.0, s.hoursCharging, 1e-9)    // charging from minute 75 to 135
    }

    @Test fun averageUnplugLeavesOutAChargeStillGoing() {
        val done = listOf(r(0, 21), r(15, 20), r(30, 50, true), r(60, 80, true), r(75, 80), r(90, 31), r(105, 30))
        assertEquals(80.0, BatteryStats.device(done, hourOf).averageUnplug!!, 1e-9)
        val going = done + listOf(r(120, 38, true), r(135, 45, true))
        assertEquals(2, BatteryStats.device(going, hourOf).charges.size)
        assertEquals(80.0, BatteryStats.device(going, hourOf).averageUnplug!!, 1e-9)
        assertNull(BatteryStats.device(listOf(r(0, 30), r(15, 38, true), r(30, 45, true)), hourOf).averageUnplug)
    }

    @Test fun aChargeHiddenInALongGapCountsInNeitherAverage() {
        val s = BatteryStats.device(listOf(r(0, 61), r(15, 60), r(735, 90), r(750, 89)), hourOf)   // 12 hours unseen
        assertEquals(1, s.charges.size)
        assertNull(s.averagePlugIn)
        assertNull(s.averageUnplug)
        // The same jump between two neighboring checks is close enough to count.
        val near = BatteryStats.device(listOf(r(0, 61), r(15, 60), r(45, 90), r(60, 89)), hourOf)
        assertEquals(60.0, near.averagePlugIn!!, 1e-9)
        assertEquals(90.0, near.averageUnplug!!, 1e-9)
    }

    @Test fun gapsAreNotCountedAsTime() {
        val s = BatteryStats.device(listOf(r(0, 15), r(30, 12), r(600, 10)), hourOf)
        assertEquals(0.5, s.hoursBelow20, 1e-9)     // the 9.5-hour gap is skipped
        assertEquals(5, s.percentUsed)               // the drop across the gap is real battery use, so it counts
    }

    @Test fun drainByHourAndLongestStretch() {
        val s = BatteryStats.device(listOf(r(0, 100), r(60, 90), r(120, 88), r(180, 87)), hourOf)
        assertEquals(10.0, s.drainByHour[0]!!, 1e-9)
        assertEquals(2.0, s.drainByHour[1]!!, 1e-9)
        assertEquals(0, s.hungriestHour)
        assertEquals(2, s.calmestHour)
        assertEquals(3.0, s.longestOnBatteryHours, 1e-9)
        assertNull(s.drainByHour[5])
    }

    @Test fun temperatureAndEnergy() {
        val t = BatteryStats.temperature(listOf(r(0, 50, false, 300), r(10, 60, true, 360), r(20, 70, true, 340)))!!
        assertEquals(36.0, t.maxC, 1e-9)
        assertEquals(35.0, t.avgChargingC!!, 1e-9)
        assertEquals(30.0, t.avgOnBatteryC!!, 1e-9)
        assertEquals(19.35, BatteryStats.wattHours(100, 5000.0), 1e-9)
    }

    // Review reproductions, now pinned to the intended behavior.
    @Test fun inferredChargeIsNotASpeedRecord() {
        val st = BatteryStats.device(listOf(rd(0.0, 20), rd(0.5, 80)), { (it / H % 24).toInt() })
        org.junit.Assert.assertEquals(1, st.charges.size)
        org.junit.Assert.assertEquals(false, st.charges[0].observed)
        org.junit.Assert.assertNull(st.fastestCharge)
    }

    @Test fun drainIsSplitAcrossClockHours() {
        val st = BatteryStats.device(listOf(rd(0.75, 100), rd(1.75, 90)), { (it / H % 24).toInt() })
        org.junit.Assert.assertEquals(10.0, st.drainByHour[1]!!, 1e-9)
        org.junit.Assert.assertNull(st.drainByHour[0])          // only 15 min seen in hour 0
    }

    @Test fun longestUnpluggedFollowsTheIntervalSetting() {
        val st = BatteryStats.device(listOf(rd(0.0, 100), rd(9.0, 90), rd(13.0, 80)),
            { (it / H % 24).toInt() }, GapLimits.forInterval(240))
        org.junit.Assert.assertEquals(13.0, st.longestOnBatteryHours, 1e-9)
    }

    @Test fun parkedAtFullOnlyCountsWhilePluggedIn() {
        val st = BatteryStats.device(listOf(rd(0.0, 100), rd(0.5, 100), rd(1.0, 100, true), rd(1.5, 100, true)),
            { (it / H % 24).toInt() })
        org.junit.Assert.assertEquals(0.5, st.hoursAt100, 1e-9)
    }

    private val H = 3_600_000L
    private fun rd(hours: Double, pct: Int, charging: Boolean? = false) =
        Reading("phone", (hours * H).toLong(), pct, charging, "android")

    // A wearable full in its case loses the widget's bolt at 100%; that time is not drain time.
    private fun w(hours: Double, pct: Int, charging: Boolean? = false) =
        Reading("ring", (hours * H).toLong(), pct, charging, SamsungWidgetSource.SOURCE)

    @Test fun fullHoldAfterChargeCountsAsCharging() {
        val r = BatteryStats.fullHoldAsCharging(listOf(w(0.0, 89, true), w(1.0, 100), w(5.0, 100), w(14.0, 100), w(15.0, 99)))
        org.junit.Assert.assertEquals(listOf(true, true, true, false, false), r.map { it.charging })
    }

    @Test fun fullHoldLeavesPhoneReadingsAlone() {
        val r = BatteryStats.fullHoldAsCharging(listOf(rd(0.0, 90, true), rd(1.0, 100), rd(2.0, 100), rd(3.0, 99)))
        org.junit.Assert.assertEquals(listOf(true, false, false, false), r.map { it.charging })
    }

    @Test fun drainClockStartsWhenTheWearableLeftTheCharger() {
        val raw = listOf(w(0.0, 89, true)) + (1..14).map { w(it.toDouble(), 100) } +
            listOf(w(15.0, 99), w(16.0, 98), w(17.0, 97), w(18.0, 96))
        val points = BatteryStats.fullHoldAsCharging(raw).map { BatteryPoint(it.timeMs, it.percent, it.charging) }
        val e = BatteryMath.estimate(points)!!
        org.junit.Assert.assertEquals(1.0, e.percentPerHour, 1e-9)   // 4% over 4 h, not over 17 h
    }
}
