package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dec 23, 2026 planted-fault pass, second part: the A/B ranges, the before/after-a-change card,
 * quiet-night detection, the per-app drain split and the percentage audit. Each test pins a
 * number worked out by hand that a deliberately wrong copy of the math used to get past the whole
 * suite. The math itself was right; the tests were too loose.
 */
class PlantedFaultGapsAnalysisTest {
    private val m = 60_000L
    private val h = 60 * m
    private val day = 24 * h
    private val t = 1_000_000_000_000L

    // ---- A/B comparison ranges -------------------------------------------------------------

    private fun run(mode: String, startMs: Long, rate: Double) =
        ExperimentResult(Experiment(0, "ring", mode, startMs, 90, startMs + h, 80), rate, null, null)

    /** Arm "a" runs at 1, 2, 4 %/h and arm "b" at [b], handed over out of time order. */
    private fun arms(vararg b: Double): List<ExperimentResult> {
        val a = listOf(run("a", t + 2 * day, 4.0), run("a", t, 1.0), run("a", t + day, 2.0))
        return a + b.mapIndexed { i, rate -> run("b", t + i * day + h, rate) }.reversed()
    }

    @Test fun pairedRangeIsTheMeanDifferencePlusOrMinusTTimesItsStandardError() {
        // Differences in time order: 1, 3, 2. Mean 2, sd 1, t(2 df) 4.3027, so 2 ± 4.3027 / sqrt(3).
        val c = ExperimentStats.compare(arms(2.0, 5.0, 6.0), "a", "b")
        val p = c.paired!!
        assertEquals(2.0, p.estimate, 1e-9)
        assertEquals(-0.4841, p.low, 0.01)
        assertEquals(4.4841, p.high, 0.01)
        assertEquals(3, p.n)
        assertTrue(c.chosen === c.paired)
        assertEquals(7 / 3.0, c.meanA!!, 1e-9)
        assertEquals(13 / 3.0, c.meanB!!, 1e-9)
    }

    @Test fun welchRangeUsesBothArmsSpreadAndItsOwnDegreesOfFreedom() {
        // Variances 7/3 and 13/3 over 3 runs each: standard error 1.4907, 3.6697 df, t 2.8778.
        val w = ExperimentStats.compare(arms(2.0, 5.0, 6.0), "a", "b").welch!!
        assertEquals(2.0, w.estimate, 1e-9)
        assertEquals(-2.290, w.low, 0.01)
        assertEquals(6.290, w.high, 0.01)
        assertEquals(6, w.n)
    }

    @Test fun unevenArmsUseEveryRunInTheWelchRange() {
        // 3 runs against 4: standard error 1.6915, 4.6798 df, t 2.6244.
        val c = ExperimentStats.compare(arms(2.0, 5.0, 6.0, 9.0), "a", "b")
        val w = c.welch!!
        assertEquals(19 / 6.0, w.estimate, 1e-9)
        assertEquals(-1.2725, w.low, 0.01)
        assertEquals(7.6058, w.high, 0.01)
        assertEquals(7, w.n)
        assertTrue(c.chosen === c.welch)
        // The paired range still covers only the first three of each arm.
        assertEquals(3, c.paired!!.n)
        assertEquals(2.0, c.paired!!.estimate, 1e-9)
    }

    // ---- before/after a change ---------------------------------------------------------------

    private val change = t + 10 * day

    /** A quiet stretch starting [startMs] that lasts [hours] and drains [rate] points an hour. */
    private fun quiet(startMs: Long, rate: Int, hours: Int = 8, aod: Double? = null, doze: Double? = null) =
        IdleStretch(startMs, startMs + hours * h, 90, 90 - rate * hours, null, aod, doze, null)

    private fun entry(category: String, windowStartMs: Long? = null) =
        JournalEntry(1, change, windowStartMs, "phone", category, "Change", null)

    private fun before(n: Int, aod: Double? = null, doze: Double? = null) =
        (1..n).map { quiet(change - it * day, 1, aod = aod, doze = doze) }.reversed()

    private fun after(n: Int, aod: Double? = null, doze: Double? = null) =
        (1..n).map { quiet(change + it * day, 2, aod = aod, doze = doze) }

