package com.batterylab.personal

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

data class CapacityProxySummary(
    val estimateMah: Double?,
    val fromFullReading: Boolean,
    val samples: Int,
    val skippedCharging: Int,
    val skippedLowPercent: Int,
    val lowPct: Int?,
    val highPct: Int?,
    val otherSamples: Int,
    val otherLowPct: Int?,
    val otherHighPct: Int?,
    val spreadMah: Double?,
    val trend: Trend,
    val earlyMah: Double?,
    val lateMah: Double?,
    /**
     * The constant behind the counter, in mAh, when it is only the percent times that constant and
     * [estimateMah] is that constant (so a note may call the headline the phone's own setting); else null.
     */
    val fixedScaleMah: Double? = null,
)

enum class Trend { NOT_ENOUGH, NO_CLEAR_CHANGE, LOWER, HIGHER }

/** Describes the charge counter's proxy for full capacity, not independently measured health. */
object CapacityProxy {
    fun capacityCaption(percent: Int?, spec: PhoneSpec?, formatMah: (Double) -> String): String = buildString {
        if (percent != null) append("Roughly $percent% of the ${formatMah(spec!!.typicalMah)} mAh advertised")
        else if (spec != null) append("Advertised: ${formatMah(spec.typicalMah)} mAh")
        if (spec != null) append(" (${formatMah(spec.ratedMah)} mAh rated minimum).")
        if (percent != null) append(" This is a charge-counter estimate, not a battery health test.")
    }

    fun readingsCaption(estimate: CapacityProxySummary, formatMah: (Double) -> String): String = buildString {
        val samples = if (estimate.fromFullReading) estimate.otherSamples else estimate.samples
        val lowPct = if (estimate.fromFullReading) estimate.otherLowPct else estimate.lowPct
        val highPct = if (estimate.fromFullReading) estimate.otherHighPct else estimate.highPct
        if (estimate.fromFullReading) {
            append("From the highest counter in the latest 100% stretch")
            if (samples > 0) append("; $samples other reading${if (samples == 1) "" else "s"}")
        } else append("From ${estimate.samples} readings")
        if (!estimate.fromFullReading || samples > 0) {
            if (lowPct != null && highPct != null) append(" between $lowPct% and $highPct%")
            append(", not charging")
        }
        append(" (${estimate.skippedCharging} skipped while charging, ${estimate.skippedLowPercent} below 20%).")
        estimate.spreadMah?.let { append(" Spread ±${formatMah(it / 2)} mAh.") }
    }

    /** Shown when [CapacityProxySummary.fixedScaleMah] is set: the figure is the phone's own setting. */
    fun fixedScaleCaption(fixedScaleMah: Double, formatMah: (Double) -> String): String =
        "On this phone the charge counter is the battery percent times a fixed ${formatMah(fixedScaleMah)} mAh. " +
            "So this figure is the phone's own setting, not something Battery Lab measured, and it only " +
            "changes if the phone changes that setting."

    /**
     * The line under the capacity figure about change over the month. Null when the figure is the
     * phone's fixed setting: [fixedScaleCaption] already says it cannot move, and "no clear change"
     * under it would read as something Battery Lab measured (Neon review of #144).
     */
    fun trendCaption(estimate: CapacityProxySummary, formatMah: (Double) -> String): String? = when {
        estimate.fixedScaleMah != null -> null
        estimate.trend == Trend.NOT_ENOUGH -> "Not enough readings yet to tell if this is changing."
        estimate.trend == Trend.NO_CLEAR_CHANGE -> "No clear change over the last 30 days."
        else -> "${if (estimate.trend == Trend.LOWER) "Lower" else "Higher"} than earlier in the month " +
            "(about ${formatMah(estimate.earlyMah!!)} to ${formatMah(estimate.lateMah!!)} mAh). " +
            "Counter estimates drift with temperature and calibration, so this is not proof of battery wear."
    }

