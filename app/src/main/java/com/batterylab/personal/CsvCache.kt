package com.batterylab.personal

import java.io.File

internal fun staleCsvCopy(name: String, prefix: String, modifiedMs: Long, nowMs: Long): Boolean =
    name.startsWith(prefix) && name.endsWith(".csv") && nowMs - modifiedMs > 3_600_000L

/** Call on a worker before creating another temporary copy. */
internal fun sweepCsvCopies(cacheDir: File, prefix: String, nowMs: Long = System.currentTimeMillis()) {
    cacheDir.listFiles { file -> file.isFile && staleCsvCopy(file.name, prefix, file.lastModified(), nowMs) }
        ?.forEach { it.delete() }
}
