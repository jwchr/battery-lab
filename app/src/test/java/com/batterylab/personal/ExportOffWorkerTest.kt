package com.batterylab.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/** Issue #119 C1: exports copy to the provider off the shared worker, through a local file. */
class ExportOffWorkerTest {
    @get:Rule val files = TemporaryFolder()

    private fun source(name: String) = listOf("src/main/java/com/batterylab/personal/$name", "app/src/main/java/com/batterylab/personal/$name")
        .map(::File).first { it.isFile }.readText()

    @Test fun exportWritesLocallyThenCopiesAndCleansUp() {
        val cache = files.newFolder()
        val out = ByteArrayOutputStream()
        var closed = false
        exportViaLocalFile(cache, write = { it.writeText("a,b\n1,2\n") }, open = {
            object : java.io.FilterOutputStream(out) { override fun close() { closed = true; super.close() } }
        })
        assertEquals("a,b\n1,2\n", out.toString())
        assertTrue("the provider stream is closed", closed)
        assertEquals(0, cache.listFiles()!!.size)
    }

    @Test fun aFailedWriteNeverOpensTheDestination() {
        val cache = files.newFolder()
        try {
            exportViaLocalFile(cache, write = { throw IllegalStateException("db read failed") }, open = {
                fail("A failed export must not open (and truncate) the destination"); ByteArrayOutputStream()
            })
            fail("expected the write failure")
        } catch (e: IllegalStateException) { assertEquals("db read failed", e.message) }
        assertEquals(0, cache.listFiles()!!.size)
    }

    @Test fun oldLeftoverCopiesArePrunedButFreshOnesKept() {
        val cache = files.newFolder()
        val now = 10_000_000_000L
        val stale = File(cache, "battery-export-old.csv").apply { writeText("x"); setLastModified(now - 2 * 3_600_000L) }
        val fresh = File(cache, "battery-export-new.csv").apply { writeText("x"); setLastModified(now - 60_000L) }
        val other = File(cache, "battery-restore-old.csv").apply { writeText("x"); setLastModified(now - 2 * 3_600_000L) }
        exportViaLocalFile(cache, write = { it.writeText("a") }, open = { ByteArrayOutputStream() }, now = now)
        assertFalse(stale.exists())
        assertTrue(fresh.exists())
        assertTrue(other.exists())
    }

    @Test fun providerCopiesRunOffTheSharedWorker() {
        val home = source("MainActivity.kt")
        val export = home.substringAfter("if (requestCode == EXPORT_CSV").substringBefore("\n    }\n")
        assertTrue(export.contains("Thread({"))
        assertTrue(export.contains("\"export-copy\""))
        assertFalse(export.contains("Background.io.execute"))
        assertTrue(export.contains("Background.io.submit(java.util.concurrent.Callable { file.bufferedWriter().use(store::exportCsv) })"))

        val range = source("RangeExportActivity.kt").substringAfter("fun copy(context: Context, uri: Uri)").substringBefore("\n        }\n    }")
        assertFalse(range.contains("Background.io.execute"))
        assertTrue(range.contains("Thread({"))
        assertTrue(range.contains("\"range-export-copy\""))
    }
}
