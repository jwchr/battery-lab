package com.batterylab.personal

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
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
        raw.use { gunzip(it).bufferedReader().use(block) }

    /** Reads [raw] as gzip when it starts with the gzip magic bytes, or as plain text otherwise. */
    fun <T> readMaybeGzip(raw: InputStream, block: (BufferedReader) -> T): T = raw.use {
        val input = BufferedInputStream(it).apply { mark(2) }
        val gz = input.read() == 0x1f && input.read() == 0x8b
        input.reset()
        (if (gz) gunzip(input) else input).bufferedReader().use(block)
    }

    /** Writes [raw] as gzip. */
    fun <T> writeGzip(raw: OutputStream, block: (BufferedWriter) -> T): T =
        raw.use { GZIPOutputStream(it).bufferedWriter().use(block) }

    private fun gunzip(raw: InputStream) = DecompressedBackupInputStream(GZIPInputStream(raw))
}

/**
 * What the restore button tells the user when a restore stops. A file that ends early (a download
 * or copy that was cut off) fails inside the unzip code with wording that explains nothing, so say
 * what happened and what to do. Readings are saved in chunks, so whole chunks read before the
 * damage are kept and the last partial chunk is not; a later full restore skips what is already there.
 */
internal fun restoreFailureMessage(e: Throwable): String = when (e) {
    is java.io.EOFException, is java.util.zip.ZipException ->
        "Restore stopped: the backup file is cut off or damaged. Part of it may already be saved. " +
            "Pick a complete copy of the backup and restore again; rows already saved are not added twice."
    else -> "Restore failed: ${e.message ?: e.javaClass.simpleName}"
}

internal class BackupLimitException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Counts bytes after decompression. At the limit a read can still confirm end of stream. */
internal class DecompressedBackupInputStream(
    private val input: InputStream,
    private val limit: Long = 512L * 1024 * 1024
) : InputStream() {
    private var remaining = limit

    override fun read(): Int {
        if (remaining < 0) throw limitExceeded()
        val byte = input.read()
        if (byte != -1 && --remaining < 0) throw limitExceeded()
        return byte
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (offset < 0 || length < 0 || offset > bytes.size - length) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        if (remaining <= 0) return read()
        val count = input.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
        if (count > 0) remaining -= count
        return count
    }

    override fun close() = input.close()

    private fun limitExceeded() = BackupLimitException("The uncompressed backup exceeds the limit of $limit bytes.")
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
