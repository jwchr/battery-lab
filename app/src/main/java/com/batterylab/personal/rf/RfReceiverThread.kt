package com.batterylab.personal.rf

import android.os.Handler
import android.os.HandlerThread

/**
 * The background thread that RF Lab's scan receivers (Wi-Fi scan results, Bluetooth on/off) run on,
 * so their hashing and file writes never block the screen. Started the first time a session watches
 * a broadcast and kept for the process: an idle looper sleeps and wakes nothing.
 */
object RfReceiverThread {
    val handler: Handler by lazy { Handler(HandlerThread("rf-receivers").apply { start() }.looper) }
}
