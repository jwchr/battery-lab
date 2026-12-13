package com.batterylab.rf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** T11: import rejects each bad archive and writes nothing outside its staging folder, which is gone afterward. */
class ImportRulesTest {
    private val propsText = "format=1\nmin_reader=1\nid=1\nstart_boot_ns=1\nprovenance=LIVE\nscope=my_links\nstate=complete\n"
    private val valid = listOf(FileNames.PROPERTIES to propsText.toByteArray(),
        FileNames.STREAMS to "id,kind\nwifi,wifi_link\n".toByteArray(),
        "obs_wifi.csv" to "seq,t_boot_ns,t_wall_ms,emitter,rssi_dbm,status\n1,1,0,0,-60,ok\n".toByteArray())

    private fun zip(entries: List<Pair<String, ByteArray>>): ByteArray = ByteArrayOutputStream().also { bo ->
        ZipOutputStream(bo).use { z -> for ((n, d) in entries) { z.putNextEntry(ZipEntry(n)); z.write(d); z.closeEntry() } }
    }.toByteArray()

    /** Imports [bytes] into a store whose root also holds a canary folder, and checks nothing leaked. */
    private fun rejected(bytes: ByteArray, expect: String? = null, input: InputStream = ByteArrayInputStream(bytes)): String {
        val parent = newRoot()
        val root = File(parent, "rf").apply { mkdirs() }
        val store = SessionStore(root)
        val existing = store.newId(1_600_000_000_000L).also { File(store.dir(it).apply { mkdirs() }, FileNames.PROPERTIES).writeText(propsText) }
        val before = allFiles(parent)
                val r = SessionArchive.import(input, store, 1_700_000_000_000L)
        assertTrue("expected a rejection, got $r", r is ImportResult.Rejected)
        assertEquals(before, allFiles(parent))
        assertEquals(listOf(existing), store.ids())
        assertFalse("the staging folder is gone", store.stagingDir.exists() && store.stagingDir.list()!!.isNotEmpty())
        val reason = (r as ImportResult.Rejected).reason
        if (expect != null) assertTrue(reason, reason.contains(expect))
        return reason
    }

    @Test fun aValidArchiveImportsAsANewMarkedSession() {
        val store = SessionStore(newRoot())
        val r = SessionArchive.import(ByteArrayInputStream(zip(valid)), store, 1_700_000_000_000L)
        assertTrue(r.toString(), r is ImportResult.Imported)
        val info = SessionReader.read(store.dir((r as ImportResult.Imported).id))
        assertTrue(info.imported)
        assertEquals(r.id, info.id)
        assertFalse(store.stagingDir.exists() && store.stagingDir.list()!!.isNotEmpty())
    }

    @Test fun aRecordedSessionAtTheSizeLimitStillImports() {
        val root = newRoot()
        val (c, sch) = controller(root)
        try {
            val stream = object : Stream {
                override val id = "fixture"
                override val kind = Kinds.UNKNOWN
                override val nominalRateHz = 0.0
                override val binary = true
                override fun start(sink: StreamSink) {
                    val chunk = ByteArray(16 * 1024) { it.toByte() }
                    repeat(1_024) { sink.binary(sch.now, sch.wall, chunk) }
                }
                override fun stop() { }
            }
            val started = c.start(StartRequest(Scope.MY_LINKS, Provenance.SIMULATED, streams = { listOf(stream) }))
                as StartResult.Started
            sch.advance(0) // Finish the size-limited recording.
            assertEquals(StopReason.SIZE_LIMIT, c.snapshot()?.stopReason)
            val limit = SessionController.SIZE_LIMIT_BYTES
            val size = c.store.sizeOf(started.id)
            assertTrue("recorded $size bytes", size in (limit - 64 * 1024)..limit)
            val source = c.store.dir(started.id)
            val archive = File(root, "session.zip")
            archive.outputStream().use { SessionArchive.export(source, it) }
            val imported = SessionArchive.import(archive, c.store, sch.wallMs())
            assertTrue(imported.toString(), imported is ImportResult.Imported)
            val dest = c.store.dir((imported as ImportResult.Imported).id)
            assertTrue(SessionReader.read(dest).imported)
            for (file in source.listFiles()!!.filter { it.name != FileNames.PROPERTIES }) {
                assertEquals(file.name, -1L, Files.mismatch(file.toPath(), File(dest, file.name).toPath()))
            }
        } finally {
            c.stop()
            root.deleteRecursively()
        }
    }

