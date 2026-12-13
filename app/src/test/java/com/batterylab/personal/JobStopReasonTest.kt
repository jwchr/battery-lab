package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Test

/** The probe log names why Android cut a background check short. */
class JobStopReasonTest {
    @Test fun commonReasonsAreNamedInPlainWords() {
        assertEquals("ran out of time", jobStopReason(3))      // STOP_REASON_TIMEOUT
        assertEquals("background time used up", jobStopReason(10))  // STOP_REASON_QUOTA
        assertEquals("stopped by the user", jobStopReason(13))  // STOP_REASON_USER
    }

    @Test fun unknownCodesStillShowTheNumber() {
        assertEquals("reason 0", jobStopReason(0))    // STOP_REASON_UNDEFINED
        assertEquals("reason 99", jobStopReason(99))
    }
}
