package com.batterylab.rf

/** One access point from a scan batch. [bssid] and [ssid] stay in memory; files get a device number. */
class WifiHit(val bssid: String, val ssid: String?, val levelDbm: Int, val freqMhz: Int, val tBootNs: Long)

/** What the Wi-Fi scan needs from Android (R26). */
interface WifiScanPort {
    /** Null when scanning may run; otherwise the status that says why not. */
    fun blocker(): String?
    fun locationOn(): Boolean
    /** Asks Android for a scan. False means Android refused the request (throttled, idle, or failed). */
    fun requestScan(): Boolean
    /** Every scan-results broadcast, ours or another app's, delivered only between these two calls. */
    fun watchResults(listener: (updated: Boolean) -> Unit)
    fun unwatchResults()
    /** The current batch. */
    fun results(): List<WifiHit>
}

/** Shared by sessions in the app process. Every request attempt counts toward the gap. */
class WifiScanPacing {
    private var lastRequestNs: Long? = null

    @Synchronized
    fun requestWhenDue(nowNs: Long, request: () -> Unit): Long {
        val waitNs = lastRequestNs?.let { WifiScanStream.REQUEST_GAP_NS - (nowNs - it) } ?: 0L
        if (waitNs > 0) return waitNs
        lastRequestNs = nowNs
        request()
        return WifiScanStream.REQUEST_GAP_NS
    }
}

/**
 * wifi_scan (R26): asks for a scan at most once every 31 seconds across sessions, which stays
 * inside Android's limit of four requests per two minutes, and never while Location is off. Every
 * results broadcast is handled, including those from other apps' scans. A batch Android marks as
 * not updated is stored as an event with no rows. From an updated batch each access point is stored
 * with its own timestamp, level and frequency, skipping results from before this stream started
 * and results already stored with the same timestamp.
 */
class WifiScanStream(
    private val port: WifiScanPort,
    private val scheduler: Scheduler,
    private val emitters: EmitterTable,
    private val pacing: WifiScanPacing,
) : Stream {
    companion object {
        const val REQUEST_GAP_NS = 31 * NS_PER_S
        const val FREQ = "freq_mhz"
        const val NOT_UPDATED = "results_not_updated"
        const val REFUSED = "scan_request_refused"
        const val REQUESTED = "scan_requested"
    }

    override val id = "wifi_scan"
    override val kind = Kinds.WIFI_SCAN
    override val nominalRateHz = 0.0
    override val extraColumns = listOf(FREQ)

    private val lock = Any()
    private var sink: StreamSink? = null
    private var started = false
    private var startNs = 0L
    private var stopped = false
    private var watching = false
    private var timer: Cancellable? = null
    private val stored = HashSet<String>()

    override fun start(sink: StreamSink) { synchronized(lock) {
        if (started || stopped) return
        started = true
        startNs = scheduler.bootNs()
        this.sink = sink
        val blocked = try { port.blocker() } catch (_: Exception) { Status.PERMISSION_NEEDED }
        if (blocked != null) { sink.status(blocked); return }
        try { port.watchResults { updated -> batch(updated) }; watching = true }
        catch (_: SecurityException) { sink.status(Status.PERMISSION_NEEDED); return }
        tick()
    } }

    /** Lock held. Wait out any remaining gap, even when the last request was in another session. */
    private fun tick() {
        if (stopped) return
        val s = sink ?: return
        val locOn = try { port.locationOn() } catch (_: Exception) { false }
        val delay = if (!locOn) {
            s.status(Status.LOCATION_OFF)
            REQUEST_GAP_NS
        } else pacing.requestWhenDue(scheduler.bootNs()) {
            val ok = try { port.requestScan() } catch (_: SecurityException) { s.status(Status.PERMISSION_NEEDED); false }
                catch (_: Exception) { false }
            if (ok) { s.status(Status.RECORDING); s.note(REQUESTED) } else s.note(REFUSED, "throttled, idle or failed")
        }
        timer = scheduler.schedule(delay) { synchronized(lock) { tick() } }
    }

    private fun batch(updated: Boolean) { synchronized(lock) {
        if (stopped || !started) return
        val s = sink ?: return
        if (!updated) { s.note(NOT_UPDATED); return }
        val hits = try { port.results() } catch (_: SecurityException) { s.status(Status.PERMISSION_NEEDED); return }
            catch (_: Exception) { return }
        val nowNs = scheduler.bootNs()
        val nowWall = scheduler.wallMs()
        var lost = 0
        for (h in hits) {
            if (h.tBootNs < startNs) continue
            if (!stored.add("${h.bssid.uppercase()}|${h.tBootNs}")) continue
            val wall = nowWall - (nowNs - h.tBootNs) / 1_000_000
            val n = emitters.see(EmitterTable.WIFI, h.bssid, h.levelDbm, h.tBootNs, wall,
                band = EmitterTable.band(h.freqMhz), name = h.ssid)
            if (n == null) { lost++; continue }
            s.observe(Obs(h.tBootNs, wall, n, h.levelDbm, Status.OK, mapOf(FREQ to h.freqMhz.toString())))
        }
        if (lost > 0) s.dropped(lost)
    } }

    /** Safe to call twice. After it returns no request is made and no late broadcast is written. */
    override fun stop() { synchronized(lock) {
        if (stopped) return
        stopped = true
        timer?.cancel(); timer = null
        if (watching) { try { port.unwatchResults() } catch (_: Exception) { } }
        watching = false
        stored.clear()
    } }
}