    fun summarize(readings: List<Reading>, nowMs: Long, zone: ZoneId = ZoneId.systemDefault(),
                  gaps: GapLimits = GapLimits()): CapacityProxySummary {
        val windowMs = 30 * 86_400_000L
        val startMs = nowMs - windowMs
        val midpointMs = startMs + windowMs / 2
        val recent = readings.filter { it.device == "phone" && it.timeMs in startMs..nowMs }
        val full = latestFullPeak(recent, gaps)
        val used = recent.mapNotNull { r ->
            BatteryMath.impliedCapacityMah(r.percent, r.remainingUah, r.charging)?.let { r to it }
        }
        val other = used.filter { it.first !== full }
        val values = used.map { it.second }
        // One value per day: polls 15 minutes apart move together, so 40 of them on one day are
        // one observation, not 40 (Neon deep review, Nov 26, 2026, 1.P2e).
        // Whole days go to one half (the day holding the midpoint goes to the later half), so two
        // polls minutes apart across the midpoint are not two days (Neon and Flash review of #96).
        fun localDate(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        val midDay = localDate(midpointMs)
        val byDay = used.groupBy { localDate(it.first.timeMs) }
        val early = dailyMedians(byDay.filterKeys { it < midDay })
        val late = dailyMedians(byDay.filterKeys { it >= midDay })
        val earlyMah = BatteryMath.median(early)
        val lateMah = BatteryMath.median(late)
        val trend = if (early.size < MIN_DAYS || late.size < MIN_DAYS) Trend.NOT_ENOUGH else {
            val difference = lateMah!! - earlyMah!!
            // A flat counter has no spread, so also require a change big enough to matter.
            val floor = maxOf(iqr(early)!!, iqr(late)!!, earlyMah * MIN_CHANGE_FRACTION)
            if (abs(difference) <= floor) Trend.NO_CLEAR_CHANGE
            else if (difference < 0) Trend.LOWER else Trend.HIGHER
        }
        val fixedScale = fixedScaleMah(recent)
        val fullMah = full?.remainingUah?.div(1000.0)
        return CapacityProxySummary(
            estimateMah = fullMah ?: BatteryMath.median(values),
            fromFullReading = full != null,
            samples = used.size,
            skippedCharging = recent.count { (it.remainingUah ?: 0) > 0 && it.charging == true },
            skippedLowPercent = recent.count { (it.remainingUah ?: 0) > 0 && it.charging != true && it.percent < 20 },
            lowPct = used.minOfOrNull { it.first.percent },
            highPct = used.maxOfOrNull { it.first.percent },
            otherSamples = other.size,
            otherLowPct = other.minOfOrNull { it.first.percent },
            otherHighPct = other.maxOfOrNull { it.first.percent },
            spreadMah = iqr(values),
            // With a fixed counter the only thing that can move is how the percent rounds, not capacity.
            trend = if (fixedScale != null && trend != Trend.NOT_ENOUGH) Trend.NO_CLEAR_CHANGE else trend,
            earlyMah = earlyMah,
            lateMah = lateMah,
            // The note calls the headline figure the phone's setting, so name the scale only when the
            // headline is that figure, not a fallback (CodeRabbit review of #144).
            fixedScaleMah = fixedScale?.takeIf { fullMah == it },
        )
    }

    /**
     * The constant (mAh) behind a charge counter that is only the battery percent, in fine steps,
     * times one fixed number: every 100% stretch peaks at the same value, every reading is a whole
     * number of thousandths of it, and every reading sits within [FIXED_SCALE_MAX_PERCENT_GAP] points
     * of its own percent. A measured counter has a full value that moves between charges, readings
     * that fall between those steps, or readings that drift away from the percent as the battery
     * wears. Null when the counter looks measured, or with fewer than [FIXED_SCALE_MIN_READINGS]
     * readings, [FIXED_SCALE_MIN_DISTINCT] different values or [FIXED_SCALE_MIN_FULL_STRETCHES]
     * separate full charges to judge by.
     */
    internal fun fixedScaleMah(recent: List<Reading>): Double? {
        val counted = recent.filter { (it.remainingUah ?: 0) > 0 }
        val values = counted.map { it.remainingUah!! }
        if (values.size < FIXED_SCALE_MIN_READINGS || values.toSet().size < FIXED_SCALE_MIN_DISTINCT) return null
        val peaks = fullPeaks(recent)
        if (peaks.size < FIXED_SCALE_MIN_FULL_STRETCHES || peaks.toSet().size != 1) return null
        val full = peaks.first()
        // Whole thousandths of the full value, in Long math so a full value that is not a round
        // number of mAh (5,000.5 mAh) still counts (CodeRabbit review of #144).
        if (!values.all { it <= full && it.toLong() * 1000 % full == 0L }) return null
        // A measured gauge with coarse steps and a round full value passes the two checks above, so
        // also require the counter to follow the percent (Neon review of #144).
        return if (counted.all { abs(it.remainingUah!! * 100.0 / full - it.percent) <= FIXED_SCALE_MAX_PERCENT_GAP })
            full / 1000.0 else null
    }

    /**
     * The highest positive counter of each separate full charge, oldest first. Only a reading below
     * 100% ends one: a hole in the log while the phone sat full is still the same charge, and must
     * not count as more evidence (Neon review of #144).
     */
    private fun fullPeaks(readings: List<Reading>): List<Int> {
        val out = mutableListOf<Int>()
        var peak = 0
        for (reading in readings.sortedBy { it.timeMs }) {
            if (reading.percent == 100) peak = maxOf(peak, reading.remainingUah ?: 0)
            else { if (peak > 0) out += peak; peak = 0 }
        }
        if (peak > 0) out += peak
        return out
    }

    internal const val FIXED_SCALE_MIN_READINGS = 50
    internal const val FIXED_SCALE_MIN_DISTINCT = 20
    internal const val FIXED_SCALE_MIN_FULL_STRETCHES = 3
    /** Percent points. The shown percent is rounded and can trail the counter's own finer percent
     *  by a point or two on a phone with a fixed counter; real wear moves a measured counter further. */
    internal const val FIXED_SCALE_MAX_PERCENT_GAP = 3.0

    /** The latest uninterrupted 100% stretch can include readings while charging. */
    private fun latestFullPeak(readings: List<Reading>, gaps: GapLimits): Reading? {
        val sorted = readings.sortedBy { it.timeMs }
        val lastFull = sorted.indexOfLast { it.percent == 100 }
        var peak: Reading? = null
        for (i in lastFull downTo 0) {
            val reading = sorted[i]
            if (reading.percent != 100 || (i < lastFull && sorted[i + 1].timeMs - reading.timeMs > gaps.stepMs)) break
            if ((reading.remainingUah ?: 0) > (peak?.remainingUah ?: 0)) peak = reading
        }
        return peak
    }

    /** Each half needs readings on this many different days before a trend is named. */
    internal const val MIN_DAYS = 4
    /** Changes of 3 percent or less are within the counter's usual drift with temperature and calibration. */
    internal const val MIN_CHANGE_FRACTION = 0.03

    /** The median capacity of each local calendar day that has readings. */
    private fun dailyMedians(days: Map<LocalDate, List<Pair<Reading, Double>>>): List<Double> =
        days.values.mapNotNull { day -> BatteryMath.median(day.map { it.second }) }

    /** Linearly interpolated quartiles, matching the other Stats spread calculations. */
    private fun iqr(values: List<Double>): Double? {
        if (values.size < 4) return null
        val sorted = values.sorted()
        return HonestyAuditor.quantile(sorted, 0.75) - HonestyAuditor.quantile(sorted, 0.25)
    }
}
