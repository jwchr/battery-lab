package com.batterylab.personal

import android.content.Context
import android.view.View
import android.view.ViewGroup
import kotlin.math.max

/**
 * A row of small views, left to right, that moves on to a new line when the next one does not fit, so none is squashed
 * or pushed off the screen at a large text size. [lineGap] is the space between lines.
 */
class ChipRow(context: Context, private val chipGap: Int, private val lineGap: Int) : ViewGroup(context) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val unlimited = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
        val sides = paddingLeft + paddingRight
        val room = if (unlimited) Int.MAX_VALUE else max(0, MeasureSpec.getSize(widthSpec) - sides)
        val chipSpec = if (unlimited) MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            else MeasureSpec.makeMeasureSpec(room, MeasureSpec.AT_MOST)
        val any = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        shown().forEach { it.measure(chipSpec, any) }
        val spots = place(room)
        setMeasuredDimension(
            resolveSize((spots.maxOfOrNull { it.x + it.view.measuredWidth } ?: 0) + sides, widthSpec),
            resolveSize((spots.maxOfOrNull { it.y + it.view.measuredHeight } ?: 0) + paddingTop + paddingBottom, heightSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        place(r - l - paddingLeft - paddingRight).forEach { (view, x, y) ->
            view.layout(paddingLeft + x, paddingTop + y, paddingLeft + x + view.measuredWidth, paddingTop + y + view.measuredHeight)
        }
    }

    private data class Spot(val view: View, val x: Int, val y: Int)

    private fun shown() = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }

    /** Fills each line in turn; a chip shorter than its line sits in the middle of it. */
    private fun place(room: Int): List<Spot> {
        val lines = mutableListOf<MutableList<View>>()
        var x = 0
        shown().forEach { chip ->
            if (lines.isEmpty() || x + chip.measuredWidth > room) { lines += mutableListOf<View>(); x = 0 }
            lines.last() += chip
            x += chip.measuredWidth + chipGap
        }
        var top = 0
        return lines.flatMap { line ->
            val tallest = line.maxOf { it.measuredHeight }
            var left = 0
            line.map { chip ->
                Spot(chip, left, top + (tallest - chip.measuredHeight) / 2).also { left += chip.measuredWidth + chipGap }
            }.also { top += tallest + lineGap }
        }
    }
}
