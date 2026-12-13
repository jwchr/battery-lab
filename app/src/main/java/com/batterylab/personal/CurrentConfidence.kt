package com.batterylab.personal

import kotlin.math.abs
import kotlin.math.roundToInt

object CurrentConfidence {
    const val LOW_MA = 20.0

    fun isLow(ma: Double): Boolean = abs(ma) < LOW_MA

    fun format(ma: Double): String =
        if (isLow(ma)) "~${ma.roundToInt()} mA (low confidence)" else "${ma.roundToInt()} mA"
}
