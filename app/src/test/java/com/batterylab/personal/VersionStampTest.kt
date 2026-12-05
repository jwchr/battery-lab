package com.batterylab.personal

import org.junit.Assert.assertTrue
import org.junit.Test

/** The stamp Jeff reads top right: 8-character commit (+ when uncommitted), Eastern day, time. */
class VersionStampTest {
    @Test
    fun stampHasCommitDayAndTime() {
        val pattern = Regex(
            "^([0-9a-f]{8,}\\+?|nogit) · " +
                "(Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday), " +
                "(January|February|March|April|May|June|July|August|September|October|November|December) " +
                "([1-9]|[12][0-9]|3[01]) · (1[0-2]|[1-9]):[0-5][0-9](am|pm)$"
        )
        assertTrue("Unexpected stamp: ${BuildConfig.BUILD_STAMP}", pattern.matches(BuildConfig.BUILD_STAMP))
    }
}
