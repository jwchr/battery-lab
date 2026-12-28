package com.batterylab.personal

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.junit.runner.Description
import org.junit.runner.JUnitCore
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener

/** Small offline JUnit 4 runner; no AndroidX test service or network dependency. */
class PersistenceTestRunner : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        BatteryStorePersistenceTest.context = targetContext
        val result = JUnitCore().apply { addListener(StatusReporter(this@PersistenceTestRunner)) }
            .run(BatteryStorePersistenceTest::class.java, ChipRowTest::class.java)
        finish(if (result.wasSuccessful()) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", "\nOn device: ${result.runCount} tests, ${result.failureCount} failures\n" +
                result.failures.joinToString("\n") { it.trace })
        })
    }
}

/**
 * Reports each test in the form `am instrument -r` prints and Gradle's connectedDebugAndroidTest
 * reads. Without it Gradle saw no tests at all and passed whatever the tests did.
 */
private class StatusReporter(private val out: Instrumentation) : RunListener() {
    private var total = 0
    private var current = 0
    private var failed = false

    private fun status(test: Description, stack: String? = null) = Bundle().apply {
        putString("id", "PersistenceTestRunner")
        putString("class", test.className)
        putString("test", test.methodName ?: "classSetup")
        putInt("numtests", total)
        putInt("current", current)
        stack?.let { putString("stack", it) }
    }

    override fun testRunStarted(description: Description) { total = description.testCount() }

    override fun testStarted(description: Description) {
        current++; failed = false
        out.sendStatus(STARTED, status(description))
    }

    override fun testFailure(failure: Failure) {
        // A failure outside any test (class setup) never got a start line of its own.
        if (failure.description.methodName == null) { current++; out.sendStatus(STARTED, status(failure.description)) }
        failed = true
        out.sendStatus(FAILED, status(failure.description, failure.trace))
    }

    override fun testAssumptionFailure(failure: Failure) {
        if (failure.description.methodName == null) { current++; out.sendStatus(STARTED, status(failure.description)) }
        failed = true
        out.sendStatus(ASSUMPTION_FAILED, status(failure.description, failure.trace))
    }

    override fun testIgnored(description: Description) {
        current++
        out.sendStatus(STARTED, status(description))
        out.sendStatus(IGNORED, status(description))
    }

    override fun testFinished(description: Description) {
        if (!failed) out.sendStatus(PASSED, status(description))
    }

    private companion object {
        // The instrumentation status codes every Android test runner uses.
        const val STARTED = 1
        const val PASSED = 0
        const val FAILED = -2
        const val IGNORED = -3
        const val ASSUMPTION_FAILED = -4
    }
}