    @Test fun anOsUpdateLeavesOutItsFirstSixHoursAndOtherChangesDoNot() {
        val soon = quiet(change + h, 5, hours = 4)       // inside the settle time
        val atSix = quiet(change + 6 * h, 2)             // starts exactly as it ends
        val all = before(4) + soon + atSix + after(2)
        val update = UpdateImpactAnalysis.assess(entry("os_update"), all)
        assertEquals(listOf(atSix) + after(2), update.after)
        assertEquals(1.0, update.delta!!.estimate, 1e-9)
        val setting = UpdateImpactAnalysis.assess(entry("setting"), all)
        assertEquals(4, setting.after.size)
        assertEquals(1.75, setting.delta!!.estimate, 1e-9)
    }

    @Test fun strengthNeedsSevenSessionsEachSideAndThreeForAFirstLook() {
        fun strength(b: Int, a: Int) = UpdateImpactAnalysis.assess(entry("setting"), before(b) + after(a)).strength
        assertEquals("Established", strength(7, 7))
        assertEquals("Preliminary", strength(7, 6))
        assertEquals("Preliminary", strength(6, 7))
        assertEquals("Preliminary", strength(3, 3))
        assertNull(strength(3, 2))
        assertNull(strength(2, 3))
        assertNull(UpdateImpactAnalysis.assess(entry("setting"), before(3) + after(2)).delta)
    }

    @Test fun onlyTheFourteenSessionsNearestTheChangeCountAndTheWindowStartEndsBefore() {
        val all = before(16) + after(16)
        val i = UpdateImpactAnalysis.assess(entry("setting"), all)
        assertEquals(before(14), i.before)
        assertEquals(after(14), i.after)
        // A detected update is a window: a night that ended inside it is not "before".
        val windowed = UpdateImpactAnalysis.assess(entry("setting", change - day), all)
        // So the fourteen are the nights from 15 days back to 2 days back.
        assertEquals(before(15).dropLast(1), windowed.before)
    }

    @Test fun aShiftInAlwaysOnDisplayOrDozeTimeIsNamedFromAQuarterUp() {
        fun confounder(b: List<IdleStretch>, a: List<IdleStretch>) =
            UpdateImpactAnalysis.assess(entry("setting"), b + a).confounder
        assertEquals("Confounded: Always-On Display time went from 0% to 50%",
            confounder(before(3, aod = 0.0), after(3, aod = 0.5)))
        assertEquals("Confounded: Always-On Display time went from 25% to 50%",
            confounder(before(3, aod = 0.25), after(3, aod = 0.5)))
        assertEquals("Confounded: Always-On Display time went from 50% to 25%",
            confounder(before(3, aod = 0.5), after(3, aod = 0.25)))
        assertNull(confounder(before(3, aod = 0.3), after(3, aod = 0.3)))
        assertNull(confounder(before(3, aod = 0.3), after(3, aod = 0.5)))
        assertEquals("Confounded: Always-On Display time went from 0% to 50%; deep-sleep (Doze) time went from 75% to 25%",
            confounder(before(3, aod = 0.0, doze = 0.75), after(3, aod = 0.5, doze = 0.25)))
        // The shares are averaged over the sessions, not taken from one of them.
        val mixed = listOf(quiet(change - 3 * day, 1, aod = 0.0), quiet(change - 2 * day, 1, aod = 0.2), quiet(change - day, 1, aod = 0.4))
        assertEquals("Confounded: Always-On Display time went from 20% to 50%", confounder(mixed, after(3, aod = 0.5)))
    }

    // ---- quiet (screen-off) stretches --------------------------------------------------------

    private fun reading(min: Long, pct: Int, source: String = "android", detail: ReadingDetail? = null, tempTenthsC: Int? = null) =
        Reading("phone", t + min * m, pct, false, source, tempTenthsC = tempTenthsC, detail = detail)

    private fun hourly(count: Int, display: (Int) -> Int?) =
        (0 until count).map { i -> reading(i * 60L, 90 - i, detail = display(i)?.let { ReadingDetail(displayState = it) }) }

    private fun bounds(s: List<IdleStretch>) = s.map { (it.startMs - t) / h to (it.endMs - t) / h }

