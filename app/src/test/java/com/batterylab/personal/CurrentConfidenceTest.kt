package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CurrentConfidenceTest {
    @Test fun marksOnlyMagnitudesStrictlyBelowTwenty() {
        assertTrue(CurrentConfidence.isLow(19.9))
        assertFalse(CurrentConfidence.isLow(20.0))
        assertTrue(CurrentConfidence.isLow(-19.9))
        assertFalse(CurrentConfidence.isLow(-20.0))
        assertTrue(CurrentConfidence.isLow(0.0))
    }

    @Test fun formatsUsingConfidenceBeforeRounding() {
        assertEquals("~20 mA (low confidence)", CurrentConfidence.format(19.9))
        assertEquals("20 mA", CurrentConfidence.format(20.0))
        assertEquals("~-20 mA (low confidence)", CurrentConfidence.format(-19.9))
        assertEquals("-20 mA", CurrentConfidence.format(-20.0))
        assertEquals("~0 mA (low confidence)", CurrentConfidence.format(0.0))
        assertEquals("21 mA", CurrentConfidence.format(20.6))
        assertEquals("-21 mA", CurrentConfidence.format(-20.6))
    }
}
