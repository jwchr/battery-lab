package com.batterylab.personal

import com.batterylab.personal.rf.TraceScale
import com.batterylab.rf.TracePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.abs

/** Small fixes from the full code review of Dec 23, 2026. All fixtures are synthetic. */
class Dec23ReviewFixesTest {
    private val m = 60_000L
    private val h = 3_600_000L
    private val t0 = 1_000_000_000_000L

    @Test fun chargeCounterPlaceholdersAreUnknown() {
        assertEquals(4_500_000, BatteryMath.validChargeCounter(4_500_000))
        assertEquals(1, BatteryMath.validChargeCounter(1))
        for (bad in listOf(null, 0, -1, Int.MIN_VALUE, Int.MAX_VALUE)) assertNull("$bad", BatteryMath.validChargeCounter(bad))
    }

    private fun direct(t: Long) = Reading("watch:x", t, 60, false, "wear_os")
    private fun widget(t: Long) = Reading("watch:samsung_widget", t, 61, false, SamsungWidgetSource.SOURCE)

    @Test fun widgetReadingsWithinFiveMinutesOfADirectOneAreDropped() {
        val d = direct(t0)
        val kept = listOf(widget(t0 - 5 * m - 1), widget(t0 + 5 * m + 1))
        val dropped = listOf(widget(t0 - 5 * m), widget(t0 - 1), widget(t0), widget(t0 + 1), widget(t0 + 5 * m))
        assertEquals(listOf(kept[0], d, kept[1]), BatteryStore.mergeWatch(dropped + kept + d))
    }

    @Test fun mergeMatchesCheckingEveryDirectReading() {
        // Uneven spacing so widget readings fall before, between, on and after direct ones.
        val directs = (0 until 40).map { direct(t0 + it * 17 * m + (it * it % 7) * m) }
        val widgets = (0 until 300).map { widget(t0 - 20 * m + it * 151_000L) }
        val all = (directs + widgets).sortedBy { it.timeMs }
        val expected = all.filter { r ->
            r.source != SamsungWidgetSource.SOURCE || directs.none { abs(it.timeMs - r.timeMs) <= 5 * m }
        }
        assertEquals(expected, BatteryStore.mergeWatch(all.reversed()))
        assertEquals(widgets, BatteryStore.mergeWatch(widgets))   // nothing direct: all widget readings stay
    }

    private fun stretch(day: Int, cell: Double) =
        IdleStretch(t0 + day * 24 * h, t0 + day * 24 * h + 8 * h, 90, 82, cell, 0.0, 0.5, 25.0)

    @Test fun confounderPercentsAreRoundedNotCutOff() {
        val update = JournalEntry(1, t0 + 10 * 24 * h, t0 + 10 * 24 * h - h, "phone", "os_update", "Update", null)
        val stretches = (1..4).map { stretch(it, 0.004) } + (11..14).map { stretch(it, 0.596) }
        assertEquals("Confounded: cellular time went from 0% to 60%", UpdateImpactAnalysis.assess(update, stretches).confounder)
    }

    @Test fun exactlyEightyPercentIsInTheMiddleBandAndTheTopBandSaysOver() {
        fun r(min: Int, pct: Int) = Reading("phone", t0 + min * m, pct, false, "android", tempTenthsC = 250)
        val matrix = HeatExposure.matrix(listOf(r(0, 80), r(30, 80), r(60, 81), r(90, 81)))
        assertEquals(1.0, matrix[0][1], 1e-9)   // two half-hour steps starting at exactly 80%
        assertEquals(0.5, matrix[0][2], 1e-9)   // one step starting at 81%
        assertEquals(listOf("<20%", "20–80%", ">80%"), HeatExposure.CHARGE_BANDS)
    }

    @Test fun traceScaleUsesOnlyTheVisibleTwoMinutes() {
        val now = 1_000_000_000_000L
        val s = 1_000_000_000L
        val old = TracePoint(now - 121 * s, -20)            // a strong reading that has scrolled off
        val edge = TracePoint(now - 120 * s, -70)
        val recent = TracePoint(now - 5 * s, -64)
        val shown = TraceScale.visible(listOf(old, edge, TracePoint(now - 60 * s, null), recent), now)
        assertEquals(listOf(edge, TracePoint(now - 60 * s, null), recent), shown)
        // -70..-64 with 3 dB margins is 12 dB tall, so it is widened to 20 dB around the middle.
        assertEquals(-77 to -57, TraceScale.range(shown.mapNotNull { it.rssiDbm }))
        assertEquals(-93 to -27, TraceScale.range(listOf(-90, -30)))
        assertNull(TraceScale.range(TraceScale.visible(listOf(old), now).mapNotNull { it.rssiDbm }))
    }
}