    @Test fun screenHistoryWinsOverTheRecordedDisplayStateOnlyWhereItReaches() {
        // Every reading says "screen on", but Android's screen history shows no screen time.
        val r = hourly(9) { 2 }
        assertEquals(listOf(0L to 8L), bounds(IdleAnalysis.stretches(r, emptyList())))
        assertEquals(listOf(0L to 8L), bounds(IdleAnalysis.stretches(r, emptyList(), screenCoverageStartMs = t - h)))
        assertEquals(listOf(0L to 8L), bounds(IdleAnalysis.stretches(r, emptyList(), screenCoverageStartMs = t)))
        // History that starts after the readings says nothing about them, and neither does none.
        assertEquals(emptyList<IdleStretch>(), IdleAnalysis.stretches(r, emptyList(), screenCoverageStartMs = t + 9 * h))
        assertEquals(emptyList<IdleStretch>(), IdleAnalysis.stretches(r, null))
    }

    @Test fun aStepIsBusyOnlyWhenTheScreenWasOnForMoreThanFivePercentOfIt() {
        val r = hourly(13) { 1 }
        fun on(minutes: Long) = listOf(Span(t + 6 * h + 10 * m, t + 6 * h + 10 * m + minutes * m))
        assertEquals(listOf(0L to 12L), bounds(IdleAnalysis.stretches(r, on(2))))
        assertEquals(listOf(0L to 12L), bounds(IdleAnalysis.stretches(r, on(3))))     // exactly 5%
        assertEquals(listOf(0L to 6L, 7L to 12L), bounds(IdleAnalysis.stretches(r, on(4))))
    }

    @Test fun withoutScreenHistoryAReadingThatSawTheScreenOnCutsBothStepsAroundIt() {
        val r = hourly(13) { if (it == 6) 2 else 1 }
        assertEquals(listOf(0L to 5L, 7L to 12L), bounds(IdleAnalysis.stretches(r, null)))
    }

    @Test fun exactlyFivePercentOfScreenTimeStaysQuietAndAnUnknownScreenStateDoesNot() {
        val r = hourly(14) { 1 }
        fun on(minutes: Long) = (0 until 13).map { Span(t + it * h + 10 * m, t + it * h + (10 + minutes) * m) }
        assertEquals(listOf(0L to 13L), bounds(IdleAnalysis.stretches(r, on(2))))
        assertEquals(listOf(0L to 13L), bounds(IdleAnalysis.stretches(r, on(3))))
        // No screen history and no recorded display state is unknown, not "screen off".
        assertEquals(emptyList<IdleStretch>(), IdleAnalysis.stretches(hourly(9) { null }, null))
        // A display state on half the readings (4 of 9, halved down) is enough to judge.
        assertEquals(listOf(0L to 8L), bounds(IdleAnalysis.stretches(hourly(9) { if (it < 4) 1 else null }, null)))
        assertEquals(emptyList<IdleStretch>(), IdleAnalysis.stretches(hourly(9) { if (it < 3) 1 else null }, null))
    }

    @Test fun aStretchEndsAtTheLastRealChangeWhenTheWidgetOnlyRepeatsItself() {
        fun series(source: String) = (0..6).map { reading(it * 60L, 90 - it, source) } +
            (7..9).map { reading(it * 60L, 84, source, ReadingDetail(qualityFlags = QualityFlags.UNCHANGED_REPEAT)) }
        val widget = IdleAnalysis.stretches(series(SamsungWidgetSource.SOURCE), emptyList()).single()
        assertEquals(t + 6 * h, widget.endMs)
        assertEquals(1.0, widget.rate, 1e-9)
        // A phone reading that repeats is real flat time and stays in.
        val phone = IdleAnalysis.stretches(series("android"), emptyList()).single()
        assertEquals(t + 9 * h, phone.endMs)
        assertEquals(6 / 9.0, phone.rate, 1e-9)
        // A widget repeat without the flag stays in too.
        val unflagged = (0..6).map { reading(it * 60L, 90 - it, SamsungWidgetSource.SOURCE) } +
            (7..9).map { reading(it * 60L, 84, SamsungWidgetSource.SOURCE, ReadingDetail(qualityFlags = QualityFlags.UNKNOWN_SOURCE_AGE)) }
        assertEquals(t + 9 * h, IdleAnalysis.stretches(unflagged, emptyList()).single().endMs)
        // So does a widget reading that carries the flag but whose value did change.
        val changed = (0..6).map { reading(it * 60L, 90 - it, SamsungWidgetSource.SOURCE) } +
            (7..9).map { reading(it * 60L, 90 - it, SamsungWidgetSource.SOURCE, ReadingDetail(qualityFlags = QualityFlags.UNCHANGED_REPEAT)) }
        assertEquals(t + 9 * h, IdleAnalysis.stretches(changed, emptyList()).single().endMs)
    }

