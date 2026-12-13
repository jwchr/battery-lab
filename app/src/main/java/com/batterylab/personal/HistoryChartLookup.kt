package com.batterylab.personal

private const val SCRUB_TOLERANCE_MS = 2_700_000uL // 45 minutes

/** Finds the nearest reading in time order, choosing the first in list order on a tie. */
internal fun nearestHistoryReading(data: List<Reading>, timeMs: Long): Reading? {
    fun firstAtOrAfter(target: Long): Int {
        var low = 0
        var high = data.size
        while (low < high) {
            val mid = low + (high - low) / 2
            if (data[mid].timeMs < target) low = mid + 1 else high = mid
        }
        return low
    }

    val next = firstAtOrAfter(timeMs)
    val before = data.getOrNull(next - 1)
    val after = data.getOrNull(next)
    // Each difference is nonnegative in time order. Unsigned distances cover even Long extremes.
    val beforeDistance = before?.let { (timeMs - it.timeMs).toULong() } ?: ULong.MAX_VALUE
    val afterDistance = after?.let { (it.timeMs - timeMs).toULong() } ?: ULong.MAX_VALUE
    if (before != null && beforeDistance <= afterDistance && beforeDistance <= SCRUB_TOLERANCE_MS) {
        // The preceding index is the last in its timestamp group. Return the first instead.
        return data[firstAtOrAfter(before.timeMs)]
    }
    return after?.takeIf { afterDistance <= SCRUB_TOLERANCE_MS }
}