    @Test fun nextImportClearsLeftoversBeforeReadingItsArchive() {
        val store = SessionStore(newRoot())
        val oldZip = File(store.stagingDir, "import-aborted.zip")
        val partial = File(store.stagingDir, "session-aborted").apply { mkdirs() }
        oldZip.writeText("partial zip")
        File(partial, FileNames.PROPERTIES).writeText(propsText)
        val input = object : ByteArrayInputStream(zip(valid)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                assertFalse(oldZip.exists())
                assertFalse(partial.exists())
                return super.read(b, off, len)
            }
        }
        assertTrue(SessionArchive.import(input, store, 1_700_000_000_000L) is ImportResult.Imported)
        assertFalse(store.stagingDir.exists())
    }

    @Test fun anOutOfMemoryDuringImportReturnsTheSizeMessageAndCleansStaging() {
        val store = SessionStore(newRoot())
        val input = object : InputStream() {
            override fun read(): Int = throw OutOfMemoryError("Synthetic memory failure")
        }
        assertEquals(ImportResult.Rejected("This session is too large to open on this phone."),
            SessionArchive.import(input, store, 1_700_000_000_000L))
        assertTrue(store.ids().isEmpty())
        assertFalse(store.stagingDir.exists())
    }

    @Test fun badNamesRejectTheWholeArchive() {
        for (name in listOf("../obs_x.csv", "..", "obs_..csv", "/obs_x.csv", "/tmp/obs_x.csv", "sub/obs_x.csv",
            "sub\\obs_x.csv", "obs_x\u0000.csv", "notes.txt", "obs_x.dat", "bin_x.csv", "obs_UPPER.csv",
            "obs_${"a".repeat(25)}.csv", "obs_.csv", "session.properties.tmp")) {
            rejected(RawZip().entry(FileNames.PROPERTIES, propsText.toByteArray()).entry(name, "x\n".toByteArray()).bytes(),
                "name")
        }
        rejected(zip(valid + ("folder/" to ByteArray(0))), "folder")
    }

    @Test fun aDuplicateNameRejects() {
        rejected(RawZip().entry(FileNames.PROPERTIES, propsText.toByteArray()).entry("obs_a.csv", "1\n".toByteArray())
            .entry("obs_a.csv", "2\n".toByteArray()).bytes(), "twice")
    }

    @Test fun moreThan64EntriesRejects() {
        val many = (1..64).map { "obs_s$it.csv" to "seq\n".toByteArray() }
        rejected(zip(listOf(FileNames.PROPERTIES to propsText.toByteArray()) + many), "64 entries")
    }

    @Test fun anEntryPast24MbRejects() {
        rejected(zip(valid + ("bin_big.dat" to ByteArray(24 * 1024 * 1024 + 1))), "24 MB")
    }

    @Test fun aTotalPast32MbRejects() {
        val sixteen = ByteArray(16 * 1024 * 1024)
        rejected(zip(valid + listOf("bin_a.dat" to sixteen, "bin_b.dat" to sixteen)), "32 MB")
    }

    @Test fun aFalseSizeFieldRejects() {
        val data = ByteArray(5000) { (it % 50).toByte() }
        // The header claims 100 bytes; the bytes read say otherwise.
        rejected(RawZip().entry(FileNames.PROPERTIES, propsText.toByteArray())
            .entry("bin_x.dat", data, deflate = true, declaredSize = 100).bytes())
        // A size field that claims little cannot sneak a large entry past the 24 MB count.
        rejected(RawZip().entry(FileNames.PROPERTIES, propsText.toByteArray())
            .entry("bin_x.dat", ByteArray(25 * 1024 * 1024), deflate = true, declaredSize = 10).bytes(), "24 MB")
    }

    @Test fun anUnsupportedMinReaderRejects() {
        val newer = propsText.replace("min_reader=1", "min_reader=2").toByteArray()
        rejected(zip(listOf(FileNames.PROPERTIES to newer) + valid.drop(1)), "newer")
    }

    @Test fun anArchiveWithoutPropertiesOrNotAZipRejects() {
        rejected(zip(valid.drop(1)), "session.properties")
        rejected("not a zip at all".toByteArray())
        rejected(zip(listOf(FileNames.PROPERTIES to "format=1\n".toByteArray())))
    }

    @Test fun aFileLargerThan64MbIsRefusedWhileCopying() {
        val total = 64L * 1024 * 1024 + 1
        val big = object : InputStream() {
            var left = total
            override fun read(): Int = if (left-- > 0) 0 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val n = minOf(len.toLong(), left).toInt(); left -= n; return n
            }
        }
        rejected(ByteArray(0), "64 MB", big)
    }
}
