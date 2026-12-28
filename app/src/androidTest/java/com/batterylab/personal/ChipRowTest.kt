package com.batterylab.personal

import android.graphics.Rect
import android.view.View
import android.view.View.MeasureSpec
import android.widget.Space
import org.junit.Assert.assertEquals
import org.junit.Test

/** Chips that don't fit must start a new line; a plain row squashed the last one or gave it no width. */
class ChipRowTest {
    private val context get() = BatteryStorePersistenceTest.context

    private fun chip(width: Int, height: Int = 48) = Space(context).apply { minimumWidth = width; minimumHeight = height }

    private fun row(vararg chips: View) = ChipRow(context, chipGap = 8, lineGap = 4).apply { chips.forEach { addView(it) } }

    private fun ChipRow.spots(width: Int): List<Rect> {
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        layout(0, 0, measuredWidth, measuredHeight)
        return (0 until childCount).map { getChildAt(it) }.filter { it.visibility != View.GONE }
            .map { Rect(it.left, it.top, it.right, it.bottom) }
    }

    @Test fun chipsThatFitShareOneLine() {
        val row = row(chip(100), chip(100))
        assertEquals(listOf(Rect(0, 0, 100, 48), Rect(108, 0, 208, 48)), row.spots(208))
        assertEquals(48, row.measuredHeight)
    }

    @Test fun chipsThatDoNotFitKeepTheirSizeOnANewLine() {
        val row = row(chip(100), chip(100, 60), chip(90), chip(100))
        assertEquals(listOf(Rect(0, 6, 100, 54), Rect(108, 0, 208, 60), Rect(0, 64, 90, 112), Rect(98, 64, 198, 112)), row.spots(210))
        assertEquals(112, row.measuredHeight)
    }

    @Test fun hiddenChipsTakeNoRoomAndPaddingIsKept() {
        val row = row(chip(100), chip(100).apply { visibility = View.GONE }, chip(100)).apply { setPadding(5, 10, 5, 6) }
        assertEquals(listOf(Rect(5, 10, 105, 58), Rect(113, 10, 213, 58)), row.spots(218))
        assertEquals(64, row.measuredHeight)
    }

    @Test fun aChipWiderThanTheRowIsHeldToTheRow() {
        val row = row(chip(100), chip(500), chip(100))
        assertEquals(listOf(Rect(0, 0, 100, 48), Rect(0, 52, 200, 100), Rect(0, 104, 100, 152)), row.spots(200))
    }
}
