package com.batterylab.personal

object GapReasons {
    // JobScheduler.PENDING_JOB_REASON_* values, kept here so this works outside Android.
    fun reasonLabel(code: Int): String? = when (code) {
        1 -> "Battery Lab was blocked from running" // APP
        2 -> "Android moved Battery Lab to a low-priority standby group" // APP_STANDBY
        3 -> "Battery Lab's background use is restricted in Settings" // BACKGROUND_RESTRICTION
        10 -> "Android expected the app wouldn't be opened soon" // CONSTRAINT_PREFETCH
        12 -> "the phone was dozing, in battery saver, hot, or low on memory" // DEVICE_STATE
        13 -> "Android delayed it to save battery" // JOB_SCHEDULER_OPTIMIZATION
        14 -> "Battery Lab used up its background time allowance" // QUOTA
        15 -> "a user action, like force stop, paused it" // USER
        0, // UNDEFINED
        -1, // EXECUTING
        -2, // INVALID_JOB_ID
        4, // CONSTRAINT_BATTERY_NOT_LOW
        5, // CONSTRAINT_CHARGING
        6, // CONSTRAINT_CONNECTIVITY
        7, // CONSTRAINT_CONTENT_TRIGGER
        8, // CONSTRAINT_DEVICE_IDLE
        9, // CONSTRAINT_MINIMUM_LATENCY
        11, // CONSTRAINT_STORAGE_NOT_LOW
        16 -> null // CONSTRAINT_DEADLINE
        else -> "another Android condition (code $code)"
    }

    fun bucketLabel(bucket: Int): String? = when (bucket) {
        5 -> "exempted"
        10 -> "active"
        20 -> "working set"
        30 -> "frequent"
        40 -> "rare"
        45 -> "restricted"
        else -> null
    }

    data class GapNote(
        val fromMs: Long,
        val toMs: Long,
        val restarted: Boolean,
        val reasons: List<String>,
        val bucket: String?,
    )

    fun explain(
        previousRunMs: Long,
        nowMs: Long,
        bootMs: Long,
        history: List<Pair<Long, IntArray>>,
        bucket: Int?,
        /** From Android's boot counter when both runs know it; wall-clock boot time can jump with clock changes. */
        restartedByCount: Boolean? = null,
    ): GapNote {
        val counts = linkedMapOf<String, Int>()
        for ((timestamp, codes) in history) {
            if (timestamp !in previousRunMs..nowMs) continue
            for (code in codes) {
                val label = reasonLabel(code) ?: continue
                counts[label] = counts.getOrDefault(label, 0) + 1
            }
        }
        // The stable sort preserves the map's first-seen order when counts match.
        val reasons = counts.entries.sortedByDescending { it.value }.map { it.key }
        return GapNote(previousRunMs, nowMs, restartedByCount ?: (bootMs > previousRunMs), reasons, bucket?.let(::bucketLabel))
    }

    /**
     * Time since the previous run. Within one boot the steady clock is used, so a wall-clock change
     * can't fake or hide a gap; across a restart (or when the boot is unknown) the wall clock is all there is.
     */
    fun sinceLastRun(nowMs: Long, previousMs: Long, nowElapsedMs: Long, previousElapsedMs: Long, sameBoot: Boolean?): Long =
        if (sameBoot == true && previousElapsedMs in 1..nowElapsedMs) nowElapsedMs - previousElapsedMs else nowMs - previousMs

    /** [historySupported] is false before Android 16, where the app can't ask Android for its reasons at all. */
    fun summary(n: GapNote, historySupported: Boolean = true): String {
        val reasons = if (n.restarted) listOf("the phone restarted") + n.reasons else n.reasons
        val explanation = reasons.joinToString("; ").ifEmpty {
            if (historySupported) "Android didn't say why" else "reason unavailable before Android 16"
        }
        return when (n.bucket) {
            "rare", "restricted" -> "$explanation (standby group: ${n.bucket})"
            else -> explanation
        }
    }

    // Each line starts with the times, restart flag and bucket, followed by one field per reason.
    fun encode(notes: List<GapNote>): String = notes.joinToString("\n") { note ->
        val fields = listOf(note.fromMs.toString(), note.toMs.toString(), note.restarted.toString(),
            note.bucket.orEmpty()) + note.reasons
        fields.joinToString("\t") { field -> field.filterNot { it == '\t' || it == '\r' || it == '\n' } }
    }

    fun decode(text: String?): List<GapNote> = text.orEmpty().lineSequence().mapNotNull { line ->
        val fields = line.split('\t')
        if (fields.size < 4) return@mapNotNull null
        val fromMs = fields[0].toLongOrNull() ?: return@mapNotNull null
        val toMs = fields[1].toLongOrNull() ?: return@mapNotNull null
        if (fromMs < 0L || toMs < fromMs) return@mapNotNull null
        val restarted = fields[2].toBooleanStrictOrNull() ?: return@mapNotNull null
        GapNote(fromMs, toMs, restarted, fields.drop(4), fields[3].ifEmpty { null })
    }.toList()

    fun append(existing: List<GapNote>, note: GapNote, keep: Int = 20): List<GapNote> =
        (existing + note).takeLast(keep.coerceAtLeast(0))
}