    @Test fun sharesAndTemperatureAreWeightedByTheTimeEachReadingCovers() {
        // Steps of 30, 30, 60, 60, 60 and 60 minutes; the last reading covers no time.
        val minutes = listOf(0L, 30, 60, 120, 180, 240, 300)
        val r = minutes.mapIndexed { i, min ->
            reading(min, 90 - i, tempTenthsC = if (i < 2) 300 else 200, detail = ReadingDetail(
                transport = if (i < 2) "cellular+vpn" else "wifi",
                displayState = when { i < 2 -> 3; i < 4 -> 4; else -> 1 },
                deviceIdle = i >= 2))
        }
        val s = IdleAnalysis.stretches(r, emptyList()).single()
        assertEquals(0.2, s.cellularShare!!, 1e-9)    // 60 of 300 minutes
        assertEquals(0.6, s.aodShare!!, 1e-9)         // 180 of 300 minutes
        assertEquals(0.8, s.dozeShare!!, 1e-9)        // 240 of 300 minutes
        assertEquals(22.0, s.avgTempC!!, 1e-9)        // (60 × 30 + 240 × 20) / 300
        assertEquals(1.2, s.rate, 1e-9)
    }

    @Test fun aNightIsUnusualOnlyWhenWellAboveTheMedianAndTheUsualSpread() {
        fun night(i: Int, drop: Int, hours: Int) = IdleStretch(t + i * day, t + i * day + hours * h, 90, 90 - drop, null, null, null, null)
        fun unusual(vararg dropAndHours: Pair<Int, Int>) =
            IdleAnalysis.report(dropAndHours.mapIndexed { i, (d, hrs) -> night(i, d, hrs) }).unusual.map { it.rate }
        val ones = Array(5) { 8 to 8 }
        // Median 1 with no spread: 1.3 is above it but not by half a point; 1.5 exactly is.
        assertEquals(emptyList<Double>(), unusual(*ones, 13 to 10))
        assertEquals(listOf(1.5), unusual(*ones, 12 to 8))
        // Rates 2, 4, 6, 8, 10: median 6, spread 2, so the bar is 12 and nothing clears it.
        assertEquals(emptyList<Double>(), unusual(16 to 8, 32 to 8, 48 to 8, 64 to 8, 80 to 8))
        // Rates 2, 4, 6, 8, 12.5: the bar is still 12, and 12.5 clears it.
        assertEquals(listOf(12.5), unusual(16 to 8, 32 to 8, 48 to 8, 64 to 8, 50 to 4))
        // Under five nights nothing is flagged.
        assertEquals(emptyList<Double>(), unusual(8 to 8, 8 to 8, 8 to 8, 80 to 8))
    }

    // ---- per-app drain split -----------------------------------------------------------------

    private fun point(min: Long, pct: Int, mv: Int? = 4000, uah: Int? = null) = BatteryPoint(t + min * m, pct, false, uah, mv)
    private fun span(fromMin: Long, toMin: Long) = Span(t + fromMin * m, t + toMin * m)

    private val screen = listOf(span(120, 150))
    private val apps = mapOf("chrome" to listOf(span(120, 135)), "maps" to listOf(span(135, 138)))
    private fun drainDay(mv: Int?) = listOf(point(0, 100, mv), point(60, 99, mv), point(120, 98, mv), point(180, 91, mv), point(240, 90, mv))

