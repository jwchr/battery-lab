package com.batterylab.personal.rf

import com.batterylab.personal.Background
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException

private val archiveCopiesInUse = HashSet<File>()

/** A provider transfer owns its cached copy until the copy and all local work are finished. */
internal fun <T> withRfArchiveCopy(cacheDir: File, prefix: String, nowMs: Long = System.currentTimeMillis(),
                                  transfer: (File) -> T): T {
    val copy = synchronized(archiveCopiesInUse) {
        cacheDir.listFiles { file ->
            file.isFile && (file.name.startsWith("rf-export-") || file.name.startsWith("rf-import-")) &&
                file !in archiveCopiesInUse && nowMs - file.lastModified() > 3_600_000L
        }?.forEach { it.delete() }
        File.createTempFile(prefix, ".zip", cacheDir).also { archiveCopiesInUse.add(it) }
    }
    try {
        return transfer(copy)
    } finally {
        synchronized(archiveCopiesInUse) {
            archiveCopiesInUse.remove(copy)
            copy.delete()
        }
    }
}

/** Wait only on the transfer thread. The shared worker touches local files, never a provider. */
internal fun <T> runLocalArchiveWork(work: () -> T): T = try {
    Background.io.submit(Callable { work() }).get()
} catch (e: ExecutionException) {
    throw e.cause ?: e
}
