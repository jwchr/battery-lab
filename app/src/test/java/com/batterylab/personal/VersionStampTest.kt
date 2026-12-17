package com.batterylab.personal

import org.junit.Assert.assertTrue
import org.junit.Test

/** The stamp Jeff reads top right: 8-character commit (+ when uncommitted), then Eastern YYMMDD HHMM (24-hour). */
class VersionStampTest {
    @Test
    fun stampHasCommitDateAndTime() {
        val pattern = Regex(
            "^([0-9a-f]{8,}\\+?|nogit) · " +
                "[0-9]{2}(0[1-9]|1[0-2])(0[1-9]|[12][0-9]|3[01]) ([01][0-9]|2[0-3])[0-5][0-9]$"
        )
        assertTrue("Unexpected stamp: ${BuildConfig.BUILD_STAMP}", pattern.matches(BuildConfig.BUILD_STAMP))
    }
}
