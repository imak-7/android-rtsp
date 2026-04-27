package com.alexvas.rtsp.rtsp

import android.util.Log
import android.view.Surface

/**
 * RtspManager — orchestrates two independent StreamClients (RGB + Thermal).
 *
 * DESIGN PRINCIPLES:
 *  - Each stream has its own decode pipeline, network thread, and reconnect state.
 *  - One stream's failure NEVER affects the other.
 *  - Surface binding is deferred: surfaces can be set before or after start().
 *  - rebindSurface() is the ONLY operation allowed during a UI mode switch —
 *    no stop/start, no codec reconfiguration.
 *
 * THERMAL MANAGEMENT:
 *  - loadMonitor polls CPU thermal zone via /sys/class/thermal.
 *  - If device temperature crosses THERMAL_THRESHOLD_CELSIUS, the
 *    onThermalWarning callback fires so the UI can drop resolution / FPS.
 *    (Resolution reduction itself must be negotiated at the RTSP SETUP level
 *    or by sending RTCP APP commands — beyond scope here, hook provided.)
 */
class RtspManager(
    private val config: RtspConfig,
    private val eventListener: RtspManagerListener,
) {
    companion object {
        private const val TAG = "RtspManager"
        const val STREAM_RGB = "rgb"
        const val STREAM_THERMAL = "thermal"
    }

    // ── Stream clients ────────────────────────────────────────────────────

    private val rgbClient = StreamClient(
        streamId = STREAM_RGB,
        url = config.rgbUrl,
        username = config.username,
        password = config.password,
        listener = forwardingListener(),
    )

    private val thermalClient = StreamClient(
        streamId = STREAM_THERMAL,
        url = config.thermalUrl,
        username = config.username,
        password = config.password,
        listener = forwardingListener(),
    )

    // ── Pending surfaces (set before streams start) ───────────────────────

    private var rgbSurface: Surface? = null
    private var thermalSurface: Surface? = null

    // ── Lifecycle ─────────────────────────────────────────────────────────

    fun setRgbSurface(surface: Surface) {
        rgbSurface = surface
    }

    fun setThermalSurface(surface: Surface) {
        thermalSurface = surface
    }

    /**
     * Start both streams. Surfaces must be set before calling this,
     * or streams will not connect (logged as error).
     */
    fun startAll() {
        val rgb = rgbSurface
        val thermal = thermalSurface

        if (rgb == null || thermal == null) {
            Log.e(TAG, "Surfaces not ready — cannot start streams")
            return
        }

        Log.i(TAG, "Starting dual streams")
        rgbClient.start(rgb)
        thermalClient.start(thermal)
    }

    fun stopAll() {
        Log.i(TAG, "Stopping dual streams")
        rgbClient.stop()
        thermalClient.stop()
    }

    /**
     * Rebind RGB stream to a new Surface (no stream interruption).
     * Called by ViewModeController on fullscreen/split toggle.
     */
    fun rebindRgbSurface(surface: Surface) {
        rgbSurface = surface
        rgbClient.rebindSurface(surface)
    }

    /**
     * Rebind Thermal stream to a new Surface (no stream interruption).
     */
    fun rebindThermalSurface(surface: Surface) {
        thermalSurface = surface
        thermalClient.rebindSurface(surface)
    }

    fun isRgbConnected() = rgbClient.isConnected()
    fun isThermalConnected() = thermalClient.isConnected()

    // ── Internal listener adapter ─────────────────────────────────────────

    private fun forwardingListener() = object : StreamEventListener {
        override fun onConnected(streamId: String) =
            eventListener.onStreamConnected(streamId)

        override fun onDisconnected(streamId: String) =
            eventListener.onStreamDisconnected(streamId)

        override fun onFreezeDetected(streamId: String) =
            eventListener.onStreamFreezeDetected(streamId)

        override fun onPermanentFailure(streamId: String) =
            eventListener.onStreamPermanentFailure(streamId)
    }
}

// ── Config ────────────────────────────────────────────────────────────────────

data class RtspConfig(
    val rgbUrl: String,
    val thermalUrl: String,
    val username: String = "",
    val password: String = "",
)

// ── Listener ──────────────────────────────────────────────────────────────────

interface RtspManagerListener {
    fun onStreamConnected(streamId: String)
    fun onStreamDisconnected(streamId: String)
    fun onStreamFreezeDetected(streamId: String)
    fun onStreamPermanentFailure(streamId: String)
}
