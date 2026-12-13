package com.batterylab.rf

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackReader
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

sealed class ImportResult {
    data class Imported(val id: String) : ImportResult()
    data class Rejected(val reason: String) : ImportResult()
}

/**
 * Export and import of one session as a zip (R16). Copies to and from document providers
 * belong to the caller.
 */
object SessionArchive {
    const val MAX_ARCHIVE_BYTES = 64L * 1024 * 1024
    const val MAX_ENTRIES = 64
    const val MAX_ENTRY_BYTES = 24L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 32L * 1024 * 1024
    const val TOO_LARGE_TO_OPEN = "This session is too large to open on this phone."

    private class Reject(val reason: String) : Exception(reason)

    /**
     * Writes every allowlisted file of the session as one flat zip. A session with a device table
     * (R17) leaves the phone without keys: devices are renumbered from 1 in first-seen order, the
     * key column is dropped, and names and aliases are kept only when [includeNames] is set.
     */
    fun export(dir: File, out: OutputStream, includeNames: Boolean = false) {
        val files = dir.listFiles()?.filter { it.isFile && FileNames.allowed(it.name) }?.sortedBy { it.name } ?: emptyList()
        val emitters = files.firstOrNull { it.name == FileNames.EMITTERS }?.let { readLatestEmitters(it) }
        val renumber = emitters?.let { renumbering(it) }
        ZipOutputStream(out).use { zip ->
            for (f in files) {
                zip.putNextEntry(ZipEntry(f.name))
                val blankAliases = !includeNames && f.name == FileNames.obs("ble_scan")
                when {
                    emitters != null && renumber != null && f.name == FileNames.EMITTERS ->
                        writeEmitters(emitters, renumber, includeNames, zip)
                    blankAliases || (renumber != null && FileNames.streamOfObs(f.name) != null) ->
                        writeObservations(f, renumber, blankAliases, zip)
                    renumber != null && !includeNames && f.name == FileNames.PROPERTIES -> {
                        val props = Props.parse(f.readText(Charsets.UTF_8))
                        props[Keys.IDENTIFIER_MODE] = Keys.MODE_NONE
                        zip.write(Props.write(props).toByteArray(Charsets.UTF_8))
                    }
                    else -> f.inputStream().use { it.copyTo(zip) }
                }
                zip.closeEntry()
            }
        }
    }

    /** A device number in one form ("01" and "1" are the same device), or null when it is not a number. */
    private fun num(v: String?): String? = v?.trim()?.toIntOrNull()?.toString()

    /** Old device number to new, from 1 in first-seen order. */
    private fun renumbering(t: CsvTable): Map<String, String> {
        val rows = t.rows.mapNotNull { r ->
            val n = t.cell(r, "emitter")?.toIntOrNull() ?: return@mapNotNull null
            Triple(n, t.cell(r, "first_boot_ns")?.toLongOrNull() ?: Long.MAX_VALUE, r)
        }.sortedWith(compareBy({ it.second }, { it.first }))
        val m = LinkedHashMap<String, String>()
        rows.forEachIndexed { i, (n, _, _) -> m[n.toString()] = (i + 1).toString() }
        return m
    }

    private fun writeEmitters(t: CsvTable, renumber: Map<String, String>, includeNames: Boolean, out: OutputStream) {
        val drop = setOf("key") + (if (includeNames) emptySet() else setOf("name"))
        val keep = t.header.indices.filter { t.header[it] !in drop }
        val header = keep.map { t.header[it] }
        val nameCol = header.indexOf("name")
        val writer = out.writer(Charsets.UTF_8).buffered()
        writer.write(Csv.line(header))
        val rows = t.rows.filter { r -> num(t.cell(r, "emitter")) in renumber }
            .sortedBy { r -> renumber.getValue(num(t.cell(r, "emitter"))!!).toInt() }
        for (r in rows) {
            val cells = keep.map { i ->
                val v = r.getOrElse(i) { "" }
                when (t.header[i]) {
                    "emitter" -> renumber.getValue(num(v)!!)
                    "alias" -> if (includeNames) v else ""
                    else -> v
                }
            }
            writer.write(Csv.line(cells, if (nameCol >= 0) setOf(nameCol) else emptySet()))
        }
        // Flush this entry without closing the shared ZIP stream.
        writer.flush()
    }

    /** Emitter 0 (the stream's own device) stays 0; a number with no device becomes empty. */
    private fun writeObservations(file: File, renumber: Map<String, String>?, blankAliases: Boolean, out: OutputStream) {
        val writer = out.writer(Charsets.UTF_8).buffered()
        PushbackReader(file.bufferedReader(Charsets.UTF_8), 1).use { reader ->
            val header = nextCsvRecord(reader) ?: emptyList()
            val col = header.indexOf("emitter")
            val aliasCol = if (blankAliases) header.indexOf("alias") else -1
            writer.write(Csv.line(header))
            while (true) {
                val row = nextCsvRecord(reader) ?: break
                val cells = row.mapIndexed { i, v ->
                    when {
                        i == aliasCol -> ""
                        i == col && renumber != null && num(v) != "0" && v.isNotEmpty() -> renumber[num(v)] ?: ""
                        else -> v
                    }
                }
                writer.write(Csv.line(cells))
            }
        }
        // Closing a writer here would close the ZIP before the remaining entries.
        writer.flush()
    }

