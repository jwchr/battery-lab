package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchReadingTest {
    private val now = 1_700_000_000_000L

    @Test fun keepsANormalSample() {
        val r = watchReading(55, now - 60_000, "Watch Model 8", true, now)!!
        assertEquals("watch:Watch Model 8", r.device)
        assertEquals(55, r.percent)
        assertEquals(now - 60_000, r.timeMs)
    }

    @Test fun dropsSamplesThatCannotBeReal() {
        assertNull(watchReading(101, now, "W", false, now))
        assertNull(watchReading(-1, now, "W", false, now))
        assertNull(watchReading(50, 0, "W", false, now))
        assertNull(watchReading(50, now + 11 * 60_000L, "W", false, now))
    }

    @Test fun allowsSmallClockLead() {
        assertEquals(now + 60_000, watchReading(50, now + 60_000, "W", false, now)!!.timeMs)
    }

    @Test fun cutsLongAndBlankModelNames() {
        val long = "x".repeat(500)
        assertEquals("watch:" + "x".repeat(WATCH_MODEL_MAX), watchReading(50, now, long, false, now)!!.device)
        assertEquals("watch:Watch", watchReading(50, now, "   ", false, now)!!.device)
        assertEquals("watch:Watch", watchReading(50, now, null, false, now)!!.device)
    }
}
