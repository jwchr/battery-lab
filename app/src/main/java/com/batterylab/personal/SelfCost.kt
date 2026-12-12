package com.batterylab.personal

import android.content.Context
import android.os.health.SystemHealthManager
import android.os.health.UidHealthStats
import java.util.Locale

/**
 * Android's own count of what Battery Lab used (issue #112 idea 3), from the system's battery
 * stats for this app. The counts run since Android last reset its battery stats, usually the
 * last time the phone came off the charger after a full charge. Null fields are ones this phone
 * doesn't report.
 */
data class SelfCostSnapshot(
    val bluetoothMams: Long?, val wifiMams: Long?, val mobileMams: Long?,
    val cpuMs: Long?, val onBatteryMs: Long?,
)

object SelfCost {
    /** Reads this app's own snapshot. Off the main thread: it is a call into the system. */
    fun read(context: Context): SelfCostSnapshot? {
        val stats = context.getSystemService(SystemHealthManager::class.java)?.takeMyUidSnapshot() ?: return null
        fun m(key: Int) = if (stats.hasMeasurement(key)) stats.getMeasurement(key) else null
        val user = m(UidHealthStats.MEASUREMENT_USER_CPU_TIME_MS)
        val system = m(UidHealthStats.MEASUREMENT_SYSTEM_CPU_TIME_MS)
        return SelfCostSnapshot(
            m(UidHealthStats.MEASUREMENT_BLUETOOTH_POWER_MAMS), m(UidHealthStats.MEASUREMENT_WIFI_POWER_MAMS),
            m(UidHealthStats.MEASUREMENT_MOBILE_POWER_MAMS),
            if (user == null && system == null) null else (user ?: 0L) + (system ?: 0L),
            m(UidHealthStats.MEASUREMENT_REALTIME_BATTERY_MS),
        )
    }

    /** mA times milliseconds to mAh. */
    fun mah(mams: Long): Double = mams / 3_600_000.0

    /**
     * One plain line for the "What Battery Lab costs" card, or null when Android reported nothing
     * usable. Radio parts this phone doesn't report are left out rather than shown as zero.
     */
    fun line(s: SelfCostSnapshot?): String? {
        if (s == null) return null
        val parts = listOfNotNull(
            s.bluetoothMams?.let { "Bluetooth ${fmtMah(mah(it))}" },
            s.wifiMams?.let { "Wi-Fi ${fmtMah(mah(it))}" },
            s.mobileMams?.let { "mobile data ${fmtMah(mah(it))}" },
            s.cpuMs?.let { "CPU ${fmtMinutes(it)}" },
        )
        if (parts.isEmpty()) return null
        val span = s.onBatteryMs?.takeIf { it > 0 }?.let { " (${fmtHours(it)} on battery)" } ?: ""
        return "Android's count since its battery stats last reset$span: ${parts.joinToString(" · ")}."
    }

    private fun fmtMah(v: Double) = if (v < 10) String.format(Locale.US, "%.1f mAh", v) else String.format(Locale.US, "%,.0f mAh", v)
    private fun fmtMinutes(ms: Long) = (ms / 60_000.0).let { if (it < 10) String.format(Locale.US, "%.1f min", it) else String.format(Locale.US, "%,.0f min", it) }
    private fun fmtHours(ms: Long) = (ms / 3_600_000.0).let { if (it < 48) String.format(Locale.US, "%.1f h", it) else String.format(Locale.US, "%.1f days", it / 24) }
}
