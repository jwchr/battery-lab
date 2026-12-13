package com.batterylab.personal.rf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RfArchiveTransferTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun transferSweepsOnlyStaleRfFilesAndCleansUpOnSuccessAndFailure() {
        val cache = temp.newFolder()
        val now = 10_000_000L
        fun cached(name: String, modified: Long) = File(cache, name).apply {
            writeText("fixture")
            assertTrue(setLastModified(modified))
        }
        val staleExport = cached("rf-export-old.zip", now - 3_601_000)
        val staleImport = cached("rf-import-old.zip", now - 3_601_000)
        val recent = cached("rf-import-recent.zip", now - 59_000)
        val unrelated = cached("battery-export-old.csv", now - 3_601_000)
        val used = withRfArchiveCopy(cache, "rf-import-", now) { copy ->
            assertFalse(staleExport.exists() || staleImport.exists())
            assertTrue(copy.isFile && copy.name.startsWith("rf-import-"))
            // Another transfer starts while this provider still holds the file open.
            assertTrue(copy.setLastModified(now - 3_601_000))
            withRfArchiveCopy(cache, "rf-export-", now) { assertTrue(copy.isFile) }
            copy
        }
        assertFalse(used.exists())
        assertThrows(IOException::class.java) {
            withRfArchiveCopy(cache, "rf-export-", now) { copy ->
                assertTrue(copy.isFile && copy.name.startsWith("rf-export-"))
                throw IOException("Synthetic provider failure")
            }
        }
        assertEquals(setOf(recent, unrelated), cache.listFiles()!!.toSet())
    }
}