    @Test fun drainIsSplitBetweenIdleAndEachAppByItsTimeOnScreen() {
        // Three dark hours lose 1 point each: idle is 1 %/h, 4 points over the 4 hours. The hour
        // with 30 screen minutes lost 7: half a point of idle for its dark half, 6.5 over the
        // screen time. Chrome had 15 of those 30 minutes, Maps 3, nothing named the other 12.
        val d = DrainAnalysis.analyze(drainDay(4000), screen, apps, h, capacityMah = 5000.0)
        assertEquals(0.5, d.screenOnHours, 1e-9)
        assertEquals(1.0, d.screenOffRate!!, 1e-9)
        assertEquals(13.0, d.screenOnRate!!, 1e-9)    // (10 − 3.5 dark hours of idle) / 0.5 h
        assertEquals(10.0, d.totalDrop, 1e-9)
        assertEquals(4.0, d.standbyDrop, 1e-9)
        assertFalse(d.usedCounter)
        assertEquals(listOf("chrome", DrainAnalysis.UNATTRIBUTED, "maps"), d.apps.map { it.app })
        val chrome = d.apps.single { it.app == "chrome" }
        assertEquals(0.25, chrome.foregroundHours, 1e-9)
        assertEquals(3.0, chrome.percent, 1e-9)       // 3.25 while on screen − 0.25 idle
        assertEquals(150.0, chrome.mahUsed!!, 1e-9)
        assertEquals(2.6, chrome.activeWatts!!, 1e-9) // 3.25% of 5000 mAh at 4.0 V over 0.25 h
        val maps = d.apps.single { it.app == "maps" }
        assertEquals(0.05, maps.foregroundHours, 1e-9)
        assertEquals(0.6, maps.percent, 1e-9)
        assertEquals(30.0, maps.mahUsed!!, 1e-9)
        assertNull(maps.activeWatts)                  // under 10 minutes on screen
        val other = d.apps.single { it.app == DrainAnalysis.UNATTRIBUTED }
        assertEquals(0.2, other.foregroundHours, 1e-9)
        assertEquals(2.4, other.percent, 1e-9)
        assertEquals(120.0, other.mahUsed!!, 1e-9)
        assertEquals(2.6, other.activeWatts!!, 1e-9)
    }

    @Test fun wattsNeedAVoltageAndACapacityButTheSplitDoesNot() {
        val noVolts = DrainAnalysis.analyze(drainDay(null), screen, apps, h, capacityMah = 5000.0)
        assertEquals(listOf(null, null, null), noVolts.apps.map { it.activeWatts })
        assertEquals(150.0, noVolts.apps.single { it.app == "chrome" }.mahUsed!!, 1e-9)
        val noCapacity = DrainAnalysis.analyze(drainDay(4000), screen, apps, h)
        assertEquals(listOf(null, null, null), noCapacity.apps.map { it.activeWatts })
        assertEquals(listOf(null, null, null), noCapacity.apps.map { it.mahUsed })
        assertEquals(3.0, noCapacity.apps.single { it.app == "chrome" }.percent, 1e-9)
        // One end of a step without a voltage: the other end's value is used.
        val half = drainDay(4000).mapIndexed { i, p -> if (i == 3) p.copy(voltageMv = null) else p }
        assertEquals(2.6, DrainAnalysis.analyze(half, screen, apps, h, capacityMah = 5000.0).apps.first().activeWatts!!, 1e-9)
    }

    @Test fun exactlyTenMinutesOnScreenIsEnoughForAWattsFigure() {
        val ten = mapOf("chrome" to listOf(span(120, 130)))
        val d = DrainAnalysis.analyze(drainDay(4000), screen, ten, h, capacityMah = 5000.0)
        // 10 of the 30 screen minutes carry a third of the 6.5 points: 0.4333 Wh over 1/6 h.
        assertEquals(2.6, d.apps.single { it.app == "chrome" }.activeWatts!!, 1e-9)
        assertEquals(1 / 3.0, d.apps.single { it.app == DrainAnalysis.UNATTRIBUTED }.foregroundHours, 1e-9)
    }

    @Test fun withoutADarkHourNothingIsSplitButScreenTimeIsStillCounted() {
        val d = DrainAnalysis.analyze(listOf(point(0, 100), point(30, 90)), listOf(span(0, 15)), apps, h)
        assertEquals(0.25, d.screenOnHours, 1e-9)
        assertNull(d.screenOffRate)
        assertNull(d.screenOnRate)
        assertEquals(10.0, d.totalDrop, 1e-9)
        assertEquals(0.0, d.standbyDrop, 1e-9)
        assertTrue(d.apps.isEmpty())
    }

    @Test fun aScreenOnRateNeedsHalfAnHourOfScreenTime() {
        fun rate(screenMinutes: Long) = DrainAnalysis.analyze(drainDay(4000), listOf(span(120, 120 + screenMinutes)), emptyMap(), h).screenOnRate
        assertEquals(13.0, rate(30)!!, 1e-9)
        assertNull(rate(29))
    }

