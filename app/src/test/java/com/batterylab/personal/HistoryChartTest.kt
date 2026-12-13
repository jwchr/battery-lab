package com.batterylab.personal

import java.io.File
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class HistoryChartTest {
    private fun reading(timeMs: Long) = Reading("phone", timeMs, 80, null, "test")

    @Test fun nearestKeepsTheFirstReadingOnTies() {
        val first = reading(100L)
        val later = reading(300L)
        val data = listOf(first, reading(100L), later, reading(300L))

        assertSame(first, nearestHistoryReading(data, 100L))
        assertSame(first, nearestHistoryReading(data, 200L))
        assertSame(later, nearestHistoryReading(data, 201L))
        assertSame(later, nearestHistoryReading(data, 301L))
    }

    @Test fun nearestAppliesTheInclusive45MinuteTolerance() {
        val item = reading(1_800_000_000_000L)
        val data = listOf(item)
        val edge = 45 * 60_000L

        assertSame(item, nearestHistoryReading(data, item.timeMs - edge))
        assertSame(item, nearestHistoryReading(data, item.timeMs + edge))
        assertNull(nearestHistoryReading(data, item.timeMs - edge - 1))
        assertNull(nearestHistoryReading(data, item.timeMs + edge + 1))
        assertNull(nearestHistoryReading(emptyList(), item.timeMs))
    }

    @Test fun binarySearchMatchesTheOldScanOnRandomSortedLists() {
        val random = Random(119)
        val start = 1_800_000_000_000L
        repeat(300) {
            // Minute buckets deliberately produce duplicate times and exact midpoints.
            val data = List(random.nextInt(150)) { reading(start + random.nextInt(48 * 60) * 60_000L) }
                .sortedBy { it.timeMs }
            repeat(50) {
                val target = start + random.nextInt(-120, 49 * 120) * 30_000L
                val expected = data.minByOrNull { abs(it.timeMs - target) }
                    ?.takeIf { abs(it.timeMs - target) <= 45 * 60_000L }
                assertSame("nearest at $target in ${data.size} readings", expected, nearestHistoryReading(data, target))
            }
        }
    }

    @Test fun drawingUsesCachedPathsWithoutRebuildingTheSeries() {
        val path = "src/main/java/com/batterylab/personal/MainActivity.kt"
        val source = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val graph = source.substringAfter("\nclass BatteryGraph(").substringBefore("\n}\n")
        val draw = graph.substringAfter("override fun onDraw(canvas: Canvas) {").substringBefore("\n    }")
        assertTrue("chart draws paths", draw.contains("canvas.drawPath("))
        assertFalse("drawing must reuse built paths", Regex("\\b(Path|buildPlot)\\s*\\(").containsMatchIn(draw))
        assertFalse("drawing must reuse the visible series", Regex("\\.\\s*(filter|map)\\w*\\s*[(\\{]").containsMatchIn(draw))
    }
}
