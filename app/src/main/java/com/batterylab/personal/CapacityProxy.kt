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
        return CapacityProxySummary(
            estimateMah = full?.remainingUah?.div(1000.0) ?: BatteryMath.median(values),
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
            trend = trend,
            earlyMah = earlyMah,
            lateMah = lateMah,
        )
    }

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