    @Test fun theChargeCounterMayReadUpToOneMahHigherAndStillCount() {
        fun counted(endUah: Int) = DrainAnalysis.analyze(
            listOf(point(0, 100, uah = 5_000_000), point(60, 100, uah = endUah)), emptyList(), emptyMap(), h, capacityMah = 5000.0).usedCounter
        assertTrue(counted(5_001_000))
        assertFalse(counted(5_001_001))
        // A counter step is in points: 25 mAh of a 5000 mAh battery is half a point.
        val d = DrainAnalysis.analyze(listOf(point(0, 100, uah = 5_000_000), point(60, 100, uah = 4_975_000),
            point(120, 99, uah = 4_950_000)), emptyList(), emptyMap(), h, capacityMah = 5000.0)
        assertTrue(d.usedCounter)
        assertEquals(1.0, d.totalDrop, 1e-9)
        assertEquals(0.5, d.screenOffRate!!, 1e-9)
    }

    // ---- the percentage audit ----------------------------------------------------------------

    @Test fun bandsRatesAndThroughputComeFromTheCounterAndTheClock() {
        // One reading per percent from 95 down to 1: 20 minutes a point down to 15, then 10.
        // The counter gives 50 mAh a point above 70, 45 from 70 to 40, 40 from 40 to 15, 30 below.
        fun uah(pct: Int) = when {
            pct >= 70 -> 3_350_000 + (pct - 70) * 50_000
            pct >= 40 -> 2_000_000 + (pct - 40) * 45_000
            pct >= 15 -> 1_000_000 + (pct - 15) * 40_000
            else -> 1_000_000 - (15 - pct) * 30_000
        }
        fun minute(pct: Int) = if (pct >= 15) (95 - pct) * 20L else 80 * 20L + (15 - pct) * 10L
        val phone = (95 downTo 1).map { Reading("phone", t + minute(it) * m, it, false, "android", remainingUah = uah(it)) }
        val a = HonestyAuditor.audit(phone, emptyList(), emptyList(), emptyList(), 4000.0)
        assertEquals(50.0, a.upperBandMahPerPct!!, 1e-9)
        assertEquals(45.0, a.midBandMahPerPct!!, 1e-9)
        assertEquals(40.0, a.lowerBandMahPerPct!!, 1e-9)
        assertEquals(1.25, a.gaugeSkewRatio!!, 1e-9)
        assertEquals(6.0, a.bottom15DrainRatePpPerHr!!, 1e-9)
        assertEquals(3.0, a.midBandDrainRatePpPerHr!!, 1e-9)
        assertEquals(2.0, a.bottom15CliffRatio!!, 1e-9)
        assertEquals(1.005, a.coulombThroughputCycles!!, 1e-9)   // 4020 mAh through a 4000 mAh battery
        assertEquals(0.94, a.pctPointThroughputCycles!!, 1e-9)
        assertNull(a.currentUnitsPerMa)
        assertNull(a.restingVoltage50Mv)
        assertNull(a.internalResistanceMilliohms)
        // Without a capacity there is no counter cycle figure; the percent one stays.
        val noCapacity = HonestyAuditor.audit(phone, emptyList(), emptyList(), emptyList(), null)
        assertNull(noCapacity.coulombThroughputCycles)
        assertEquals(0.94, noCapacity.pctPointThroughputCycles!!, 1e-9)
    }