    /** Keep only the latest row per device, rather than a copy of the whole metadata file. */
    private fun readLatestEmitters(file: File): CsvTable =
        PushbackReader(file.bufferedReader(Charsets.UTF_8), 1).use { reader ->
            val header = nextCsvRecord(reader) ?: emptyList()
            val table = CsvTable(header, emptyList())
            val latest = LinkedHashMap<String, List<String>>()
            while (true) {
                val row = nextCsvRecord(reader) ?: break
                val number = table.cell(row, "emitter") ?: continue
                latest.remove(number)
                latest[number] = row
            }
            EmitterFile.latest(CsvTable(header, latest.values.toList()))
        }

    /**
     * Split complete logical records, not physical lines: quoted cells can contain newlines.
     * Csv remains the parsing oracle. Blank records and an unterminated final record retain
     * its existing behavior, while memory holds only one record plus fixed reader buffers.
     */
    private fun nextCsvRecord(reader: PushbackReader): List<String>? {
        val record = StringBuilder()
        var inQuotes = false
        while (true) {
            val c = reader.read()
            if (c < 0) return null // No record terminator: a torn last write, as in Csv.parse.
            record.append(c.toChar())
            if (c == '"'.code) {
                if (inQuotes) {
                    val next = reader.read()
                    if (next == '"'.code) record.append('"')
                    else {
                        inQuotes = false
                        if (next >= 0) reader.unread(next)
                    }
                } else inQuotes = true
            }
            if (c == '\n'.code && !inQuotes) {
                val cells = Csv.parse(record.toString()).header
                if (cells.isNotEmpty()) return cells
                record.setLength(0)
            }
        }
    }

    /** Copies the stream into staging before validating and importing it. */
    fun import(input: InputStream, store: SessionStore, wallMs: Long,
               maxArchiveBytes: Long = MAX_ARCHIVE_BYTES, activeId: () -> String? = { null }): ImportResult =
        importZip(store, wallMs, activeId) { staging ->
            File.createTempFile("import-", ".zip", staging).also { copyZip(input, it, maxArchiveBytes) }
        }

    /** Imports a local copy, leaving its cleanup to the caller. */
    fun import(file: File, store: SessionStore, wallMs: Long, activeId: () -> String? = { null }): ImportResult =
        importZip(store, wallMs, activeId) {
            if (file.length() > MAX_ARCHIVE_BYTES) throw Reject("The file is larger than 64 MB")
            file
        }

    /**
     * Removes leftovers from an interrupted import, then validates and unpacks the zip in staging.
     * Only a validated folder is moved into sessions. [activeId] is read before retention so a
     * recording in progress is kept. Imports share the staging folder and run one at a time.
     */
    @Synchronized
    private fun importZip(store: SessionStore, wallMs: Long, activeId: () -> String?,
                          source: (File) -> File): ImportResult {
        val staging = store.stagingDir
        try {
            if (!staging.deleteRecursively() || !staging.mkdirs()) throw Reject("Could not prepare the staging folder")
            val zip = source(staging)
            val folder = File(staging, "session")
            unpack(zip, folder)
            if (!File(folder, FileNames.PROPERTIES).isFile) throw Reject("The file has no session.properties")
            try { SessionReader.read(folder) } catch (e: RfFormatException) { throw Reject(e.message ?: "The session does not parse") }
            val id = store.newId(wallMs)
            updateProperties(folder) {
                it[Keys.ID] = id
                it[Keys.IMPORTED] = "true"
            }
            store.sessionsDir.mkdirs()
            Files.move(folder.toPath(), store.dir(id).toPath(), StandardCopyOption.ATOMIC_MOVE)
            store.enforceRetention(keep = setOfNotNull(id, activeId()))
            return ImportResult.Imported(id)
        } catch (e: Reject) {
            return ImportResult.Rejected(e.reason)
        } catch (_: OutOfMemoryError) {
            return ImportResult.Rejected(TOO_LARGE_TO_OPEN)
        } catch (e: Exception) {
            return ImportResult.Rejected("The file could not be read (${e.javaClass.simpleName})")
        } finally {
            staging.deleteRecursively()
        }
    }

    /** Copies the archive without letting a provider fill the cache with an oversized download. */
    fun copyZip(input: InputStream, to: File, max: Long = MAX_ARCHIVE_BYTES) {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        FileOutputStream(to).use { out ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > max) throw Reject("The file is larger than 64 MB")
                out.write(buf, 0, n)
            }
        }
    }

    private fun unpack(zipFile: File, folder: File) {
        if (!folder.mkdirs()) throw Reject("Could not create the staging folder")
        val seen = HashSet<String>()
        var total = 0L
        val buf = ByteArray(64 * 1024)
        try {
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    if (seen.size + 1 > MAX_ENTRIES) throw Reject("The file has more than $MAX_ENTRIES entries")
                    if (entry.isDirectory) throw Reject("The file contains a folder")
                    if (!FileNames.allowed(name)) throw Reject("The file contains a name RF Lab does not accept")
                    if (!seen.add(name)) throw Reject("The file contains the same name twice")
                    // The name is one of the validated forms, so it cannot leave the staging folder.
                    var entryBytes = 0L
                    FileOutputStream(File(folder, name)).use { out ->
                        while (true) {
                            val n = zip.read(buf)
                            if (n < 0) break
                            entryBytes += n
                            total += n
                            if (entryBytes > MAX_ENTRY_BYTES) throw Reject("An entry is larger than 24 MB")
                            if (total > MAX_TOTAL_BYTES) throw Reject("The entries add up to more than 32 MB")
                            out.write(buf, 0, n)
                        }
                    }
                    zip.closeEntry()
                }
            }
        } catch (e: Reject) {
            throw e
        } catch (e: java.util.zip.ZipException) {
            throw Reject("The file is not a valid zip")
        } catch (e: IllegalArgumentException) {
            throw Reject("The file is not a valid zip")
        }
        if (seen.isEmpty()) throw Reject("The file is empty")
    }
}
