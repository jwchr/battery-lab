package com.batterylab.personal

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Reads and writes backup files as text and always closes the opened stream, even when the gzip
 * header throws (a damaged file on read, a full disk on write).
 */
internal object BackupStreams {
    /** Reads [raw] as gzip. */
    fun <T> readGzip(raw: InputStream, block: (BufferedReader) -> T): T =
        raw.use { GZIPInputStream(it).bufferedReader().use(block) }

    /** Reads [raw] as gzip when it starts with the gzip magic bytes, or as plain text otherwise. */
    fun <T> readMaybeGzip(raw: InputStream, block: (BufferedReader) -> T): T = raw.use {
        val input = BufferedInputStream(it).apply { mark(2) }
        val gz = input.read() == 0x1f && input.read() == 0x8b
        input.reset()
        (if (gz) GZIPInputStream(input) else input).bufferedReader().use(block)
    }

    /** Writes [raw] as gzip. */
    fun <T> writeGzip(raw: OutputStream, block: (BufferedWriter) -> T): T =
        raw.use { GZIPOutputStream(it).bufferedWriter().use(block) }
}

/**
 * Opens a picked file for a fresh write. "wt" truncates, so a shorter export doesn't leave old rows
 * at the end. Some document providers accept only "w", which Android allows to keep old content,
 * so that fallback is used only when the file can be cut to empty here; otherwise the export fails
 * with a clear message instead of reporting success over leftover rows.
 */
internal fun openTruncating(open: (String) -> java.io.OutputStream?): java.io.OutputStream? = try {
    open("wt")
} catch (e: Exception) {
    if (e is IllegalArgumentException || e is UnsupportedOperationException || e is java.io.FileNotFoundException)
        open("w")?.let(::truncatedOrClosed)
    else throw e
}

private fun truncatedOrClosed(out: java.io.OutputStream): java.io.OutputStream {
    val cut = try { (out as? java.io.FileOutputStream)?.channel?.truncate(0) != null } catch (_: java.io.IOException) { false }
    if (cut) return out
    try { out.close() } catch (_: java.io.IOException) {}
    throw java.io.IOException("the app that holds the file can't replace it; pick a new file name")
}
