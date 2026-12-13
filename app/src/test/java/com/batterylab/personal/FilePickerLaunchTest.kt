package com.batterylab.personal

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A phone with no file picker app must get a message, not a crash, from every picker button. */
class FilePickerLaunchTest {
    private fun source(relative: String): String = listOf(File("src/main/java/$relative"), File("app/src/main/java/$relative"))
        .first { it.isFile }.readText()

    @Test fun everyFilePickerLaunchIsGuardedWithThePickerMessage() {
        val pickers = Regex("""Intent\.ACTION_(OPEN_DOCUMENT_TREE|OPEN_DOCUMENT|CREATE_DOCUMENT)\b""")
        for (file in listOf("com/batterylab/personal/MainActivity.kt", "com/batterylab/personal/rf/RfLabActivity.kt")) {
            val lines = source(file).lines()
            val launches = lines.indices.filter { pickers.containsMatchIn(lines[it]) }
            assertTrue("$file has no file picker launches to check", launches.isNotEmpty())
            for (i in launches) {
                // The guard opens at most a few lines above the intent (export() builds the intent first, then launches it).
                val window = lines.subList(maxOf(0, i - 3), minOf(lines.size, i + 8)).joinToString("\n")
                assertTrue("$file:${i + 1} launches a file picker without launchSafely(FILE_PICKER_UNAVAILABLE)",
                    window.contains("launchSafely(FILE_PICKER_UNAVAILABLE)"))
            }
        }
    }
}