    @Test fun restingVoltageAndResistanceUseOnlyReadingsThatQualify() {
        fun r(min: Long, pct: Int, mv: Int?, ua: Int = -100_000, display: Int = 1, temp: Int = 250,
              charging: Boolean = false, uah: Int? = null) =
            Reading("phone", t + min * m, pct, charging, "android", temp, mv, uah, ReadingDetail(currentNowRaw = ua, displayState = display))
        val resting80 = listOf(
            r(0, 80, 4010),
            r(40, 80, 3900, display = 2),         // screen on
            r(80, 80, 4000),
            r(120, 80, 3800, ua = -400_000),      // 400 mA is not resting
            r(160, 80, 4020),
            r(200, 80, 3700, temp = 350),         // too warm
            r(240, 80, 4300, charging = true),
            r(280, 77, 3600))                     // outside 78..82
        // Pairs 5 minutes apart at one percentage: resistance = voltage change / current change.
        val pairs = listOf(
            r(320, 74, 3900, display = 2), r(325, 74, 3850, ua = -600_000, display = 2),                    // 50 mV / 0.5 A = 100 mΩ
            r(365, 72, 3800, ua = -800_000, display = 2), r(370, 72, 3880, ua = -300_000, display = 2),     // 80 / 0.5 = 160
            r(410, 70, 3700, display = 2), r(415, 70, 3652, ua = -500_000, display = 2),                    // 48 / 0.4 = 120
            r(455, 68, 3600, display = 2), r(460, 68, 3540, ua = -250_000, display = 2),                    // only 150 mA apart
            r(500, 66, 3500, display = 2), r(531, 66, 3440, ua = -700_000, display = 2),                    // 31 minutes apart
            r(571, 64, 3400, display = 2), r(576, 62, 3350, ua = -600_000, display = 2))                    // 2 points apart
        // Six readings 20 minutes apart losing 100 mAh each (300 mA) while reporting 300,000: µA.
        val units = (0..5).map { r(616 + it * 20L, 60 - it * 2, null, ua = -300_000, display = 2, uah = 3_000_000 - it * 100_000) }
        val resting50 = listOf(r(756, 50, 3800), r(796, 50, 3810))
        val a = HonestyAuditor.audit(resting80 + pairs + units + resting50, emptyList(), emptyList(), emptyList(), 4000.0)
        assertEquals(1000.0, a.currentUnitsPerMa!!, 0.0)
        assertEquals(4010, a.restingVoltage80Mv)
        assertEquals(3805, a.restingVoltage50Mv)
        assertNull(a.restingVoltage20Mv)
        assertEquals(120, a.internalResistanceMilliohms)
        // Until the current's units are known, neither figure is given.
        val unknownUnits = HonestyAuditor.audit(resting80 + pairs + resting50, emptyList(), emptyList(), emptyList(), 4000.0)
        assertNull(unknownUnits.currentUnitsPerMa)
        assertNull(unknownUnits.restingVoltage80Mv)
        assertNull(unknownUnits.internalResistanceMilliohms)
    }

    @Test fun widgetErrorsPairEachWidgetReadingWithTheNearestDirectOneInItsWindow() {
        fun r(device: String, min: Long, pct: Int, source: String) = Reading(device, t + min * m, pct, false, source)
        val widget = SamsungWidgetSource.SOURCE
        val phone = listOf(r("phone", 0, 80, "android"), r("phone", 10, 79, "android"), r("phone", 20, 78, "android"))
        // +2 a minute late, −1 a minute late, 0 exactly 2 minutes late, and one 10 minutes from anything.
        val phoneWidget = listOf(r("phone", 1, 82, widget), r("phone", 11, 78, widget), r("phone", 22, 78, widget), r("phone", 30, 70, widget))
        // Watch: +3 at 3 minutes, −2 at 4, and a pair 6 minutes apart that is too far.
        val watch = listOf(r("watch", 0, 60, widget), r("watch", 3, 57, "wear_os"), r("watch", 30, 50, widget), r("watch", 34, 52, "wear_os"),
            r("watch", 60, 40, widget), r("watch", 66, 30, "wear_os"))
        // Ring: −4 at exactly 5 minutes, and one 6 minutes away.
        val ring = listOf(r(BatteryStore.RING_ID, 0, 40, widget), r(BatteryStore.RING_ID, 5, 44, "ring_ble"),
            r(BatteryStore.RING_ID, 60, 30, widget), r(BatteryStore.RING_ID, 66, 10, "ring_ble"))
        val a = HonestyAuditor.audit(phone, phoneWidget, watch, ring, null)
        assertEquals(3, a.phoneWidgetPairs)
        assertEquals(1 / 3.0, a.phoneWidgetMeanErrorPp!!, 1e-9)
        assertEquals(2, a.phoneWidgetMaxAbsErrorPp)
        assertEquals(1.0, a.phoneWidgetMeanAbsErrorPp!!, 1e-9)
        assertEquals(2, a.watchWidgetVsCompanionPairs)
        assertEquals(2.5, a.watchWidgetMeanAbsErrorPp!!, 1e-9)
        assertEquals(1, a.ringWidgetVsBlePairs)
        assertEquals(4.0, a.ringWidgetMeanAbsErrorPp!!, 1e-9)
    }
}
