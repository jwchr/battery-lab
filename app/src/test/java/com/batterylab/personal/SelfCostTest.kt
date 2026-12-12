package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelfCostTest {
    @Test fun maMillisecondsBecomeMah() {
        assertEquals(1.0, SelfCost.mah(3_600_000L), 1e-9)
        assertEquals(0.0, SelfCost.mah(0L), 1e-9)
    }

    @Test fun nothingReportedHidesTheLine() {
        assertNull(SelfCost.line(null))
        assertNull(SelfCost.line(SelfCostSnapshot(null, null, null, null, 5_000_000L)))
    }

    @Test fun lineListsOnlyReportedParts() {
        val s = SelfCostSnapshot(bluetoothMams = 4_320_000L, wifiMams = null, mobileMams = 0L,
            cpuMs = 90_000L, onBatteryMs = 18_000_000L)
        assertEquals("Android's count since its battery stats last reset (5.0 h on battery): " +
            "Bluetooth 1.2 mAh · mobile data 0.0 mAh · CPU 1.5 min.", SelfCost.line(s))
    }

    @Test fun largeValuesAndLongSpans() {
        val s = SelfCostSnapshot(bluetoothMams = 3_600_000L * 1234, wifiMams = null, mobileMams = null,
            cpuMs = 60_000L * 75, onBatteryMs = 3_600_000L * 72)
        assertEquals("Android's count since its battery stats last reset (3.0 days on battery): " +
            "Bluetooth 1,234 mAh · CPU 75 min.", SelfCost.line(s))
    }

    @Test fun zeroBatteryTimeDropsTheSpan() {
        val s = SelfCostSnapshot(null, null, null, cpuMs = 30_000L, onBatteryMs = 0L)
        assertEquals("Android's count since its battery stats last reset: CPU 0.5 min.", SelfCost.line(s))
    }
}
